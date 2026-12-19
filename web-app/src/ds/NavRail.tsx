import '../styles/navrail.css'
import { useEffect, useState } from 'react'
import { useLocation } from 'react-router'
import { CastPanel } from '../cast/CastPanel'
import { FocusGroup, Focusable } from '../nav/Focusable'
import { Avatar } from '../components/Avatar'
import { Icon } from './icons'
import { useGo, useBackHandler } from '../nav/back'
import { getCurrentFocusKey, setFocus } from '../nav/spatial'
import { can, type Capability } from '../lib/can'
import { useAccess, useMe } from '../api/me'
import { useSwitchable } from '../api/people'
import { useRecordings } from '../api/hooks'
import { useSlashToSearch } from '../lib/searchQuery'
import { useSession } from '../store/session'
import { useWho } from '../store/who'
import { JoinRoomDialog } from '../room/JoinRoomDialog'

export interface Dest { to: string; label: string; icon: string; at?: string[]; needs?: Capability; testId: string }

export const MY_LIST: Dest = { to: '/favorites', label: 'My List', icon: 'bookmark', testId: 'nav-my-list' }
export const SEARCH: Dest = { to: '/search', label: 'Search', icon: 'search', testId: 'nav-search' }
export const HOME: Dest = { to: '/', label: 'Home', icon: 'home', at: ['/for-you'], testId: 'nav-home' }
/** Libraries: what the household's own sources hold. */
export const LIBRARIES: Dest[] = [
  { to: '/browse/movies', label: 'Movies', icon: 'film', at: ['/browse/vod', '/discover/movies'], testId: 'nav-movies' },
  { to: '/browse/shows', label: 'TV Shows', icon: 'shows', at: ['/browse/series', '/discover/shows'], testId: 'nav-shows' },
  { to: '/recordings', label: 'Recordings', icon: 'record', needs: 'recordings', testId: 'nav-recordings' },
]
/** On StreamHub: live channels and everything the hub adds on top of the libraries. */
export const ON_HUB: Dest[] = [
  { to: '/live', label: 'Live TV', icon: 'tv', at: ['/guide'], testId: 'nav-live-tv' },
  { to: '/sports', label: 'Sports', icon: 'trophy', needs: 'sports', testId: 'nav-sports' },
  { to: '/for-you', label: 'For You', icon: 'star', testId: 'nav-for-you' },
  { to: '/requests', label: 'Requests', icon: 'list', needs: 'requests', testId: 'nav-requests' },
]
/** The profile row's submenu: who is watching and the household's own settings. */
export const PROFILE_MENU: Dest[] = [
  { to: '/settings?tab=profiles', label: 'Profile', icon: 'user', testId: 'nav-profile-settings' },
  { to: '/sources', label: 'Sources', icon: 'source', needs: 'sources', testId: 'nav-sources' },
  { to: '/users', label: 'Users', icon: 'users', needs: 'users', testId: 'nav-users' },
  { to: '/dashboard', label: 'Dashboard', icon: 'eye', needs: 'settings.admin', testId: 'nav-dashboard' },
  { to: '/settings', label: 'Settings', icon: 'settings', testId: 'nav-settings' },
]

/**
 * The TV and desktop navigation: a slim column of icons (profile, search, home, menu) at the left edge.
 * Focus moving onto it opens the full menu as a dark panel over the dimmed page; focus leaving closes it.
 * The profile row opens a submenu beside the panel. The <nav> itself keeps the slim width, so spatial
 * navigation measures it there: Right from the open panel still lands on the page.
 */
