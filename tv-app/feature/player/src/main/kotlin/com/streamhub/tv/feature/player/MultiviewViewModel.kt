package com.streamhub.tv.feature.player

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.streamhub.tv.core.data.api.ApiException
import com.streamhub.tv.core.data.api.StreamHubApi
import com.streamhub.tv.core.data.api.StreamRefusals
import com.streamhub.tv.core.data.auth.Session
import com.streamhub.tv.core.data.auth.SessionStore
import com.streamhub.tv.core.data.auth.sameSwitchSession
import com.streamhub.tv.core.data.model.AlternateFeed
import com.streamhub.tv.core.data.model.InboxStop
import com.streamhub.tv.core.data.model.MultiviewRequest
import com.streamhub.tv.core.data.model.PlaybackDescriptor
import com.streamhub.tv.core.data.model.PlaybackMode
import com.streamhub.tv.core.data.model.PlaybackRequest
import com.streamhub.tv.core.data.repo.AtomicMultiviewLease
import com.streamhub.tv.core.data.repo.AudioPlaybackAttempt
import com.streamhub.tv.core.data.repo.DeviceSignals
import com.streamhub.tv.core.data.repo.audioPlaybackAttempt
import com.streamhub.tv.core.data.repo.PlaybackCoordinator
import com.streamhub.tv.core.player.PlayerFactory
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/** How the two pictures share the screen. */
enum class MultiviewLayout(val label: String) {
    /** Side by side, the same size. */
    Equal("Side by side"),
    /** Side by side, the channel that has the sound the larger one. */
    Large("70 / 30"),
    /** One above the other. */
    Stacked("Top and bottom"),
    /** One in the top left corner, one in the bottom right, their inner corners overlapping a little. */
    Diagonal("Corner to corner"),
    /** The channel that has the sound fills the screen, the other is a small picture in its corner. */
    Pip("Picture in picture"),
    /** Where the viewer put them ("Move and resize"). Offered once there is one. */
    Custom("My layout");

    /** The next one round, for Up and Down on the remote; "My layout" is in the round only when there is one. */
    fun step(by: Int, hasCustom: Boolean): MultiviewLayout {
        val round = offered(hasCustom)
        return round[(round.indexOf(this).coerceAtLeast(0) + by).mod(round.size)]
    }

    companion object {
        fun offered(hasCustom: Boolean): List<MultiviewLayout> = entries.filter { it != Custom || hasCustom }
    }
}

/**
 * A picture where the viewer put it: its centre and its width as fractions of the screen (its height
 * follows, 16:9). Kept as fractions so it means the same on every TV.
 */
data class CustomPane(val cx: Float, val cy: Float, val w: Float) {
    /** Moved by [dx], [dy] steps, kept wholly on a screen of [screen] width to height. */
    fun moved(dx: Int, dy: Int, screen: Float = 16f / 9f): CustomPane = copy(cx = cx + dx * MOVE_STEP, cy = cy + dy * MOVE_STEP * screen).onScreen(screen)
    /** Made larger ([by] > 0) or smaller about its centre, between a fifth of the screen's width and all of it. */
    fun resized(by: Int, screen: Float = 16f / 9f): CustomPane = copy(w = (w + by * SIZE_STEP).coerceIn(MIN_W, minOf(1f, 16f / 9f / screen))).onScreen(screen)
    private fun onScreen(screen: Float): CustomPane {
        val halfW = w / 2f; val halfH = w * 9f / 16f * screen / 2f
        return copy(cx = cx.coerceIn(halfW, 1f - halfW), cy = cy.coerceIn(halfH, 1f - halfH))
    }
    fun rect(width: Float, height: Float): PaneRect { val pw = w * width; val ph = pw * 9f / 16f; return PaneRect(cx * width - pw / 2f, cy * height - ph / 2f, pw, ph) }

    companion object {
        const val MOVE_STEP = 0.02f
        const val SIZE_STEP = 0.03f
        const val MIN_W = 0.2f
        fun of(r: PaneRect, width: Float, height: Float) = CustomPane((r.x + r.width / 2f) / width, (r.y + r.height / 2f) / height, r.width / width)
    }
}

/** "Move and resize": which picture the arrows work on, and whether they move it or size it. */
data class Arrange(val slot: Int, val resize: Boolean = false, /** The second picture's turn: OK after its sizing is "done". */ val second: Boolean = false)

/**
 * What one of the two pictures plays: a live channel, a film, an episode. [name] may be empty until the
 * server has said what it is (a title chosen in the web app comes as an id). [startMs]: where a film
 * goes on from, when that is not where the server last saw it.
 */
