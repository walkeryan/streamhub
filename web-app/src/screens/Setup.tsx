import { useEffect, useState, type ReactNode } from 'react'
import { useNavigate } from 'react-router'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { ApiError } from '../api/client'
import { cleanName, NAME_MAX, nameProblem, useSettings, useSources } from '../api/hooks'
import { setup, type SetupStatus } from '../api/setup'
import { passwordProblem, signInError } from '../api/signin'
import { HomeNetworkSettings } from '../components/HomeNetworkSettings'
import { Button, ErrorState } from '../components/ui'
import { FocusGroup, FocusableInput } from '../nav/Focusable'
import { useBackHandler } from '../nav/back'
import { setFocus } from '../nav/spatial'
import { cn } from '../lib/util'
import { useSession } from '../store/session'
import { SETUP_STEPS, useSetupProgress, type SetupStep } from '../store/setup'
import { LoginGate } from './GoogleLogin'
import { Pair } from './Pair'
import { Sources } from './Sources'

/*
 * The first-run wizard. On a fresh server (GET /setup says required) it stands in for the sign-in
 * screen: the first person at home names the owner and chooses the password, which signs them in.
 * The legal notice comes next, as for anyone's first sign-in (App), then the rest: a source, the
 * household's internet address, the TV. Every step after the first can be skipped and done later
 * from Sources, Settings or Connect a TV, which these steps are.
 */

const NAMES: Record<SetupStep, string> = {
  admin: 'Create your admin', sources: 'Add a source', address: 'Public address', tv: 'Pair your TV', done: 'Done',
}

function Frame({ step, wide, children }: { step: SetupStep; wide?: boolean; children: ReactNode }) {
  const at = SETUP_STEPS.indexOf(step)
  return (
    <main className="auth-screen setup-screen" data-testid="setup-wizard" data-step={step}>
      <FocusGroup focusKey="setup" boundary className={cn('auth-col auth-col-wide', wide && 'setup-col-wide')}>
        <span className="auth-mark" aria-hidden="true">Stream<b>Hub</b></span>
        <ol className="setup-steps" aria-label="Setting up StreamHub">
          {SETUP_STEPS.map((s, i) => (
            <li key={s} data-state={i < at ? 'done' : i === at ? 'current' : 'todo'} aria-current={i === at ? 'step' : undefined}>{NAMES[s]}</li>
          ))}
        </ol>
        <h1 className="auth-title">{NAMES[step]}</h1>
        {children}
      </FocusGroup>
    </main>
  )
}

/* ------------------------------ step 1: signed out ------------------------------ */
/** In place of the sign-in screen while the server's setup is open. `status` is GET /setup's answer. */
export function FirstRunSetup({ status }: { status: SetupStatus }) {
  const [signIn, setSignIn] = useState(false)
  const qc = useQueryClient()
  useBackHandler(() => { setSignIn(false); return true }, signIn)
  // The headless way in stays: the password the server printed in its log, on the ordinary sign-in screen.
  if (signIn) return <LoginGate />
  if (!status.allowed_here) return (
    <Frame step="admin">
      <AwayNote onRetry={() => void qc.invalidateQueries({ queryKey: ['setup-status'] })} onSignIn={() => setSignIn(true)} />
    </Frame>
  )
  return (
    <Frame step="admin">
      <p className="acct-note">This StreamHub is new. Choose the name and password of its owner: the person who adds sources, invites the household and changes settings. You are signed in with them straight away.</p>
      <div className="auth-panel"><CreateAdmin onSignIn={() => setSignIn(true)} /></div>
    </Frame>
  )
}

function AwayNote({ onRetry, onSignIn }: { onRetry: () => void; onSignIn: () => void }) {
  useEffect(() => { const id = window.setTimeout(() => void setFocus('setup:retry'), 50); return () => window.clearTimeout(id) }, [])
  return (
    <div className="auth-panel" data-testid="setup-away">
      <p role="alert">Finish setting up from a device on the same network as the server.</p>
      <p className="acct-note">So that nobody on the internet can claim a new server, the owner is chosen at home: open StreamHub there by the server's home address, for example http://192.168.1.10:8787. If a reverse proxy sits in front of it, set FORWARDED_ALLOW_IPS to the proxy's address so the server can tell who is at home.</p>
      <FocusGroup focusKey="setup:away" className="acct-actions">
        <Button focusKey="setup:retry" primary icon="refresh" onEnter={onRetry} testId="setup-retry">Check again</Button>
        <Button focusKey="setup:signin" onEnter={onSignIn}>Sign in another way</Button>
      </FocusGroup>
    </div>
  )
}

