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

/** "Who's watching?" while the household loads: the title and a row of faces. */
export function PickerSkeleton({ count = 4 }: { count?: number }) {
  return (
    <div className="sk-picker" aria-busy="true" aria-label="Loading profiles">
      {Array.from({ length: count }, (_, i) => <span key={i} className="sk-face"><SkelBlock round className="sk-face-disc" /><SkelBlock className="sk-face-name" /></span>)}
    </div>
  )
}
