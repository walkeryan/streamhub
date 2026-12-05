import { useEffect, useState } from 'react'

/**
 * The page colour of a piece of artwork: the hue that carries the picture (the teal of an underwater still,
 * the blue of a winter night), deep enough that white text on it reads at TV distance (contrast of white on
 * the result is at least 6:1). Computed in the browser from a small copy of the image and cached, in memory
 * and in localStorage, by the image's address. A picture with no colour to speak of gets a deep slate.
 *
 * `artTint(src)` resolves to a CSS colour, or null when the image cannot be read (a cross-origin image the
 * server does not allow to be read back). `useArtTint(src)` is the same as a hook: the cached answer at once,
 * else null until it is known.
 */

const STORE = 'sh.artTint.v1'
const KEEP = 160
const memory = new Map<string, string | null>()
let stored: Record<string, string> | null = null

function store(): Record<string, string> {
  if (stored) return stored
  try { stored = JSON.parse(localStorage.getItem(STORE) ?? '{}') as Record<string, string> } catch { stored = {} }
  return stored ?? (stored = {})
}

function remember(src: string, colour: string | null) {
  memory.set(src, colour)
  if (!colour) return
  const all = store()
  all[src] = colour
  const keys = Object.keys(all)
  // Oldest first (insertion order): drop the oldest once past the cap.
  for (const key of keys.slice(0, Math.max(0, keys.length - KEEP))) delete all[key]
  try { localStorage.setItem(STORE, JSON.stringify(all)) } catch { /* full or blocked: memory still has it */ }
}

/** The cached tint of `src`, without reading the image. */
export function cachedTint(src: string | null | undefined): string | null | undefined {
  if (!src) return null
  if (memory.has(src)) return memory.get(src)
  return store()[src]
}

type RGB = [number, number, number]

function toHsl([r, g, b]: RGB): [number, number, number] {
  const R = r / 255, G = g / 255, B = b / 255
  const max = Math.max(R, G, B), min = Math.min(R, G, B), l = (max + min) / 2
  if (max === min) return [0, 0, l]
  const d = max - min
  const s = l > 0.5 ? d / (2 - max - min) : d / (max + min)
  const h = max === R ? (G - B) / d + (G < B ? 6 : 0) : max === G ? (B - R) / d + 2 : (R - G) / d + 4
  return [h * 60, s, l]
}

function fromHsl(h: number, s: number, l: number): RGB {
  const k = (n: number) => (n + h / 30) % 12
  const a = s * Math.min(l, 1 - l)
  const f = (n: number) => l - a * Math.max(-1, Math.min(k(n) - 3, Math.min(9 - k(n), 1)))
  return [Math.round(f(0) * 255), Math.round(f(8) * 255), Math.round(f(4) * 255)]
}

function luminance([r, g, b]: RGB): number {
  const f = (v: number) => { const c = v / 255; return c <= 0.03928 ? c / 12.92 : ((c + 0.055) / 1.055) ** 2.4 }
  return 0.2126 * f(r) + 0.7152 * f(g) + 0.0722 * f(b)
}

/** White on this luminance is (1.05 / (L + 0.05)): 0.125 gives 6:1. */
const TARGET_L = 0.125

/** The page colour for RGBA pixel data: exported for tests. */
export function tintOf(data: ArrayLike<number>): string {
  // Twelve hue buckets, each pixel weighted by how colourful and how bright it is.
  const weight = new Array<number>(12).fill(0)
  const sum = Array.from({ length: 12 }, () => [0, 0, 0])
  let grey = [0, 0, 0], greyN = 0
  for (let i = 0; i + 3 < data.length; i += 4) {
    const px: RGB = [data[i]!, data[i + 1]!, data[i + 2]!]
    const [h, s, l] = toHsl(px)
    greyN++; grey = [grey[0]! + px[0], grey[1]! + px[1], grey[2]! + px[2]]
    if (l < 0.08 || l > 0.94 || s < 0.18) continue
    const w = s * s * (1 - Math.abs(l - 0.5))
    const b = Math.floor(h / 30) % 12
    weight[b]! += w
    sum[b]![0]! += px[0] * w; sum[b]![1]! += px[1] * w; sum[b]![2]! += px[2] * w
  }
  let best = -1, bestW = 0
  for (let b = 0; b < 12; b++) {
    // A bucket is helped by its neighbours, so a hue split across a boundary still wins.
    const w = weight[b]! + 0.5 * (weight[(b + 11) % 12]! + weight[(b + 1) % 12]!)
    if (w > bestW) { bestW = w; best = b }
  }
  const total = weight.reduce((a, b) => a + b, 0)
  let h: number, s: number
  if (best < 0 || total < greyN * 0.01) {
    // Hardly any colour: a slate leaning to the picture's own cast.
    const avg: RGB = greyN ? [grey[0]! / greyN, grey[1]! / greyN, grey[2]! / greyN] : [30, 36, 48]
    ;[h] = toHsl(avg)
    s = 0.18
  } else {
    const w = weight[best]!
    ;[h, s] = toHsl([sum[best]![0]! / w, sum[best]![1]! / w, sum[best]![2]! / w])
    s = Math.min(0.78, Math.max(0.42, s))
  }
  // Find the lightness that lands on the target luminance (luminance rises with lightness).
  let lo = 0, hi = 0.6
  for (let n = 0; n < 18; n++) {
    const mid = (lo + hi) / 2
    if (luminance(fromHsl(h, s, mid)) > TARGET_L) hi = mid; else lo = mid
  }
  const [r, g, b] = fromHsl(h, s, lo)
  return `rgb(${r} ${g} ${b})`
}

const pending = new Map<string, Promise<string | null>>()

export function artTint(src: string): Promise<string | null> {
  const known = cachedTint(src)
  if (known !== undefined) return Promise.resolve(known)
  const running = pending.get(src)
  if (running) return running
  const job = (async () => {
    try {
      const img = new Image()
      img.crossOrigin = 'anonymous'
      img.src = src
      await img.decode()
      const canvas = document.createElement('canvas')
      canvas.width = 48; canvas.height = 27
      const ctx = canvas.getContext('2d', { willReadFrequently: true })
      if (!ctx) return null
      ctx.drawImage(img, 0, 0, 48, 27)
      const colour = tintOf(ctx.getImageData(0, 0, 48, 27).data)
      remember(src, colour)
      return colour
    } catch {
      memory.set(src, null)
      return null
    } finally { pending.delete(src) }
  })()
  pending.set(src, job)
  return job
}

export function useArtTint(src: string | null | undefined): string | null {
  const [tint, setTint] = useState<{ src: string | null | undefined; colour: string | null }>(() => ({ src, colour: cachedTint(src) ?? null }))
  useEffect(() => {
    if (!src) return
    let live = true
    void artTint(src).then((colour) => { if (live) setTint({ src, colour }) })
    return () => { live = false }
  }, [src])
  // A new picture: its cached answer straight away rather than the last picture's colour.
  return tint.src === src ? tint.colour : cachedTint(src) ?? null
}
