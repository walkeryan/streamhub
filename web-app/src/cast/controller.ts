import { create } from 'zustand'
import { requestId } from './requestId'
import { authenticatedFetch, API_BASE } from '../api/client'
import { titlePlay } from '../shellProtocol'
import { useSession } from '../store/session'
import { useUi } from '../store/ui'
import type { CastCommand, CastPlayback } from '../player/castNative'
import { CHROMECAST_ID, chromecastLoad } from './chromecast'

export type CastSession = {
  id: string; target_id: string; target_name: string; status: 'connected' | 'pending'
  playback: CastPlayback; last_ack: number; last_error: string | null
}
type CommandBody = {
  action: 'load' | 'play' | 'pause' | 'seek' | 'stop'; id?: string; variant_id?: string; source_id?: string
  audio_track?: number; position_ms?: number; catchup_programme_id?: string; rewind_at?: string; buffer_at?: string
}
/** A cast request with no answer by now is given up: one lost request must not leave a remote or a receiver waiting. */
export const CAST_REQUEST_TIMEOUT_MS = 8000
/** A signal that aborts with `outer` (if any) or after `ms`, whichever comes first; `done` lets go of both. */
export function within(outer: AbortSignal | undefined, ms: number): { signal: AbortSignal; done: () => void } {
  const inner = new AbortController()
  const stop = () => inner.abort()
  const timer = window.setTimeout(stop, ms)
  if (outer?.aborted) stop()
  else outer?.addEventListener('abort', stop, { once: true })
  return { signal: inner.signal, done: () => { window.clearTimeout(timer); outer?.removeEventListener('abort', stop) } }
}
export type ReceiverSync = { session: CastSession | null; controller_name: string | null; command: (CastCommand & { session_id?: string }) | null }
export async function castRequest<T>(path: string, method = 'GET', body?: unknown, signal?: AbortSignal, keepalive = false): Promise<T> {
  const response = await authenticatedFetch(new Request(new URL(API_BASE + '/cast/' + path, window.location.origin), {
    method, signal, keepalive, headers: body === undefined ? undefined : { 'Content-Type': 'application/json' }, body: body === undefined ? undefined : JSON.stringify(body),
  }))
  if (!response.ok) throw new Error(response.status === 403 ? 'You no longer have access to this TV.' : response.status === 409 ? 'The connection has changed. Check the TV and try again.' : 'Could not reach the TV. Check the connection and try again.')
  return response.status === 204 ? undefined as T : response.json() as Promise<T>
}
const scope = () => useSession.getState().profile?.id ?? ''
const sessionKey = () => 'sh.cast.selection:' + scope()
const playOnKey = () => 'sh.cast.playon:' + scope()
const stored = (key: string) => { try { return sessionStorage.getItem(key) } catch { return null } }
// A session chosen with "Play on…" does not take over this device's Play buttons, so it is nothing to wait for.
const hint = () => { const id = stored(sessionKey()); return !!id && id !== stored(playOnKey()) }
const remember = (id: string | null) => {
  try { if (id) sessionStorage.setItem(sessionKey(), id); else sessionStorage.removeItem(sessionKey()) } catch { /* Storage is optional. */ }
}
const rememberPlayOn = (id: string | null) => {
  try { if (id) sessionStorage.setItem(playOnKey(), id); else sessionStorage.removeItem(playOnKey()) } catch { /* Storage is optional. */ }
}
type Outstanding = { session: string; request: string; payload: CommandBody; seq: number | null; at: number }
type ControllerState = {
  session: CastSession | null; restoring: boolean; problem: string | null; outstanding: Outstanding | null
  /** The session was made by "Play on…" (cast/PlayOnSheet): this device is its remote, but its own Play buttons still play here. */
  playOn: string | null
}
export const useCastController = create<ControllerState>(() => ({ session: null, restoring: hint(), problem: null, outstanding: null, playOn: stored(playOnKey()) }))
/* Play on…: the next play this device starts may be armed to go to another device (dispatchCastPlay). */
export type PlayOnTarget = { id: string; name: string }
/** An armed choice lasts this long: long enough to pick a version or an audio track on the way. */
const ARMED_MS = 120_000
let armed: { target: PlayOnTarget; at: number } | null = null
export function setCastSession(next: CastSession | null) {
  const old = useCastController.getState()
  const outstanding = old.outstanding?.session === next?.id ? old.outstanding : null
  const complete = !!(next && outstanding?.seq && next.last_ack >= outstanding.seq)
  let problem: string | null = null
  if (complete && next?.last_error) problem = 'The TV could not complete that command.'
  else if (old.session && !next) problem = old.session.status === 'pending' ? 'The TV declined or the request expired.' : 'The TV disconnected.'
  else if (outstanding && Date.now() - outstanding.at > (outstanding.payload.action === 'load' ? 100_000 : 30_000)) problem = 'The TV has not confirmed the command. Retry or disconnect.'
  else if (outstanding?.seq === null || (!next && !old.session)) problem = old.problem
  remember(next?.id ?? null)
  const playOn = next && old.playOn === next.id ? old.playOn : null
  if (!playOn) rememberPlayOn(null)
  // An acknowledged command is over, whether it worked or not: only one still on its way holds the next one back.
  useCastController.setState({ session: next, restoring: false, problem, outstanding: complete ? null : outstanding, playOn })
}
useSession.subscribe((next, prev) => {
  if (next.generation === prev.generation && next.profile?.id === prev.profile?.id) return
  try {
    sessionStorage.removeItem('sh.cast.selection:' + (prev.profile?.id ?? ''))
    sessionStorage.removeItem('sh.cast.playon:' + (prev.profile?.id ?? ''))
  } catch { /* Storage is optional. */ }
  armed = null
  useCastController.setState({ session: null, restoring: false, outstanding: null, problem: null, playOn: null })
})
export async function sendCastCommand(payload: CommandBody, retry = false) {
  const { session, outstanding, problem } = useCastController.getState()
  if (!session || session.status !== 'connected') return
  // A command that was refused, failed or timed out is kept only so Retry can resend it: a new one replaces it.
  if (!retry && outstanding && !problem) {
    useUi.getState().toast('Waiting for the TV. Open TV controls to retry or disconnect.')
    return
  }
  // If transport failed, resubmit the same idempotency key. After an acknowledged failure, a retry is a new command.
  const request = retry && outstanding && (!outstanding.seq || session.last_ack < outstanding.seq)
    ? outstanding.request : requestId()
  const action = { session: session.id, payload, request, seq: null, at: Date.now() }
  useCastController.setState({ outstanding: action, problem: null })
  try {
    // With a time limit: a lost request shows Retry (which resends it under the same key) instead of greying the remote out.
    const limit = within(undefined, CAST_REQUEST_TIMEOUT_MS)
    const { seq } = await castRequest<{ seq: number }>('commands', 'POST', { session_id: session.id, request_id: request, ...payload }, limit.signal).finally(limit.done)
    if (useCastController.getState().outstanding?.request === request) useCastController.setState({ outstanding: { ...action, seq } })
  } catch (error) {
    if (useCastController.getState().outstanding?.request === request) useCastController.setState({ problem: (error as Error).message })
  }
}
/* ---------------- Play on…: one play sent to another device of this account ---------------- */
/** The next play this device starts goes to `target` instead of playing here (once). */
export function armPlayOn(target: PlayOnTarget): void { armed = { target, at: Date.now() } }
export function disarmPlayOn(): void { armed = null }
export const playOnArmed = (): PlayOnTarget | null => (armed && Date.now() - armed.at < ARMED_MS ? armed.target : null)