export function NavRail() {
  const loc = useLocation()
  const go = useGo()
  const profile = useSession((s) => s.profile)
  const access = useAccess()
  const [open, setOpen] = useState(false)
  const [sub, setSub] = useState(false)
  const [joinRoom, setJoinRoom] = useState(false)
  const me = useMe().data
  const switchable = useSwitchable(!!me?.shared_device).data
  const showWho = useWho((s) => s.show)
  const manages = can(access, 'settings.admin')
  const recordings = useRecordings(can(access, 'recordings') || manages, false)
  const recordingsOffered = !!recordings.data && (recordings.data.enabled ? can(access, 'recordings') : manages)
  const offered = (d: Dest) => (d.to === '/recordings' ? recordingsOffered : !d.needs || can(access, d.needs))
  const here = (d: Dest) => {
    const path = d.to.split('?')[0]!
    return path === '/' ? [path, ...(d.at ?? [])].some((p) => p === '/' ? loc.pathname === '/' : loc.pathname.startsWith(p)) : [path, ...(d.at ?? [])].some((p) => loc.pathname.startsWith(p))
  }
  const libraries = LIBRARIES.filter(offered)
  const onHub = ON_HUB.filter(offered)
  const profileMenu = PROFILE_MENU.filter(offered)
  const main = [MY_LIST, SEARCH, HOME, ...libraries, ...onHub]
  // The slim column: profile, search, home, menu, and the section the viewer is in, so they can see where they are.
  const current = main.find(here) ?? profileMenu.find(here)
  const slim = (d: Dest) => d === SEARCH || d === HOME || d === current
  // Focus enters on the entry for where the viewer is; a screen outside every section (a title page) keeps the last.
  const [entry, setEntry] = useState(current && main.includes(current) ? current.to : HOME.to)
  if (current && main.includes(current) && current.to !== entry) setEntry(current.to)

  const close = () => { setSub(false); void setFocus('MAIN') }
  useBackHandler(() => { if (sub) { setSub(false); void setFocus('rail:profile') } else close() }, open && !joinRoom)
  // The menu icon exists only in the slim column: once the panel opens, focus moves to where the viewer is.
  useEffect(() => { if (open && getCurrentFocusKey() === 'rail:more') void setFocus(`rail:${entry}`) }, [open, entry])
  useEffect(() => { if (!open) setSub(false) }, [open])
  useSlashToSearch(() => { if (loc.pathname !== SEARCH.to) go(SEARCH.to) })

  // The screen reached puts focus in itself (useRestoreFocus); one that does not (the screen already shown) gets it here.
  const visit = (to: string) => {
    setSub(false)
    go(to)
    window.setTimeout(() => { if (getCurrentFocusKey()?.startsWith('rail:')) void setFocus('MAIN') }, 700)
  }
  const openSub = () => { setSub(true); requestAnimationFrame(() => void setFocus(switchable ? 'rail:sub:switch' : `rail:sub:${profileMenu[0]?.to}`)) }
  const item = (d: Dest) => (
    <Focusable key={d.to} focusKey={`rail:${d.to}`} className="nr-item" role="link" label={d.label} href={d.to}
      pointerOnly={!open && !slim(d)} data={{ slim: slim(d) }}
      aria-current={here(d) ? 'page' : undefined} data-testid={d.testId} onEnter={() => visit(d.to)}>
      <Icon name={d.icon} /><span className="nr-lbl">{d.label}</span>
    </Focusable>
  )
  const face = (size: string) => <Avatar name={profile?.name} avatar={me?.user.avatar ?? profile?.avatar} picture={me?.user.picture} size={size} />

  return <>
    <div className="nr-dim" data-open={open} aria-hidden="true" onClick={close} />
    <FocusGroup focusKey="RAIL" as="nav" label="Main navigation" className="nr" remember={false} preferred={`rail:${entry}`}
      onFocusChange={setOpen} data-testid="rail" data={{ open }}>
      <div className="nr-panel">
        <Focusable focusKey="rail:profile" className="nr-item nr-profile" label={`Profile ${profile?.name ?? ''}`} data-testid="nav-profile"
          data={{ slim: true }} aria={{ haspopup: 'menu', expanded: sub }} onEnter={openSub}
          onArrow={(d) => { if (d === 'right' && open) { openSub(); return false } return true }}>
          {face('2.1rem')}<span className="nr-lbl">{profile?.name ?? 'Profile'}</span><Icon name="chevR" className="nr-chev" />
        </Focusable>
        {item(MY_LIST)}{item(SEARCH)}{item(HOME)}
        {libraries.length > 0 && <div className="nr-head" aria-hidden="true"><span>Libraries</span></div>}
        {libraries.map(item)}
        <div className="nr-head" aria-hidden="true"><span>On StreamHub</span></div>
        {onHub.map(item)}
        <Focusable focusKey="rail:more" className="nr-item nr-more" label="Menu" title="Menu" data-testid="nav-more" pointerOnly={open} data={{ slim: true }}
          onEnter={() => void setFocus(`rail:${entry}`)}>
          <Icon name="menu" />
        </Focusable>
      </div>
      {open && sub && (
        <FocusGroup focusKey="rail:sub" boundary className="nr-sub" role="menu" label="Profile" data-testid="profile-menu"
          onArrow={(d) => { if (d === 'left') { setSub(false); void setFocus('rail:profile'); return false } return true }}>
          {switchable && <Focusable focusKey="rail:sub:switch" className="nr-item" role="menuitem" label="Switch Profile" data-testid="nav-switch-profile"
            onEnter={() => { setSub(false); void setFocus('MAIN'); showWho() }}><Icon name="users" /><span className="nr-lbl">Switch Profile</span></Focusable>}
          {profileMenu.map((d) => (
            <Focusable key={d.to} focusKey={`rail:sub:${d.to}`} className="nr-item" role="menuitem" label={d.label} href={d.to}
              aria-current={here(d) ? 'page' : undefined} data-testid={d.testId} onEnter={() => visit(d.to)}>
              <Icon name={d.icon} /><span className="nr-lbl">{d.label}</span>
            </Focusable>
          ))}
          {can(access, 'rooms.join') && <Focusable focusKey="rail:sub:join-room" className="nr-item" role="menuitem" label="Join a room" data-testid="nav-join-room"
            onEnter={() => { setSub(false); void setFocus('MAIN'); setJoinRoom(true) }}><Icon name="people" /><span className="nr-lbl">Join a room</span></Focusable>}
        </FocusGroup>
      )}
    </FocusGroup>
    {/* Outside RAIL: a dialog's focus must not count as focus in the rail, which would open the menu behind it. */}
    <CastPanel />
    <JoinRoomDialog open={joinRoom} onClose={() => setJoinRoom(false)} />
  </>
}
