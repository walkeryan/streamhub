import './components/viewingAppearance.css'
import { lazy, Suspense, useEffect, useState } from 'react'
import { matchPath, Navigate, Outlet, Route, Routes, useLocation, useNavigate } from 'react-router'
import { useQuery } from '@tanstack/react-query'
import { api, unwrap } from './api/client'
import type { Profile } from './api/types'
import { useDisclaimer } from './api/hooks'
import { useMe } from './api/me'
import { useSwitchable } from './api/people'
import { useCatalogFreshness } from './api/catalogFreshness'
import { Rail } from './components/Rail'
import { WhoIsWatching } from './components/WhoIsWatching'
import { Button, ErrorState, Skeleton, Toasts } from './components/ui'
import { ControllerHint } from './components/PadHints'
import { FocusGroup } from './nav/Focusable'
import { PickerSkeleton, ShellSkeleton } from './ds/Skeleton'
import { useGlobalBack, useGo } from './nav/back'
import { setFocus, SKIP_LINK } from './nav/spatial'
import { useIdleTimeout } from './session/useIdleTimeout'
import { useViewingAppearance } from './api/viewingPreferences'
import { bootTheme, useTheme } from './lib/theme'
import { useOfflineSession } from './components/OfflineEpisodes'
import { useSession } from './store/session'
import { useReturnToRoom } from './room/returnToRoom'
import { useWho } from './store/who'
import { AwayFromHome, DisclaimerGate } from './screens/Gate'
import { LoginGate } from './screens/GoogleLogin'
import { FirstRunSetup, SetupSteps } from './screens/Setup'
import { useSetupStatus } from './api/setup'
import { useSetupProgress } from './store/setup'
import { InviteLanding } from './screens/Invite'
import { Home } from './screens/Home'
import { Search } from './screens/Search'
import { SearchCollection } from './screens/SearchCollection'
import { TitleScreen } from './screens/Title'
import { PersonScreen } from './screens/Person'
import { Discover } from './screens/Discover'
import { Requests } from './screens/Requests'
import { Sources } from './screens/Sources'
import { Pair } from './screens/Pair'
import { ShellPlay } from './screens/ShellPlay'
import { inTvShell, useShellAttention } from './shell'
import { ShortcutHelp } from './player/ShortcutHelp'
import { PlayerHost } from './player/PlayerHost'
import { InboxWatch } from './api/inbox'
import { OwnerMessages } from './components/OwnerMessages'
import { PlayOnHost } from './cast/PlayOnHost'
import { ErrorBoundary, ScreenCrash } from './components/ErrorBoundary'
import { NotFound } from './screens/NotFound'
import { loadScreen } from './lib/lazyScreen'

// A chunk gone since this page loaded (the hub was updated) reloads the page once (lib/lazyScreen.ts).
const Sports = lazy(() => loadScreen(() => import('./screens/Sports')).then((m) => ({ default: m.Sports })))
const ForYou = lazy(() => loadScreen(() => import('./screens/ForYou')).then(m => ({ default: m.ForYou })))
const Settings = lazy(() => loadScreen(() => import('./screens/Settings')).then((m) => ({ default: m.Settings })))
const SettingsAlias = lazy(() => loadScreen(() => import('./screens/Settings')).then((m) => ({ default: m.SettingsAlias })))
// watch rooms and recordings
const RoomScreen = lazy(() => loadScreen(() => import('./screens/Room')).then((m) => ({ default: m.RoomScreen })))
const Recordings = lazy(() => loadScreen(() => import('./screens/Recordings')).then((m) => ({ default: m.Recordings })))
const Users = lazy(() => loadScreen(() => import('./screens/Users')).then((m) => ({ default: m.Users })))
const Dashboard = lazy(() => loadScreen(() => import('./screens/Dashboard')).then((m) => ({ default: m.Dashboard })))
const UserDetail = lazy(() => loadScreen(() => import('./screens/UserDetail')).then((m) => ({ default: m.UserDetail })))
// The big TV screens are chunks of their own, fetched once the app is idle so the first visit is instant.
// (Search stays in the main bundle: the top bar's field navigates to it as the viewer types, and a route
// still loading would hold that navigation back while the keys keep coming.)
const screens = {
  browse: () => import('./screens/Browse'),
  live: () => import('./screens/LiveTV'), favorites: () => import('./screens/Favorites'),
}
const Browse = lazy(() => loadScreen(screens.browse).then((m) => ({ default: m.Browse })))
const LiveTV = lazy(() => loadScreen(screens.live).then((m) => ({ default: m.LiveTV })))
const Favorites = lazy(() => loadScreen(screens.favorites).then((m) => ({ default: m.Favorites })))
const prefetchScreens = () => { for (const load of Object.values(screens)) void load().catch(() => undefined) }
if (typeof window !== 'undefined') {
  const idle = (window as Window & { requestIdleCallback?: (cb: () => void, o?: { timeout: number }) => number }).requestIdleCallback
  if (idle) idle(prefetchScreens, { timeout: 4000 }); else window.setTimeout(prefetchScreens, 2500)
}

