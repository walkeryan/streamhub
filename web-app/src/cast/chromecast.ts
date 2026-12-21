import { create } from 'zustand'
import { api, reportProgress, unwrap } from '../api/client'
import type { PlaybackDescriptor } from '../api/types'
import { inTvShell } from '../shell'
import { useSession } from '../store/session'
import { useUi } from '../store/ui'
import { castEnd } from './castEnd'
import type { CastContext, CastSdkWindow, ChromeMedia, RemotePlayer, RemotePlayerController } from './castSdk'

/**
 * Chromecast and Google TV: this browser sends a play to a Cast device with Google's own sender library
 * and stays its remote. The device runs Google's default media player and fetches the stream itself
 * from this server (a stream address carries its own token), so what it is given is what a browser is
 * given: an H.264 and AAC file as it is, anything else as HLS.
 *
 * The library comes from Google and only exists in Chromium browsers. It is fetched the first time the
 * "Play on…" sheet opens, or at once when this tab was casting before a reload, and never inside the TV app.
 */
export const CHROMECAST_ID = 'chromecast'
const SDK = 'https://www.gstatic.com/cv/js/sender/v1/cast_sender.js?loadCastFramework=1'
const CASTING_KEY = 'sh.chromecast'

export interface ChromecastLoad {
  id: string; sourceId?: string | null; variantId?: string; audioTrack?: number | null; positionMs?: number | null
  catchupProgrammeId?: string | null; rewindAt?: string | null
}
/** What the device plays, also kept on the device (customData) so a reloaded tab can pick it up again. */
interface Item {
  load: ChromecastLoad; title: string; profileId: string
  /** A restart-at-offset stream: media time zero is this position in the title. */
  startMs: number | null
  durationMs: number | null; live: boolean; variantId: string | null; progressSession: string | null
}
interface ChromecastState {
  /** The library is loaded and this browser can cast. */
  ready: boolean
  /** A Cast device is on the network. */
  devices: boolean
  connected: boolean
  device: string | null
  item: Item | null
  positionMs: number
  playing: boolean
  loading: boolean
  problem: string | null
}
export const useChromecast = create<ChromecastState>(() => ({
  ready: false, devices: false, connected: false, device: null, item: null, positionMs: 0, playing: false, loading: false, problem: null,
}))

const win = () => window as unknown as CastSdkWindow
const flag = (on: boolean) => { try { if (on) sessionStorage.setItem(CASTING_KEY, '1'); else sessionStorage.removeItem(CASTING_KEY) } catch { /* Storage is optional. */ } }
/** This tab was casting before it reloaded: the library is worth fetching straight away to rejoin. */
export const wasCasting = (): boolean => { try { return sessionStorage.getItem(CASTING_KEY) === '1' } catch { return false } }

