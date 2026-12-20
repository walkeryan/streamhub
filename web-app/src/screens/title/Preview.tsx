import { useEffect, useState, type CSSProperties, type ReactNode } from 'react'
import type { Tile } from '../../api/types'
import { Crossfade } from '../../components/ui'
import { SafeImg } from '../../components/SafeImg'
import { TitleClock } from './TitleClock'

/**
 * The frame of a title page (the page colour, the artwork on the right, the clock) and its first screen
 * while the detail loads. The frame is the same element before and after the detail arrives, so the
 * artwork and the colour carry straight on rather than loading again; what the opening tile knew (seed.ts)
 * fills the first screen meanwhile: the logo or the name, the year, the art.
 */
export function TitleFrame({ kind, tint, art, loaded, children }: { kind?: string; tint: string | null; art: string | null; loaded: boolean; children: ReactNode }) {
  return (
    <div data-testid={loaded ? 'title-detail' : 'title-loading'} aria-busy={loaded ? undefined : true} className="tp" data-kind={kind}
      data-tinted={tint ? 'true' : 'false'} style={tint ? { '--tp-tint': tint } as CSSProperties : undefined}>
      <div className="tp-tint" aria-hidden="true" />
      <div className="tp-bg" aria-hidden="true">
        <div className="tp-art"><Crossfade src={art} priority /></div>
        <div className="tp-veil" />
      </div>
      <TitleClock />
      {children}
    </div>
  )
}

/** The first screen before the detail: the seed's logo, name and year where known, quiet blocks elsewhere. */
export function TitlePreviewBody({ seed }: { seed?: Tile }) {
  return (
    <div className="tp-page">
      <div className="tp-hero">
        <h1 className="tp-logo">
          <span className="tp-show">
            {seed?.logo ? <><SafeImg className="tp-logo-img" src={seed.logo} alt="" priority fallback={<span className="tp-logo-text" aria-hidden="true">{seed.title}</span>} /><span className="sr-only">{seed.title}</span></>
              : seed ? <span className="tp-logo-text">{seed.title}</span> : <span className="tp-sk tp-sk-logo" />}
          </span>
        </h1>
        <p className="tp-meta">{seed?.year ? <span>{seed.year}</span> : <span className="tp-sk" style={{ width: '9rem' }} />}</p>
        <div className="tp-sk-lines" aria-hidden="true">
          <span className="tp-sk" style={{ width: '9rem' }} />
          <span className="tp-sk" style={{ width: '33rem', marginTop: '1.4rem' }} />
          <span className="tp-sk" style={{ width: '31rem' }} />
          <span className="tp-sk" style={{ width: '24rem' }} />
        </div>
        <div className="tp-actrow" aria-hidden="true">
          <div className="tp-actions">
            {[0, 1, 2, 3].map((i) => <span key={i} className="tp-sk tp-sk-circle" />)}
          </div>
        </div>
      </div>
    </div>
  )
}

/** Renders `children` only once the page around it has painted (its own state: the page does not re-render). */
export function AfterFirstPaint({ children }: { children: () => ReactNode }) {
  return useAfterFirstPaint() ? <>{children()}</> : null
}

/**
 * False until two frames after `ready`: what is below the first screen mounts after the first screen has
 * painted, so a TV draws the hero in one short task and the rows in the next.
 */
export function useAfterFirstPaint(ready = true): boolean {
  const [done, setDone] = useState(false)
  useEffect(() => {
    if (!ready || done) return
    let timer = 0
    const frame = requestAnimationFrame(() => { timer = window.setTimeout(() => setDone(true), 0) })
    return () => { cancelAnimationFrame(frame); window.clearTimeout(timer) }
  }, [ready, done])
  return done
}