data class PaneTitle(val id: String, val name: String = "", val sourceId: String? = null, val variantId: String? = null, val startMs: Long? = null) {
    val live: Boolean get() = id.startsWith("ch:")
    /** What to call it on screen. */
    val label: String get() = name.ifBlank { if (live) "This channel" else "This title" }
}

/** What the split screen opens with: its two pictures, and which one is heard. */
data class MultiviewStart(val panes: List<PaneTitle>, val audioPane: Int = 0)

/**
 * A picture is being chosen for the split screen in the app's own browse and search: [keep] stays, and
 * the next title played takes [pane]. [previous] is what [pane] had, when a running pair asked for
 * another: calling the choice off goes back to it.
 */
data class MultiviewPick(val keep: PaneTitle, val pane: Int = 1, val previous: PaneTitle? = null, val audioPane: Int = 0)

/** The pair once [chosen] is played, or null when it is what the other picture already shows. */
fun pickedPair(pick: MultiviewPick, chosen: PaneTitle): MultiviewStart? {
    if (chosen.id == pick.keep.id) return null
    return MultiviewStart(if (pick.pane == 0) listOf(chosen, pick.keep) else listOf(pick.keep, chosen), pick.audioPane)
}

/** The pair to go back to when the choice is called off, or null when there was only [MultiviewPick.keep]. */
fun cancelledPair(pick: MultiviewPick): MultiviewStart? = pick.previous?.let { pickedPair(pick, it) }

/**
 * Carries a [MultiviewStart] to the split screen, and a [MultiviewPick] to the shell while the viewer
 * browses for the other picture. Process-wide: the activities share the process.
 */
object MultiviewHandoff {
    @Volatile var start: MultiviewStart? = null
    val pick = MutableStateFlow<MultiviewPick?>(null)
}

data class MultiviewState(
    /** What each pane plays; pane 0 is the one the screen was opened from. */
    val selected: List<PaneTitle?> = listOf(null, null),
    /** Starting or stopping; nothing can be changed meanwhile. */
    val busy: Boolean = false,
    /** Both channels are playing. */
    val active: Boolean = false,
    /** The pane that is heard. */
    val audioPane: Int = 0,
    /** Pane 1 is drawn on the left. */
    val swapped: Boolean = false,
    val layout: MultiviewLayout = MultiviewLayout.Equal,
    /** "My layout": each slot's place, or null before the viewer has arranged them. */
    val custom: List<CustomPane>? = null,
    /** "Move and resize" is under way. */
    val arrange: Arrange? = null,
    val menu: Boolean = false,
    /** Why the pair is not playing, when it should be. */
    val failure: String? = null,
    /** Something the screen did by itself that the viewer should know (a pane moved to another feed of its game). */
    val notice: String? = null,
    /** Nothing here can go on (signed out, another profile): the screen closes. */
    val gone: Boolean = false,
)

/** The panes from left to right. */
fun paneOrder(swapped: Boolean): List<Int> = if (swapped) listOf(1, 0) else listOf(0, 1)

/**
 * Which pane each of the screen's two picture slots shows. Side by side the slots are left and right.
 * In picture-in-picture slot 0 is the whole screen and slot 1 the small picture, and the pane that is
 * heard is always the one on the whole screen.
 */
fun slotPanes(s: MultiviewState): List<Int> = if (s.layout == MultiviewLayout.Pip) listOf(s.audioPane, 1 - s.audioPane) else paneOrder(s.swapped)

/** A picture's place on screen, in dp. */
data class PaneRect(val x: Float, val y: Float, val width: Float, val height: Float)

/**
 * Where the two slots are drawn on a [width] x [height] screen; every picture is 16:9. [heardSlot] is
 * the slot of the pane with the sound: in 70 / 30 it is the larger one, wherever it is. Slot 1 is drawn
 * over slot 0 where they overlap (corner to corner, picture in picture, "My layout").
 */