/** Chromium outside the TV app, on a page the browser lets present to other screens. */
export const chromecastPossible = (): boolean =>
  !inTvShell() && window.isSecureContext && (!!win().cast?.framework || /\b(Chrome|Chromium|Edg)\//.test(navigator.userAgent))

let context: CastContext | null = null
let player: RemotePlayer | null = null
let controller: RemotePlayerController | null = null
let loadingSdk: Promise<boolean> | null = null
let media: ChromeMedia | null = null
let retried = 0
/** Where a title was last carried on from after its stream ended short (see `castEnd`). */
let carriedOn: { id: string; ms: number } | null = null

/** Fetch Google's sender library (once) and start listening. False where this browser cannot cast. */
export function loadChromecast(): Promise<boolean> {
  if (!chromecastPossible()) return Promise.resolve(false)
  loadingSdk ??= new Promise<boolean>((done) => {
    const finish = (ok: boolean) => { if (ok) { try { setup() } catch { ok = false } } done(ok) }
    if (win().cast?.framework && win().chrome?.cast) { finish(true); return }
    win().__onGCastApiAvailable = finish
    const script = document.createElement('script')
    script.src = SDK
    script.async = true
    script.onerror = () => { loadingSdk = null; done(false) }
    document.head.appendChild(script)
    window.setTimeout(() => done(false), 15_000)
  })
  return loadingSdk
}

function setup() {
  const { cast, chrome } = win()
  if (!cast?.framework || !chrome?.cast) throw new Error('no cast')
  const f = cast.framework
  context = f.CastContext.getInstance()
  context.setOptions({ receiverApplicationId: chrome.cast.media.DEFAULT_MEDIA_RECEIVER_APP_ID, autoJoinPolicy: chrome.cast.AutoJoinPolicy.ORIGIN_SCOPED })
  player = new f.RemotePlayer()
  controller = new f.RemotePlayerController(player)
  context.addEventListener(f.CastContextEventType.CAST_STATE_CHANGED, sync)
  context.addEventListener(f.CastContextEventType.SESSION_STATE_CHANGED, sync)
  controller.addEventListener(f.RemotePlayerEventType.ANY_CHANGE, sync)
  useChromecast.setState({ ready: true })
  sync()
}

const titlePosition = (item: Item) => Math.max(0, Math.floor((item.startMs ?? 0) + (player?.currentTime ?? 0) * 1000))

function report(item: Item, state: 'playing' | 'paused' | 'stopped', positionMs: number) {
  if (useSession.getState().profile?.id !== item.profileId) return
  reportProgress({
    id: item.load.id, source_id: item.load.sourceId ?? null, state, expected_profile_id: item.profileId,
    progress_session_id: item.progressSession, variant_id: item.variantId, position_ms: positionMs, duration_ms: item.durationMs,
  })
}

/** The device's state, read into the store; what changed since the last look is reported as progress. */
function sync() {
  const f = win().cast?.framework
  if (!context || !player || !f) return
  const castState = context.getCastState()
  const session = context.getCurrentSession()
  const connected = castState === f.CastState.CONNECTED && !!session
  const before = useChromecast.getState()
  const loaded = connected && player.isMediaLoaded
  // A tab that reloaded finds what it was casting on the device.
  const carried = loaded ? (player.mediaInfo?.customData as { sh?: Item } | null | undefined)?.sh ?? null : null
  let item = loaded ? before.item ?? carried : before.loading ? before.item : null
  if (item && item.profileId !== useSession.getState().profile?.id) item = null
  const playing = !!item && loaded && !player.isPaused && player.playerState !== 'IDLE'
  const positionMs = item && loaded && !before.loading ? titlePosition(item) : before.positionMs
  if (loaded && !media) media = session?.getMediaSession() ?? null
  if (before.item && !before.loading) {
    if (!item) ended(before.item, before.positionMs)
    else if (before.playing && !playing) report(item, 'paused', positionMs)
  }
  flag(connected)
  useChromecast.setState({
    devices: castState !== f.CastState.NO_DEVICES_AVAILABLE, connected, device: connected ? session?.getCastDevice().friendlyName ?? null : null,
    item, playing, positionMs, problem: connected ? before.problem : null,
  })
}

/** Playback on the device is over: finished, stopped there or here, or failed. */
function ended(item: Item, positionMs: number) {
  const reason = media?.idleReason ?? null
  media = null
  const end = castEnd(item, reason, positionMs, carriedOn?.id === item.load.id ? carriedOn.ms : null, Date.now() - retried)
  report(item, 'stopped', end === 'finished' && item.durationMs ? item.durationMs : positionMs)
  const connected = !!context?.getCurrentSession()
  if (end === 'carry-on' && connected) {
    // The stream ended short of the film (its source dropped, or it was left paused): a new one from there.
    carriedOn = { id: item.load.id, ms: positionMs }
    void chromecastLoad({ ...item.load, positionMs })
  } else if (end === 'retry' && connected) {
    // A stream that was paused past the server's patience is gone: ask for it again where it stopped, once.
    retried = Date.now()
    void chromecastLoad({ ...item.load, positionMs: item.live ? null : positionMs })
  } else if (end === 'retry' || end === 'failed') useChromecast.setState({ problem: 'The Chromecast could not play this.' })
}

window.setInterval(() => {
  const { item, playing, loading } = useChromecast.getState()
  if (!item || loading) return
  sync()
  if (playing) report(item, 'playing', useChromecast.getState().positionMs)
}, 10_000)

// Someone else's profile must not inherit what this one was casting, nor its progress reports.
useSession.subscribe((next, prev) => {
  if (next.profile?.id === prev.profile?.id && next.generation === prev.generation) return
  if (useChromecast.getState().connected) chromecastDisconnect()
})

/**
 * Connect to a Cast device: the browser's own picker opens (it must be called from a press). True when
 * a device is connected, false when the picker was dismissed or the connection failed.
 */
export async function chromecastConnect(): Promise<boolean> {
  if (!context) return false
  if (context.getCurrentSession()) return true
  try {
    const error = await context.requestSession()
    if (error) return false
  } catch { return false }
  sync()
  return !!context.getCurrentSession()
}

async function resolveFor(load: ChromecastLoad, startMs: number | null): Promise<PlaybackDescriptor> {
  const { generation } = await unwrap<{ generation: string }>(api.GET('/playback/generation'))
  return unwrap<PlaybackDescriptor>(api.POST('/playback/resolve', {
    body: {
      id: load.id, preview_only: false, variant_id: load.variantId, allow_unverified_audio: false, source_id: load.sourceId ?? null,
      // What a browser gets, always as HLS where it is not a plain file: the device cannot play raw MPEG-TS.
      client: 'web', prefer_hls: true, prefer_canvas: false, recovery_generation: generation,
      rewind_at: load.rewindAt ?? null, catchup_programme_id: load.catchupProgrammeId ?? null, audio_track: load.audioTrack ?? null,
      start_position_ms: startMs == null ? null : Math.max(0, Math.floor(startMs)), max_height: null, replaces: null,
    },
  }))
}

const absolute = (url: string) => new URL(url, window.location.origin).toString()

/** Play `load` on the connected device, from `positionMs` or where the profile left it. */
export async function chromecastLoad(load: ChromecastLoad): Promise<boolean> {
  const chrome = win().chrome
  const session = context?.getCurrentSession()
  const profileId = useSession.getState().profile?.id
  if (!chrome?.cast || !session || !profileId) return false
  const before = useChromecast.getState()
  // What was playing is replaced: its place is kept before the device lets go of it.
  if (before.item && !before.loading) report(before.item, 'stopped', before.positionMs)
  useChromecast.setState({ loading: true, problem: null })
  try {
    let d = await resolveFor(load, load.positionMs ?? null)
    if (d.mode === 'handoff' || !d.url) throw new Error('It opens in its own app.')
    if (Object.keys(d.headers ?? {}).length) throw new Error('Its source only plays in this app.')
    const want = d.live ? 0 : load.positionMs ?? d.resume_position_ms ?? 0
    // A converted stream that starts well before the wanted point would have to be watched up to it: start it there.
    if (d.start_position_ms != null && want - d.start_position_ms > 30_000) d = await resolveFor(load, want)
    if (!d.url) throw new Error('It has no stream.')
    const hls = d.mode === 'hls' || /mpegurl/i.test(d.mime ?? '') || /\.m3u8(\?|$)/.test(d.url)
    const item: Item = {
      load: { ...load, positionMs: null }, title: d.title ?? load.id, profileId, startMs: d.start_position_ms ?? null,
      durationMs: d.duration_ms ?? null, live: !!d.live, variantId: d.variant_id ?? null, progressSession: d.progress_session_id ?? null,
    }
    const m = chrome.cast.media
    const info = new m.MediaInfo(absolute(d.url), hls ? 'application/x-mpegURL' : d.mime || 'video/mp4')
    info.streamType = d.live ? m.StreamType.LIVE : m.StreamType.BUFFERED
    const meta = new m.GenericMediaMetadata()
    meta.title = item.title
    if (d.subtitle) meta.subtitle = d.subtitle
    if (d.poster) meta.images = [new chrome.cast.Image(absolute(d.poster))]
    info.metadata = meta
    if (hls) { info.hlsSegmentFormat = 'ts'; info.hlsVideoSegmentFormat = 'mpeg2_ts' }
    if (!d.live && d.start_position_ms == null && d.duration_ms) info.duration = d.duration_ms / 1000
    info.customData = { sh: item }
    const request = new m.LoadRequest(info)
    request.autoplay = true
    if (!d.live) request.currentTime = Math.max(0, (want - (d.start_position_ms ?? 0)) / 1000)
    useChromecast.setState({ item, positionMs: want, playing: false })
    const error = await session.loadMedia(request)
    if (error) throw new Error('The device refused it.')
    media = session.getMediaSession()
    useChromecast.setState({ loading: false })
    sync()
    return true
  } catch (e) {
    const why = e instanceof Error && e.message ? ' ' + e.message : ''
    useChromecast.setState({ loading: false, item: null, playing: false })
    useUi.getState().toast(`Could not play on ${before.device ?? 'the Chromecast'}.${why}`, 'error')
    return false
  }
}

export function chromecastToggle(): void { controller?.playOrPause() }

/** Move to `ms` in the title. A converted stream only holds what it has produced: outside that it starts again there. */
export function chromecastSeek(ms: number): void {
  const { item, loading } = useChromecast.getState()
  if (!item || item.live || loading || !player || !controller) return
  const target = Math.max(0, item.durationMs ? Math.min(item.durationMs - 1000, ms) : ms)
  if (item.startMs != null) {
    const produced = item.startMs + Math.max(player.duration || 0, player.currentTime) * 1000
    if (target < item.startMs || target > produced - 5000) { void chromecastLoad({ ...item.load, positionMs: target }); return }
  }
  player.currentTime = (target - (item.startMs ?? 0)) / 1000
  controller.seek()
  useChromecast.setState({ positionMs: target })
}

/** Stop what plays; the device stays connected. */
export function chromecastStop(): void { controller?.stop() }

/** Stop casting and let the device go. */
export function chromecastDisconnect(): void {
  const { item, positionMs, loading } = useChromecast.getState()
  if (item && !loading) report(item, 'stopped', positionMs)
  useChromecast.setState({ item: null, playing: false })
  context?.endCurrentSession(true)
  flag(false)
}
