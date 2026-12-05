import { useState } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { api, ok, unwrap } from '../api/client'
import { qk, useSettings } from '../api/hooks'
import type { components } from '../api/schema'
import { FocusGroup, Focusable } from '../nav/Focusable'
import { useSession } from '../store/session'
import { useUi } from '../store/ui'
import { GlassPanel } from '../ds/States'
import { SectionHeader } from '../ds/Section'
import { SkelBlock } from '../ds/Skeleton'
import { Icon } from './Icon'
import { Button } from './ui'
import { Toggle } from './PeopleControls'

type Status = components['schemas']['MediaAnalysisStatus']
type Kind = 'previews' | 'intro'
/** A failure names its title when the hub says which one; older hubs give the kind and the reason only. */
type Failure = Status['recent_failures'][number] & { title?: string | null }

/** How often the open section asks again. Only while it is on screen and the tab is visible (React Query's default). */
export const MEDIA_ANALYSIS_POLL_MS = 5_000

const KIND_NAME: Record<Kind, string> = { previews: 'Scrub previews', intro: 'Intro & credits' }
const SETTING: Record<Kind, 'scrub_previews' | 'intro_detection'> = { previews: 'scrub_previews', intro: 'intro_detection' }

/** 1.2 GB, 640 MB: one decimal below ten, none above. */
export function formatBytes(n: number): string {
  const units = ['bytes', 'KB', 'MB', 'GB', 'TB']
  let i = 0, v = n
  while (v >= 1024 && i < units.length - 1) { v /= 1024; i++ }
  if (i === 0) return `${v} bytes`
  return `${v < 10 ? Math.round(v * 10) / 10 : Math.round(v)} ${units[i]}`
}
function ago(iso: string | null | undefined): string | null {
  if (!iso) return null
  const s = Math.max(0, (Date.now() - new Date(iso).getTime()) / 1000)
  if (!Number.isFinite(s)) return null
  if (s < 60) return 'just now'
  if (s < 3600) return `${Math.round(s / 60)} min ago`
  if (s < 86_400) return `${Math.round(s / 3600)} h ago`
  return `${Math.round(s / 86_400)} d ago`
}
const n = (states: Record<string, number>, key: string) => states[key] ?? 0

/**
 * Settings, Previews & intros (administrators): switch the hub's background work on or off and see how far it has got.
 * Mounted only while the section is open, so the status is asked for every five seconds then and never otherwise.
 */
export function MediaAnalysisSettings() {
  const settings = useSettings()
  const profileId = useSession((s) => s.profile?.id ?? null)
  const qc = useQueryClient()
  const toast = useUi((s) => s.toast)
  const status = useQuery({
    queryKey: ['media-analysis', profileId],
    queryFn: ({ signal }) => unwrap<Status>(api.GET('/settings/media_analysis', { signal })),
    refetchInterval: MEDIA_ANALYSIS_POLL_MS,
    refetchIntervalInBackground: false,
    staleTime: 0,
    retry: false,
  })
  const [saving, setSaving] = useState<Kind | null>(null)
  const set = async (kind: Kind, on: boolean) => {
    setSaving(kind)
    try {
      await ok(api.PATCH('/settings', { body: { [SETTING[kind]]: on } }))
      await qc.invalidateQueries({ queryKey: qk.settings })
      void qc.invalidateQueries({ queryKey: ['media-analysis'] })
    } catch (e) { toast(e instanceof Error ? e.message : 'Could not save.', 'error') } finally { setSaving(null) }
  }
  const on = (kind: Kind) => settings.data?.[SETTING[kind]] ?? status.data?.[kind].enabled ?? true
  return (
    <>
      <GlassPanel as="section" className="acct-group" testId="media-analysis">
        <SectionHeader title="Background work" />
        <p className="acct-note">The server prepares these quietly, one title at a time, at the lowest priority, for titles your sources don't already cover.</p>
        <FocusGroup focusKey="ma:switches" className="px-ma-switches">
          <Toggle focusKey="ma:previews" testId="ma-previews" label="Scrub previews" on={on('previews')} onChange={saving ? undefined : (v) => void set('previews', v)}
            hint="Small pictures above the progress bar while you skip through a film or episode." />
          <Toggle focusKey="ma:intro" testId="ma-intro" label="Skip intro & credits detection" on={on('intro')} onChange={saving ? undefined : (v) => void set('intro', v)}
            hint="Listens for the theme tune each episode of a season shares, so you get Skip intro and Skip credits buttons." />
        </FocusGroup>
      </GlassPanel>
      <GlassPanel as="section" className="acct-group" testId="media-analysis-status">
        <SectionHeader title="Status" />
        {status.data ? <StatusBlock status={status.data} />
          : status.error ? <div className="px-ma-error" role="status" data-testid="ma-error">
            <p className="acct-note">Couldn't get the status from the server just now.</p>
            <FocusGroup><Button focusKey="ma:retry" ghost icon="refresh" onEnter={() => void status.refetch()}>Try again</Button></FocusGroup>
          </div>
          : <StatusSkeleton />}
      </GlassPanel>
    </>
  )
}