fun slotRects(layout: MultiviewLayout, heardSlot: Int, width: Float, height: Float, custom: List<CustomPane>? = null, gap: Float = 6f): List<PaneRect> {
    fun fitted(w: Float, x: Float, h: Float = height, y: Float = 0f): PaneRect { val ph = minOf(w * 9f / 16f, h); val pw = ph * 16f / 9f; return PaneRect(x + (w - pw) / 2f, y + (h - ph) / 2f, pw, ph) }
    return when (layout) {
        MultiviewLayout.Equal -> { val w = (width - 3 * gap) / 2f; listOf(fitted(w, gap), fitted(w, 2 * gap + w)) }
        MultiviewLayout.Large -> {
            val room = width - 3 * gap
            val first = room * if (heardSlot == 0) 0.7f else 0.3f
            listOf(fitted(first, gap), fitted(room - first, 2 * gap + first))
        }
        MultiviewLayout.Stacked -> { val h = (height - 3 * gap) / 2f; listOf(fitted(width, 0f, h, gap), fitted(width, 0f, h, 2 * gap + h)) }
        MultiviewLayout.Diagonal -> {
            val w = minOf(width * 0.56f, (height * 0.56f) * 16f / 9f); val h = w * 9f / 16f
            listOf(PaneRect(gap, gap, w, h), PaneRect(width - gap - w, height - gap - h, w, h))
        }
        MultiviewLayout.Pip -> {
            val w = width * 0.27f; val h = w * 9f / 16f; val margin = width * 0.025f
            listOf(fitted(width, 0f), PaneRect(width - margin - w, height - margin - h, w, h))
        }
        MultiviewLayout.Custom -> custom?.takeIf { it.size == 2 }?.map { it.rect(width, height) } ?: slotRects(MultiviewLayout.Equal, heardSlot, width, height, null, gap)
    }
}

/** Where a picture's name is drawn: a box of [width] x [height] at [x], [y], the name at its right end when [atEnd]. [inside]: over the picture, there being nowhere else. */
data class LabelSpot(val x: Float, val y: Float, val width: Float, val height: Float, val atEnd: Boolean = false, val inside: Boolean = false)

/**
 * A picture's name goes beside the picture, not over it: under it where the screen has room, else
 * above it, else to its right or left, in each case clear of the [other] picture when that can be
 * had. Only a picture with no room around it at all (the one that fills the screen) has it inside.
 */
fun labelSpot(own: PaneRect, other: PaneRect, width: Float, height: Float, labelWidth: Float = 230f, labelHeight: Float = 30f, gap: Float = 5f): LabelSpot {
    val w = minOf(labelWidth, own.width)
    val right = own.x + own.width; val bottom = own.y + own.height
    val spots = listOf(
        LabelSpot(own.x, bottom + gap, w, labelHeight), LabelSpot(right - w, bottom + gap, w, labelHeight, atEnd = true),
        LabelSpot(own.x, own.y - gap - labelHeight, w, labelHeight), LabelSpot(right - w, own.y - gap - labelHeight, w, labelHeight, atEnd = true),
        LabelSpot(right + gap, bottom - labelHeight, labelWidth, labelHeight), LabelSpot(own.x - gap - labelWidth, bottom - labelHeight, labelWidth, labelHeight, atEnd = true),
    ).filter { it.x >= 0f && it.y >= 0f && it.x + it.width <= width && it.y + it.height <= height }
    fun LabelSpot.over(r: PaneRect) = x < r.x + r.width && x + this.width > r.x && y < r.y + r.height && y + this.height > r.y
    return spots.firstOrNull { !it.over(other) } ?: spots.firstOrNull()
        ?: LabelSpot(own.x + 10f, bottom - 10f - labelHeight, minOf(labelWidth, own.width - 20f), labelHeight, inside = true)
}

/**
 * The pane heard after Left ([side] 0) or Right (1): the picture on that side. Where neither is to the
 * side of the other (top and bottom, picture in picture) either key gives the sound to the other one.
 */
fun heardAfter(s: MultiviewState, side: Int): Int {
    val panes = slotPanes(s)
    val centres = slotRects(s.layout, panes.indexOf(s.audioPane), 960f, 540f, s.custom).map { it.x + it.width / 2f }
    if (s.layout == MultiviewLayout.Pip || kotlin.math.abs(centres[0] - centres[1]) < 48f) return 1 - s.audioPane
    val leftSlot = if (centres[0] <= centres[1]) 0 else 1
    return panes[if (side == 0) leftSlot else 1 - leftSlot]
}

/** What the screen does about a pane whose picture is not moving. */
enum class StallStep { Wait, Rejoin, GiveUp }

/**
 * A pane's picture has not moved for [stalledMs]. First it joins its own stream again at the live edge,
 * which costs the other pane nothing; a pane that has needed that [rejoins] times without a steady spell
 * between, or that stays still well after one, has a channel that is not coming back by itself.
 * [played]: it has shown a picture since it started (starting takes longer than carrying on).
 */
fun stallStep(stalledMs: Long, rejoins: Int, played: Boolean): StallStep {
    val patience = if (played) STALL_REJOIN_MS else STALL_START_MS
    return when {
        stalledMs < patience -> StallStep.Wait
        rejoins >= STALL_MAX_REJOINS -> StallStep.GiveUp
        else -> StallStep.Rejoin
    }
}

const val STALL_REJOIN_MS = 8_000L
const val STALL_START_MS = 15_000L
const val STALL_MAX_REJOINS = 3
/** A pane that plays this long without a stall is taken as well again. */
const val STALL_STEADY_MS = 30_000L

