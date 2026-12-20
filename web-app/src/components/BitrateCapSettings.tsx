import { useQueryClient } from '@tanstack/react-query'
import { api, ok } from '../api/client'
import { qk, useSettings } from '../api/hooks'
import { FocusGroup } from '../nav/Focusable'
import { useUi } from '../store/ui'
import { Chip } from './ui'

// The caps offered, in kbit/s; null is no cap. 8 Mbps is about one 1080p stream at full quality.
const CAPS: (number | null)[] = [null, 20000, 8000, 4000, 2000]

function capLabel(kbps: number | null): string {
  return kbps == null ? 'No limit' : `${kbps / 1000} Mbps`
}

/**
 * Settings > Playback > Server (administrators): the video bit rate playback is held to at home and
 * away from home, and whether a device on Tailscale counts as home for them. A film over the cap is
 * converted down; nothing is ever raised above what the player asked for.
 */
export function BitrateCapSettings() {
  const { data } = useSettings()
  const qc = useQueryClient()
  const toast = useUi((s) => s.toast)
  if (!data) return null
  const patch = async (body: { home_max_bitrate_kbps?: number | null; away_max_bitrate_kbps?: number | null; tailscale_is_home?: boolean }) => {
    try { await ok(api.PATCH('/settings', { body })); void qc.invalidateQueries({ queryKey: qk.settings }) }
    catch (e) { toast(e instanceof Error ? e.message : 'Could not save.', 'error') }
  }
  const row = (label: string, field: 'home_max_bitrate_kbps' | 'away_max_bitrate_kbps', note: string) => {
    const current = data[field] ?? null
    // A cap set elsewhere (the API) that is not one of the choices is still shown as the one in force.
    const choices = CAPS.includes(current) ? CAPS : [...CAPS, current]
    return (
      <section className="acct-field">
        <h3 className="acct-kicker">{label}</h3>
        <p className="acct-small">{note}</p>
        <FocusGroup focusKey={`pb:${field}`} className="acct-chips" role="group" label={label}>
          {choices.map((v) => (
            <Chip key={String(v)} focusKey={`pbo:${field}:${v ?? 'none'}`} pressed={current === v} testId={`${field}-${v ?? 'none'}`}
              onEnter={() => void patch(field === 'home_max_bitrate_kbps' ? { home_max_bitrate_kbps: v } : { away_max_bitrate_kbps: v })}>{capLabel(v)}</Chip>
          ))}
        </FocusGroup>
      </section>
    )
  }
  const tailscale = !!data.tailscale_is_home
  return (
    <>
      {row('Quality at home', 'home_max_bitrate_kbps', 'The most a film may use on your home network. Films above it are converted down.')}
      {row('Quality away from home', 'away_max_bitrate_kbps', 'The most a film may use anywhere else, such as a phone on mobile data.')}
      <section className="acct-field">
        <h3 className="acct-kicker">Count Tailscale as home</h3>
        <p className="acct-small">A phone on Tailscale may be on mobile data, so it gets the away limit unless you count it as home.</p>
        <FocusGroup focusKey="pb:tailscale_is_home" className="acct-chips" role="group" label="Count Tailscale as home">
          <Chip focusKey="pbo:tailscale_is_home:off" pressed={!tailscale} testId="tailscale-away" onEnter={() => void patch({ tailscale_is_home: false })}>Away</Chip>
          <Chip focusKey="pbo:tailscale_is_home:on" pressed={tailscale} testId="tailscale-home" onEnter={() => void patch({ tailscale_is_home: true })}>Home</Chip>
        </FocusGroup>
      </section>
    </>
  )
}
