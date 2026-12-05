import assert from 'node:assert/strict'
import { test } from 'node:test'
import { paintServerFrames, startCanvasTimeline, unpackFrames } from '../src/player/serverCanvas.ts'

/** An ID3 tag with one `streamhub.canvas.v2` frame: [ms after the first audio sample, JPEG bytes] per picture. */
function pictureTag(frames) {
  const owner = new TextEncoder().encode('streamhub.canvas.v2\0')
  const body = [frames.length >> 8, frames.length & 255]
  for (const [ms, jpeg] of frames) {
    const entry = new Uint8Array(8)
    new DataView(entry.buffer).setInt32(0, ms)
    new DataView(entry.buffer).setUint32(4, jpeg.length)
    body.push(...entry, ...jpeg)
  }
  const frameSize = owner.length + body.length
  const tag = new Uint8Array(20 + frameSize)
  const size = n => [21, 14, 7, 0].map(shift => (n >> shift) & 127)
  tag.set([73, 68, 51, 4, 0, 0, ...size(10 + frameSize)])
  tag.set([80, 82, 73, 86, ...size(frameSize), 0, 0], 10)
  tag.set(owner, 20)
  tag.set(body, 20 + owner.length)
  return tag
}

/** A segment of `fps` frames a second for two seconds. Frame n's JPEG carries n so a test can tell what was drawn. */
function segmentAt(fps, offsetMs = 0) {
  return Array.from({ length: fps * 2 }, (_, n) => [Math.round(offsetMs + (n * 1000) / fps), [255, 216, n >> 8, n & 255, 255, 217]])
}

function setup(t, { manual = false } = {}) {
  const pending = []
  const decoded = []
  const frameOf = async blob => { const b = new Uint8Array(await blob.arrayBuffer()); return (b[2] << 8) | b[3] }
  const globals = {
    document: new EventTarget(),
    cancelAnimationFrame() {},
    requestAnimationFrame() { return 1 },
    createImageBitmap: blob => new Promise((resolve) => {
      const finish = async () => {
        const frame = await frameOf(blob)
        decoded.push(frame)
        resolve({ width: 854, height: 480, frame, close() { this.closed = true } })
      }
      if (manual) pending.push(finish); else void finish()
    }),
  }
  for (const [name, value] of Object.entries(globals)) {
    const previous = Object.getOwnPropertyDescriptor(globalThis, name)
    Object.defineProperty(globalThis, name, { configurable: true, value })
    t.after(() => { if (previous) Object.defineProperty(globalThis, name, previous); else delete globalThis[name] })
  }
  const audio = Object.assign(new EventTarget(), { paused: true, currentTime: 0, readyState: 4, playbackRate: 1, textTracks: new EventTarget() })
  const drawn = []
  const canvas = { hidden: true, getContext: () => ({ drawImage: image => drawn.push(image.frame) }) }
  const timeline = startCanvasTimeline(audio)
  const at = async (time, event = 'timeupdate') => {
    audio.currentTime = time
    audio.dispatchEvent(new Event(event))
    await settle()
  }
  return { audio, canvas, drawn, decoded, pending, timeline, at }
}

const settle = () => new Promise(resolve => setTimeout(resolve, 0))

test('v2 payloads carry each frame with its own time', () => {
  const tag = pictureTag([[-20, [255, 216, 255, 217]], [13, [255, 216, 1, 255, 217]]])
  const payload = tag.slice(20 + 'streamhub.canvas.v2\0'.length)
  const frames = unpackFrames(payload)
  assert.deepEqual(frames.map(f => f.at), [-0.02, 0.013])
  assert.deepEqual([...frames[1].bytes], [255, 216, 1, 255, 217])
  assert.deepEqual(unpackFrames(payload.slice(0, -1)), []) // a truncated payload is nothing, not a broken picture
})