/**
 * The feed a failed pane moves to: the first other feed of the same game (GET /playback/alternates, in
 * the server's order) that this run has not tried and the other pane is not showing. Null: there is none.
 */
fun nextFeed(alternates: List<AlternateFeed>, tried: Set<String>, otherPane: String?): AlternateFeed? =
    alternates.firstOrNull { it.channelId.startsWith("ch:") && it.channelId != otherPane && it.channelId !in tried }

/** [feed] as a pane's channel. */
fun paneOf(feed: AlternateFeed): PaneTitle = PaneTitle(feed.channelId, feed.channelName)

/** The panes with every empty name filled from what the server said each one is. */
fun named(selected: List<PaneTitle?>, descriptors: List<PlaybackDescriptor>): List<PaneTitle?> =
    selected.mapIndexed { index, pane -> if (pane != null && pane.name.isBlank()) pane.copy(name = descriptors.getOrNull(index)?.title.orEmpty()) else pane }

/** A title that plays in another app (a streaming service's own) has no picture to put beside another. */
class OpensElsewhere(val title: String) : Exception("$title opens in another app")

/** What to tell the viewer when the pair could not start; [code] is the server's error code, if it gave one. */
fun multiviewFailure(code: String?): String = when (code) {
    "source_busy", "source_limit_reached", "multiview_capacity" ->
        "Your TV provider is not allowing two channels at once right now. Something else may be using it: another screen, or a recording."
    "stream_limit_reached" -> "This profile is not allowed two streams at once. The limit is in Settings, under Users."
    // The owner stopped one of the two a moment ago. The server holds it for a few seconds.
    StreamRefusals.STREAM_STOPPED -> OwnerStop.LINE
    else -> "The two could not be started together."
}

/**
 * Did the owner stop one of the pair? [refused]: the server's code on each pane's stream, if it
 * refused it. [stop]: what the inbox said, if anything. [playing]: the ids of the two pictures.
 * The server ends both panes together, so one is enough.
 */
internal fun pairStoppedByOwner(refused: List<String?>, stop: InboxStop? = null, playing: List<String?> = emptyList()): Boolean =
    refused.any { it == StreamRefusals.STREAM_STOPPED } || (stop != null && OwnerStop.matches(stop, playing))

/**
 * Two pictures at once, one of them heard: two live channels, or a channel beside a film or an episode.
 *
 * Two live channels are admitted by the server together or not at all (`POST /playback/multiview`, see
 * contracts/multiview.md): there is never one pane playing while the other is refused. A pair with a
 * film or an episode in it is two ordinary plays (`POST /playback/resolve` each), since only one of
 * them, at most, holds a connection to the TV provider. Either way, giving a pane something else
 * stops both and starts the new pair.
 *
 * What a pane plays is chosen in the app's own browse and search ([MultiviewPick]), not here.
 *
 * A pane in trouble is helped in three steps, the cheapest first:
 *  1. it joins its own stream again at the live edge (the player does this for a failure, [watch] for a
 *     picture that stands still); the other pane is not touched;
 *  2. if that does not bring it back, it moves to another feed of the same game, when the hub knows one
 *     (`GET /playback/alternates`, as the ordinary player's failover does): a new pair, so both restart;
 *  3. with no other feed, the pair itself is asked for again, [MAX_RETRIES] times before the viewer is told.
 *
 * A pair the owner stopped is not helped at all: both stop, the viewer is told, and "Try again" is theirs.
 *
 * Both players decode their own sound and are always playing it; the one that is not heard has its
 * volume at zero, so the sound moves from one channel to the other at once.
 */
