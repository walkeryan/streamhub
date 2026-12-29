package com.streamhub.tv.core.data.repo

import com.streamhub.tv.core.data.api.StreamHubApi
import com.streamhub.tv.core.data.auth.SessionStore
import com.streamhub.tv.core.data.auth.ShellEntry
import com.streamhub.tv.core.data.auth.shellEntry
import com.streamhub.tv.core.data.model.Inbox
import com.streamhub.tv.core.data.model.InboxMessage
import com.streamhub.tv.core.data.model.InboxStop
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What the owner sends to this TV: short messages, and the news that a stream was stopped.
 *
 * The TV asks GET /inbox every few seconds, but only while a screen of the app is on show
 * ([watch]) and someone is signed in. The server gives each item once, so this is the only place
 * in the app that asks. The web app inside the TV shell does not ask.
 *
 *  - [message] is the message to show now. Messages wait in line; each is shown for [SHOW_MS].
 *  - [stops] tells the player that the owner stopped a stream of this TV.
 *
 * Nothing is stored. A failed ask is tried again later; an ended session is the HTTP client's to report.
 */
@Singleton
class DeviceSignals internal constructor(
    private val fetch: suspend () -> Inbox,
    private val signedIn: suspend () -> Boolean,
    scope: CoroutineScope,
    /** A clock that only goes forward, in ms. */
    private val now: () -> Long,
) {
    @Inject constructor(api: StreamHubApi, sessions: SessionStore) : this(
        fetch = { api.inbox() },
        signedIn = { shellEntry(sessions.current()) != ShellEntry.Pair },
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + com.streamhub.tv.core.data.crash.BackgroundFailures),
        now = { System.nanoTime() / 1_000_000 },
    )

    private val _message = MutableStateFlow<InboxMessage?>(null)
    val message: StateFlow<InboxMessage?> = _message.asStateFlow()

    private val _stops = MutableSharedFlow<InboxStop>(extraBufferCapacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val stops: SharedFlow<InboxStop> = _stops.asSharedFlow()

    private val watchers = MutableStateFlow(0)
    private val waiting = Channel<InboxMessage>(MAX_WAITING, BufferOverflow.DROP_OLDEST)
    /** One ask at a time: an item is given once, so two asks must not cross. */
    private val asking = Mutex()
    private var askedAt: Long? = null
    private var waitMs = DEFAULT_POLL_S * 1_000L

    init {
        scope.launch {
            watchers.map { it > 0 }.distinctUntilChanged().collectLatest { watched ->
                if (!watched) return@collectLatest
                while (true) {
                    // A screen that comes and goes does not ask more often than the server wants.
                    askedAt?.let { last -> delay((last + waitMs - now()).coerceAtLeast(0)) }
                    ask()
                }
            }
        }
        scope.launch {
            for (next in waiting) {
                _message.value = next
                delay(SHOW_MS)
                _message.value = null
                delay(GAP_MS)
            }
        }
    }

    /** Keeps the inbox asked for as long as the caller runs. Call it while a screen of the app is started. */
    suspend fun watch(): Nothing {
        watchers.update { it + 1 }
        try { awaitCancellation() } finally { watchers.update { it - 1 } }
    }

    /**
     * Asks the inbox now and returns the stops it held (they are also sent on [stops]). For a player
     * about to move to another feed: a stream the owner stopped must not be replaced by itself.
     * Empty when the ask failed or nobody is signed in.
     */
    suspend fun stopsNow(): List<InboxStop> = ask()?.stopped.orEmpty()

    private suspend fun ask(): Inbox? = asking.withLock {
        askedAt = now()
        val inbox = try {
            if (signedIn()) fetch() else null
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            waitMs = FAILED_WAIT_MS
            return@withLock null
        }
        waitMs = (inbox?.pollS ?: DEFAULT_POLL_S).coerceIn(MIN_POLL_S, MAX_POLL_S) * 1_000L
        inbox?.messages?.forEach { if (it.text.isNotBlank()) waiting.trySend(it) }
        inbox?.stopped?.forEach { _stops.tryEmit(it) }
        inbox
    }

    companion object {
        /** How long one message stays on screen. */
        const val SHOW_MS = 12_000L
        /** A short empty moment between two messages, so the second is seen as new. */
        const val GAP_MS = 500L
        const val FAILED_WAIT_MS = 20_000L
        private const val DEFAULT_POLL_S = 10
        private const val MIN_POLL_S = 5
        private const val MAX_POLL_S = 60
        private const val MAX_WAITING = 20
    }
}
