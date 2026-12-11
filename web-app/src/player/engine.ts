import type { PlaybackDescriptor } from '../api/types'
import type shakaNs from 'shaka-player'
import { startCanvasTimeline } from './serverCanvas'
import { liveCushion } from './liveCushion'
import { sessionGone } from './restartSeek'

export type EngineKind = 'hls' | 'mpegts' | 'dash' | 'native'

export interface TrackInfo { id: number; label: string; active: boolean; language?: string }

export interface PlayerHandle {
  kind: EngineKind
  livePosition?: () => number | null
  programmeTime?: () => number | undefined
  destroy: () => void
  audioTracks: () => TrackInfo[]
  /** False while an engine is still discovering its initial track list. */
  audioReady?: () => boolean
  setAudio: (id: number) => void
  subtitleTracks: () => TrackInfo[]
  /** -1 turns subtitles off */
  setSubtitle: (id: number) => void
  /** The engine's measured download rate in kbit/s, when it keeps one (the stream information panel shows it). */
  downloadKbps?: () => number | null
  /** True while a live stream holds its picture to rebuild its reserve. */
  holding?: () => boolean
}

export interface AttachOptions {
  signal?: AbortSignal
  /** `refusal` is the server's JSON answer when it turned the stream away (401, 403, 409), if the engine can read it. */
  onFatal: (reason: string, refusal?: unknown) => void
  onTracks?: (resetAudio?: boolean) => void
  /** A live stream is holding its picture until it has a reserve again (see `liveCushion`). */
  onHold?: (holding: boolean) => void
}

/** Pick an engine from descriptor.mime (falls back to the URL extension). */
export function pickEngine(d: Pick<PlaybackDescriptor, 'mime' | 'url'>): EngineKind {
  const mime = (d.mime ?? '').toLowerCase()
  const path = (d.url ?? '').split('?')[0]?.toLowerCase() ?? ''
  if (mime.includes('mpegurl') || (!mime && path.endsWith('.m3u8'))) return 'hls'
  if (mime === 'video/mp2t' || mime === 'video/mpeg' || (!mime && (path.endsWith('.ts') || path.endsWith('.mts')))) return 'mpegts'
  if (mime.includes('dash') || (!mime && path.endsWith('.mpd'))) return 'dash'
  return 'native'
}

const isSafari = () => /^((?!chrome|android|crios|fxios).)*safari/i.test(navigator.userAgent)

const noTracks = { audioTracks: () => [], setAudio: () => undefined, subtitleTracks: () => [], setSubtitle: () => undefined }

function nativeTextTracks(video: HTMLMediaElement) {
  return {
    subtitleTracks: (): TrackInfo[] =>
      Array.from(video.textTracks)
        .filter((t) => t.kind === 'subtitles' || t.kind === 'captions')
        .map((t, i) => ({ id: i, label: t.label || t.language || `Track ${i + 1}`, active: t.mode === 'showing' })),
    setSubtitle: (id: number) => {
      const list = Array.from(video.textTracks).filter((t) => t.kind === 'subtitles' || t.kind === 'captions')
      list.forEach((t, i) => (t.mode = i === id ? 'showing' : 'disabled'))
    },
  }
}

