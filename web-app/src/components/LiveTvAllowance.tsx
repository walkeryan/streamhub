import type { Limits } from '../lib/people'
import { FocusGroup } from '../nav/Focusable'
import { GlassIconButton } from '../ds/GlassIconButton'
import { Toggle } from './PeopleControls'
import { Button, Chip } from './ui'
import './liveTvAllowance.css'

type Key = 'iptv' | 'max_iptv_streams'
export const IPTV_MAX = 20

const streams = (n: number | null | undefined) => (n ? `${n} at once` : 'No cap')

/**
 * Live TV (IPTV): whether this person (or role) may play streams from IPTV sources at all, and how
 * many of their streams may come from them at once. Independent of the permissions: a role can keep
 * live TV while one person on it has it switched off, or capped below the provider's connections.
 *
 * For a user pass `role` (the role's own values) and `overridden`: each control then says whether its
 * value is the role default or the person's own, and offers a reset to the role.
 */
export function LiveTvAllowance(p: {
  scope: string
  limits: Pick<Limits, Key> & { max_streams?: number | null }
  role?: Pick<Limits, Key>
  overridden?: Partial<Record<Key, boolean>>
  onChange?: (change: Partial<Pick<Limits, Key>>) => void
  onReset?: (key: Key) => void
}) {
  const on = p.limits.iptv !== false
  const cap = p.limits.max_iptv_streams ?? null
  const note = (key: Key) => (p.overridden ? (p.overridden[key] ? 'Overridden' : 'From role') : undefined)
  const reset = (key: Key, label: string) => p.overridden?.[key] && p.onReset
    ? <GlassIconButton focusKey={`${p.scope}:${key}:reset`} icon="restart" size="sm" label={`Reset ${label} to the role`} tip="Reset to the role" onEnter={() => p.onReset!(key)} testId={`iptv-reset-${key}`} />
    : null
  const set = (value: number | null) => p.onChange?.({ max_iptv_streams: value })
  const total = p.limits.max_streams ?? null
  return (
    <div className="iptv-allowance flex flex-col gap-3" data-testid="iptv-allowance" data-iptv={on ? 'on' : 'off'}>
      <FocusGroup focusKey={`${p.scope}:switch`} className="toggle-list">
        <div className="toggle-row" data-overridden={p.overridden ? !!p.overridden.iptv : undefined}>
          <Toggle focusKey={`${p.scope}:iptv`} label="Live TV (IPTV)" testId="iptv-switch" on={on} note={note('iptv')}
            hint={on ? 'Channels, the guide and on-demand titles from IPTV providers' : 'Every stream from an IPTV provider is refused'}
            onChange={p.onChange && ((value) => p.onChange!({ iptv: value }))} />
          {reset('iptv', 'live TV')}
        </div>
      </FocusGroup>
      <section className="acct-field" data-limit="max_iptv_streams" data-overridden={p.overridden ? !!p.overridden.max_iptv_streams : undefined} aria-disabled={!on || undefined}>
        <div className="flex items-center gap-2 flex-wrap">
          <h3 className="acct-kicker" id={`${p.scope}:cap-label`}>Live TV streams at once</h3>
          {p.overridden && <span className="ds-pill acct-pill">{note('max_iptv_streams')}</span>}
        </div>
        <FocusGroup focusKey={`${p.scope}:cap`} className="iptv-stepper" role="group" label="Live TV streams at once">
          <Chip focusKey={`${p.scope}:cap:none`} pressed={cap === null} onEnter={() => set(null)} testId="iptv-cap-none">No cap</Chip>
          <Button focusKey={`${p.scope}:cap:less`} iconOnly ghost label="Fewer live TV streams" disabled={!p.onChange || cap === null || cap <= 1} onEnter={() => set(cap === null ? 1 : cap - 1)} testId="iptv-cap-less"><span aria-hidden="true" className="iptv-sign">−</span></Button>
          <output className="iptv-count" aria-live="polite" data-testid="iptv-cap-value" aria-labelledby={`${p.scope}:cap-label`}>{cap ?? '—'}</output>
          <Button focusKey={`${p.scope}:cap:more`} iconOnly ghost label="More live TV streams" disabled={!p.onChange || (cap ?? 0) >= IPTV_MAX} onEnter={() => set(cap === null ? 1 : cap + 1)} testId="iptv-cap-more"><span aria-hidden="true" className="iptv-sign">+</span></Button>
          {reset('max_iptv_streams', 'live TV streams')}
        </FocusGroup>
        <p className="acct-small" data-testid="iptv-cap-hint">
          {!on ? 'Live TV is off, so no IPTV stream plays whatever this says.'
            : cap === null ? `Live TV counts only towards ${total ? `the ${total} streams at once` : 'the overall stream limit'}.`
              : `At most ${cap} of their streams can come from IPTV providers at once${total ? `, inside their ${total} streams overall` : ''}.`}
          {p.role && <> Role default: {p.role.iptv === false ? 'off' : `on, ${streams(p.role.max_iptv_streams).toLowerCase()}`}.</>}
        </p>
      </section>
    </div>
  )
}
