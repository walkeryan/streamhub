import '../styles/picker.css'
import { useEffect, useState } from 'react'
import { useNavigate } from 'react-router'
import { useQueryClient } from '@tanstack/react-query'
import { ApiError, absent } from '../api/client'
import { people, type Switchable } from '../api/people'
import { FocusGroup, Focusable } from '../nav/Focusable'
import { useBackHandler, useOverlayFocus } from '../nav/back'
import { useSession } from '../store/session'
import { useWho } from '../store/who'
import { Avatar } from './Avatar'
import { Icon } from './Icon'
import { AskSecretDialog, NOUN, kindOf } from './SignInSecret'
import { Button, ErrorState } from './ui'
import { Clock } from '../ds/Clock'
import { PickerSkeleton } from '../ds/Skeleton'
import { useCan } from '../api/me'

/**
 * The picker a shared household device opens on, and shows again from the profile entry. Choosing
 * someone switches this device's session to them: the server asks for their PIN when they have one,
 * and refuses a switch to wider access when they have none. The PIN is asked for the way that person
 * chose it: on the keypad, as an arrow pattern pressed on the remote's D-pad (it arrives as the arrow
 * keys) or as a typed password. Choosing the person already watching
 * hands nothing over; when they have a PIN the same call checks it. `mandatory` is the picker at the
 * start of the app, which has no way out but choosing.
 */
export function WhoIsWatching({ users, mandatory, error, onRetry }: { users: Switchable[] | undefined; mandatory?: boolean; error?: unknown; onRetry?: () => void }) {
  const pick = useWho((s) => s.pick)
  const hide = useWho((s) => s.hide)
  const setSession = useSession((s) => s.setSession)
  const refreshSession = useSession((s) => s.refreshSession)
  const qc = useQueryClient()
  const navigate = useNavigate()
  const [asking, setAsking] = useState<Switchable | null>(null)
  const [busy, setBusy] = useState(false)
  const [problem, setProblem] = useState<string | null>(null)
  const managesUsers = useCan('users')
  const first = `who:${(users?.find((u) => u.current) ?? users?.[0])?.id ?? 'retry'}`
  // At the start there is nothing behind the picker to go back to; later, Back closes it.
  useBackHandler(() => { if (!mandatory && !asking) hide() }, !asking)
  useOverlayFocus(true, first)
  useEffect(() => {
    document.body.classList.add('no-scroll')
    return () => document.body.classList.remove('no-scroll')
  }, [])

  const switchTo = async (u: Switchable, pin?: string) => {
    const { refresh, generation } = useSession.getState()
    let t
    try { t = await people.switchTo(u.id, pin) } catch (e) {
      // Not someone this device can be handed to any more: removed, suspended, or taken off shared devices.
      if (!absent(e)) throw e
      void qc.invalidateQueries({ queryKey: ['switchable'] })
      throw new Error(`${u.display_name} can no longer be chosen on this device.`, { cause: e })
    }
    // The same person stays: new tokens for the same session, and nothing of theirs to throw away.
    if (u.current && refresh && refreshSession(t.access_token, t.refresh_token, t.profile, refresh, generation)) { pick(); return }
    // Everything cached belongs to the person who was watching.
    await qc.cancelQueries()
    qc.clear()
    pick()
    setSession(t.access_token, t.refresh_token, t.profile)
    navigate('/', { replace: true })
  }
  const refused = (u: Switchable) => (code: string | undefined) =>
    code === 'pin_setup_required' ? `${u.display_name} has no PIN yet, and this device cannot switch to wider access without one. It is set on the Users screen.`
      : code === 'not_shared_device' ? 'This device is no longer set up as a shared household device.'
      : undefined
  const choose = async (u: Switchable) => {
    if (busy) return
    setProblem(null)
    if (u.has_pin) { setAsking(u); return }
    // Staying as the person already watching needs no switch.
    if (u.current) { pick(); return }
    setBusy(true)
    try { await switchTo(u) } catch (e) {
      const code = e instanceof ApiError ? e.code : undefined
      if (code === 'pin_required') setAsking(u)
      else setProblem(refused(u)(code) ?? (e instanceof ApiError && e.status === 429 ? 'Too many attempts. Wait a few minutes and try again.' : e instanceof Error ? e.message : 'Could not switch.'))
    } finally { setBusy(false) }
  }

  return (
    <div role="dialog" aria-modal="true" aria-label="Who's watching?" className="who-screen" data-testid="who-is-watching" data-mandatory={!!mandatory}>
      <Clock />
      <FocusGroup focusKey="who" boundary className="who-col">
        <h1 className="who-title">Who's watching?</h1>
        {error ? <ErrorState error={error} onRetry={onRetry} /> : !users ? <PickerSkeleton /> : (
          <div className="who-grid">
            {users.map((u) => (
              <Focusable key={u.id} focusKey={`who:${u.id}`} className="who-card" label={`${u.display_name}${kindOf(u) ? `, ${NOUN[kindOf(u)!]} needed` : ''}${u.current ? ', watching now' : ''}`}
                data-testid="who-card" data={{ current: u.current, locked: u.has_pin }} onEnter={() => void choose(u)}>
                <span className="who-face">
                  <Avatar name={u.display_name} avatar={u.avatar} picture={u.picture} size={13.4} />
                  {u.has_pin && <span className="who-lock" aria-hidden="true" data-testid="who-lock"><Icon name="lock" size={16} /></span>}
                </span>
                <span className="who-name">{u.display_name}</span>
                <span className="who-role">{u.current ? 'Watching now' : u.role_name ?? ' '}</span>
              </Focusable>
            ))}
          </div>
        )}
        {problem && <p role="alert" data-testid="who-problem" className="acct-error" style={{ textAlign: 'center', maxWidth: '34rem' }}>{problem}</p>}
        {/* Manage: the household's people (who may manage them), else this profile's own settings. Not at the start,
            where nobody has been chosen to manage anything yet. */}
        {!mandatory && <div className="who-manage">
          <Button focusKey="who:manage" onEnter={() => { hide(); navigate(managesUsers ? '/users' : '/settings?tab=profiles') }} testId="who-manage">Manage</Button>
          <Button focusKey="who:close" ghost onEnter={hide} testId="who-close">Cancel</Button>
        </div>}
      </FocusGroup>
      {asking && <AskSecretDialog open kind={kindOf(asking) ?? 'pin'} arrows={asking.pin_arrows} onClose={() => setAsking(null)} submitLabel="Switch"
        title={{ pin: `PIN for ${asking.display_name}`, arrows: `Arrow pattern for ${asking.display_name}`, password: `Password for ${asking.display_name}` }}
        hint={{
          pin: 'Enter their PIN to switch this device to them.',
          arrows: 'Press their arrow pattern on the remote or the arrow keys to switch this device to them.',
          password: 'Enter their password to switch this device to them.',
        }}
        explain={refused(asking)} onSubmit={(pin) => switchTo(asking, pin)} />}
    </div>
  )
}