export async function attachSource(video: HTMLMediaElement, d: PlaybackDescriptor, opt: AttachOptions): Promise<PlayerHandle> {
  const url = d.url
  if (!url) throw new Error('No stream URL in playback descriptor')
  const kind = pickEngine(d)
  const live = !!d.live

  if (kind === 'hls') {
    const { default: Hls } = await import('hls.js')
    opt.signal?.throwIfAborted()
    if (!d.canvas && isSafari() && video.canPlayType('application/vnd.apple.mpegurl') || !Hls.isSupported()) {
      video.src = url
      return { kind: 'native', destroy: () => { video.removeAttribute('src'); video.load() }, ...noTracks, ...nativeTextTracks(video) }
    }
    const hls = new Hls({ lowLatencyMode: live, enableWorker: true, backBufferLength: d.canvas ? 8 : live ? 30 : 90, ...(d.canvas ? { enableID3MetadataCues: false, maxBufferLength: 12, maxMaxBufferLength: 24 } : {}) })
    const pictures = d.canvas ? startCanvasTimeline(video) : null
    if (pictures) {
      hls.on(Hls.Events.FRAG_PARSING_METADATA, (_e, { samples }) => {
        for (const sample of samples) pictures.add(sample.pts, sample.data)
      })
      hls.on(Hls.Events.BUFFER_FLUSHING, (_e, range) => pictures.flush(range.startOffset, range.endOffset))
    }
    let netRetries = 0
    let confirmedAudio = -1
    let audioReady = false
    let gone = false
    hls.on(Hls.Events.ERROR, (_e, data) => {
      if (gone) return
      // The session behind a restart-at-offset stream is gone (see `sessionGone`). hls.js would ask for the
      // segment for half a minute before giving up; a new stream from here is what helps, so start it now.
      if (d.start_position_ms != null && sessionGone(data.details, data.response?.code)) {
        gone = true
        hls.stopLoad()
        opt.onFatal('session gone')
        return
      }
      if (!data.fatal) return
      // The server turned the stream away and says why: no free connection (409), not for this user here (403),
      // or the session it was issued to is gone (401). Loading again cannot succeed.
      const status = data.response?.code
      if (status === 409 || status === 403 || status === 401) {
        let refusal: unknown
        try { refusal = JSON.parse((data.networkDetails as XMLHttpRequest | undefined)?.responseText ?? '') } catch { refusal = undefined }
        opt.onFatal(`http ${status}`, refusal)
        return
      }
      if (data.type === Hls.ErrorTypes.NETWORK_ERROR && netRetries++ < 2) hls.startLoad()
      else if (data.type === Hls.ErrorTypes.MEDIA_ERROR && netRetries++ < 3) hls.recoverMediaError()
      else opt.onFatal(`${data.type}: ${data.details}`)
    })
    hls.on(Hls.Events.MANIFEST_PARSED, () => { audioReady = true; opt.onTracks?.() })
    hls.on(Hls.Events.AUDIO_TRACK_SWITCHING, () => { confirmedAudio = -1; opt.onTracks?.() })
    hls.on(Hls.Events.AUDIO_TRACK_SWITCHED, (_event, data) => { confirmedAudio = data.id; opt.onTracks?.() })
    hls.on(Hls.Events.AUDIO_TRACKS_UPDATED, () => { confirmedAudio = -1; opt.onTracks?.(true) })
    hls.on(Hls.Events.SUBTITLE_TRACKS_UPDATED, () => opt.onTracks?.())
    hls.loadSource(url)
    hls.attachMedia(video)
    return {
      kind: 'hls',
      audioReady: () => audioReady,
      livePosition: () => hls.liveSyncPosition,
      programmeTime: () => hls.playingDate?.getTime(),
      destroy: () => { pictures?.stop(); hls.destroy() },
      audioTracks: () => hls.audioTracks.map((t, i) => ({ id: i, label: t.name || t.lang || `Audio ${i + 1}`, language: t.lang, active: confirmedAudio === i })),
      setAudio: (id) => { hls.audioTrack = id },
      subtitleTracks: () => hls.subtitleTracks.map((t, i) => ({ id: i, label: t.name || t.lang || `Subtitles ${i + 1}`, active: hls.subtitleTrack === i })),
      setSubtitle: (id) => { hls.subtitleTrack = id; hls.subtitleDisplay = id >= 0 },
      downloadKbps: () => (Number.isFinite(hls.bandwidthEstimate) && hls.bandwidthEstimate > 0 ? hls.bandwidthEstimate / 1000 : null),
    }
  }

  if (kind === 'mpegts') {
    const { default: mpegts } = await import('mpegts.js')
    opt.signal?.throwIfAborted()
    if (!mpegts.isSupported()) throw new Error('This browser cannot play MPEG-TS streams')
    const p = mpegts.createPlayer(
      { type: 'mpegts', isLive: live, url },
      // Keep the library defaults for packet buffering and live-latency chasing. A game runs for
      // hours: live drops what was watched over two minutes ago so the browser's buffer stays bounded.
      {
        enableStashBuffer: true, liveBufferLatencyChasing: false, isLive: live, lazyLoad: false,
        autoCleanupSourceBuffer: live, autoCleanupMaxBackwardDuration: 120, autoCleanupMinBackwardDuration: 60,
      },
    )
    p.on(mpegts.Events.ERROR, (type: string, detail: string) => opt.onFatal(`${type}: ${detail}`))
    // The library reports its loader speed in KB/s.
    let speed: number | null = null
    p.on(mpegts.Events.STATISTICS_INFO, (info: { speed?: number }) => { speed = typeof info.speed === 'number' && info.speed > 0 ? info.speed * 8 : null })
    p.attachMediaElement(video)
    p.load()
    const cushion = live ? liveCushion(video, (holding) => opt.onHold?.(holding)) : null
    return {
      kind: 'mpegts',
      destroy: () => { cushion?.stop(); try { p.unload(); p.detachMediaElement(); p.destroy() } catch { /* already gone */ } },
      ...noTracks, ...nativeTextTracks(video), downloadKbps: () => speed,
      holding: () => cushion?.holding() ?? false,
    }
  }

  if (kind === 'dash') {
    const mod = await import('shaka-player')
    opt.signal?.throwIfAborted()
    const shaka = ((mod as unknown as { default?: typeof shakaNs }).default ?? mod) as typeof shakaNs
    shaka.polyfill.installAll()
    if (!shaka.Player.isBrowserSupported()) throw new Error('This browser cannot play DASH streams')
    const player = new shaka.Player()
    await player.attach(video)
    player.addEventListener('error', (e: Event) => opt.onFatal(`dash: ${String((e as unknown as { detail?: { code?: number } }).detail?.code ?? 'error')}`))
    player.addEventListener('trackschanged', () => opt.onTracks?.(true))
    player.addEventListener('variantchanged', () => opt.onTracks?.())
    try {
      opt.signal?.throwIfAborted()
      await player.load(url)
      opt.signal?.throwIfAborted()
    } catch (e) { await player.destroy(); throw e }
    return {
      kind: 'dash',
      destroy: () => { void player.destroy() },
      audioTracks: () => player.getAudioTracks().map((t, i) => ({ id: i, label: t.label || t.language || `Audio ${i + 1}`, language: t.language, active: t.active })),
      setAudio: (id) => { const t = player.getAudioTracks()[id]; if (t) player.selectAudioTrack(t) },
      subtitleTracks: () => player.getTextTracks().map((t, i) => ({ id: i, label: t.label || t.language || `Subtitles ${i + 1}`, active: t.active })),
      setSubtitle: (id) => { player.selectTextTrack(player.getTextTracks()[id] ?? null) },
      downloadKbps: () => { const rate = player.getStats().estimatedBandwidth; return Number.isFinite(rate) && rate > 0 ? rate / 1000 : null },
    }
  }

  // mp4 / webm / anything the browser decodes natively
  video.src = url
  return { kind: 'native', destroy: () => { video.removeAttribute('src'); video.load() }, ...noTracks, ...nativeTextTracks(video) }
}
