package com.streamhub.tv.feature.player

import com.streamhub.tv.core.data.model.Tile
import com.streamhub.tv.core.data.model.UpNext

/**
 * The post-play screen of a film, or of the last episode there is (UpNextFlow.Kind.EndsPlayback):
 * Plex's end-of-movie screen. Pure, like [UpNextFlow]: the player feeds it a look four times a second.
 *
 *  - It opens where the credits start (the last credits marker; without one, [UpNextFlow.NO_MARKER_LEAD_MS]
 *    before the end), when Skip credits is pressed, or when the picture runs out. The picture shrinks
 *    into a corner and keeps playing the credits; beside it "Up next" (the first recommendation that
 *    plays here) and "More like this" (the rest), Replay and Back to title.
 *  - While the credits play nothing counts down: they are part of the film. Once the picture has run
 *    out a [COUNTDOWN_MS] countdown starts: at zero the Up next title plays when the profile's
 *    `autoplay_next` is on and there is one, otherwise the player closes (back to the title).
 *  - Moving around the screen stops the countdown (somebody is choosing); nothing then happens by itself.
 *  - Back during the credits returns to the full picture ("keep watching the credits"); the screen
 *    comes back at the very end. Seeking back before the credits arms it again. Back at the end closes.
 *  - Episodes with a next one keep the Up next card ([UpNextFlow]); live, recordings, catch-up and
 *    rooms get none of this.
 */
object PostPlayFlow {
    const val COUNTDOWN_MS = UpNextFlow.COUNTDOWN_MS
    /** Recommendations shown at most. */
    const val MAX_CARDS = 8
    private const val MAX_STEP_MS = 1_000L

    enum class Phase { Waiting, Showing, Dismissed, AtEnd, Done }

    data class State(
        val phase: Phase = Phase.Waiting,
        val countedMs: Long = 0,
        val lastLookMs: Long? = null,
        /** A key moved focus on the screen: the countdown stops for good (until it opens afresh). */
        val interacted: Boolean = false,
    )

    enum class Effect { None, PlayUpNext, Close }

    fun applies(plan: UpNextFlow.Plan): Boolean = plan.kind == UpNextFlow.Kind.EndsPlayback

    /** Where the screen opens by itself; null without a known length (and no credits marker). */
    fun startMs(plan: UpNextFlow.Plan, durationMs: Long): Long? = when {
        !applies(plan) -> null
        plan.credits != null -> plan.credits.startMs
        durationMs > UpNextFlow.NO_MARKER_LEAD_MS -> durationMs - UpNextFlow.NO_MARKER_LEAD_MS
        else -> null
    }

    fun showing(state: State): Boolean = state.phase == Phase.Showing || state.phase == Phase.AtEnd

    /** Whether the countdown is running (or would, on the next look): only at the end, untouched. */
    fun counting(state: State): Boolean = state.phase == Phase.AtEnd && !state.interacted

    fun secondsLeft(state: State): Int = ((COUNTDOWN_MS - state.countedMs).coerceAtLeast(0) + 999).div(1000).toInt()

    /** [UpNextFlow.Look]: [positionMs] is the title position (the scrub target while seeking). */
    fun observe(state: State, plan: UpNextFlow.Plan, look: UpNextFlow.Look, hasUpNext: Boolean, autoplay: Boolean): Pair<State, Effect> {
        val step = state.lastLookMs?.let { (look.nowMs - it).coerceIn(0, MAX_STEP_MS) } ?: 0L
        var s = state.copy(lastLookMs = look.nowMs)
        if (!applies(plan)) return s to Effect.None
        val start = startMs(plan, look.durationMs)
        val before = start == null || look.positionMs < start - UpNextFlow.REARM_SLACK_MS
        val wasCounting = counting(state)
        s = when (s.phase) {
            Phase.Waiting -> when {
                look.ended -> s.copy(phase = Phase.AtEnd, countedMs = 0, interacted = false)
                start != null && look.positionMs >= start -> s.copy(phase = Phase.Showing, countedMs = 0, interacted = false)
                else -> s
            }
            Phase.Showing -> when {
                look.ended -> s.copy(phase = Phase.AtEnd, countedMs = 0)
                before -> s.copy(phase = Phase.Waiting, countedMs = 0)
                else -> s
            }
            Phase.Dismissed -> when {
                look.ended -> s.copy(phase = Phase.AtEnd, countedMs = 0, interacted = false)
                before -> s.copy(phase = Phase.Waiting, countedMs = 0)
                else -> s
            }
            Phase.AtEnd -> if (!look.ended && before) s.copy(phase = Phase.Waiting, countedMs = 0, interacted = false) else s
            Phase.Done -> s
        }
        // As the Up next card: counted from the look after the countdown began, never the gap before it.
        if (wasCounting && counting(s)) {
            val counted = s.countedMs + step
            if (counted >= COUNTDOWN_MS) {
                return s.copy(phase = Phase.Done, countedMs = COUNTDOWN_MS) to if (autoplay && hasUpNext) Effect.PlayUpNext else Effect.Close
            }
            s = s.copy(countedMs = counted)
        }
        return s to Effect.None
    }

