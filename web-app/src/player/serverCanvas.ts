/** The hub puts every video frame of a two-second HLS segment, each as its own JPEG with the time it is
 * shown, into a private ID3 frame (`streamhub.canvas.v2`, see hub-server/app/proxy/canvas.py). Native HLS
 * and hls.js expose that frame on the audio metadata track, so the pictures follow the audio clock. */
interface PictureCue extends TextTrackCue {
  value?: { key?: string; info?: string; data?: ArrayBuffer }
}

const OWNER = 'streamhub.canvas.v2'
/** Decoded frames kept ready ahead of the playhead: enough to cover a slow decode, few enough for a phone. */
const AHEAD_FRAMES = 8
const AHEAD_SECONDS = 0.35
const MAX_DECODES = 4

type Sheet = { startTime: number; bytes: Uint8Array<ArrayBuffer> }
const timelines = new WeakMap<HTMLMediaElement, Map<number, Sheet>>()

/** Keep metadata on the same timeline as the media buffer. Some MSE implementations
 * discard the first in-band TextTrack cue when they initialize the audio SourceBuffer. */
export function startCanvasTimeline(media: HTMLMediaElement) {
  const sheets = new Map<number, Sheet>()
  timelines.set(media, sheets)
  const owner = new TextEncoder().encode(`${OWNER}\0`)
  return {
    add(startTime: number, tag: Uint8Array) {
      const header = new DataView(tag.buffer, tag.byteOffset, tag.byteLength)
      for (let i = 10; i + 10 <= tag.length;) {
        const size = (header.getUint8(i + 4) << 21) | (header.getUint8(i + 5) << 14) | (header.getUint8(i + 6) << 7) | header.getUint8(i + 7)
        const end = i + 10 + size
        if (!size || end > tag.length) break
        if (header.getUint32(i) === 0x50524956 /* PRIV */ &&
          size > owner.length + 2 && owner.every((byte, k) => tag[i + 10 + k] === byte)) {
          const bytes = tag.slice(i + 10 + owner.length, end)
          sheets.set(startTime, { startTime, bytes })
          // Bound memory even on engines that never report a back-buffer flush.
          if (sheets.size > 20) sheets.delete(sheets.keys().next().value!)
          break
        }
        i = end
      }
    },
    flush(start: number, end: number) {
      for (const time of sheets.keys()) if (time >= start && time + 2 <= end) sheets.delete(time)
    },
    stop() { if (timelines.get(media) === sheets) timelines.delete(media); sheets.clear() },
  }
}

export type Frame = { at: number; bytes: Uint8Array<ArrayBuffer> }
type Segment = { startTime: number; end: number; frames: Frame[] }

/** A frame count, then for each frame its time after the segment's first audio sample (ms), its length and its JPEG. */
export function unpackFrames(bytes: Uint8Array<ArrayBuffer>): Frame[] {
  if (bytes.length < 2) return []
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength)
  const count = view.getUint16(0)
  const frames: Frame[] = []
  let pos = 2
  for (let i = 0; i < count; i++) {
    if (pos + 8 > bytes.length) return []
    const at = view.getInt32(pos) / 1000
    const length = view.getUint32(pos + 4)
    pos += 8
    if (!length || pos + length > bytes.length) return []
    frames.push({ at, bytes: bytes.subarray(pos, pos + length) })
    pos += length
  }
  return pos === bytes.length ? frames : []
}

type Picture = { image: CanvasImageSource; width: number; height: number; close: () => void }

/** Decode off the main thread where the browser can: drawing a JPEG that is not decoded yet decodes it on the spot. */
async function decode(bytes: Uint8Array<ArrayBuffer>): Promise<Picture> {
  const blob = new Blob([bytes], { type: 'image/jpeg' })
  if (typeof createImageBitmap === 'function') {
    const bitmap = await createImageBitmap(blob)
    return { image: bitmap, width: bitmap.width, height: bitmap.height, close: () => bitmap.close() }
  }
  const url = URL.createObjectURL(blob)
  try {
    const image = new Image()
    image.src = url
    await image.decode()
    return { image, width: image.naturalWidth, height: image.naturalHeight, close: () => undefined }
  } finally {
    URL.revokeObjectURL(url)
  }
}

