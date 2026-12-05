import { Skeleton } from '../ds'

/** The guide while its channels load: the time header, the channel column and rows of programme bars. */
export function GuideSkeleton() {
  return <div className="epg epg-skel-grid" aria-hidden="true" data-testid="guide-loading">
    <div className="epg-skel-head">{Array.from({ length: 5 }, (_, i) => <Skeleton key={i} className="epg-skel-tick" />)}</div>
    {Array.from({ length: 7 }, (_, r) => <div key={r} className="epg-skel-row">
      <Skeleton className="epg-skel-chan" />
      {[38, 24, 30, 20].map((w, i) => <Skeleton key={i} className="epg-skel-cell" style={{ flexGrow: (w + r * 7 * (i + 1)) % 40 + 10 }} />)}
    </div>)}
  </div>
}
