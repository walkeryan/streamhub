import { useLocation } from 'react-router'
import { FocusGroup, Focusable } from '../nav/Focusable'
import { useGo } from '../nav/back'

/** Home's sections. Popular is the catalog's most-watched titles (Discover), StreamHub's "trending". */
const TABS = [
  { to: '/', label: 'Home', match: (p: string) => p === '/' },
  { to: '/for-you', label: 'For You', match: (p: string) => p.startsWith('/for-you') },
  { to: '/discover/movies', label: 'Popular', match: (p: string) => p.startsWith('/discover') },
]

/** The pill row at the top of Home and its sibling screens: the current one ringed, the focused one filled white. */
export function HomeTabs() {
  const at = useLocation().pathname
  const go = useGo()
  const current = TABS.find((t) => t.match(at))
  return (
    <FocusGroup focusKey="home-tabs" as="nav" label="Home sections" className="home-tabs" remember={false} preferred={current && `home-tab:${current.to}`} data-testid="home-tabs">
      {TABS.map((t) => (
        <Focusable key={t.to} focusKey={`home-tab:${t.to}`} className="home-tab" role="link" href={t.to} label={t.label}
          aria-current={t === current ? 'page' : undefined} scroll={false} onEnter={() => { if (t !== current) go(t.to) }}>
          {t.label}
        </Focusable>
      ))}
    </FocusGroup>
  )
}
