package com.streamhub.tv.feature.player

import com.streamhub.tv.core.data.api.ApiErrors
import com.streamhub.tv.core.data.api.ApiException
import com.streamhub.tv.core.data.api.StreamRefusals
import com.streamhub.tv.core.data.api.UserError
import com.streamhub.tv.core.data.model.ApiError
import com.streamhub.tv.core.data.model.InboxStop

/**
 * The owner stopped a stream of this TV (the Dashboard's "Stop stream").
 *
 * The player hears it in one of three ways: the stream's address answers 403 `stream_stopped`, a
 * fresh resolve answers the same for a few seconds, or the inbox names the title (the only way for a
 * stream the TV fetches straight from its source). The reaction is always the same: stop, say so,
 * and wait for the viewer. Nothing reconnects, nothing is resolved again and no other feed is tried.
 */
internal object OwnerStop {
    /** What the dialog says. "Try again" is the viewer's own choice. */
    val notice: UserError = ApiErrors.describe(ApiException(403, ApiError(StreamRefusals.STREAM_STOPPED, "The owner stopped this stream."), "The owner stopped this stream."))

    /** The same, as one line, where there is no dialog (split screen). */
    const val LINE = "The owner stopped this stream. You can start it again."

    fun isStop(e: Throwable?): Boolean = (e as? ApiException)?.error?.code == StreamRefusals.STREAM_STOPPED

    /** Is [stop] about what this player plays? [playing]: the ids it knows its title by (some may be null). */
    fun matches(stop: InboxStop, playing: Collection<String?>): Boolean =
        playing.any { it != null && it.isNotBlank() && it in stop.contentIds }
}

/** What the player does when the server refuses the stream's own address. */
internal enum class RefusalStep {
    /** The owner stopped it: stop and say so. */
    OwnerStopped,
    /** Refresh the session and resolve again, once. */
    Reauthorize,
    /** Resolve again once with a fresh generation (a server restart looks like this). */
    ResumeAfterPause,
    /** Fetch the room's descriptor again. */
    RecoverRoom,
    /** Tell the viewer. */
    Show,
}

/**
 * The step for a refusal with [code]. An owner's stop comes first and depends on nothing else: no
 * silent retry of any kind may start the stream again.
 */
internal fun refusalStep(code: String?, reauthorized: Boolean, roomCanRecover: Boolean): RefusalStep = when {
    code == StreamRefusals.STREAM_STOPPED -> RefusalStep.OwnerStopped
    code in StreamRefusals.ABOUT_THE_SESSION && !reauthorized -> RefusalStep.Reauthorize
    code == StreamRefusals.PLAYBACK_PAUSED -> RefusalStep.ResumeAfterPause
    code == StreamRefusals.STREAM_EPOCH_STALE && roomCanRecover -> RefusalStep.RecoverRoom
    else -> RefusalStep.Show
}
