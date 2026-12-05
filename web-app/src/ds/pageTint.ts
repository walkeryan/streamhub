import { useEffect, useState } from 'react'
import { tintOf } from './tintColour'

/**
 * The page colour of a piece of artwork (tintColour.ts), kept off the first paint: the page shows a neutral
 * colour, the tint is worked out from a small copy of the image in a worker (else on the main thread when it
 * is idle), and the page fades to it. Cached in memory and in localStorage by the image's address, so a title
 * opened before is tinted from its first frame.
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

let saveTimer = 0
function remember(src: string, colour: string | null) {
  memory.set(src, colour)
  if (!colour) return
  const all = store()
  all[src] = colour
  // One write per burst of answers, when the page is idle.
  window.clearTimeout(saveTimer)
  saveTimer = window.setTimeout(() => {
    const keys = Object.keys(all)
    // Oldest first (insertion order): drop the oldest once past the cap.
    for (const key of keys.slice(0, Math.max(0, keys.length - KEEP))) delete all[key]
    try { localStorage.setItem(STORE, JSON.stringify(all)) } catch { /* full or blocked: memory still has it */ }
  }, 1500)
}

/** The cached tint of `src`, without reading the image. */
export function cachedTint(src: string | null | undefined): string | null | undefined {
  if (!src) return null
  if (memory.has(src)) return memory.get(src)
  return store()[src]
}

/** A small copy of a TMDB image (w300) for reading colours: a few KB instead of the full backdrop. */
export function smallArt(src: string): string {
  return src.replace(/(image\.tmdb\.org\/t\/p\/)(w\d+|original)\//, '$1w300/')
}

let worker: Worker | null | undefined
const waiting = new Map<string, (colour: string | null) => void>()
function tintWorker(): Worker | null {
  if (worker !== undefined) return worker
  try {
    if (typeof OffscreenCanvas === 'undefined' || typeof createImageBitmap === 'undefined') throw new Error('unsupported')
    worker = new Worker(new URL('./tint.worker.ts', import.meta.url), { type: 'module' })
    worker.onmessage = (e: MessageEvent<{ src: string; colour: string | null }>) => {
      waiting.get(e.data.src)?.(e.data.colour)
      waiting.delete(e.data.src)
    }
    worker.onerror = () => { for (const done of waiting.values()) done(null); waiting.clear(); worker = null }
  } catch { worker = null }
  return worker
}

function inWorker(src: string): Promise<string | null> {
  const w = tintWorker()
  if (!w || /^data:image\/svg|\.svg(\?|$)/.test(src)) return Promise.resolve(null)
  return new Promise((done) => { waiting.set(src, done); w.postMessage({ src, url: smallArt(src) }) })
}

const idle = (): Promise<void> => new Promise((done) => {
  const ric = (window as { requestIdleCallback?: (cb: () => void, o?: { timeout: number }) => number }).requestIdleCallback
  if (ric) ric(() => done(), { timeout: 800 }); else window.setTimeout(done, 120)
})

/** The main thread's way, for what the worker cannot read: after the page has painted, from a 48×27 draw. */
async function onMainThread(src: string): Promise<string | null> {
  await idle()
  const img = new Image()
  img.crossOrigin = 'anonymous'
  img.decoding = 'async'
  img.src = smallArt(src)
  await img.decode()
  const canvas = document.createElement('canvas')
  canvas.width = 48; canvas.height = 27
  const ctx = canvas.getContext('2d', { willReadFrequently: true })
  if (!ctx) return null
  ctx.drawImage(img, 0, 0, 48, 27)
  return tintOf(ctx.getImageData(0, 0, 48, 27).data)
}

const pending = new Map<string, Promise<string | null>>()

export function artTint(src: string): Promise<string | null> {
  const known = cachedTint(src)
  if (known !== undefined) return Promise.resolve(known)
  const running = pending.get(src)
  if (running) return running
  const job = (async () => {
    try {
      const colour = (await inWorker(src)) ?? (await onMainThread(src))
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
