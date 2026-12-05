import { useLocation } from 'react-router'
import { useGo } from '../nav/back'
import { PillTabs } from './Plex'

/** Home's sections. Popular is the catalog's most-watched titles (Discover), StreamHub's "trending". */
const TABS = [
  { to: '/', label: 'Home', match: (p: string) => p === '/' },
  { to: '/for-you', label: 'For You', match: (p: string) => p.startsWith('/for-you') },
  { to: '/discover/movies', label: 'Popular', match: (p: string) => p.startsWith('/discover') },
]

/** The pill row at the top of Home and its sibling screens: the screen kit's pill tabs as links between pages. */
export function HomeTabs() {
  const at = useLocation().pathname
  const go = useGo()
  const current = TABS.find((t) => t.match(at))
  return <PillTabs focusKey="home-tabs" role="nav" label="Home sections" className="home-tabs" testId="home-tabs"
    tabs={TABS.map((t) => ({ id: t.to, href: t.to, label: t.label }))} value={current?.to ?? ''} onChange={go} />
}