    /** Skip credits: the screen opens now, whatever the position. */
    fun open(state: State): State = if (showing(state) || state.phase == Phase.Done) state else state.copy(phase = Phase.Showing, countedMs = 0, interacted = false)

    /** Back during the credits: the full picture again, until the end. */
    fun dismiss(state: State): State = if (state.phase == Phase.Showing) state.copy(phase = Phase.Dismissed, countedMs = 0) else state

    /** Focus moved on the screen. */
    fun interact(state: State): State = if (showing(state)) state.copy(interacted = true) else state

    /** Replay: from the start, the screen closed (it opens again at the credits). */
    fun replay(): State = State()

    /**
     * The cards from GET /titles/{id}/similar: only what plays here (a card always plays when chosen),
     * never the title that just played, at most [MAX_CARDS].
     */
    fun cards(tiles: List<Tile>, playedId: String?, showId: String?): List<Tile> =
        tiles.asSequence().filter { it.playableInApp && it.id != playedId && it.id != showId }.distinctBy { it.id }.take(MAX_CARDS).toList()

    /** A card as the title the player moves on to. */
    fun asUpNext(tile: Tile): UpNext = UpNext(
        id = tile.id,
        title = tile.title,
        subtitle = listOfNotNull(tile.year?.toString(), tile.subtitle).joinToString(" · "),
        image = tile.backdrop ?: tile.poster,
    )
}

/** What the post-play screen shows. [upNext] is the first card; [more] the rest. */
data class PostPlayModel(
    val title: String,
    /** "Garden Stories · S1 · E8" or "2024 · 1 h 52 min": under the title in the corner. */
    val subtitle: String?,
    val poster: String?,
    val upNext: com.streamhub.tv.core.data.model.Tile?,
    val more: List<com.streamhub.tv.core.data.model.Tile>,
    /** Whole seconds left on the countdown; null while it does not run (credits playing, or a key was pressed). */
    val secondsLeft: Int?,
    val progress: Float,
    /** What the countdown ends in: the Up next title plays, or the player closes. */
    val countdownPlays: Boolean,
    /** The recommendations are still being fetched. */
    val loading: Boolean,
    /** The picture has run out (the corner shows the poster). */
    val ended: Boolean,
)

/** The keys the player still reads while the post-play screen has focus (pure, unit-tested). */
object PostPlayKeys {
    fun isBack(code: Int): Boolean = code == android.view.KeyEvent.KEYCODE_BACK || code == android.view.KeyEvent.KEYCODE_ESCAPE
    fun isPlayPause(code: Int): Boolean = code == android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE || code == android.view.KeyEvent.KEYCODE_MEDIA_PLAY ||
        code == android.view.KeyEvent.KEYCODE_MEDIA_PAUSE
    /** A press that moves focus or chooses: somebody is choosing, so the countdown stops. */
    fun movesFocus(code: Int): Boolean = code in setOf(
        android.view.KeyEvent.KEYCODE_DPAD_LEFT, android.view.KeyEvent.KEYCODE_DPAD_RIGHT, android.view.KeyEvent.KEYCODE_DPAD_UP,
        android.view.KeyEvent.KEYCODE_DPAD_DOWN,
    )
}