/** Connect to `target` and load there in one call; this device becomes its remote (cast/RemoteControls). */
export async function startPlayOn(target: PlayOnTarget, load: Omit<CommandBody, 'action'> & { id: string }): Promise<boolean> {
  const request = requestId()
  const payload: CommandBody = { action: 'load', ...load }
  try {
    const { session, seq } = await castRequest<{ session: CastSession; seq: number }>('play', 'POST', { target_id: target.id, request_id: request, ...load })
    rememberPlayOn(session.id)
    useCastController.setState({ playOn: session.id })
    setCastSession(session)
    useCastController.setState({ outstanding: { session: session.id, request, payload, seq, at: Date.now() }, problem: null })
    return true
  } catch (error) {
    useUi.getState().toast(`Could not play on ${target.name}. ${(error as Error).message}`, 'error')
    return false
  }
}

export function dispatchCastPlay(to: string): boolean {
  if (!to.startsWith('/play/')) return false
  const target = playOnArmed()
  if (target) {
    armed = null
    const play = titlePlay(to, () => false)
    if (!play || play.kind !== 'title') return false
    const { id, source_id, variant_id, audio_track, start_position_ms, catchup_programme_id, rewind_at, buffer_at } = play
    if (target.id === CHROMECAST_ID) {
      void chromecastLoad({ id, sourceId: source_id, variantId: variant_id, audioTrack: audio_track, positionMs: start_position_ms, catchupProgrammeId: catchup_programme_id, rewindAt: rewind_at })
      return true
    }
    void startPlayOn(target, { id, source_id, variant_id, audio_track, position_ms: start_position_ms, catchup_programme_id, rewind_at, buffer_at })
    return true
  }
  const { session, restoring, playOn } = useCastController.getState()
  // A remote made with "Play on…" leaves this device's own Play buttons playing here.
  if (session && playOn === session.id) return false
  if (!restoring && !session) return false
  if (restoring || session?.status === 'pending') { useUi.getState().toast(restoring ? 'Reconnecting to your TV.' : 'Accept the connection on your TV.'); return true }
  const play = titlePlay(to, () => false)
  if (!play || play.kind !== 'title') return false
  const { id, source_id, variant_id, audio_track, start_position_ms, catchup_programme_id, rewind_at, buffer_at } = play
  void sendCastCommand({ action: 'load', id, source_id, variant_id, audio_track, position_ms: start_position_ms, catchup_programme_id, rewind_at, buffer_at })
  return true
}
