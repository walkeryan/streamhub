/*
 * The "ten-foot" screen kit: the pieces the Live TV, browse, My List, search, settings and sports screens
 * share for their TV look (docs/specs/2026-11-18-app-restyle.md). A screen opens with ScreenTop (pill tabs
 * on the left, its tools and the clock on the right), may describe what is in focus in a Hero over an
 * AmbientBackdrop tinted from that art, and shows Skeletons, never a spinner, while it loads.
 * Styles: ./plex.css. Nothing here changes the shared components in ./index.ts.
 */
import './plex.css'
import { Fragment, useEffect, useState, type CSSProperties, type ReactNode } from 'react'
import { FocusGroup, Focusable } from '../nav/Focusable'
import { Skeleton } from '../components/ui'
import { SafeImg } from '../components/SafeImg'
import { cn, fmtTime, hueOf, useNow } from '../lib/util'

/* ------------------------------------------------------------------ clock */

/** The time, top right of every screen, as a TV shows it. */
export function Clock({ className }: { className?: string }) {
  const now = useNow(10_000)
  return <time className={cn('px-clock', className)} dateTime={new Date(now).toISOString()} aria-label={`The time is ${fmtTime(now)}`} data-testid="screen-clock">{fmtTime(now)}</time>
}

/* --------------------------------------------------------------- top line */

/** A screen's first line: pill tabs (or a title) on the left; its tools, then the clock, on the right. */
export function ScreenTop({ children, tools, className, clock = true }: { children?: ReactNode; tools?: ReactNode; className?: string; clock?: boolean }) {
  return <div className={cn('px-top', className)}>
    <div className="px-top-start">{children}</div>
    <div className="px-top-end">{tools}{clock && <Clock />}</div>
  </div>
}

export interface PillTab { id: string; label: ReactNode; testId?: string; ariaLabel?: string }

/**
 * Tabs as pills in one frosted capsule: the chosen one is outlined, the focused one is white. OK chooses.
 * `tabs` role by default; `role="group"` makes them toggle buttons (aria-pressed) where they are filters.
 */
export function PillTabs({ focusKey, label, tabs, value, onChange, role = 'tablist', className, testId, panels }: {
  focusKey: string; label: string; tabs: PillTab[]; value: string; onChange: (id: string) => void
  role?: 'tablist' | 'group'; className?: string; testId?: string
  /** Each tab names (aria-controls) a TabPanels panel `${focusKey}:${id}:panel`; the tab's id is its focus key. */
  panels?: boolean
}) {
  const asTabs = role === 'tablist'
  return <FocusGroup focusKey={focusKey} className={cn('px-pills', className)} role={role} label={label} preferred={`${focusKey}:${value}`} data-testid={testId}>
    {tabs.map((t) => <Focusable key={t.id} focusKey={`${focusKey}:${t.id}`} id={panels ? `${focusKey}:${t.id}` : undefined} role={asTabs ? 'tab' : 'button'} className="px-pill fx-none"
      aria={asTabs ? { selected: value === t.id, ...(panels ? { controls: `${focusKey}:${t.id}:panel` } : {}) } : undefined} aria-pressed={asTabs ? undefined : value === t.id}
      data={{ chosen: value === t.id }} label={t.ariaLabel} data-testid={t.testId} scroll={false} onEnter={() => onChange(t.id)}>
      {t.label}
    </Focusable>)}
  </FocusGroup>
}

/* ---------------------------------------------------------------- timing */

/**
 * `value`, once it has held still for `ms`: what a hero describes while focus races along a row. The first
 * value, and a change back to null, are immediate; only the moves in between wait.
 */
export function useSettled<T>(value: T, ms = 120): T {
  const [settled, setSettled] = useState(value)
  useEffect(() => {
    if (value === settled) return
    if (settled === null || settled === undefined || value === null || value === undefined) { setSettled(value); return }
    const t = window.setTimeout(() => setSettled(value), ms)
    return () => window.clearTimeout(t)
  }, [value, settled, ms])
  return settled
}

