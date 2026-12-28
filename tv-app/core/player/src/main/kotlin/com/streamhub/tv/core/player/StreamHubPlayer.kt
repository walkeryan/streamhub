package com.streamhub.tv.core.player

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import com.streamhub.tv.core.data.api.StreamRefusals
import com.streamhub.tv.core.data.auth.Session
import com.streamhub.tv.core.data.auth.SessionStore
import com.streamhub.tv.core.data.auth.sameSwitchSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import com.streamhub.tv.core.data.repo.OwnedProgressJobs
import com.streamhub.tv.core.data.repo.channelPlayback
import com.streamhub.tv.core.data.api.ApiException
import com.streamhub.tv.core.data.api.StreamHubApi
import com.streamhub.tv.core.data.model.PlaybackDescriptor
import com.streamhub.tv.core.data.model.PlaybackState
import com.streamhub.tv.core.data.model.ProgressReport
import com.streamhub.tv.core.data.perf.LaunchTimeline
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import kotlin.math.min

data class TrackOption(
    val label: String,
    val language: String?,
    val groupIndex: Int,
    val trackIndex: Int,
    val selected: Boolean,
    val revision: Long = 0,
    /** False when this TV has no decoder for the track: listed so the viewer sees it exists, but not selectable. */
    val supported: Boolean = true,
)

data class PlayerUiState(
    val isPlaying: Boolean = false,
    val buffering: Boolean = false,
    val seekable: Boolean = false,
    val positionMs: Long = 0,
    /** How far ahead of the position the stream is loaded (the timeline's lighter part). */
    val bufferedMs: Long = 0,
    val durationMs: Long = 0,
    val error: String? = null,
    val incompatibleVariant: String? = null,
    /**
     * With [incompatibleVariant]: what this TV refused may have been plain HEVC video, so the
     * converted form is not to be HEVC either. False when it was something else of the file (its
     * sound, a Dolby Vision or AV1 picture), which says nothing against the TV's HEVC decoder.
     */
    val incompatibleHevc: Boolean = true,
    /** A stream stopped on a decoder or container fault that playing the same stream again would meet again. */
    val codecFailure: Boolean = false,
    val reconnectAttempt: Int = 0,
    val audioTracks: List<TrackOption> = emptyList(),
    val textTracks: List<TrackOption> = emptyList(),
    val subtitlesOff: Boolean = true,
    val audioBlocked: Boolean = false,
    val audioNotice: String? = null,
    /**
     * Set with [error] when the failure was the server refusing the media URL itself (see
     * StreamRefusals): the session or account behind the stream, the home network, the rating
     * ceiling or the user's stream limit. Never reconnected; the screen decides what to do about it.
     */
    val refusal: ApiException? = null,
    /** A title (not a live stream) played to its very end. */
    val ended: Boolean = false,
)

/**
 * The player's own numbers for the stream information panel, as plain values: the picture being
 * decoded, how it is keeping up, and what the network is estimated to carry.
 */
data class PlayerStats(
    val width: Int = 0,
    val height: Int = 0,
    val frameRate: Float? = null,
    val videoCodec: String? = null,
    val audioCodec: String? = null,
    val droppedFrames: Int = 0,
    val bufferedMs: Long = 0,
    val bitrateEstimateBps: Long = 0,
)

/**
 * Media3 wrapper used by the full-screen player and the Live TV preview.
 *
 *  - Per-descriptor headers (User-Agent/Referer from #EXTVLCOPT / Xtream) via DefaultHttpDataSource.Factory
 *  - Progressive MPEG-TS, HLS and DASH (DefaultMediaSourceFactory picks by MIME)
 *  - Live: reconnect with exponential backoff (1 s → 30 s, unlimited while screen is open)
 *  - Track selection helpers (audio / text / disable subtitles)
 *  - Progress reporting to POST /playback/progress every 10 s + on pause/stop (VOD only)
 */