bootTheme()

/** html[data-scrolled] while the page is scrolled: the top bar is clear over the top of a page and frosts once content passes under it. */
function useScrolledFlag() {
  useEffect(() => {
    const root = document.documentElement
    const update = () => root.toggleAttribute('data-scrolled', window.scrollY > 8)
    update()
    window.addEventListener('scroll', update, { passive: true })
    return () => { window.removeEventListener('scroll', update); root.removeAttribute('data-scrolled') }
  }, [])
}

/**
 * The first stop for Tab in a browser, shown only while it has focus: past the navigation to the screen itself
 * (where focus was there last, else its first control). nav/spatial.ts lets Tab reach it from the address bar.
 */
function SkipLink() {
  // Enter is the link's own: spatial navigation must not also press the control it last focused.
  const ownEnter = (e: React.KeyboardEvent) => { if (e.key === 'Enter') e.nativeEvent.stopPropagation() }
  return (
    <a id={SKIP_LINK} className="skip-link" href="#main" onClick={(e) => { e.preventDefault(); void setFocus('MAIN') }} onKeyDown={ownEnter}>
      Skip to content
    </a>
  )
}

function Shell() {
  const [shortcuts, setShortcuts] = useState(false)
  useEffect(() => {
    const showHelp = (event: KeyboardEvent) => {
      if (event.key !== '?' || event.defaultPrevented || event.altKey || event.ctrlKey || event.metaKey ||
          document.querySelector('[role="dialog"], [role="menu"]') ||
          (event.target instanceof HTMLElement && (event.target.isContentEditable || event.target.closest('input, textarea, select')))) return
      event.preventDefault()
      setShortcuts(true)
    }
    window.addEventListener('keydown', showHelp)
    return () => window.removeEventListener('keydown', showHelp)
  }, [])
  const loc = useLocation()
  const go = useGo()
  useEffect(() => { window.scrollTo(0, 0) }, [loc.pathname])
  useScrolledFlag()
  return (
    <div className="shell">
      {!inTvShell() && <SkipLink />}
      <Rail />
      {/* Down from the top bar, and Back while in it, return to what was focused here. */}
      <FocusGroup focusKey="MAIN" as="main" className="main" label={loc.pathname === '/search' ? 'Search' : undefined}>
        {/* A screen that fails to draw shows what happened in its place; the navigation stays, and another screen starts afresh. */}
        <ErrorBoundary resetKey={loc.pathname} fallback={(crash, reset) => <ScreenCrash crash={crash} onRetry={reset} onHome={() => { reset(); go('/') }} />}>
          <Suspense fallback={<div className="page-pad"><Skeleton style={{ height: '16rem' }} /></div>}><Outlet context={{ openShortcuts: () => setShortcuts(true) }} /></Suspense>
        </ErrorBoundary>
      </FocusGroup>
      <ShortcutHelp open={shortcuts} onClose={() => setShortcuts(false)} />
    </div>
  )
}

