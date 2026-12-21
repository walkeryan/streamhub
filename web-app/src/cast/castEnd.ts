/**
 * What it means when a Chromecast's playback is over (see `ended` in chromecast.ts). Kept apart from the
 * Cast library so it can be tested on its own.
 *
 * A converted (restart-at-offset) stream can end before the film does: the server closes its playlist when
 * the source drops, and when the film was left paused long enough to give its source connection back. The
 * device then plays to that end and reports it as finished. The browser's own player carries on from there,
 * and so does the Chromecast; only a stream that ends again without having played on is given up.
 */
export interface CastEnded {
  live: boolean
  /** A restart-at-offset stream: media time zero is this position in the title. */
  startMs: number | null
  durationMs: number | null
}

export type CastEnd =
  /** It played to its end: report it watched. */
  | 'finished'
  /** A converted stream that ended short of the film: ask for a new one from there. */
  | 'carry-on'
  /** The device could not play it (a stream paused past the server's patience): ask for it again, once. */
  | 'retry'
  /** It failed again, or ended short again without playing on: say so. */
  | 'failed'
  /** Stopped on the device or from here. */
  | 'stopped'

/** How far short of its length a converted stream may end and still be the film's end (as in usePlayback). */
export const CARRY_ON_SLACK_MS = 30_000
/** How far a carried-on stream must play before it may be carried on again. */
export const CARRY_ON_PROGRESS_MS = 10_000
/** How long after a retry another error is a failure. */
export const RETRY_AFTER_MS = 60_000

/**
 * `reason` is the device's idle reason, `positionMs` the last position in the title, `carriedFromMs` where
 * this title was last carried on from (null if it was not), `sinceRetryMs` how long ago the last retry was.
 */
export function castEnd(item: CastEnded, reason: string | null, positionMs: number, carriedFromMs: number | null, sinceRetryMs: number): CastEnd {
  if (reason === 'ERROR') return sinceRetryMs > RETRY_AFTER_MS ? 'retry' : 'failed'
  const short = item.startMs != null && !item.live && !!item.durationMs && positionMs < item.durationMs - CARRY_ON_SLACK_MS
  if (reason === 'FINISHED' && short) return carriedFromMs == null || positionMs > carriedFromMs + CARRY_ON_PROGRESS_MS ? 'carry-on' : 'failed'
  if (reason === 'FINISHED' || (!!item.durationMs && !item.live && positionMs >= item.durationMs - 5000)) return 'finished'
  return 'stopped'
}