function CreateAdmin({ onSignIn }: { onSignIn: () => void }) {
  const setSession = useSession((s) => s.setSession)
  const go = useSetupProgress((s) => s.go)
  const qc = useQueryClient()
  const [name, setName] = useState('')
  const [password, setPassword] = useState('')
  const [again, setAgain] = useState('')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const [closed, setClosed] = useState(false)
  useEffect(() => { const id = window.setTimeout(() => { if (!(document.activeElement instanceof HTMLInputElement)) void setFocus('setup:name') }, 50); return () => window.clearTimeout(id) }, [])
  const submit = async () => {
    if (busy) return
    const problem = nameProblem(name) ?? passwordProblem('', password, again)
    if (problem) { setError(problem); return }
    setBusy(true); setError(null)
    try {
      const tokens = await setup.claim(cleanName(name), password)
      // The wizard goes on after the sign-in, from the step after this one.
      go({ step: 'sources', profileId: tokens.profile.id })
      qc.clear()
      setSession(tokens.access_token, tokens.refresh_token, tokens.profile)
    } catch (e) {
      if (e instanceof ApiError && e.code === 'setup_closed') { setClosed(true); setPassword(''); setAgain(''); window.setTimeout(() => void setFocus('setup:signin'), 30); return }
      setError(e instanceof ApiError && e.code === 'home_network_only'
        ? 'This device is not on the home network as the server sees it. Finish setting up from a device at home.'
        : signInError(e, 'That did not work. Please try again.'))
    } finally { setBusy(false) }
  }
  if (closed) return (
    <FocusGroup focusKey="setup:closed" className="secret-form" data-testid="setup-closed">
      <p role="alert">This StreamHub has just been set up, from another device or with the password the server printed in its log. Sign in instead.</p>
      <div><Button focusKey="setup:signin" primary onEnter={() => { void qc.invalidateQueries({ queryKey: ['setup-status'] }); onSignIn() }}>Go to sign-in</Button></div>
    </FocusGroup>
  )
  return (
    <FocusGroup focusKey="setup:form" className="secret-form" role="group" label="The owner's name and password" data-testid="setup-admin">
      <div className="acct-field"><span className="acct-kicker" aria-hidden="true">Your name</span>
        <FocusableInput focusKey="setup:name" label="Your name" placeholder="As the household knows you" maxLength={NAME_MAX} autoComplete="name" value={name} onChange={setName} onSubmit={() => void setFocus('setup:password')} /></div>
      <div className="acct-field"><span className="acct-kicker" aria-hidden="true">Password</span>
        <FocusableInput focusKey="setup:password" label="Password" placeholder="At least 10 characters" type="password" maxLength={256} autoComplete="new-password" value={password} onChange={setPassword} onSubmit={() => void setFocus('setup:again')} /></div>
      <FocusableInput focusKey="setup:again" label="Password again" placeholder="The same password again" type="password" maxLength={256} autoComplete="new-password" value={again} onChange={setAgain} onSubmit={() => void submit()} />
      <p className="acct-small">At least 10 characters, and not one of the passwords everybody tries first. There is no e-mail recovery, so keep it somewhere safe.</p>
      {error && <p role="alert" data-testid="setup-error" className="acct-error">{error}</p>}
      <div className="acct-actions">
        <Button focusKey="setup:save" primary disabled={busy} onEnter={() => void submit()} testId="setup-admin-save">{busy ? 'Creating…' : 'Create admin'}</Button>
        <Button focusKey="setup:logged" ghost onEnter={onSignIn}>Use the password from the server log</Button>
      </div>
    </FocusGroup>
  )
}