export function App() {
  const profile = useSession((s) => s.profile)
  const setProfile = useSession((s) => s.setProfile)
  const signOut = useSession((s) => s.clear)
  const away = useSession((s) => s.away)
  const me = useMe()
  // A shared household device asks who is watching before it shows anything. No list (an older server,
  // or the server calls this a personal device) means no picker.
  const shared = !!profile && !!me.data?.shared_device
  const switchable = useSwitchable(shared)
  const who = useWho()
  const asks = shared && !who.picked && switchable.data !== null
  // "At the start" means just that: a device made shared while it is in use keeps going until its next start.
  const pickNow = who.pick
  const personal = me.data ? !me.data.shared_device : me.data === null
  useEffect(() => { if (personal) pickNow() }, [personal, pickNow])
  useOfflineSession()
  useCatalogFreshness(profile?.id)
  const disclaimer = useDisclaimer()
  const googleComplete = new URLSearchParams(window.location.search).has('google_complete')
  const location = useLocation()
  const navigate = useNavigate()
  const invite = matchPath('/invite/:token', location.pathname)?.params.token
  // A fresh server asks for its owner instead of a sign-in; the wizard's later steps follow that owner's sign-in.
  const setupStatus = useSetupStatus(!profile && !googleComplete && invite === undefined)
  const setupProgress = useSetupProgress((s) => s.progress)
  const settingUp = !!profile && setupProgress?.profileId === profile.id
  // The TV app's native menu asks for "Who's watching?" with `?who=1`.
  useEffect(() => {
    if (!profile || new URLSearchParams(location.search).get('who') !== '1') return
    useWho.getState().show()
    navigate(location.pathname, { replace: true })
  }, [location.search, location.pathname, navigate, profile])
  // Over the TV app's native screens, this page comes to the front while it must be answered first.
  const disclaimerNeeded = !!(profile && disclaimer.data && profile.disclaimer_accepted_version !== disclaimer.data.version)
  useShellAttention('gate', !!profile && !googleComplete && (away || asks || (who.open && !!switchable.data) || disclaimerNeeded))
  const current = useQuery({
    queryKey: ['current-profile', profile?.id],
    enabled: !!profile && !googleComplete,
    staleTime: 30_000,
    queryFn: async () => {
      const profiles = await unwrap<Profile[]>(api.GET('/profiles'))
      const found = profiles.find((p) => p.id === profile?.id)
      if (!found) throw new Error('Your profile is no longer available. Sign in again.')
      return found
    },
  })
  useEffect(() => {
    if (current.data && current.data.id === useSession.getState().profile?.id && JSON.stringify(current.data) !== JSON.stringify(useSession.getState().profile)) setProfile(current.data)
  }, [current.data, setProfile])
  useTheme(profile?.theme_id)
  useViewingAppearance()
  useIdleTimeout(me.data === undefined || me.isPlaceholderData ? undefined : shared)
  useGlobalBack()
  // A room link opened signed out returns to the room once signed in.
  useReturnToRoom(!!profile && !googleComplete)

  let body
  // An invitation is answered before anything else, whoever is or is not signed in.
  if (invite !== undefined && !googleComplete) body = <InviteLanding token={invite} />
  else if (!profile && !googleComplete && setupStatus.isPending) body = <main className="auth-screen"><p className="acct-note">Loading sign-in…</p></main>
  else if (!profile && !googleComplete && setupStatus.data && setupStatus.data.required) body = <FirstRunSetup status={setupStatus.data} />
  else if (!profile || googleComplete) body = <LoginGate />
  // Away from home without remote.access the server answers nothing else: say so in one place.
  else if (away) body = <AwayFromHome name={profile.name} onSignOut={signOut} />
  // Nothing is offered before the server has said what this user may do.
  else if (current.isPending || me.isPending) body = <ShellSkeleton />
  else if (current.error || me.error) body = (
    <div className="page-pad">
      <ErrorState error={current.error ?? me.error} onRetry={() => { void current.refetch(); void me.refetch() }}>
        <Button focusKey="boot:signout" onEnter={signOut}>Sign out</Button>
      </ErrorState>
    </div>
  )
  else if (asks && switchable.isPending) body = <div className="who-screen"><PickerSkeleton /></div>
  else if (asks) body = <WhoIsWatching mandatory users={switchable.data ?? undefined} error={switchable.error} onRetry={() => void switchable.refetch()} />
  else if (disclaimer.data && profile.disclaimer_accepted_version !== disclaimer.data.version) {
    body = <DisclaimerGate onAccepted={() => setProfile({ ...profile, disclaimer_accepted_version: disclaimer.data!.version })} />
  } else if (disclaimer.isLoading) body = <ShellSkeleton />
  else if (settingUp) body = <SetupSteps />
  else {
    body = (
      <Suspense fallback={null}>
        {/* Both start afresh for another profile. They are siblings, so each key names its own part. */}
        <Routes key={`routes:${profile.id}`}>
          {/* The player itself lives above the routes (PlayerHost), so it can keep playing minimised.
              Inside the Android TV app the TV's own player plays (shell.ts). */}
          <Route path="/play/:id" element={inTvShell() ? <ShellPlay /> : null} />
          <Route path="/room/:code" element={<RoomScreen />} />
          <Route element={<Shell />}>
            <Route index element={<Home />} />
            <Route path="for-you" element={<ForYou />} />
            <Route path="search" element={<Search />} />
            <Route path="search/actor/:id" element={<SearchCollection kind="actor" />} />
            <Route path="search/service/:id" element={<SearchCollection kind="service" />} />
            <Route path="title/:id" element={<TitleScreen />} />
            <Route path="person/:name" element={<PersonScreen />} />
            <Route path="discover/:section" element={<Discover />} />
            <Route path="browse/:section" element={<Browse />} />
            <Route path="live" element={<LiveTV />} />
            <Route path="guide" element={<Navigate to="/live?view=guide" replace />} />
            <Route path="sports" element={<Sports />} />
            <Route path="favorites" element={<Favorites />} />
            <Route path="requests" element={<Requests />} />
            <Route path="sources" element={<Sources />} />
            <Route path="users" element={<Users />} />
            <Route path="users/:id" element={<UserDetail />} />
            <Route path="dashboard" element={<Dashboard />} />
            <Route path="settings" element={<Settings />} />
            <Route path="settings/:section" element={<SettingsAlias />} />
            <Route path="pair" element={<Pair />} />
            <Route path="recordings" element={<Recordings />} />
            <Route path="*" element={<NotFound />} />
          </Route>
        </Routes>
        <PlayerHost key={`player:${profile.id}`} />
        <InboxWatch key={`inbox:${profile.id}`} />
        <PlayOnHost key={`play-on:${profile.id}`} />
        {who.open && switchable.data && <WhoIsWatching users={switchable.data} />}
      </Suspense>
    )
  }
  return <>{body}<Toasts /><OwnerMessages /><ControllerHint /></>
}
