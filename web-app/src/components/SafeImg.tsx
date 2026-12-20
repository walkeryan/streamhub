import { useRef, useState, type CSSProperties, type ReactNode } from 'react'
import { artSources, type ArtKind } from '../lib/art'

/** Up to two initials ("Demo Sport" -> "DS", "TF1" -> "TF"); never empty. */
export function initialsOf(name: string): string {
  const words = name.replace(/[^\p{L}\p{N}\s]/gu, ' ').trim().split(/\s+/).filter(Boolean)
  if (words.length === 0) return '?'
  if (words.length === 1) return (words[0] ?? '?').slice(0, 2).toUpperCase()
  return ((words[0]?.[0] ?? '') + (words[1]?.[0] ?? '')).toUpperCase()
}

/** Generated placeholder: initials on a surface-coloured block. Fills its positioned parent. */
export function Initials({ name, className, style }: { name: string; className?: string; style?: CSSProperties }) {
  return (
    <div className={className} data-testid="img-fallback" aria-hidden="true"
      style={{ position: 'absolute', inset: 0, display: 'grid', placeItems: 'center', background: 'var(--t-surface-alt)',
        color: 'var(--t-text)', fontWeight: 700, letterSpacing: '0.04em', ...style }}>
      {initialsOf(name)}
    </div>
  )
}

/** An image that loads within this long came from a cache: it is shown at once, never faded in. */
const CACHED_MS = 50

/**
 * <img> that never shows the browser's broken-image glyph: if `src` is empty or fails to load, `fallback` renders
 * instead. The error state is keyed to the URL, so a new src gets a fresh attempt. Fetched when it nears the screen
 * and decoded off the main thread unless told otherwise (`loading`, `decoding`, `priority`).
 */
export function SafeImg({ src, fallback, reveal, priority, art, loading = 'lazy', decoding = 'async', ...img }: { src: string | null | undefined; fallback: ReactNode
  /** TMDB artwork of this kind is offered at the widths TMDB has, for the browser to pick the one the tile needs (lib/art.ts). */
  art?: ArtKind
  /** Hidden until it has fully loaded, then faded in (`data-loaded`): a slow image never paints top to bottom.
   *  An image the browser already has is shown at once (`data-loaded="instant"`): fading in what was
   *  on screen at the last launch read as the whole screen reloading. */
  reveal?: boolean
  /** On the first screen (the hero, the first row): fetched at once and ahead of the rest, never lazily. */
  priority?: boolean } & Omit<React.ImgHTMLAttributes<HTMLImageElement>, 'src' | 'onError' | 'onLoad'>) {
  const [failed, setFailed] = useState<string | null>(null)
  const [loaded, setLoaded] = useState<{ src: string; instant: boolean } | null>(null)
  const started = useRef<{ src: string; at: number } | null>(null)
  if (!src || failed === src) return <>{fallback}</>
  const shown = loaded?.src === src ? (loaded.instant ? 'instant' : 'true') : 'false'
  const sources = art ? artSources(src, art) : undefined
  return <img {...img} loading={priority ? 'eager' : loading} decoding={decoding} {...(priority ? { fetchPriority: 'high' } as const : {})} {...(sources ?? {})} src={src} onError={() => setFailed(src)}
    {...(reveal ? {
      'data-loaded': shown,
      onLoad: () => {
        if (loaded?.src !== src) setLoaded({ src, instant: started.current?.src === src && performance.now() - started.current.at < CACHED_MS })
      },
      ref: (el: HTMLImageElement | null) => {
        if (!el) return
        // Already decoded or in the memory cache: complete before React could listen for load. Set in
        // the commit, before the first paint, so it never shows hidden for a frame.
        if (el.complete && el.naturalWidth > 0) { if (loaded?.src !== src) setLoaded({ src, instant: true }) }
        else if (started.current?.src !== src) started.current = { src, at: performance.now() }
      },
    } : {})} />
}