@OptIn(UnstableApi::class)
class StreamHubPlayer(
    private val context: Context,
    private val api: StreamHubApi,
    private val sessions: SessionStore,
    private val reportProgress: Boolean = true,
    private val handleAudioFocus:Boolean=true,
    private val allowLiveReconnect:Boolean=true,
    engine: PlayerEngine? = null,
    /**
     * A pane of two channels: its address was given for the pair and cannot be asked for again alone, so
     * a live failure (fell behind the playlist, a segment gone, the stream ended) is met by preparing the
     * same address again at the live edge, [MAX_REJOINS] times in a row before it is an error.
     */
    private val rejoinInPlace: Boolean = false,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var progressJob: Job? = null
    private var progressOwner: Session? = null
    private val reportJobs=OwnedProgressJobs()
    private var tickerJob: Job? = null
    private var tokenJob: Job? = null
    private var reconnectJob: Job? = null
    private var current: PlaybackDescriptor? = null
    private var mediaEpoch=0L
    private var trackRevision=0L
    private var wantsPlayback=false
    private var waitingForAudio=false
    private var requestedPreferredAudio:Pair<androidx.media3.common.TrackGroup,Int>?=null
    private var updatingMedia=false
    private val audioApproval=RuntimeAudioApproval<androidx.media3.common.TrackGroup>()

    private val _state = MutableStateFlow(PlayerUiState())
    val state: StateFlow<PlayerUiState> = _state.asStateFlow()

    /** The ExoPlayer side; a warmed (or preloaded) one when [PlayerFactory] had it ready. */
    private val engine: PlayerEngine = engine ?: PlayerEngine(context, handleAudioFocus)
    val exoPlayer: ExoPlayer = this.engine.exo

    private val listener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            _state.value = _state.value.copy(isPlaying = isPlaying)
            if (!isPlaying && exoPlayer.playbackState == Player.STATE_READY) report(PlaybackState.PAUSED)
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            _state.value = _state.value.copy(buffering = playbackState == Player.STATE_BUFFERING, ended = playbackState == Player.STATE_ENDED && current?.live == false)
            if (playbackState == Player.STATE_READY) {
                LaunchTimeline.mark("ready")
                reconnectJob?.cancel()
                _state.value = _state.value.copy(error = null, refusal = null, codecFailure = false, reconnectAttempt = 0)
                enforceAudioLanguage()
            }
            if (playbackState == Player.STATE_ENDED) {
                if(current?.bufferAvailable == true) _state.value = _state.value.copy(error="Buffered playback ended. Choose Go Live or retry.")
                else if (current?.live == true && allowLiveReconnect) scheduleReconnect("Stream ended") else if(current?.live==true && rejoinInPlace) scheduleRejoin() else if(current?.live==true) _state.value=_state.value.copy(error="Stream ended. Start a new pair.") else report(PlaybackState.STOPPED)
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            val d = current
            // The server refused the stream for a reason the same address cannot get past: say so instead
            // of reconnecting. (A two-pane player keeps its own wording and has no screen for this.)
            // A stream the owner stopped is said by every player, a pane too: none of them joins it again.
            val refusal = if (allowLiveReconnect) streamRefusal(error) else ownerStop(error)
            if (refusal != null) {
                reconnectJob?.cancel()
                val text = if (refusal.error?.code == StreamRefusals.STREAM_STOPPED) OWNER_STOPPED else friendly(error)
                _state.value = _state.value.copy(error = text, refusal = refusal, reconnectAttempt = 0)
                return
            }
            if (d?.tvCompatibleAvailable == true && allowLiveReconnect && isCodecFailure(error.errorCode)) {
                val failed = (error as? ExoPlaybackException)?.takeIf { it.type == ExoPlaybackException.TYPE_RENDERER }?.rendererFormat?.sampleMimeType
                // A fault with no track to its name (the container, a decoder that was never chosen) is not known to spare HEVC.
                val hevc = failed == null || refusedHevc(MimeTypes.isVideo(failed), listOf(failed))
                _state.value = _state.value.copy(incompatibleVariant = d.variantId, incompatibleHevc = hevc)
                return
            }
            if(d?.bufferAvailable == true) {
                _state.value = _state.value.copy(error="Buffered playback interrupted. Choose Go Live or retry.")
            } else if (d?.live == true && allowLiveReconnect) {
                scheduleReconnect(error.errorCodeName)
            } else if (rejoinInPlace && d?.live == true && !isCodecFailure(error.errorCode)) {
                scheduleRejoin()
            } else if (!allowLiveReconnect) {
                _state.value = _state.value.copy(error="A pane failed. Start a new pair to retry.")
            } else if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                exoPlayer.seekToDefaultPosition(); exoPlayer.prepare()
            } else if (d != null && resumesAfter(error.errorCode, httpStatus(error))) {
                // A film or episode that lost the network (Wi-Fi dropped, the hub restarted) carries on
                // from where it stopped once the stream is back, instead of ending on an error.
                scheduleResume(error)
            } else {
                _state.value = _state.value.copy(error = friendly(error), codecFailure = isCodecFailure(error.errorCode))
            }
        }

        override fun onTracksChanged(tracks: Tracks) {
            val descriptor = current
            if (!updatingMedia && descriptor?.tvCompatibleAvailable == true && allowLiveReconnect &&
                listOf(C.TRACK_TYPE_VIDEO, C.TRACK_TYPE_AUDIO).any { tracks.containsType(it) && !tracks.isTypeSupported(it) }) {
                val videoRefused = tracks.containsType(C.TRACK_TYPE_VIDEO) && !tracks.isTypeSupported(C.TRACK_TYPE_VIDEO)
                val videoMimes = tracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }.flatMap { group -> (0 until group.length).map { group.getTrackFormat(it).sampleMimeType } }
                _state.value = _state.value.copy(incompatibleVariant = descriptor.variantId, incompatibleHevc = refusedHevc(videoRefused, videoMimes))
                return
            }
            trackRevision++
            _state.value = _state.value.copy(
                audioTracks = options(tracks, C.TRACK_TYPE_AUDIO),
                textTracks = options(tracks, C.TRACK_TYPE_TEXT),
                subtitlesOff = exoPlayer.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT) ||
                    options(tracks, C.TRACK_TYPE_TEXT).none { it.selected },
            )
            enforceAudioLanguage()
        }
    }

    /** Hears a load that the server refused because the owner stopped the stream, before the picture runs out. */
    private val stopListener = object : AnalyticsListener {
        override fun onLoadError(eventTime: AnalyticsListener.EventTime, loadEventInfo: LoadEventInfo, mediaLoadData: MediaLoadData, error: IOException, wasCanceled: Boolean) {
            val refusal = ownerStop(error) ?: return
            if (current == null || _state.value.refusal != null) return
            reconnectJob?.cancel()
            _state.value = _state.value.copy(error = OWNER_STOPPED, refusal = refusal, reconnectAttempt = 0)
        }
    }

    init {
        scope.launch {sessions.session.collect {latest ->
            reportJobs.retainFor(latest)
            if(progressOwner?.let {!sameSwitchSession(it,latest)}==true) progressOwner=null
        }}
        exoPlayer.addListener(listener)
        exoPlayer.addAnalyticsListener(stopListener)
        // Subtitles off by default (PlayerEngine); the viewer turns them on from the Menu overlay.
        // The session's token is renewed by the player itself while it plays (see PlayerToken.kt): the
        // page that owns the session is hidden behind it and cannot be relied on to answer.
        tokenJob = scope.launch {
            while (isActive) {
                delay(TOKEN_CHECK_MS)
                renewToken()
            }
        }
        tickerJob = scope.launch {
            while (isActive) {
                _state.value = _state.value.copy(
                    seekable = exoPlayer.isCurrentMediaItemSeekable && exoPlayer.duration > 0,
                    positionMs = exoPlayer.currentPosition.coerceAtLeast(0),
                    bufferedMs = exoPlayer.bufferedPosition.coerceAtLeast(0),
                    durationMs = exoPlayer.duration.takeIf { it != C.TIME_UNSET } ?: 0,
                )
                delay(500)
            }
        }
    }

    /**
     * Start playing a descriptor (replaces whatever was playing). [startPositionMs] is a position of
     * the stream: for a room's shared stream that is the title position minus the stream's time zero
     * (RoomSync.playerPosition), and it is honoured exactly, 0 included. [PlayerUiState.positionMs]
     * and [seekTo] are on the same stream timeline; progress is reported in title time.
     */
    fun play(d: PlaybackDescriptor, owner:Session?=null, startPositionMs: Long = d.resumePositionMs) {
        LaunchTimeline.mark("player_play")
        reportJobs.retainFor(owner)
        if (current != null && current?.id != d.id) report(PlaybackState.STOPPED)
        updatingMedia=true
        exoPlayer.playWhenReady=false
        current = d
        progressOwner=owner
        scope.launch { renewToken() }
        mediaEpoch++;trackRevision++;audioApproval.clear();requestedPreferredAudio=null
        wantsPlayback=true;waitingForAudio=needsRuntimeAudioCheck(d.audioLanguageRequired,d.preferredAudioLanguages)
        reconnectJob?.cancel()
        _state.value = _state.value.copy(error = null, refusal = null, incompatibleVariant = null, incompatibleHevc = true, codecFailure = false, reconnectAttempt = 0,audioBlocked=false,audioNotice=null,audioTracks=emptyList(),ended=false)
        // Loaded already while the player screen opened (PlayerFactory.preload): it carries on from there.
        val preloaded = engine.takePreloaded(d, startPositionMs)
        if (!preloaded) engine.load(d, startPositionMs)
        updatingMedia=false
        if (preloaded) {
            // What happened before this player listened: its state and tracks are taken as they are now.
            listener.onTracksChanged(exoPlayer.currentTracks)
            listener.onPlaybackStateChanged(exoPlayer.playbackState)
        }
        exoPlayer.playWhenReady = !waitingForAudio
        enforceAudioLanguage()
        startProgressLoop()
    }

    val currentDescriptor: PlaybackDescriptor? get() = current

    /** The viewer means this to play: not paused by them, and not stopped. Holds for audio do not change it. */
    val wantsToPlay: Boolean get() = wantsPlayback

    /** A snapshot of Media3's own numbers. Call on the main thread, like every other player call. */
    fun stats(): PlayerStats {
        val size = exoPlayer.videoSize
        val video = exoPlayer.videoFormat
        return PlayerStats(
            width = size.width.takeIf { it > 0 } ?: video?.width?.takeIf { it > 0 } ?: 0,
            height = size.height.takeIf { it > 0 } ?: video?.height?.takeIf { it > 0 } ?: 0,
            frameRate = video?.frameRate?.takeIf { it > 0 },
            videoCodec = video?.sampleMimeType?.substringAfter('/'),
            audioCodec = exoPlayer.audioFormat?.sampleMimeType?.substringAfter('/'),
            droppedFrames = exoPlayer.videoDecoderCounters?.let { it.ensureUpdated(); it.droppedBufferCount } ?: 0,
            bufferedMs = exoPlayer.totalBufferedDuration.coerceAtLeast(0),
            // The meter the player was built with: Media3's process-wide default.
            bitrateEstimateBps = DefaultBandwidthMeter.getSingletonInstance(context).bitrateEstimate,
        )
    }

    private fun enforceAudioLanguage(): Boolean {
        if(updatingMedia) return false
        val d=current ?: return false
        // Tracks the TV cannot decode are listed for the menu but can never play, so they do not count as observed audio.
        val audio=options(exoPlayer.currentTracks,C.TRACK_TYPE_AUDIO).filter {it.supported}
        val selectedTracks=exoPlayer.currentTracks.groups.filter {it.type==C.TRACK_TYPE_AUDIO}.flatMap {group ->
            (0 until group.length).filter {group.isTrackSelected(it)}.map {group.mediaTrackGroup to it}
        }
        val explicit=selectedTracks.isNotEmpty() && selectedTracks.all {(group,index)->audioApproval.accepts(mediaEpoch,group,index)}
        val decision=runtimeAudioDecision(d.audioLanguageRequired,d.preferredAudioLanguages,audio.size,audio.filter{it.selected}.map{it.language},explicit)
        val unready=decision==RuntimeAudioDecision.Unobservable && exoPlayer.playbackState!=Player.STATE_READY
        if(decision==RuntimeAudioDecision.Blocked || unready) {
            // A known foreign default must not win over an available tagged preferred track.
            val preferred=preferredAudioIndex(d.preferredAudioLanguages,audio.map {it.language})?.let {audio[it]}
            if(preferred!=null) {
                val group=exoPlayer.currentTracks.groups.getOrNull(preferred.groupIndex)
                if(group!=null && group.isTrackSupported(preferred.trackIndex) && requestedPreferredAudio!=(group.mediaTrackGroup to preferred.trackIndex)) {
                    exoPlayer.playWhenReady=false;waitingForAudio=true
                    requestedPreferredAudio=group.mediaTrackGroup to preferred.trackIndex
                    exoPlayer.trackSelectionParameters=exoPlayer.trackSelectionParameters.buildUpon()
                        .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup,preferred.trackIndex)).build()
                    return false
                }
            }
            // A channel with no preferred track to switch to plays its own default below, never paused for a choice.
            if(unready || audioHoldsForViewer(decision,channelPlayback(d.id))) {
                exoPlayer.playWhenReady=false;waitingForAudio=true
                if(exoPlayer.playbackState==Player.STATE_READY) _state.value=_state.value.copy(audioBlocked=true,audioNotice="Preferred audio is unavailable or unverified. Choose Audio in playback controls.")
                return false
            }
        }
        val wasBlocked=_state.value.audioBlocked
        // Nothing says "unverified" either: on a channel banner or a film's controls it was the same nag in
        // quieter words. Audio in the playback controls is always there to change it.
        _state.value=_state.value.copy(audioBlocked=false,audioNotice=null,error=if(wasBlocked)null else _state.value.error)
        if(waitingForAudio) {waitingForAudio=false;exoPlayer.playWhenReady=wantsPlayback}
        return true
    }

    /** Never: choosing a track is the whole consent, like pressing Play was. */
    @Suppress("UNUSED_PARAMETER")
    fun audioTrackNeedsConfirmation(option:TrackOption):Boolean = false

    private fun scheduleReconnect(reason: String) {
        val d = current ?: return
        if (reconnectJob?.isActive == true) return
        reconnectJob = scope.launch {
            val attempt = _state.value.reconnectAttempt + 1
            val backoff = resumeBackoffMs(attempt)
            _state.value = _state.value.copy(error = "Reconnecting… ($reason)", reconnectAttempt = attempt)
            delay(backoff)
            if (current === d) reload(d)
        }
    }

    /** A pane's own recovery: the same address again, at the live edge. See [rejoinInPlace]. */
    private fun scheduleRejoin() {
        val d = current ?: return
        if (reconnectJob?.isActive == true) return
        val attempt = _state.value.reconnectAttempt + 1
        if (attempt > MAX_REJOINS) {
            _state.value = _state.value.copy(error = "A pane failed. Start a new pair to retry.", reconnectAttempt = 0)
            return
        }
        _state.value = _state.value.copy(reconnectAttempt = attempt)
        reconnectJob = scope.launch {
            delay(resumeBackoffMs(attempt))
            if (current === d) rejoinNow()
        }
    }

    /** Joins the live stream being played again at its edge, now: for a screen that saw the picture stop. */
    fun rejoinNow() {
        val d = current ?: return
        if (!d.live) return
        exoPlayer.seekToDefaultPosition()
        exoPlayer.prepare()
    }

    /**
     * Prepares the same title again after a network failure: Media3 keeps the position, so it picks up
     * where it stopped. Waits as a live reconnect does; after [MAX_RESUMES] tries in a row with no
     * playback in between, the error stays on screen for the viewer.
     */
    private fun scheduleResume(error: PlaybackException) {
        val d = current ?: return
        if (reconnectJob?.isActive == true) return
        val attempt = _state.value.reconnectAttempt + 1
        if (attempt > MAX_RESUMES) {
            _state.value = _state.value.copy(error = friendly(error), codecFailure = false, reconnectAttempt = 0)
            return
        }
        reconnectJob = scope.launch {
            _state.value = _state.value.copy(error = "Reconnecting… (${error.errorCodeName})", reconnectAttempt = attempt)
            delay(resumeBackoffMs(attempt))
            if (current === d) exoPlayer.prepare()
        }
    }

    /**
     * A live channel started again at the edge the server is sending now. A progressive channel stream
     * cannot be seeked (the player would read it from its start again anyway), so a member of a live
     * room who fell behind the others catches up this way; the hub's shared upstream makes it a new
     * reader of a connection already open, not a new connection to the source.
     */
    fun rejoinLive() {
        val d = current ?: return
        if (!d.live) return
        reconnectJob?.cancel()
        reload(d)
    }

    private fun reload(d: PlaybackDescriptor) {
        updatingMedia=true
        mediaEpoch++;trackRevision++;audioApproval.clear();requestedPreferredAudio=null;waitingForAudio=needsRuntimeAudioCheck(d.audioLanguageRequired,d.preferredAudioLanguages)
        exoPlayer.playWhenReady=false
        exoPlayer.trackSelectionParameters=exoPlayer.trackSelectionParameters.buildUpon().clearOverridesOfType(C.TRACK_TYPE_AUDIO).build()
        exoPlayer.setMediaItem(MediaItemMapper.toMediaItem(d))
        exoPlayer.prepare()
        updatingMedia=false
        exoPlayer.playWhenReady = wantsPlayback && !waitingForAudio
        enforceAudioLanguage()
    }

    private suspend fun renewToken() {
        val owner = progressOwner ?: return
        runCatching { api.renewPlayerToken(owner) }.onFailure { if (it is CancellationException) throw it }
    }

    private fun startProgressLoop() {
        progressJob?.cancel()
        if (!reportProgress) return
        progressJob = scope.launch {
            while (isActive) {
                delay(PROGRESS_INTERVAL_MS)
                if (exoPlayer.isPlaying) report(PlaybackState.PLAYING)
            }
        }
    }

    private fun cancelReports() {reportJobs.cancelAll()}

    private fun report(state: PlaybackState, completed: Boolean = false) {
        if(updatingMedia) return
        val owner=progressOwner ?: return
        val d = current ?: return
        if (!reportProgress || d.live) return
        // A room's shared stream starts part-way into the title and its own length is only what has been
        // produced so far: the report is in title time, against the title's length.
        val pinned = MediaItemMapper.pinsPosition(d)
        val dur = if (pinned) d.durationMs else exoPlayer.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: d.durationMs
        // Watched: "stopped" at the full length is the server's explicit completion signal.
        val pos = if (completed && dur != null && dur > 0) dur else exoPlayer.currentPosition.coerceAtLeast(0) + MediaItemMapper.timeZeroMs(d)
        val job=scope.launch(start=CoroutineStart.LAZY) {
            runCatching {api.reportProgress(ProgressReport(id=d.id,progressSessionId=d.progressSessionId,variantId=d.variantId,expectedProfileId=owner.profile?.id,positionMs=pos,durationMs=dur,state=state),owner)}
        }
        reportJobs.track(job,owner)
        job.start()
    }

    // ---- Track selection --------------------------------------------------------------------

    private fun options(tracks: Tracks, type: Int): List<TrackOption> {
        val out = mutableListOf<TrackOption>()
        tracks.groups.forEachIndexed { gi, g ->
            if (g.type != type) return@forEachIndexed
            for (ti in 0 until g.length) {
                // Unsupported tracks are kept (marked) rather than hidden: a film whose only English track is
                // one this TV cannot decode should say so in the menu instead of appearing to have no English.
                val f = g.getTrackFormat(ti)
                out += TrackOption(label(f, out.size), f.language, gi, ti, g.isTrackSelected(ti),trackRevision,g.isTrackSupported(ti))
            }
        }
        return out
    }

    private fun label(f: Format, i: Int): String {
        val lang = f.language?.let { java.util.Locale.forLanguageTag(it).displayLanguage.ifBlank { it } }
        val ch = when (f.channelCount) { 1 -> "Mono"; 2 -> "Stereo"; 6 -> "5.1"; 8 -> "7.1"; else -> null }
        val codec = f.sampleMimeType?.substringAfter('/')?.uppercase()
        return listOfNotNull(f.label ?: lang ?: "Track ${i + 1}", ch, codec).joinToString(" · ")
    }

    fun selectTrack(option: TrackOption, type: Int, allowUnverifiedAudio:Boolean=false):Boolean {
        if(option.revision!=trackRevision) return false
        val group=exoPlayer.currentTracks.groups.getOrNull(option.groupIndex) ?: return false
        if(group.type!=type || option.trackIndex !in 0 until group.length || !group.isTrackSupported(option.trackIndex)) return false
        if(type==C.TRACK_TYPE_AUDIO) {
            if(audioTrackNeedsConfirmation(option) && !allowUnverifiedAudio) return false
            exoPlayer.playWhenReady=false;waitingForAudio=true
            audioApproval.approve(mediaEpoch,group.mediaTrackGroup,option.trackIndex)
        }
        exoPlayer.trackSelectionParameters=exoPlayer.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(type,false)
            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup,option.trackIndex)).build()
        if(type==C.TRACK_TYPE_AUDIO) enforceAudioLanguage()
        return true
    }

    fun disableSubtitles() {
        exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            .build()
        _state.value = _state.value.copy(subtitlesOff = true)
    }

    /**
     * Subtitles on in [language] for the next stream loaded, which has no tracks to choose from yet:
     * the player picks that language's text track as soon as it has one.
     */
    fun preferSubtitles(language: String?) {
        exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .setPreferredTextLanguage(language)
            .build()
        _state.value = _state.value.copy(subtitlesOff = false)
    }

    fun setPreferredAudioLanguages(langs: List<String>) {
        if (langs.isEmpty()) return
        exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters.buildUpon()
            .setPreferredAudioLanguages(*langs.toTypedArray())
            .build()
    }

    fun pause() {wantsPlayback=false;exoPlayer.pause()}
    fun resume() {wantsPlayback=true;if(enforceAudioLanguage())exoPlayer.play()}
    fun togglePlayPause() {if(exoPlayer.isPlaying)pause() else resume()}
    fun seekBy(ms: Long) {
        if (exoPlayer.isCurrentMediaItemSeekable && exoPlayer.duration > 0) {
            exoPlayer.seekTo((exoPlayer.currentPosition + ms).coerceIn(0, exoPlayer.duration))
        }
    }

    /** Absolute seek for the scrubber and "Start over"; the position shown updates at once. */
    fun seekTo(positionMs: Long) {
        if (exoPlayer.isCurrentMediaItemSeekable && exoPlayer.duration > 0) {
            val target = positionMs.coerceIn(0, exoPlayer.duration)
            exoPlayer.seekTo(target)
            _state.value = _state.value.copy(positionMs = target)
        }
    }

    /**
     * Stops playback. [completed]: the title was watched to its end (its credits skipped, or the next
     * episode taken), so the final report marks it watched instead of leaving a resume position.
     */
    fun stop(completed: Boolean = false) {
        // Nothing of this player's is playing yet: the engine may hold a preload (PlayerFactory.preload)
        // that the next play() takes, so it is left alone.
        if (current == null && engine.preloaded != null) { wantsPlayback=false; return }
        cancelReports()
        report(PlaybackState.STOPPED, completed)
        progressOwner=null
        current=null;wantsPlayback=false;waitingForAudio=false;audioApproval.clear();mediaEpoch++;trackRevision++
        exoPlayer.stop()
        _state.value=_state.value.copy(audioBlocked=false,audioNotice=null,audioTracks=emptyList(),ended=false)
        progressJob?.cancel()
        reconnectJob?.cancel()
    }

    /**
     * Frees the player. Call [stop] first when leaving a screen: its STOPPED report carries the final
     * position, and it is given a moment here to reach the server instead of being cancelled with
     * the scope. Reports for a session that has since changed are still dropped (see the collector in init).
     */
    fun release() {
        progressOwner=null
        tickerJob?.cancel();tokenJob?.cancel();progressJob?.cancel();reconnectJob?.cancel()
        exoPlayer.removeListener(listener)
        exoPlayer.removeAnalyticsListener(stopListener)
        exoPlayer.release()
        val closing=scope
        closing.launch {
            withTimeoutOrNull(FINAL_REPORT_GRACE_MS) {reportJobs.joinAll()}
            closing.cancel()
        }
    }

    private fun friendly(e: PlaybackException): String = when (e.errorCode) {
        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> "The source refused the stream (HTTP error)."
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> "Can't reach the stream. Check your network."
        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED -> "This TV can't decode the stream. Try proxy/transcode mode on the server."
        else -> "Playback error: ${e.errorCodeName}"
    }

    companion object {
        const val OWNER_STOPPED = "The owner stopped this stream."
        const val PROGRESS_INTERVAL_MS = 10_000L
        const val TOKEN_CHECK_MS = 60_000L
        const val FINAL_REPORT_GRACE_MS = 3_000L
        const val BASE_BACKOFF_MS = 1_000L
        const val MAX_BACKOFF_MS = 30_000L
        /** About two minutes of tries (1, 2, 4, 8, 16, 30, 30, 30 s) before a film's network error stays on screen. */
        const val MAX_RESUMES = 8
        /** A pane's tries at joining its stream again, in a row, before it gives up to its screen. */
        const val MAX_REJOINS = 4
        const val DEFAULT_UA = "StreamHub-AndroidTV/1.0 (Media3)"
    }
}

