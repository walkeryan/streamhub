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
import { Clock } from './Clock'
import { useArtTint } from './pageTint'
import { SafeImg } from '../components/SafeImg'
import { cn, hueOf } from '../lib/util'

/* ------------------------------------------------------------------ clock */

/** The app's one clock (./Clock.tsx): fixed top right, at the height of this top line. */
export { Clock }

/* --------------------------------------------------------------- top line */

/** A screen's first line: pill tabs (or a title) on the left; its tools, then the clock, on the right. */
export function ScreenTop({ children, tools, className, clock = true }: { children?: ReactNode; tools?: ReactNode; className?: string; clock?: boolean }) {
  return <div className={cn('px-top', className)}>
    <div className="px-top-start">{children}</div>
    {/* The clock is fixed in the same place on every screen; the tools keep clear of it. */}
    <div className="px-top-end" data-clock={clock || undefined}>{tools}{clock && <Clock />}</div>
  </div>
}

export interface PillTab { id: string; label: ReactNode; testId?: string; ariaLabel?: string; href?: string }

/**
 * Tabs as pills in one frosted capsule: the chosen one is outlined, the focused one is white. OK chooses.
 * `tabs` role by default; `role="group"` makes them toggle buttons (aria-pressed) where they are filters;
 * `role="nav"` makes them links between pages (each tab's `href`, aria-current on the chosen one), as on Home.
 */
export function PillTabs({ focusKey, label, tabs, value, onChange, role = 'tablist', className, testId, panels }: {
  focusKey: string; label: string; tabs: PillTab[]; value: string; onChange: (id: string) => void
  role?: 'tablist' | 'group' | 'nav'; className?: string; testId?: string
  /** Each tab names (aria-controls) a TabPanels panel `${focusKey}:${id}:panel`; the tab's id is its focus key. */
  panels?: boolean
}) {
  const asTabs = role === 'tablist', asNav = role === 'nav'
  return <FocusGroup focusKey={focusKey} as={asNav ? 'nav' : undefined} className={cn('px-pills', className)} role={asNav ? undefined : role} label={label}
    remember={asNav ? false : undefined} preferred={`${focusKey}:${value}`} data-testid={testId}>
    {tabs.map((t) => <Focusable key={t.id} focusKey={`${focusKey}:${t.id}`} id={panels ? `${focusKey}:${t.id}` : undefined} role={asTabs ? 'tab' : asNav ? 'link' : 'button'} className="px-pill fx-none"
      href={asNav ? t.href : undefined} aria-current={asNav && value === t.id ? 'page' : undefined}
      aria={asTabs ? { selected: value === t.id, ...(panels ? { controls: `${focusKey}:${t.id}:panel` } : {}) } : undefined} aria-pressed={asTabs || asNav ? undefined : value === t.id}
      data={{ chosen: value === t.id }} label={t.ariaLabel ?? (asNav && typeof t.label === 'string' ? t.label : undefined)} data-testid={t.testId} scroll={false} onEnter={() => { if (!asNav || value !== t.id) onChange(t.id) }}>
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
  // The app's one art tint (./pageTint.ts: read in a worker, cached across visits), as the title page uses.
  const color = useArtTint(steady ? null : art)
  const hue = hueOf(seed || 'StreamHub')
  const style = { '--px-tint': color ?? `hsl(${hue} 70% 42%)`, '--px-tint-2': `hsl(${(hue + 150) % 360} 70% 38%)` } as CSSProperties
  return <div className={cn('px-ambient', className)} style={style} aria-hidden="true">
    {art && <SafeImg key={art} className="px-ambient-art" src={art} alt="" loading="eager" decoding="async" reveal fallback={null} />}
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

/** The app's one skeleton set lives in ./Skeleton.tsx; the screens import these from the kit. */
export { CardRowsSkeleton, HeroSkeleton, ListSkeleton, PosterGridSkeleton } from './Skeleton'