test('the audio clock picks every frame at 30 fps, including the first segment and a backwards seek', async (t) => {
  const { audio, canvas, drawn, timeline, at } = setup(t)
  timeline.add(0, pictureTag(segmentAt(30, 10)))
  timeline.add(2, pictureTag(segmentAt(30)))
  const stop = paintServerFrames(audio, canvas)
  await at(0.6)
  assert.equal(drawn.at(-1), 17) // 10 ms offset: frame 17 starts at 576.7 ms
  assert.equal(canvas.hidden, false)
  assert.equal(canvas.width, 854)
  // One frame per 1/30 s of audio: 24 steps of 1/30 s paint 24 different pictures, none skipped.
  const before = drawn.length
  for (let i = 1; i <= 24; i++) await at(0.6 + i / 30)
  assert.equal(drawn.length - before, 24)
  assert.deepEqual(drawn.slice(before), Array.from({ length: 24 }, (_, i) => 18 + i))
  await at(2.01, 'seeked')
  assert.equal(drawn.at(-1), 0)
  await at(0.6, 'seeked')
  assert.equal(drawn.at(-1), 17)
  timeline.flush(0, 2)
  await at(0.7)
  assert.equal(canvas.hidden, true)
  stop()
  timeline.stop()
})

test('24 and 25 fps sources keep their own frame times', async (t) => {
  const { audio, canvas, drawn, timeline, at } = setup(t)
  timeline.add(0, pictureTag(segmentAt(24)))
  timeline.add(2, pictureTag(segmentAt(25)))
  const stop = paintServerFrames(audio, canvas)
  await at(1.0)
  assert.equal(drawn.at(-1), 24)
  await at(1.04)
  assert.equal(drawn.at(-1), 24) // 41.7 ms frames: still frame 24
  await at(1.042)
  assert.equal(drawn.at(-1), 25)
  await at(2 + 1.0)
  assert.equal(drawn.at(-1), 25)
  await at(2 + 1.04)
  assert.equal(drawn.at(-1), 26)
  stop()
  timeline.stop()
})

test('frames ahead of the playhead, into the next segment, are decoded before they are due', async (t) => {
  const { audio, canvas, decoded, drawn, timeline, at } = setup(t)
  timeline.add(0, pictureTag(segmentAt(30)))
  timeline.add(2, pictureTag(segmentAt(30)))
  const stop = paintServerFrames(audio, canvas)
  await at(1.9)
  // Wait for the decode queue (four at a time) to fill up to the look-ahead.
  for (let i = 0; i < 5; i++) await at(1.9)
  assert.ok(decoded.includes(0), 'the next segment\'s first frame is ready before 2.0 s')
  const decodedBefore = decoded.length
  audio.currentTime = 2.0
  audio.dispatchEvent(new Event('timeupdate'))
  // Painted in the same task: no decode stands between the playhead and the picture.
  assert.equal(drawn.at(-1), 0)
  assert.equal(decoded.length, decodedBefore)
  stop()
  timeline.stop()
})

test('the picture stays up while a late frame decodes, and a seek clears it', async (t) => {
  const { audio, canvas, drawn, pending, timeline, at } = setup(t, { manual: true })
  timeline.add(0, pictureTag(segmentAt(30)))
  timeline.add(2, pictureTag(segmentAt(30)))
  audio.currentTime = 1.0
  const stop = paintServerFrames(audio, canvas)
  await settle()
  assert.equal(canvas.hidden, true) // nothing decoded yet
  await pending.shift()()
  await settle()
  assert.equal(canvas.hidden, false)
  assert.equal(drawn.at(-1), 30)
  // Playback jumps past everything decoded: the last picture stays on screen until the new one is ready.
  while (pending.length) { await pending.shift()(); await settle() }
  await at(2.5)
  assert.equal(canvas.hidden, false)
  assert.equal(drawn.at(-1), 30)
  await pending.shift()()
  await settle()
  assert.equal(drawn.at(-1), 15)
  // A seek is a different picture altogether: nothing stale is shown while it loads.
  audio.dispatchEvent(new Event('seeking'))
  assert.equal(canvas.hidden, true)
  stop()
  timeline.stop()
})
