import { useState } from 'react'
import { Toggle } from '../components/PeopleControls'
import { Button } from '../components/ui'
import { FocusGroup, FocusableInput } from '../nav/Focusable'
import { inShell } from '../shell'
import { useSession } from '../store/session'
import { useUi } from '../store/ui'
import { guessDevice } from './deviceName'
import { useReceiverPrefs } from './receiverPrefs'

/**
 * Settings for this browser as a "Play on…" receiver: whether this account's other devices may play
 * here, whether they ask first, and the name they see. Kept on this device. Not inside the TV app,
 * whose receiver has its own settings (TV controls).
 */
export function ReceiveSettings() {
  const prefs = useReceiverPrefs((s) => s.prefs)
  const set = useReceiverPrefs((s) => s.set)
  const profileName = useSession((s) => s.profile?.name)
  const guess = guessDevice(navigator.userAgent, profileName, navigator.maxTouchPoints)
  const [name, setName] = useState(prefs.name)
  if (inShell()) return null
  const save = () => { set({ name: name.trim() }); useUi.getState().toast(name.trim() ? `This device is now “${name.trim()}”.` : `This device is “${guess.name}” again.`, 'success') }
  return (
    <div className="flex flex-col gap-3" data-testid="receive-settings">
      <FocusGroup focusKey="rx:toggles" className="toggle-list">
        <Toggle focusKey="rx:enabled" testId="receive-enabled" label="Let my other devices play here" on={prefs.enabled}
          hint="While StreamHub is open on this device, it is listed when you long-press Play on your phone, TV or computer."
          onChange={(on) => set({ enabled: on })} />
        <Toggle focusKey="rx:ask" testId="receive-ask" label="Ask before playing" on={prefs.ask}
          hint="Each new connection waits for someone here to allow it."
          onChange={prefs.enabled ? (on) => set({ ask: on }) : undefined} />
      </FocusGroup>
      <div className="acct-field">
        <label className="acct-kicker" htmlFor="rx-name">Device name</label>
        <FocusGroup focusKey="rx:name-row" className="acct-actions">
          <FocusableInput id="rx-name" focusKey="rx:name" label="Device name" placeholder={guess.name} maxLength={64} value={name} onChange={setName} onSubmit={save} />
          <Button focusKey="rx:name-save" ghost onEnter={save} testId="receive-name-save">Save name</Button>
        </FocusGroup>
      </div>
    </div>
  )
}