/* ------------------------------ the steps after it: signed in as the owner ------------------------------ */
export function SetupSteps() {
  const progress = useSetupProgress((s) => s.progress)
  const go = useSetupProgress((s) => s.go)
  const finish = useSetupProgress((s) => s.finish)
  const profile = useSession((s) => s.profile)
  const navigate = useNavigate()
  const step = progress?.step ?? 'done'
  const move = (to: SetupStep) => { if (profile) go({ step: to, profileId: profile.id }) }
  const back = (): boolean => {
    const i = SETUP_STEPS.indexOf(step)
    // The first step is done for good; Back goes no further than the step after it.
    if (i <= 1) return true
    move(SETUP_STEPS[i - 1]!)
    return true
  }
  useBackHandler(back)
  const done = () => { finish(); navigate('/', { replace: true }) }
  const actions = (next: SetupStep, nextLabel: string, testId: string) => (
    <FocusGroup focusKey={`setup:${step}:actions`} className="acct-actions setup-actions">
      {SETUP_STEPS.indexOf(step) > 1 && <Button focusKey={`setup:${step}:back`} onEnter={back}>Back</Button>}
      <Button focusKey={`setup:${step}:next`} primary onEnter={() => move(next)} testId={testId}>{nextLabel}</Button>
    </FocusGroup>
  )
  if (step === 'sources') return <Frame step="sources" wide><SourcesStep actions={(added) => actions('address', added ? 'Next' : 'Skip for now', 'setup-next')} /></Frame>
  if (step === 'address') return <Frame step="address"><AddressStep />{actions('tv', 'Next', 'setup-next')}</Frame>
  if (step === 'tv') return <Frame step="tv"><TvStep />{actions('done', 'Next', 'setup-next')}</Frame>
  return <Frame step="done"><DoneStep onDone={done} /></Frame>
}

function SourcesStep({ actions }: { actions: (added: boolean) => ReactNode }) {
  const sources = useSources()
  const added = (sources.data ?? []).some((s) => s.type !== 'streaming_service')
  return (
    <>
      <p className="acct-note">Connect where your films, shows and channels come from. Once a source is added, its check button tests the connection. You can add more at any time under Sources.</p>
      <Sources embedded />
      {actions(added)}
    </>
  )
}

function AddressStep() {
  const lookup = useQuery({ queryKey: ['setup-public-address'], retry: false, staleTime: 60_000, queryFn: ({ signal }) => setup.publicAddress(signal) })
  useEffect(() => { const id = window.setTimeout(() => void setFocus('setup:address:next'), 50); return () => window.clearTimeout(id) }, [])
  return (
    <>
      <div className="auth-panel" data-testid="setup-address">
        <p>Do your TVs open StreamHub through a web address, by a tunnel or a reverse proxy, rather than by its home address? Then the server sees your home's internet address instead of a home one, and people kept to the home network would be turned away at home.</p>
        {lookup.error ? <ErrorState error={lookup.error} onRetry={() => void lookup.refetch()} />
          : !lookup.data ? <p className="auth-status" aria-live="polite">Looking up your internet address…</p>
            : lookup.data.address ? <p data-testid="setup-address-seen">Your internet address right now: <strong>{lookup.data.address}</strong></p>
              : <p className="acct-small" data-testid="setup-address-unknown">The server could not look up your internet address just now. You can come back to this in Settings.</p>}
        <p className="acct-small">If every device at home opens StreamHub by its home address, leave this as it is and go on.</p>
      </div>
      <HomeNetworkSettings />
    </>
  )
}

function TvStep() {
  return (
    <>
      <p className="acct-note">Install StreamHub on the TV and open it. When it asks for the server's address, enter <strong data-testid="setup-host">{window.location.host}</strong>. It then shows a code: type it here. You can also pair a TV later from Connect a TV.</p>
      <Pair embedded />
    </>
  )
}

function DoneStep({ onDone }: { onDone: () => void }) {
  const profile = useSession((s) => s.profile)
  const sources = useSources()
  const settings = useSettings()
  const count = (sources.data ?? []).filter((s) => s.type !== 'streaming_service').length
  useEffect(() => { const id = window.setTimeout(() => void setFocus('setup:finish'), 50); return () => window.clearTimeout(id) }, [])
  return (
    <div className="auth-panel" data-testid="setup-done">
      <ul className="setup-summary">
        <li>The owner is <strong>{profile?.name}</strong>.</li>
        <li>{count ? `${count} source${count === 1 ? '' : 's'} connected.` : 'No sources yet: add them under Sources.'}</li>
        {settings.data && settings.data.home_public_address != null && <li>{settings.data.home_public_address ? 'Your internet address counts as home.' : 'Only home addresses count as home.'}</li>}
      </ul>
      <p className="acct-note">At home you sign in by choosing your profile. To sign in from anywhere else, add a username and password, or link Google or Plex, under Settings, Profile, Sign-in methods.</p>
      <FocusGroup focusKey="setup:done" className="acct-actions">
        <Button focusKey="setup:finish" primary onEnter={onDone} testId="setup-finish">Start watching</Button>
      </FocusGroup>
    </div>
  )
}
