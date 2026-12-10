import { useState } from 'react'
import { Button, Chip } from '../components/ui'
import { GlassPanel, SectionHeader } from '../ds'
import { FocusGroup, FocusableInput } from '../nav/Focusable'
import { useIdleMinutes } from './useIdleTimeout'

export function IdleSetting() {
  const pref = useIdleMinutes()
  const [custom, setCustom] = useState('')
  const n = Number(custom)
  const valid = Number.isInteger(n) && n >= 1 && n <= 1440
  return (
    <GlassPanel as="section" className="acct-group" label="Idle timeout" testId="idle-setting">
      <SectionHeader title="Idle timeout" />
      <p className="acct-note">A shared TV left alone this long on your profile goes back to Who's watching. Watching a title keeps it where it is. Browsers, phones and a TV of your own are not signed out.</p>
      <FocusGroup focusKey="idle:presets" className="acct-chips">
        {[0, 5, 15, 30, 60].map((value) => (
          <Chip
            key={value}
            focusKey={'idle:' + value}
            pressed={pref.value === value}
            onEnter={() => pref.update(value)}
          >
            {value ? value + ' min' : 'Off'}
          </Chip>
        ))}
      </FocusGroup>
      {/* A custom length matches no chip, so this line is the only place that says what is set. */}
      <p className="acct-small" aria-live="polite">
        {pref.value
          ? 'A shared TV goes back to Who\'s watching after ' + pref.value + (pref.value === 1 ? ' minute' : ' minutes') + ' without activity.'
          : 'Off: a shared TV stays on this profile.'}
      </p>
      <section className="acct-field">
        <h3 className="acct-kicker">Custom timeout</h3>
        <div className="acct-actions">
          <div style={{ width: '22rem', maxWidth: '100%' }}>
            <FocusableInput
              label="Custom idle timeout in minutes"
              placeholder="1–1440 minutes"
              focusKey="idle:minutes"
              inputMode="numeric"
              value={custom}
              maxLength={4}
              onChange={setCustom}
            />
          </div>
          <Button
            focusKey="idle:save"
            disabled={!pref.ready || !valid || pref.saving}
            onEnter={() => {
              pref.update(n)
              setCustom('')
            }}
          >
            Set custom timeout
          </Button>
        </div>
      </section>
      {pref.error && <p role="alert" className="acct-error">{pref.error}</p>}
    </GlassPanel>
  )
}