@HiltViewModel
class MultiviewViewModel @Inject constructor(
    private val api: StreamHubApi,
    private val sessions: SessionStore,
    private val coordinator: PlaybackCoordinator,
    factory: PlayerFactory,
    @ApplicationContext context: Context,
    private val signals: DeviceSignals,
) : ViewModel() {
    val players = listOf(factory.createPane(), factory.createPane())
    /** The layout is kept from one evening to the next, "My layout" with it. */
    private val prefs = context.getSharedPreferences("multiview", Context.MODE_PRIVATE)
    private val mutable = MutableStateFlow(remembered())
    val state = mutable.asStateFlow()

    private val lease = AtomicMultiviewLease(api::reserveMultiview, api::releaseMultiview)
    private val registration = "multiview-${java.util.UUID.randomUUID()}"
    private var owner: Session? = null
    /** Bumped by everything that makes a start under way out of date. */
    private var epoch = 0L
    private var startJob: Job? = null
    private var stopJob: Job? = null
    private var settledJob: Job? = null
    private var watchJob: Job? = null
    private var failoverJob: Job? = null
    private var noticeJob: Job? = null
    /** The feeds each pane has been on since the viewer last chose its channel: none is gone back to. */
    private val triedFeeds = listOf(mutableSetOf<String>(), mutableSetOf<String>())
    private var foreground = true
    /** The pair should be playing: it is started again when the app comes back to the front. */
    private var wanted = false
    private var retries = 0

    private val manager = context.getSystemService(AudioManager::class.java)
    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        if (change < 0 && mutable.value.active) { wanted = false; stopThen { fail("Something else on the TV took over the sound.") } }
    }
    private val focusRequest = if (Build.VERSION.SDK_INT >= 26) AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()).setOnAudioFocusChangeListener(focusListener).build() else null

    init {
        applyVolumes(0)
        viewModelScope.launch {
            sessions.session.collect { current ->
                val prior = owner ?: return@collect
                if (!sameSwitchSession(prior, current) || prior.profile?.languages != current.profile?.languages) {
                    owner = null; wanted = false
                    stopThen { mutable.update { it.copy(gone = true) } }
                }
            }
        }
        viewModelScope.launch {
            combine(players[0].state, players[1].state) { left, right -> listOf(left, right) }.collect { panes ->
                if (!mutable.value.active) return@collect
                // Before anything is tried for a failed pane: a stop by the owner is not a failure to recover from.
                if (pairStoppedByOwner(panes.map { it.refusal?.error?.code })) { ownerStopped(); return@collect }
                val pane = panes.indexOfFirst { it.error != null }
                if (pane >= 0) failover(pane)
            }
        }
        viewModelScope.launch { signals.stops.collect { stop -> if (mutable.value.active && pairStoppedByOwner(emptyList(), stop, playingIds())) ownerStopped() } }
    }

    /** Opens with [start]'s two pictures and plays them. Once: a restored screen keeps what it had. */
    fun begin(start: MultiviewStart) {
        if (mutable.value.selected.any { it != null } || start.panes.size != 2) return
        mutable.update { it.copy(selected = start.panes, audioPane = start.audioPane.coerceIn(0, 1)) }
        start()
    }

    /**
     * Another title for [pane]: both stop, and what the shell needs to let the viewer browse for it
     * comes back (the other pane stays, this pane's title is what calling it off returns to).
     */
    suspend fun pickFor(pane: Int): MultiviewPick? {
        if (pane !in 0..1) return null
        stopAndWait()
        val s = mutable.value
        val keep = s.selected.getOrNull(1 - pane) ?: return null
        return MultiviewPick(keep, pane, s.selected.getOrNull(pane), s.audioPane)
    }

    // ------------------------------------------------------------------ while playing

    /** An arrow on the remote: Left and Right move the sound, Up and Down change the layout; in "Move and resize" they do that. */
    fun arrow(dx: Int, dy: Int) {
        val s = mutable.value
        if (!s.active) return
        val arranging = s.arrange
        when {
            arranging != null -> mutable.update { st ->
                val placed = st.custom ?: return@update st
                st.copy(custom = placed.mapIndexed { slot, pane ->
                    if (slot != arranging.slot) pane else if (arranging.resize) pane.resized(if (dy != 0) -dy else dx) else pane.moved(dx, dy)
                })
            }
            dx != 0 -> chooseAudio(heardAfter(s, if (dx < 0) 0 else 1))
            dy != 0 -> { mutable.update { it.copy(layout = it.layout.step(dy, it.custom != null)) }; remember() }
        }
    }

    /** OK on the remote: the options, or in "Move and resize" the next step (move, size, the other picture, done). */
    fun ok() {
        val s = mutable.value
        val a = s.arrange
        when {
            a == null -> openMenu()
            !a.resize -> mutable.update { it.copy(arrange = a.copy(resize = true)) }
            !a.second -> mutable.update { it.copy(arrange = Arrange(1 - a.slot, second = true)) }
            else -> endArrange()
        }
    }

    fun chooseAudio(pane: Int) {
        if (pane !in 0..1) return
        applyVolumes(pane)
        mutable.update { it.copy(audioPane = pane) }
    }

    /** Play or pause, for a film or an episode that has the sound. A live channel has no pause here. */
    fun playPause() { heardFilm()?.togglePlayPause() }
    fun seekBy(ms: Long) { heardFilm()?.seekBy(ms) }
    private fun heardFilm() = mutable.value.takeIf { it.active && it.selected.getOrNull(it.audioPane)?.live == false }?.let { players[it.audioPane] }

    private fun applyVolumes(heard: Int) = players.forEachIndexed { index, player -> player.exoPlayer.volume = if (index == heard) 1f else 0f }

    /** The two pictures change places. */
    fun swapSides() = mutable.update { it.copy(swapped = !it.swapped, menu = false) }
    fun setLayout(layout: MultiviewLayout) { mutable.update { it.copy(layout = layout, menu = false) }; remember() }

    /** "Move and resize": the pictures start where they are now, as "My layout", and the one with the sound is first. */
    fun startArrange() {
        mutable.update { s ->
            if (!s.active) return@update s
            val panes = slotPanes(s)
            val heardSlot = panes.indexOf(s.audioPane)
            val placed = slotRects(s.layout, heardSlot, 960f, 540f, s.custom).map { CustomPane.of(it, 960f, 540f) }
            s.copy(layout = MultiviewLayout.Custom, custom = placed, swapped = panes[0] == 1, arrange = Arrange(heardSlot), menu = false)
        }
    }

    fun endArrange() { mutable.update { it.copy(arrange = null) }; remember() }

    private fun remember() {
        val s = mutable.value
        prefs.edit().putString(KEY_LAYOUT, s.layout.name).putString(KEY_CUSTOM, s.custom?.joinToString(";") { "${it.cx},${it.cy},${it.w}" }).apply()
    }

    private fun remembered(): MultiviewState {
        val custom = runCatching {
            prefs.getString(KEY_CUSTOM, null)?.split(";")?.map { part -> part.split(",").map(String::toFloat).let { CustomPane(it[0], it[1], it[2]) } }?.takeIf { it.size == 2 }
        }.getOrNull()
        val layout = runCatching { MultiviewLayout.valueOf(prefs.getString(KEY_LAYOUT, null).orEmpty()) }.getOrDefault(MultiviewLayout.Equal)
        return MultiviewState(layout = if (layout == MultiviewLayout.Custom && custom == null) MultiviewLayout.Equal else layout, custom = custom)
    }

    fun openMenu() { if (mutable.value.active) mutable.update { it.copy(menu = true) } }
    fun closeMenu() = mutable.update { it.copy(menu = false) }

    // ------------------------------------------------------------------ start

    private suspend fun valid(expected: Session, generation: Long): Boolean {
        val current = sessions.current()
        return foreground && epoch == generation && sameSwitchSession(expected, current) && expected.profile?.languages == current.profile?.languages
    }

    private suspend fun ensure(expected: Session, generation: Long) {
        currentCoroutineContext().ensureActive()
        if (!valid(expected, generation)) throw CancellationException("Multiview intent changed")
    }

    /**
     * Each pane is a channel, and a channel is never held for an audio choice (owner's decision: "if I open a
     * channel, don't prompt me at all"). The options call still proves the pane's own variant before a pair is
     * reserved; opening it is the consent, sent explicitly so a server that still checks channel audio admits it.
     */
    private suspend fun preflight(channel: PaneTitle, original: Session, generation: Long): PlaybackRequest {
        val options = api.playbackOptions(channel.id, channel.sourceId); ensure(original, generation)
        // A channel chosen in the web app comes without its source: the option that is this channel names it.
        val own = options.options.firstOrNull { it.variantId == channel.id && (channel.sourceId == null || it.sourceId == channel.sourceId) }
        require(options.id == channel.id && own != null) { "Channel audio options unavailable" }
        return PlaybackRequest(channel.id, sourceId = own.sourceId, variantId = channel.id, allowUnverifiedAudio = true)
    }

    /** Two live channels: the server admits both or neither. */
    private suspend fun pair(panes: List<PaneTitle>, original: Session, generation: Long): List<PlaybackDescriptor> {
        val requests = panes.map { channel -> preflight(channel, original, generation) }
        ensure(original, generation)
        val recovery = api.playbackGeneration(); ensure(original, generation)
        return lease.open(original, MultiviewRequest(requests, recovery.generation)) { valid(original, generation) }.panes
    }

    /** A pair with a film or an episode in it: each is played the ordinary way, as a press of Play would. */
    private suspend fun each(panes: List<PaneTitle>, original: Session, generation: Long): List<PlaybackDescriptor> = panes.map { pane ->
        val attempt = audioPlaybackAttempt(PlaybackRequest(pane.id, sourceId = pane.sourceId, variantId = pane.variantId), preflight = pane.variantId == null, api::playbackOptions, api::resolve)
        ensure(original, generation)
        val descriptor = (attempt as? AudioPlaybackAttempt.Ready)?.descriptor ?: error("No stream for ${pane.id}")
        if (descriptor.mode == PlaybackMode.HANDOFF) throw OpensElsewhere(descriptor.title.ifBlank { pane.label })
        // Going back in a live channel needs the whole screen's controls: not offered beside another picture.
        descriptor.copy(bufferAvailable = false)
    }

    /** Starts the selected pair. Also "Try again". */
    fun start() {
        val s = mutable.value
        val panes = s.selected.filterNotNull()
        if (s.active || !foreground || panes.size != 2 || panes[0].id == panes[1].id) return
        if (startJob?.isActive == true) return
        wanted = true
        val generation = ++epoch
        mutable.update { it.copy(busy = true, failure = null, menu = false) }
        val stopping = stopJob
        startJob = viewModelScope.launch {
            // A stop under way gives its connections back first: the server counts them.
            stopping?.join()
            val original = sessions.current(); owner = original
            try {
                coordinator.unregisterActivePlayer(registration)
                players.forEach { it.stop() }; check(lease.close()) { "Previous pair cleanup uncertain" }
                coordinator.clearForProfileSwitch() // The player this screen was opened from lets go of its channel before two are asked for.
                ensure(original, generation)
                coordinator.registerActivePlayer(registration) { wanted = false; halt() }
                val descriptors = if (panes.all { it.live }) pair(panes, original, generation) else each(panes, original, generation)
                ensure(original, generation)
                mutable.update { it.copy(selected = named(it.selected, descriptors)) }
                if (!requestFocus()) error("Audio focus unavailable")
                applyVolumes(mutable.value.audioPane)
                players.forEachIndexed { index, player -> ensure(original, generation); val d = descriptors[index]; player.play(d, original, panes[index].startMs ?: d.resumePositionMs) }
                check(players.none { it.state.value.error != null }) { "A pane failed during startup" }
                mutable.update { it.copy(active = true, busy = false) }
                settledJob?.cancel()
                settledJob = viewModelScope.launch { delay(SETTLED_MS); retries = 0 }
                watchJob?.cancel()
                watchJob = viewModelScope.launch { watch() }
                players.indexOfFirst { it.state.value.error != null }.takeIf { it >= 0 }?.let(::failover)
            } catch (e: CancellationException) {
                withContext(NonCancellable) { players.forEach { it.stop() }; lease.close(); abandonFocus() }
                throw e
            } catch (e: Exception) {
                players.forEach { it.stop() }; lease.close(); abandonFocus()
                if (epoch == generation) {
                    wanted = false
                    fail(if (e is OpensElsewhere) "${e.title} plays in another app, so it cannot share the screen." else multiviewFailure((e as? ApiException)?.error?.code))
                }
            } finally {
                if (epoch == generation) mutable.update { it.copy(busy = false) }
            }
        }
    }

    private fun playingIds(): List<String?> = mutable.value.selected.flatMap { listOf(it?.id, it?.variantId) }

    /** The owner stopped one of the two: both stop and the viewer is told. Nothing is asked for again. */
    private fun ownerStopped() {
        wanted = false
        failoverJob?.cancel()
        stopThen { fail(OwnerStop.LINE) }
    }

    private fun fail(message: String) = mutable.update { it.copy(active = false, busy = false, menu = false, failure = message) }

    /**
     * Looks at both pictures once a second while the pair plays. A picture that stands still (no failure
     * reported, nothing arriving) is what a dead feed looks like more often than an error is.
     */
    private suspend fun watch() {
        val last = LongArray(2) { -1L }
        val stalled = LongArray(2)
        val steady = LongArray(2)
        val rejoins = IntArray(2)
        val played = BooleanArray(2)
        while (true) {
            delay(WATCH_EVERY_MS)
            if (!mutable.value.active) continue
            for (pane in 0..1) {
                // A film stands still when it is paused or over: only a live channel is expected to keep moving.
                if (mutable.value.selected.getOrNull(pane)?.live != true) continue
                val position = players[pane].exoPlayer.currentPosition
                val moved = last[pane] >= 0 && position != last[pane]
                last[pane] = position
                if (moved) {
                    played[pane] = true; stalled[pane] = 0
                    steady[pane] += WATCH_EVERY_MS
                    if (steady[pane] >= STALL_STEADY_MS) rejoins[pane] = 0
                    continue
                }
                steady[pane] = 0
                stalled[pane] += WATCH_EVERY_MS
                when (stallStep(stalled[pane], rejoins[pane], played[pane])) {
                    StallStep.Wait -> Unit
                    StallStep.Rejoin -> { rejoins[pane]++; stalled[pane] = 0; last[pane] = -1; players[pane].rejoinNow() }
                    StallStep.GiveUp -> { failover(pane); return }
                }
            }
        }
    }

    /**
     * [pane]'s channel is not coming back by itself: it moves to another feed of the same game when there
     * is one, and the viewer is told. Otherwise the pair is asked for again ([recover]).
     */
    private fun failover(pane: Int) {
        if (failoverJob?.isActive == true || !mutable.value.active) return
        val s = mutable.value
        val channel = s.selected.getOrNull(pane)?.takeIf { it.live } ?: return recover()
        val generation = epoch
        failoverJob = viewModelScope.launch {
            // A stream the owner stopped looks like a dead feed at first. The inbox is asked before another is tried.
            if (signals.stopsNow().any { pairStoppedByOwner(emptyList(), it, playingIds()) }) { if (epoch == generation) ownerStopped(); return@launch }
            if (epoch != generation) return@launch
            triedFeeds[pane] += channel.id
            val feeds = runCatching { api.playbackAlternates(channel.id).alternates }.getOrElse { if (it is CancellationException) throw it; emptyList() }
            if (epoch != generation) return@launch // The viewer did something meanwhile: theirs stands.
            val next = nextFeed(feeds, triedFeeds[pane], s.selected.getOrNull(1 - pane)?.id)?.let(::paneOf)
            if (next == null) { recover(); return@launch }
            mutable.update { it.copy(selected = it.selected.toMutableList().also { list -> list[pane] = next }) }
            say("${channel.label} stopped. Now on ${next.label}, the same game.")
            stopThen { start() }
        }
    }

    private fun say(text: String) {
        mutable.update { it.copy(notice = text) }
        noticeJob?.cancel()
        noticeJob = viewModelScope.launch { delay(NOTICE_MS); mutable.update { it.copy(notice = null) } }
    }

    /** A pane stopped and has no other feed: the pair is asked for again, a few times, before the viewer is told. */
    private fun recover() {
        if (retries >= MAX_RETRIES) { wanted = false; stopThen { fail("One of the two stopped and would not come back.") }; return }
        retries++
        stopThen { mutable.update { it.copy(busy = true) }; delay(RETRY_PAUSE_MS); start() }
    }

    private fun requestFocus(): Boolean =
        if (Build.VERSION.SDK_INT >= 26) manager.requestAudioFocus(focusRequest!!) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        else @Suppress("DEPRECATION") (manager.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)

    private fun abandonFocus() {
        if (Build.VERSION.SDK_INT >= 26) manager.abandonAudioFocusRequest(focusRequest!!) else @Suppress("DEPRECATION") manager.abandonAudioFocus(focusListener)
    }

    // ------------------------------------------------------------------ stop

    /** Stops both players and gives the pair back to the server. */
    private suspend fun halt() {
        epoch++
        val pending = startJob; startJob = null; pending?.cancelAndJoin()
        settledJob?.cancel(); watchJob?.cancel()
        keepPlaces()
        players.forEach { it.stop() }
        lease.close(); abandonFocus(); coordinator.unregisterActivePlayer(registration)
        mutable.update { it.copy(active = false, busy = false) }
    }

    /** A film or an episode that has been playing goes on from where it is when the pair next starts. */
    private fun keepPlaces() {
        val places = players.map { it.state.value.positionMs }
        mutable.update { s -> s.copy(selected = s.selected.mapIndexed { pane, title -> if (title != null && !title.live && places[pane] > 0) title.copy(startMs = places[pane]) else title }) }
    }

    /** Stops, one stop after another, then runs [after] (which may start again). */
    private fun stopThen(after: suspend () -> Unit = {}) {
        epoch++; startJob?.cancel()
        mutable.update { it.copy(active = false, busy = true, menu = false, arrange = null) }
        val previous = stopJob
        stopJob = viewModelScope.launch { previous?.join(); halt(); after() }
    }

    /** Both stopped and given back, for good: what the screen waits for before it plays one channel alone, or leaves. */
    suspend fun stopAndWait() {
        wanted = false
        stopThen()
        stopJob?.join()
    }

    fun background() {
        foreground = false
        stopThen()
    }

    fun foreground() {
        foreground = true
        if (wanted) viewModelScope.launch { stopJob?.join(); if (wanted) start() }
    }

    override fun onCleared() {
        epoch++; val pending = startJob; pending?.cancel(); abandonFocus(); coordinator.unregisterActivePlayer(registration)
        val cleanup = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        cleanup.launch { try { pending?.join(); stopJob?.join(); lease.close() } finally { players.forEach { it.release() }; cleanup.cancel() } }
    }

    private companion object {
        const val KEY_LAYOUT = "layout"
        const val KEY_CUSTOM = "custom"
        const val WATCH_EVERY_MS = 1_000L
        const val NOTICE_MS = 9_000L
        const val MAX_RETRIES = 3
        const val RETRY_PAUSE_MS = 1_500L
        /** A pair that has played this long is taken as working: the next failure starts counting again. */
        const val SETTLED_MS = 60_000L
    }
}
