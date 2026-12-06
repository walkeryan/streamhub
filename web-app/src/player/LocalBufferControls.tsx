import { useEffect, useImperativeHandle, useRef, useState, type Ref, type RefObject } from 'react'
import { Button } from '../components/ui'
import { fmtDuration } from '../lib/util'
import { Scrubber } from './Scrubber'
import type { BufferWindow } from './bufferSession'

export type LiveSeek = { available: boolean; step: (seconds: number) => void; start: () => void; goLive: () => void }
type Bounds = { start: number; end: number; position: number }
const clamp = (v: number, lo: number, hi: number) => Math.max(lo, Math.min(hi, v))

/** Only a contiguous range that contains the playhead is safe to seek in locally. */
function playableRange(v: HTMLMediaElement, first: number, furthest: number): Bounds | null {
  for (let i = 0; i < v.seekable.length; i++) {
    const start = Math.max(first, v.seekable.start(i))
    const limit = v.seekable.end(i)
    if (limit <= start || v.currentTime < start - .25 || v.currentTime > limit + .25) continue
    // Downloaded bytes alone do not guarantee seek support. Some direct servers expose
    // a complete buffered file with an empty (or zero-length) seekable range.
    let end = Math.min(furthest, limit)
    for (let j = 0; j < v.buffered.length; j++) {
      if (v.buffered.start(j) <= v.currentTime + .25 && v.buffered.end(j) >= v.currentTime - .25) {
        end = Math.min(limit, v.buffered.end(j))
        break
      }
    }
    if (end > start) return { start, end, position: clamp(v.currentTime, start, end) }
  }
  return null
}

export function LocalBufferControls({ window: lease, media, programmeTime, playbackAt, seekServer, resume, control, timeshifted, markLocalSeek, livePosition }: {
  window: BufferWindow | null; media: RefObject<HTMLMediaElement | null>; programmeTime: () => number | undefined
  timeshifted: boolean; markLocalSeek: (behind: boolean) => void; livePosition: () => number | null
  playbackAt: string | null; seekServer: (at: string | null) => unknown; resume: () => void; control: Ref<LiveSeek>
}) {
  const [local, setLocal] = useState<Bounds | null>(null)
  const [utc, setUtc] = useState<number | null>(null)
  const [target, setTarget] = useState<number | null>(null)
  const pending = useRef<number | null>(null)
  const timer = useRef<ReturnType<typeof setTimeout> | undefined>(undefined)
  const cancelStep = () => { clearTimeout(timer.current); pending.current = null }
  useEffect(() => () => clearTimeout(timer.current), [])
  const clock = useRef(programmeTime)
  clock.current = programmeTime
  useEffect(() => {
    const video = media.current
    if (!video) return
    let first: number | null = null
    let furthest = 0
    let playbackStart: number | null = null
    const reset = () => { cancelStep(); first = null; furthest = 0; playbackStart = null; setLocal(null); setUtc(null); setTarget(null) }
    const sample = () => {
      if (video.readyState < HTMLMediaElement.HAVE_CURRENT_DATA) return
      first ??= video.currentTime
      furthest = Math.max(furthest, video.currentTime)
      playbackStart ??= video.currentTime
      setLocal(playableRange(video, first, furthest))
      const stamp = clock.current()
      setUtc(stamp != null && Number.isFinite(stamp) ? stamp / 1000 : playbackAt
        ? Date.parse(playbackAt) / 1000 + video.currentTime - playbackStart : null)
    }
    reset(); sample()
    const events = ['loadeddata', 'timeupdate', 'progress', 'seeked', 'durationchange']
    for (const name of events) video.addEventListener(name, sample)
    video.addEventListener('emptied', reset)
    return () => { for (const name of events) video.removeEventListener(name, sample); video.removeEventListener('emptied', reset) }
  }, [media, playbackAt])
  const start = lease?.start ? Date.parse(lease.start) / 1000 : NaN
  const advertisedEnd = lease?.end ? Date.parse(lease.end) / 1000 : NaN
  const video = media.current
  const sync = livePosition()
  const playableEdge = utc != null && video && sync != null ? utc + sync - video.currentTime : NaN
  const end = Number.isFinite(playableEdge) ? playableEdge : advertisedEnd
  const server = advertisedEnd > start && end > start
  const following = !timeshifted && video && !video.paused
  const bounds = server ? { start, end, position: following ? end : clamp(utc ?? (playbackAt ? Date.parse(playbackAt) / 1000 : end), start, end) } : local
  const duration = bounds ? bounds.end - bounds.start : 0
  const elapsed = bounds ? bounds.position - bounds.start : 0
  const goLive = () => {
    cancelStep()
    setTarget(null)
    const video = media.current
    if (playbackAt || server && (!video || !local)) { void seekServer(null); return }
    if (video && local) {
      video.currentTime = clamp(livePosition() ?? local.end - .1, local.start, local.end)
      markLocalSeek(false)
      resume()
    }
  }
  const seekAt = (at: number, edge: boolean) => {
    cancelStep()
    setTarget(null)
    if (!bounds) return
    if (edge || at >= bounds.end - .25) { goLive(); return }
    const point = clamp(at, bounds.start, bounds.end)
    const video = media.current
    const mapped = server ? utc != null && video ? video.currentTime + point - utc : null : point
    if (video && local && mapped != null && mapped >= local.start && mapped <= local.end) {
      video.currentTime = mapped
      markLocalSeek(true)
    } else if (server) { void seekServer(new Date(point * 1000).toISOString()) }
  }
  const commit = (seconds: number) => { if (bounds) seekAt(bounds.start + seconds, seconds >= duration - .25) }
  const latestSeek = useRef(seekAt)
  latestSeek.current = seekAt
  const step = (seconds: number) => {
    if (!bounds) return
    const point = clamp((pending.current ?? bounds.position) + seconds, bounds.start, bounds.end)
    clearTimeout(timer.current)
    pending.current = point
    setTarget(point)
    const edge = point >= bounds.end - .25
    timer.current = setTimeout(() => latestSeek.current(point, edge), 300)
  }
  useImperativeHandle(control, () => ({ available: !!bounds, step, start: () => commit(0), goLive }))
  const label = (s: number) => duration - s <= 1 ? 'Live' : fmtDuration(Math.ceil(duration - s)) + ' behind live'
  const preview = bounds && target !== null ? clamp(target - bounds.start, 0, duration) : null
  return <div data-testid="local-buffer-controls" className="watched-rewind">
    <Scrubber label="Rewind watched channel" format={label} position={elapsed} duration={duration} loaded={bounds ? [[0, duration]] : []}
      target={preview} hint={null} busy={false} disabled={!bounds} onSeek={commit}
      onStep={dir => step(dir * 10)}
      onEnter={() => { if (preview !== null) commit(preview) }} />
    {/* The times line is laid out for words alone: with Live in it they are centred on the button's height. */}
    <div className="ptimes items-center"><span>{bounds ? fmtDuration(Math.floor(duration)) + ' available' : 'Building rewind window…'}</span>
      {bounds && <><span>{label(elapsed)}</span><Button focusKey="buffer:live" ghost onEnter={goLive}>Live</Button></>}
    </div>
  </div>
}
