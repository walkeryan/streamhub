import '../styles/touchnav.css'
import { useEffect, useRef, useState } from 'react'
import { useLocation } from 'react-router'
import { CastPanel } from '../cast/CastPanel'
import { useCastPanelUi } from '../cast/panelUi'
import { FocusGroup, Focusable } from '../nav/Focusable'
import { Avatar } from '../components/Avatar'
import { Icon } from './icons'
import { useGo, useBackHandler } from '../nav/back'
import { setFocus } from '../nav/spatial'
import { can } from '../lib/can'
import { useTouchNavMode } from '../lib/layout'
import { useAccess, useMe } from '../api/me'
import { useSwitchable } from '../api/people'
import { useRecordings } from '../api/hooks'
import { useSlashToSearch } from '../lib/searchQuery'
import { useSession } from '../store/session'
import { useWho } from '../store/who'
import { JoinRoomDialog } from '../room/JoinRoomDialog'
import { HOME, LIBRARIES, MY_LIST, ON_HUB, PROFILE_MENU, SEARCH, type Dest } from './NavRail'

/** The history entry an open drawer adds, so that the phone's own Back gesture closes it. */
const DRAWER_ENTRY = 'shDrawer'
const SETTINGS = PROFILE_MENU.filter((d) => d.testId !== 'nav-profile-settings')

/**
 * A browser on a touch screen wider than a phone (a tablet, an unfolded foldable, a touch laptop): the places of
 * the left rail, by name, in a side navigation as the Plex tablet app has it.
 *  - 'side' (a landscape screen of 1024 px and more): always open beside the page, the page starting after it.
 *  - 'drawer': a slim header (menu button, where the viewer is, Search, the profile) over the page; the menu button
 *    opens the navigation as a drawer that stays open until an entry is chosen, the scrim is tapped, Back or Escape
 *    is pressed, or the menu button is tapped again. Nothing opens on hover or on focus.
 * Test ids and focus keys are the left rail's, so a remote, a keyboard and the tests find the same places.
 */
