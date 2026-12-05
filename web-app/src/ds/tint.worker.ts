/// <reference lib="webworker" />
import { tintOf } from './tintColour'

/**
 * Reads a picture's page colour off the main thread: fetch, decode at 48×27 (createImageBitmap scales while
 * decoding), read the pixels. Answers { src, colour } with colour null when the picture cannot be read here
 * (no CORS, an SVG, no OffscreenCanvas): the page then reads it on the main thread when idle.
 */
const W = 48, H = 27
self.onmessage = async (e: MessageEvent<{ src: string; url: string }>) => {
  const { src, url } = e.data
  try {
    const res = await fetch(url, { mode: 'cors', credentials: 'same-origin' })
    if (!res.ok) throw new Error(String(res.status))
    const bitmap = await createImageBitmap(await res.blob(), { resizeWidth: W, resizeHeight: H, resizeQuality: 'low' })
    const canvas = new OffscreenCanvas(W, H)
    const ctx = canvas.getContext('2d', { willReadFrequently: true })
    if (!ctx) throw new Error('no 2d')
    ctx.drawImage(bitmap, 0, 0, W, H)
    bitmap.close()
    self.postMessage({ src, colour: tintOf(ctx.getImageData(0, 0, W, H).data) })
  } catch {
    self.postMessage({ src, colour: null })
  }
}