/** A TMDB picture at another of its sizes (w342 posters, w780 card backdrops); any other address as it is. */
export function tmdbSized(src: string | null | undefined, size: 'w185' | 'w342' | 'w500' | 'w780' | 'w1280'): string | null | undefined {
  return src?.replace(/(image\.tmdb\.org\/t\/p\/)(w\d+|original)\//, `$1${size}/`)
}

/* ----------------------------------------------------------------- colour */

const tints = new Map<string, string | null>()
/**
 * The colour of a picture, for the screen's tint: its average, brightened, read from a tiny canvas. A
 * picture from another site without CORS cannot be read: then null, and the caller falls back to a hue
 * made from the title. Answers are kept for the visit.
 */
export function useArtColor(src: string | null | undefined): string | null {
  const [color, setColor] = useState<string | null>(() => (src ? tints.get(src) ?? null : null))
  useEffect(() => {
    if (!src) { setColor(null); return }
    if (tints.has(src)) { setColor(tints.get(src)!); return }
    let live = true
    const img = new Image()
    img.crossOrigin = 'anonymous'
    img.decoding = 'async'
    img.onload = () => {
      let out: string | null = null
      try {
        const c = document.createElement('canvas')
        c.width = 12; c.height = 12
        const g = c.getContext('2d', { willReadFrequently: true })
        if (g) {
          g.drawImage(img, 0, 0, 12, 12)
          const d = g.getImageData(0, 0, 12, 12).data
          let r = 0, gr = 0, b = 0, n = 0
          for (let i = 0; i < d.length; i += 4) { if (d[i + 3]! < 128) continue; r += d[i]!; gr += d[i + 1]!; b += d[i + 2]!; n++ }
          if (n) {
            // Lift dark art so the tint still reads as a colour behind white text.
            const lift = (v: number) => Math.round(Math.min(255, (v / n) * 1.35 + 18))
            out = `rgb(${lift(r)} ${lift(gr)} ${lift(b)})`
          }
        }
      } catch { out = null }
      tints.set(src, out)
      if (live) setColor(out)
    }
    img.onerror = () => { tints.set(src, null); if (live) setColor(null) }
    img.src = src
    return () => { live = false }
  }, [src])
  return color
}

/**
 * Behind the whole screen: the focused art on the right, fading into the page, over a wash of its colour.
 * Changes of art crossfade. Decoration only (aria-hidden); it never takes a pointer.
 */
export function AmbientBackdrop({ art, seed, className, steady }: {
  art?: string | null; seed: string; className?: string
  /** Keep the wash's colour (from `seed`) while the art changes: on screens where focus moves fast (the guide,
   * What's On) a new colour would repaint the whole screen on every move; the art alone crossfades. */
  steady?: boolean
}) {
  const color = useArtColor(steady ? null : art)
  const hue = hueOf(seed || 'StreamHub')
  const style = { '--px-tint': color ?? `hsl(${hue} 70% 42%)`, '--px-tint-2': `hsl(${(hue + 150) % 360} 70% 38%)` } as CSSProperties
  return <div className={cn('px-ambient', className)} style={style} aria-hidden="true">
    {art && <SafeImg key={art} className="px-ambient-art" src={art} alt="" decoding="async" reveal fallback={null} />}
  </div>
}

/* ------------------------------------------------------------------- hero */

/** Words for what is in focus: the big title, a second line (an episode), the facts, two lines of synopsis. */
export function Hero({ title, subtitle, facts, rating, synopsis, art, children, className, testId, live }: {
  title: ReactNode; subtitle?: ReactNode; facts?: Array<ReactNode | false | null | undefined>; rating?: string | null
  synopsis?: ReactNode; art?: ReactNode; children?: ReactNode; className?: string; testId?: string; live?: boolean
}) {
  const shown = (facts ?? []).filter((f) => f !== false && f !== null && f !== undefined && f !== '')
  return <section className={cn('px-hero', className)} data-testid={testId} aria-live="polite">
    <div className="px-hero-copy">
      <h2 className="px-hero-title">{title}</h2>
      {subtitle && <p className="px-hero-sub">{subtitle}</p>}
      {(shown.length > 0 || rating || live) && <p className="px-hero-facts">
        {live && <span className="px-livebadge">LIVE</span>}
        {shown.map((f, i) => <Fragment key={i}>{i > 0 && <span className="px-sep"> · </span>}<span>{f}</span></Fragment>)}
        {rating && <span className="px-rating">{rating}</span>}
      </p>}
      {synopsis && <p className="px-hero-synopsis">{synopsis}</p>}
      {children}
    </div>
    {art && <div className="px-hero-art">{art}</div>}
  </section>
}

/* ------------------------------------------------------------ live cards */

/**
 * A programme on now as a wide card: its picture (or the channel's logo on a tint), LIVE in the corner,
 * how far it has got along the foot, and "On Now · 33m left" under it.
 */
export function LiveCard({ focusKey, art, logo, name, title, caption, live = true, badge, progressPct, onEnter, onFocus, label, testId, className, data }: {
  focusKey: string; art?: string | null; logo?: string | null; name: string; title?: ReactNode; caption?: ReactNode
  live?: boolean; badge?: ReactNode; progressPct?: number | null; onEnter: () => void; onFocus?: () => void
  label: string; testId?: string; className?: string; data?: Record<string, string | boolean | undefined>
}) {
  const h = hueOf(name)
  return <div className={cn('px-livecard', className)}>
    <Focusable focusKey={focusKey} className="px-livecard-art fx-none" label={label} data-testid={testId} data={data} onEnter={onEnter} onFocus={() => onFocus?.()}>
      <span className="px-livecard-fill" style={{ background: `linear-gradient(135deg, hsl(${h} 55% 34%), hsl(${(h + 40) % 360} 60% 18%))` }} />
      {art ? <SafeImg className="px-livecard-img" src={art} alt="" loading="lazy" decoding="async" fallback={<span className="px-livecard-name">{name}</span>} />
        : logo ? <SafeImg className="px-livecard-logo" src={logo} alt="" loading="lazy" decoding="async" fallback={<span className="px-livecard-name">{name}</span>} />
        : <span className="px-livecard-name">{name}</span>}
      {title && <span className="px-livecard-title">{title}</span>}
      {(live || badge) && <span className="px-livecard-badges">{badge}{live && <span className="px-livebadge">LIVE</span>}</span>}
      {typeof progressPct === 'number' && <span className="px-livecard-bar" aria-hidden="true"><i style={{ width: `${Math.max(0, Math.min(100, progressPct))}%` }} /></span>}
    </Focusable>
    {caption && <p className="px-livecard-cap">{caption}</p>}
  </div>
}

/** "33m left", "1h 41m left": what is left of a programme. */
export function leftOf(stop: string | number, now: number): string {
  const mins = Math.max(0, Math.round((new Date(stop).getTime() - now) / 60_000))
  return mins >= 60 ? `${Math.floor(mins / 60)}h ${mins % 60}m left` : `${mins}m left`
}

/* -------------------------------------------------------------- skeletons */

/** Posters (with their caption lines) where a grid will be. */
export function PosterGridSkeleton({ count = 12, testId }: { count?: number; testId?: string }) {
  return <div className="px-grid px-skel-grid" aria-hidden="true" data-testid={testId}>
    {Array.from({ length: count }, (_, i) => <div key={i} className="px-skel-poster"><Skeleton className="px-skel-art" /><Skeleton className="px-skel-line" /><Skeleton className="px-skel-line px-skel-short" /></div>)}
  </div>
}
/** Rows of wide cards. */
export function CardRowsSkeleton({ rows = 2, count = 4, testId }: { rows?: number; count?: number; testId?: string }) {
  return <div className="px-skel-rows" aria-hidden="true" data-testid={testId}>
    {Array.from({ length: rows }, (_, r) => <div key={r} className="px-skel-cardrow"><Skeleton className="px-skel-heading" />
      <div className="px-skel-cards">{Array.from({ length: count }, (_, i) => <Skeleton key={i} className="px-skel-card" />)}</div></div>)}
  </div>
}
/** A list of rows (settings, channels, search results). */
export function ListSkeleton({ count = 6, className }: { count?: number; className?: string }) {
  return <div className={cn('px-skel-list', className)} aria-hidden="true">{Array.from({ length: count }, (_, i) => <Skeleton key={i} className="px-skel-listrow" />)}</div>
}
/** The hero's lines while what it describes loads. */
export function HeroSkeleton() {
  return <div className="px-hero px-skel-hero" aria-hidden="true"><div className="px-hero-copy">
    <Skeleton className="px-skel-title" /><Skeleton className="px-skel-line" /><Skeleton className="px-skel-line" /><Skeleton className="px-skel-line px-skel-short" />
  </div></div>
}