export function TouchNav() {
  const mode = useTouchNavMode()
  const side = mode === 'side'
  const loc = useLocation()
  const go = useGo()
  const profile = useSession((s) => s.profile)
  const access = useAccess()
  const me = useMe().data
  const switchable = useSwitchable(!!me?.shared_device).data
  const showWho = useWho((s) => s.show)
  const showCast = useCastPanelUi((s) => s.show)
  const [open, setOpen] = useState(false)
  const [joinRoom, setJoinRoom] = useState(false)
  const pushed = useRef(false)
  const openRef = useRef(open)
  openRef.current = open

  const manages = can(access, 'settings.admin')
  const recordings = useRecordings(can(access, 'recordings') || manages, false)
  const recordingsOffered = !!recordings.data && (recordings.data.enabled ? can(access, 'recordings') : manages)
  const offered = (d: Dest) => (d.to === '/recordings' ? recordingsOffered : !d.needs || can(access, d.needs))
  const here = (d: Dest) => {
    const path = d.to.split('?')[0]!
    return [path, ...(d.at ?? [])].some((p) => (p === '/' ? loc.pathname === '/' : loc.pathname.startsWith(p)))
  }
  const libraries = LIBRARIES.filter(offered)
  const onHub = ON_HUB.filter(offered)
  const settings = SETTINGS.filter(offered)
  const top = side ? [HOME, SEARCH, MY_LIST] : [HOME, MY_LIST]
  const current = [HOME, SEARCH, MY_LIST, ...libraries, ...onHub, ...settings].find(here)

  /** Close the drawer; `thenGo` replaces the drawer's history entry with the place chosen. */
  const close = (thenGo?: string) => {
    const hadEntry = pushed.current
    pushed.current = false
    setOpen(false)
    if (thenGo) go(thenGo, hadEntry ? { replace: true } : undefined)
    else {
      if (hadEntry && (window.history.state as Record<string, unknown> | null)?.[DRAWER_ENTRY]) window.history.back()
      void setFocus('MAIN')
    }
  }
  const openDrawer = () => {
    setOpen(true)
    window.history.pushState({ ...(window.history.state as object | null), [DRAWER_ENTRY]: true }, '')
    pushed.current = true
    requestAnimationFrame(() => void setFocus(`rail:${current?.to ?? HOME.to}`))
  }
  // The phone's Back (a gesture or the browser's button) takes the drawer's entry off: the drawer closes.
  useEffect(() => {
    const onPop = () => { if (openRef.current) { pushed.current = false; setOpen(false) } }
    window.addEventListener('popstate', onPop)
    return () => window.removeEventListener('popstate', onPop)
  }, [])
  // Escape, or a remote's Back.
  useBackHandler(() => close(), open && !joinRoom)
  // Turned to landscape: the navigation is beside the page now.
  useEffect(() => { if (side && openRef.current) { pushed.current = false; setOpen(false) } }, [side])
  useEffect(() => {
    if (!open) return
    document.body.classList.add('no-scroll')
    return () => document.body.classList.remove('no-scroll')
  }, [open])
  useSlashToSearch(() => { if (loc.pathname !== SEARCH.to) go(SEARCH.to) })

  const visit = (to: string) => (side ? go(to) : close(to))
  const later = (action: () => void) => { if (side) action(); else { close(); action() } }
  const openProfile = () => (switchable ? later(showWho) : visit('/settings?tab=profiles'))
  const face = (size: string) => <Avatar name={profile?.name} avatar={me?.user.avatar ?? profile?.avatar} picture={me?.user.picture} size={size} />
  const item = (d: Dest) => (
    <Focusable key={d.to} focusKey={`rail:${d.to}`} className="tn-item fx-none" role="link" label={d.label} href={d.to}
      aria-current={here(d) ? 'page' : undefined} data-testid={d.testId} scroll={false} onEnter={() => visit(d.to)}>
      <Icon name={d.icon} /><span className="tn-lbl">{d.label}</span>
    </Focusable>
  )
  const showPanel = side || open

  return <>
    {!side && <div className="tn-scrim" data-open={open} aria-hidden="true" onClick={() => close()} data-testid="nav-scrim" />}
    <FocusGroup focusKey="RAIL" as="nav" label="Main navigation" className="tn" remember={false} preferred={side ? `rail:${current?.to ?? HOME.to}` : 'rail:more'}
      data-testid="rail" data={{ mode, open: showPanel }}>
      {!side && (
        <div className="tn-bar">
          <Focusable focusKey="rail:more" className="tn-btn fx-none" label={open ? 'Close menu' : 'Menu'} data-testid="nav-more"
            aria={{ expanded: open, controls: 'tn-panel' }} scroll={false} onEnter={() => (open ? close() : openDrawer())}>
            <Icon name={open ? 'x' : 'menu'} />
          </Focusable>
          <span className="tn-where" data-testid="nav-where">{current?.label ?? <>Stream<b>Hub</b></>}</span>
          <span className="tn-gap" />
          <Focusable focusKey="rail:/search" className="tn-btn fx-none" role="link" label="Search" href="/search"
            aria-current={here(SEARCH) ? 'page' : undefined} data-testid="nav-search" scroll={false} onEnter={() => visit(SEARCH.to)}>
            <Icon name="search" />
          </Focusable>
          <Focusable focusKey="rail:cast" className="tn-btn fx-none" label="Watch on a TV" data-testid="nav-cast" scroll={false} onEnter={() => later(showCast)}>
            <Icon name="tv" />
          </Focusable>
          <Focusable focusKey="rail:profile" className="tn-btn tn-face fx-none" label={`Profile ${profile?.name ?? ''}`} title={profile?.name}
            data-testid="nav-profile" scroll={false} onEnter={openProfile}>
            {face('2rem')}
          </Focusable>
        </div>
      )}
      {showPanel && (
        <div className="tn-panel" id="tn-panel" data-testid="nav-panel">
          {side
            ? <Focusable focusKey="rail:profile" className="tn-item tn-profile fx-none" label={`Profile ${profile?.name ?? ''}`} data-testid="nav-profile"
                scroll={false} onEnter={openProfile}>
                {face('2.25rem')}<span className="tn-lbl"><b>{profile?.name ?? 'Profile'}</b>{switchable && <small>Switch profile</small>}</span>
              </Focusable>
            : <Focusable focusKey="rail:sub:profile" className="tn-item tn-profile fx-none" label={`Profile ${profile?.name ?? ''}`} data-testid="nav-profile-row"
                scroll={false} onEnter={openProfile}>
                {face('2.25rem')}<span className="tn-lbl"><b>{profile?.name ?? 'Profile'}</b>{switchable && <small>Switch profile</small>}</span>
              </Focusable>}
          {top.map(item)}
          {libraries.length > 0 && <div className="tn-head" aria-hidden="true">Libraries</div>}
          {libraries.map(item)}
          <div className="tn-head" aria-hidden="true">On StreamHub</div>
          {onHub.map(item)}
          <div className="tn-head" aria-hidden="true">Household</div>
          {settings.map(item)}
          {can(access, 'rooms.join') && <Focusable focusKey="rail:join-room" className="tn-item fx-none" role="button" label="Join a room" data-testid="nav-join-room"
            scroll={false} onEnter={() => later(() => setJoinRoom(true))}><Icon name="people" /><span className="tn-lbl">Join a room</span></Focusable>}
          {side && <Focusable focusKey="rail:cast" className="tn-item fx-none" label="Watch on a TV" data-testid="nav-cast" scroll={false} onEnter={showCast}>
            <Icon name="tv" /><span className="tn-lbl">Watch on a TV</span></Focusable>}
        </div>
      )}
    </FocusGroup>
    <CastPanel />
    <JoinRoomDialog open={joinRoom} onClose={() => setJoinRoom(false)} />
  </>
}