function StatusSkeleton() {
  return (
    <div className="px-ma-status" data-testid="ma-skeleton" aria-busy="true" aria-label="Loading status">
      {[0, 1].map((i) => <div key={i} className="px-ma-kind"><SkelBlock className="sk-line" style={{ width: '9rem' }} /><SkelBlock className="px-ma-bar-skel" round /><SkelBlock className="sk-line" style={{ width: '14rem' }} /></div>)}
      <SkelBlock className="sk-line" style={{ width: '18rem' }} />
      <SkelBlock className="sk-line" style={{ width: '12rem' }} />
    </div>
  )
}

function StatusBlock({ status }: { status: Status }) {
  const [open, setOpen] = useState(false)
  const failures = status.recent_failures as Failure[]
  const running = status.running
  const cacheShare = status.cache_max_bytes > 0 ? Math.min(1, status.cache_bytes / status.cache_max_bytes) : 0
  return (
    <div className="px-ma-status">
      {!status.available && <p className="acct-note px-ma-warn" data-testid="ma-unavailable"><Icon name="alert" size={16} /> The server can't open your files itself (or ffmpeg isn't installed), so nothing new is being prepared.</p>}
      {(['previews', 'intro'] as const).map((kind) => <KindProgress key={kind} kind={kind} status={status} />)}
      <dl className="px-ma-facts">
        <div><dt>Now</dt><dd data-testid="ma-running">{running
          ? <>{running.kind === 'previews' ? 'Making scrub previews for ' : 'Listening for the intro in '}<strong>{running.title}</strong>{ago(running.started_at) && <span className="px-ma-dim"> · started {ago(running.started_at)}</span>}</>
          : 'Nothing running right now'}</dd></div>
        <div><dt>Matching</dt><dd data-testid="ma-fingerprint">{status.fingerprint === 'chromaprint'
          ? 'Chromaprint, the precise audio matcher'
          : <>ffmpeg's built-in audio matcher <span className="px-ma-dim">(Chromaprint isn't installed; a little less precise)</span></>}</dd></div>
        <div><dt>Preview storage</dt><dd data-testid="ma-storage">
          <span>{formatBytes(status.cache_bytes)} of {formatBytes(status.cache_max_bytes)}</span>
          <span className="px-ma-bar px-ma-bar-inline" aria-hidden="true"><span style={{ width: `${cacheShare * 100}%` }} /></span>
        </dd></div>
      </dl>
      {failures.length > 0 && <div className="px-ma-failures" data-testid="ma-failures">
        <FocusGroup>
          <Focusable focusKey="ma:failures" className="acct-row px-ma-disclose" role="button" aria={{ expanded: open, controls: 'ma-failure-list' }}
            data-testid="ma-failures-toggle" onEnter={() => setOpen(!open)}>
            <span className="acct-row-main"><span className="acct-row-title"><strong>Recent problems</strong></span><span className="acct-row-meta">{failures.length}</span></span>
            <Icon name={open ? 'up' : 'down'} size={18} />
          </Focusable>
        </FocusGroup>
        {open && <ul id="ma-failure-list" className="px-ma-failure-list">
          {failures.map((f, i) => <li key={i} data-testid="ma-failure">
            <strong>{f.title || KIND_NAME[f.kind as Kind] || f.kind}</strong>
            <span className="px-ma-dim">{[f.title ? KIND_NAME[f.kind as Kind] ?? f.kind : null, f.error || 'Gave up after three tries', ago(f.at)].filter(Boolean).join(' · ')}</span>
          </li>)}
        </ul>}
      </div>}
    </div>
  )
}

function KindProgress({ kind, status }: { kind: Kind; status: Status }) {
  const { enabled, states } = status[kind]
  const done = n(states, 'done'), queued = n(states, 'queued') + n(states, 'running'), failed = n(states, 'failed')
  const waiting = n(states, 'fingerprinted'), skipped = n(states, 'skipped')
  // Skipped titles have their own (or cannot be opened here): not part of the work.
  const total = done + queued + failed + waiting
  const share = total ? done / total : 0
  const parts = [`${done.toLocaleString()} done`, `${queued.toLocaleString()} queued`]
  if (waiting) parts.push(`${waiting.toLocaleString()} waiting for the rest of their season`)
  parts.push(`${failed.toLocaleString()} failed`)
  if (skipped) parts.push(`${skipped.toLocaleString()} not needed`)
  return (
    <div className="px-ma-kind" data-testid={`ma-kind-${kind}`}>
      <div className="px-ma-kind-head"><strong>{KIND_NAME[kind]}</strong><span className="px-ma-dim">{enabled ? (total ? `${Math.round(share * 100)}%` : 'Nothing to do yet') : 'Off'}</span></div>
      <span className="px-ma-bar" role="progressbar" aria-label={`${KIND_NAME[kind]} progress`} aria-valuemin={0} aria-valuemax={100} aria-valuenow={Math.round(share * 100)} data-off={!enabled || undefined}>
        <span style={{ width: `${share * 100}%` }} />
      </span>
      <span className="acct-small" data-testid={`ma-counts-${kind}`}>{parts.join(' · ')}</span>
    </div>
  )
}