/**
 * Whether what this TV refused of a file may have been plain HEVC: the video was refused
 * ([videoRefused]) and one of its tracks ([videoMimes], their sample MIME types) is HEVC, or of no
 * known type. A Dolby Vision, AV1 or other picture refused, or the sound alone, leaves the TV's
 * HEVC decoder unquestioned: the server can still convert the file to HEVC, 4K and HDR included.
 */
internal fun refusedHevc(videoRefused: Boolean, videoMimes: List<String?>): Boolean =
    videoRefused && (videoMimes.isEmpty() || videoMimes.any { it == null || it.equals(MimeTypes.VIDEO_H265, ignoreCase = true) })

/** Waits before reconnect try [attempt] (from 1): 1 s, doubling, at most [StreamHubPlayer.MAX_BACKOFF_MS]. */
internal fun resumeBackoffMs(attempt: Int): Long =
    min(StreamHubPlayer.MAX_BACKOFF_MS, StreamHubPlayer.BASE_BACKOFF_MS shl min(attempt - 1, 5).coerceAtLeast(0))

/**
 * Failures a film or episode recovers from by asking for the stream again: the network or the hub
 * was away. A refusal from the hub (checked before this) and a decoder fault are not among them.
 */
internal fun resumesAfter(code: Int, httpStatus: Int? = null): Boolean = when (code) {
    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
    PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
    PlaybackException.ERROR_CODE_TIMEOUT -> true
    // A gateway in front of a restarting hub answers 502 or 503; a 404 or 410 will not change.
    PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS ->
        httpStatus != null && (httpStatus >= 500 || httpStatus == 408 || httpStatus == 429)
    else -> false
}

/** Connectivity, authentication and policy errors keep their normal recovery paths. */
internal fun isCodecFailure(code: Int): Boolean = when (code) {
    PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
    PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
    PlaybackException.ERROR_CODE_DECODING_FAILED,
    PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
    PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
    PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
    PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
    PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
    PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED -> true
    else -> false
}