export function paintServerFrames(media: HTMLMediaElement, canvas: HTMLCanvasElement): () => void {
  const ctx = canvas.getContext('2d', { alpha: false })
  if (!ctx) return () => {}
  const listeners = new AbortController()
  const options = { signal: listeners.signal }
  const parsed = new WeakMap<object, Segment | null>()
  /** Decoded or decoding pictures by the JPEG they come from. */
  const pictures = new Map<Uint8Array, { picture?: Picture; failed?: boolean }>()
  let decoding = 0
  let painted: Uint8Array | null = null
  let timer = 0
  let stopped = false
  // The audio clock. Some engines move currentTime in coarse steps; between them it is carried on by wall time.
  let clockMedia = -1, clockWall = 0

  function now() {
    const t = media.currentTime
    const wall = performance.now()
    if (t !== clockMedia || media.paused || media.seeking || media.readyState < 3) {
      clockMedia = t
      clockWall = wall
      return t
    }
    return t + Math.min(0.1, ((wall - clockWall) / 1000) * (media.playbackRate || 1))
  }
  function segment(entry: Sheet | PictureCue): Segment | null {
    if (parsed.has(entry)) return parsed.get(entry)!
    const bytes = 'bytes' in entry ? entry.bytes : entry.value?.data && new Uint8Array(entry.value.data)
    const frames = bytes ? unpackFrames(bytes) : []
    const last = frames.at(-1)
    const value = last ? { startTime: entry.startTime, end: entry.startTime + Math.max(2.12, last.at + 0.12), frames } : null
    parsed.set(entry, value)
    return value
  }
  /** Segments that hold a picture for the playhead or just after it, earliest first. */
  function segments(t: number): Segment[] {
    const entries: (Sheet | PictureCue)[] = []
    const timeline = timelines.get(media)
    if (timeline) {
      for (const sheet of timeline.values()) if (sheet.startTime < t + 3 && t < sheet.startTime + 4) entries.push(sheet)
    } else {
      for (const track of Array.from(media.textTracks)) {
        if (track.kind !== 'metadata') continue
        if (track.mode === 'disabled') track.mode = 'hidden'
        for (const cue of Array.from(track.cues ?? []) as PictureCue[]) {
          if (cue.value?.key === 'PRIV' && cue.value.info === OWNER && cue.startTime < t + 3 && t < cue.startTime + 4) entries.push(cue)
        }
      }
    }
    return entries.map(segment).filter((s): s is Segment => !!s).sort((a, b) => a.startTime - b.startTime)
  }
  function forget() {
    for (const { picture } of pictures.values()) picture?.close()
    pictures.clear()
    painted = null
  }
  function clear() {
    forget()
    canvas.hidden = true
  }
  function want(frames: Frame[]) {
    const keep = new Set<Uint8Array>(frames.map(f => f.bytes))
    if (painted) keep.add(painted)
    for (const [bytes, entry] of pictures) {
      if (!keep.has(bytes)) { entry.picture?.close(); pictures.delete(bytes) }
    }
    for (const { bytes } of frames) {
      if (decoding >= MAX_DECODES) break
      if (pictures.has(bytes)) continue
      const entry: { picture?: Picture; failed?: boolean } = {}
      pictures.set(bytes, entry)
      decoding++
      decode(bytes).then(picture => {
        if (stopped || pictures.get(bytes) !== entry) { picture.close(); return }
        entry.picture = picture
      }, () => { entry.failed = true }).finally(() => {
        decoding--
        if (!stopped) refresh()
      })
    }
  }
  function refresh() {
    if (media.seeking) return
    const t = now()
    const all = segments(t)
    let index = -1
    for (let i = 0; i < all.length; i++) if (all[i]!.startTime <= t + 0.001 && t < all[i]!.end) index = i
    const current = all[index]
    if (!current) {
      // Nothing for this time: a gap in the metadata, or before the first segment arrives.
      if (!all.some(s => s.startTime > t && s.startTime < t + 0.5)) clear()
      return
    }
    // The last frame due by now. Before the first one (a small offset from the audio) show the first.
    let frame = 0
    while (frame + 1 < current.frames.length && current.startTime + current.frames[frame + 1]!.at <= t + 0.001) frame++
    const upcoming: Frame[] = []
    for (const s of all.slice(index)) {
      for (const [i, f] of s.frames.entries()) {
        if (s === current && i < frame) continue
        if (upcoming.length >= AHEAD_FRAMES || (upcoming.length && s.startTime + f.at > t + AHEAD_SECONDS)) break
        upcoming.push(f)
      }
    }
    want(upcoming)
    const target = current.frames[frame]!.bytes
    // Until this frame is decoded the last one stays up: hiding the canvas showed the black behind it.
    const picture = pictures.get(target)?.picture
    if (!picture || target === painted) return
    if (canvas.width !== picture.width) canvas.width = picture.width
    if (canvas.height !== picture.height) canvas.height = picture.height
    ctx!.drawImage(picture.image, 0, 0)
    canvas.hidden = false
    painted = target
  }
  function tick() {
    cancelAnimationFrame(timer)
    refresh()
    if (!media.paused && !media.ended && !document.hidden) timer = requestAnimationFrame(tick)
  }
  for (const event of ['playing', 'pause', 'seeked', 'timeupdate', 'loadedmetadata', 'ended']) media.addEventListener(event, tick, options)
  for (const event of ['emptied', 'loadstart', 'seeking', 'error']) media.addEventListener(event, clear, options)
  media.textTracks.addEventListener('addtrack', tick, options)
  document.addEventListener('visibilitychange', tick, options)
  tick()
  return () => { stopped = true; listeners.abort(); cancelAnimationFrame(timer); clear() }
}
