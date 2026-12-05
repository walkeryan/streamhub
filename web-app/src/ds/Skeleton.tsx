import '../styles/skeleton.css'
import type { CSSProperties } from 'react'
import { cn } from '../lib/util'

/**
 * Grey blocks in the shape of what is loading, laid out where it will appear, in place of a spinner.
 * They pulse gently (not at all with reduced motion).
 */
export function SkelBlock({ className, style, round }: { className?: string; style?: CSSProperties; round?: boolean }) {
  return <span className={cn('sk', round && 'sk-round', className)} style={style} aria-hidden="true" />
}

/** A row of posters under a short title bar. */
export function SkelPosterRow({ count = 8, title = true }: { count?: number; title?: boolean }) {
  return (
    <div className="sk-row" aria-hidden="true">
      {title && <SkelBlock className="sk-row-title" />}
      <div className="sk-row-tiles">{Array.from({ length: count }, (_, i) => <SkelBlock key={i} className="sk-poster" />)}</div>
    </div>
  )
}

/** Home while it loads: the tabs, the hero's title, facts and synopsis, then two rows of posters. */
export function HomeSkeleton() {
  return (
    <div className="sk-home" data-testid="home-loading" aria-busy="true" aria-label="Loading">
      <div className="sk-tabs"><SkelBlock className="sk-pill" /><SkelBlock className="sk-pill" /><SkelBlock className="sk-pill" /></div>
      <div className="sk-hero">
        <SkelBlock className="sk-hero-title" />
        <SkelBlock className="sk-line" style={{ width: '16rem' }} />
        <SkelBlock className="sk-line" style={{ width: '26rem' }} />
        <SkelBlock className="sk-line" style={{ width: '20rem' }} />
      </div>
      <SkelPosterRow />
      <SkelPosterRow />
    </div>
  )
}

/** The slim rail and Home, before the app knows who is signed in. */
export function ShellSkeleton() {
  return (
    <div className="sk-shell" aria-busy="true" aria-label="Loading">
      <div className="sk-rail"><SkelBlock round /><SkelBlock round /><SkelBlock round /><SkelBlock round /></div>
      <HomeSkeleton />
    </div>
  )
}

/* The screen kit's shapes (Live TV, library, My List, search, settings, sports: ds/Plex.tsx re-exports them). */
/** Posters (with their caption lines) where a grid will be. */
export function PosterGridSkeleton({ count = 12, testId }: { count?: number; testId?: string }) {
  return <div className="px-grid px-skel-grid" aria-hidden="true" data-testid={testId}>
    {Array.from({ length: count }, (_, i) => <div key={i} className="px-skel-poster"><SkelBlock className="px-skel-art" /><SkelBlock className="px-skel-line" /><SkelBlock className="px-skel-line px-skel-short" /></div>)}
  </div>
}
/** Rows of wide cards. */
export function CardRowsSkeleton({ rows = 2, count = 4, testId }: { rows?: number; count?: number; testId?: string }) {
  return <div className="px-skel-rows" aria-hidden="true" data-testid={testId}>
    {Array.from({ length: rows }, (_, r) => <div key={r} className="px-skel-cardrow"><SkelBlock className="px-skel-heading" />
      <div className="px-skel-cards">{Array.from({ length: count }, (_, i) => <SkelBlock key={i} className="px-skel-card" />)}</div></div>)}
  </div>
}
/** A list of rows (settings, channels, search results). */
export function ListSkeleton({ count = 6, className }: { count?: number; className?: string }) {
  return <div className={cn('px-skel-list', className)} aria-hidden="true">{Array.from({ length: count }, (_, i) => <SkelBlock key={i} className="px-skel-listrow" />)}</div>
}
/** The hero's lines while what it describes loads. */
export function HeroSkeleton() {
  return <div className="px-hero px-skel-hero" aria-hidden="true"><div className="px-hero-copy">
    <SkelBlock className="px-skel-title" /><SkelBlock className="px-skel-line" /><SkelBlock className="px-skel-line" /><SkelBlock className="px-skel-line px-skel-short" />
  </div></div>
}

/** "Who's watching?" while the household loads: the title and a row of faces. */
export function PickerSkeleton({ count = 4 }: { count?: number }) {
  return (
    <div className="sk-picker" aria-busy="true" aria-label="Loading profiles">
      {Array.from({ length: count }, (_, i) => <span key={i} className="sk-face"><SkelBlock round className="sk-face-disc" /><SkelBlock className="sk-face-name" /></span>)}
    </div>
  )
}
