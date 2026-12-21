import { useState } from 'react'
import { Navigate } from 'react-router'
import { useQuery } from '@tanstack/react-query'
import { api, unwrap } from '../api/client'
import { useAccess } from '../api/me'
import { can } from '../lib/can'
import type { AdminDashboard, DashboardError, DashboardSession, DashboardSource } from '../api/types'
import { Button, Empty, ErrorState, Skeleton } from '../components/ui'
import { Icon } from '../components/Icon'
import { GlassIconButton, PageHeader, Section } from '../ds'
import { FocusGroup, Focusable } from '../nav/Focusable'
import { useGo, useRestoreFocus } from '../nav/back'
import { ago } from '../lib/people'
import { useSession } from '../store/session'
import { SERVICES } from './Sources'
import '../styles/dashboard.css'

/** How often the open page asks again: only while it is on screen and the tab is visible (React Query's default). */
export const DASHBOARD_POLL_MS = 5_000

const MODE: Record<DashboardSession['mode'], string> = {
  direct: 'Direct', proxy: 'Through the server', hls: 'Converted', handoff: 'Opened in app',
}
const LEVEL: Record<DashboardError['level'], string> = { warning: 'Warning', error: 'Error', critical: 'Critical' }
const SOURCE_TYPE: Record<string, string> = { plex: 'Plex', jellyfin: 'Jellyfin', xtream: 'Xtream', m3u: 'M3U playlist' }
const CODEC: Record<string, string> = { h264: 'H.264', hevc: 'HEVC', av1: 'AV1', vp9: 'VP9', mpeg2video: 'MPEG-2' }

/** "in 4 h", "in 20 min", "due now": when something scheduled comes next. */
function inTime(iso: string | null | undefined): string | null {
  if (!iso) return null
  const minutes = Math.round((Date.parse(iso) - Date.now()) / 60_000)
  if (!Number.isFinite(minutes)) return null
  if (minutes <= 0) return 'due now'
  if (minutes < 60) return `in ${minutes} min`
  if (minutes < 60 * 48) return `in ${Math.round(minutes / 60)} h`
  return `in ${Math.round(minutes / (60 * 24))} days`
}
const rate = (kbps: number) => (kbps >= 1000 ? `${Math.round(kbps / 100) / 10} Mbps` : `${kbps} kbps`)
const serviceName = (key: string | null | undefined) => SERVICES.find((s) => s.key === key)?.name ?? key ?? 'another app'

/** What happens to the stream on its way to the player, in words. */
export function deliveryLine(s: DashboardSession): string {
  if (s.mode === 'direct') return 'Plays straight from the source; the server only hears its progress'
  if (s.mode === 'proxy') return 'Passed through the server as it is'
  if (s.mode === 'handoff') return `Opened in ${serviceName(s.handoff_service)}; the server can't see what happens there`
  const codec = s.video_codec ? CODEC[s.video_codec] ?? s.video_codec.toUpperCase() : null
  if (s.video === 'transcode') {
    const parts = [`Video encoded here${s.height ? ` to ${s.height}p` : ''}${codec ? ` ${codec}` : ''}`]
    if (s.max_bitrate_kbps) parts.push(`up to ${rate(s.max_bitrate_kbps)}`)
    if (s.source_height && s.height && s.source_height > s.height) parts.push(`from ${s.source_height}p`)
    return parts.join(', ')
  }
  if (s.video === 'canvas') return `Drawn for the canvas player${s.height ? ` at ${s.height}p` : ''}`
  return `Video copied as it is${s.height ? ` (${s.height}p${codec ? ` ${codec}` : ''})` : codec ? ` (${codec})` : ''}, repackaged as HLS`
}

/**
 * The administrator's dashboard (system.manage): who is watching what and how each stream reaches them, how every
 * source is doing, and the server's recent warnings and errors. Asks again every five seconds while it is open.
 */
export function Dashboard() {
  const access = useAccess()
  // Until /auth/me answers nobody is turned away: the page waits with its placeholder.
  const known = access.permissions !== undefined
  const allowed = can(access, 'settings.admin')
  const profileId = useSession((s) => s.profile?.id ?? null)
  const go = useGo()
  const snapshot = useQuery({
    queryKey: ['admin-dashboard', profileId],
    queryFn: ({ signal }) => unwrap<AdminDashboard>(api.GET('/system/dashboard', { signal })),
    enabled: allowed,
    refetchInterval: DASHBOARD_POLL_MS,
    refetchIntervalInBackground: false,
    staleTime: 0,
    retry: false,
  })
  useRestoreFocus(!!snapshot.data || !!snapshot.error, 'dash:refresh')
  if (known && !allowed) return <Navigate to="/" replace />
  const data = snapshot.data
  const streams = data?.sessions.filter((s) => s.mode !== 'handoff') ?? []
  const failing = data?.sources.filter((s) => s.consecutive_failures > 0 || s.status === 'error' || s.status === 'unauthenticated') ?? []
  return (
    <div className="page-pad acct-page" data-testid="dashboard">
      <PageHeader title="Dashboard" meta={data ? `Updated ${ago(data.generated_at)}` : undefined}>
        <FocusGroup focusKey="dash:tools" className="row-actions">
          <GlassIconButton focusKey="dash:refresh" icon="refresh" label="Refresh" tip="Ask the server again now"
            onEnter={() => void snapshot.refetch()} testId="dash-refresh" />
        </FocusGroup>
      </PageHeader>
      <div className="acct-body acct-body-wide">
        {snapshot.error && !data ? <ErrorState error={snapshot.error} onRetry={() => void snapshot.refetch()} />
          : !data ? <DashboardSkeleton />
          : <>
            {snapshot.error && <p className="acct-note dash-stale" role="status" data-testid="dash-stale"><Icon name="alert" size={16} /> Couldn't reach the server just now; this is what it said {ago(data.generated_at)}.</p>}
            <dl className="dash-totals" data-testid="dash-totals">
              <div><dt>Watching</dt><dd>{streams.length}</dd></div>
              <div><dt>Converted here</dt><dd>{streams.filter((s) => s.mode === 'hls').length}</dd></div>
              <div><dt>Away from home</dt><dd>{data.sessions.filter((s) => s.at_home === false).length}</dd></div>
              <div><dt>Sources with problems</dt><dd data-tone={failing.length ? 'warn' : undefined}>{failing.length}</dd></div>
            </dl>
            <Sessions sessions={data.sessions} />
            <Sources sources={data.sources} openSources={() => go('/sources')} />
            <Problems data={data} />
          </>}
      </div>
    </div>
  )
}

function DashboardSkeleton() {
  return (
    <div className="dash-skeleton" data-testid="dash-skeleton" aria-busy="true" aria-label="Loading the dashboard">
      <Skeleton style={{ height: '4.5rem' }} />
      <Skeleton style={{ height: '10rem' }} />
      <Skeleton style={{ height: '8rem' }} />
    </div>
  )
}

function Sessions({ sessions }: { sessions: DashboardSession[] }) {
  return (
    <Section title="Watching now" meta={sessions.length || undefined} className="acct-group" testId="dash-sessions">
      {sessions.length === 0
        ? <Empty compact icon="play" title="Nobody is watching right now" hint="Streams show here while they play, with how each one reaches its screen." />
        : <FocusGroup focusKey="dash:sessions" className="acct-list" role="list" label="Watching now">
          {sessions.map((s) => <SessionRow key={s.id} s={s} />)}
        </FocusGroup>}
    </Section>
  )
}

function SessionRow({ s }: { s: DashboardSession }) {
  const title = s.title ?? 'A private title'
  const who = [s.user_name ?? 'Someone', s.profile_name && s.profile_name !== s.user_name ? s.profile_name : null].filter(Boolean).join(' · ')
  const device = s.device_label ?? (s.client === 'android_tv' ? 'TV' : s.client === 'web' ? 'Browser' : null)
  const where = s.address ? `${s.address}${s.at_home === true ? ' (home)' : s.at_home === false ? ' (away)' : ''}` : null
  const idle = s.idle_s != null && s.idle_s >= 15 ? `quiet for ${s.idle_s} s` : null
  return (
    <Focusable focusKey={`dash:s:${s.id}`} className="acct-row dash-row fx-flat" role="listitem"
      label={`${title}, ${who}, ${MODE[s.mode]}`} data-testid="dash-session" data={{ mode: s.mode }}>
      <span className="dash-icon" aria-hidden="true"><Icon name={s.mode === 'handoff' ? 'external' : s.kind === 'channel' ? 'tv' : 'play'} /></span>
      <span className="acct-row-main">
        <span className="acct-row-title">
          <strong>{title}</strong>
          <span className="ds-pill acct-pill dash-mode" data-mode={s.mode}>{MODE[s.mode]}</span>
          {s.at_home === false && <span className="ds-pill acct-pill" data-tone="warn">Away</span>}
        </span>
        <span className="acct-row-meta">{[who, device, s.source_name].filter(Boolean).join(' · ')}</span>
        <span className="acct-row-meta dash-delivery" data-testid="dash-delivery">{deliveryLine(s)}</span>
        <span className="acct-row-meta">{[where, `${s.mode === 'handoff' ? 'opened' : 'started'} ${ago(s.started_at)}`, idle].filter(Boolean).join(' · ')}</span>
      </span>
    </Focusable>
  )
}

function sourcePill(s: DashboardSource): { text: string; tone?: 'ok' | 'warn' } {
  if (!s.enabled) return { text: 'Off' }
  if (s.syncing || s.status === 'syncing') return { text: 'Syncing' }
  if (s.status === 'unauthenticated') return { text: 'Sign in again', tone: 'warn' }
  if (s.consecutive_failures > 1) return { text: `Failed ${s.consecutive_failures} times in a row`, tone: 'warn' }
  if (s.consecutive_failures === 1 || s.status === 'error') return { text: 'Last sync failed', tone: 'warn' }
  return { text: 'OK', tone: 'ok' }
}

function Sources({ sources, openSources }: { sources: DashboardSource[]; openSources: () => void }) {
  return (
    <Section title="Sources" meta={sources.length || undefined} className="acct-group" testId="dash-sources">
      {sources.length === 0
        ? <Empty compact icon="source" title="No sources connected" hint="Add Plex, Jellyfin, an IPTV provider or a playlist to see how each one is doing.">
          <FocusGroup><Button focusKey="dash:add-source" icon="plus" onEnter={openSources}>Open Sources</Button></FocusGroup>
        </Empty>
        : <FocusGroup focusKey="dash:sources" className="acct-list" role="list" label="Sources">
          {sources.map((s) => <SourceRow key={s.id} s={s} />)}
        </FocusGroup>}
    </Section>
  )
}

function SourceRow({ s }: { s: DashboardSource }) {
  const pill = sourcePill(s)
  const synced = s.last_sync ? `Synced ${ago(s.last_sync)}` : 'Never synced'
  const next = s.enabled && !s.syncing ? inTime(s.next_sync) : null
  const guide = s.epg.status ? `Guide ${s.epg.status === 'ok' ? 'refreshed' : 'failed'} ${ago(s.epg.finished_at ?? s.epg.started_at)}` : null
  const connections = s.max_connections ? `${s.connections_in_use} of ${s.max_connections} connections in use`
    : s.connections_in_use ? `${s.connections_in_use} connection${s.connections_in_use === 1 ? '' : 's'} in use` : null
  const problem = s.last_error ?? (s.catalog.status === 'error' ? s.catalog.message : null) ?? (s.epg.status === 'error' ? s.epg.message : null)
  return (
    <Focusable focusKey={`dash:src:${s.id}`} className="acct-row dash-row fx-flat" role="listitem"
      label={`${s.name}, ${pill.text}`} data-testid="dash-source" data={{ status: pill.tone ?? 'none' }}>
      <span className="dash-icon" aria-hidden="true"><Icon name={s.type === 'm3u' ? 'list' : 'source'} /></span>
      <span className="acct-row-main">
        <span className="acct-row-title">
          <strong>{s.name}</strong>
          <span className="ds-pill acct-pill" data-tone={pill.tone}>{pill.text}</span>
        </span>
        <span className="acct-row-meta">{[SOURCE_TYPE[s.type] ?? s.type, synced, next ? `next ${next}` : null].filter(Boolean).join(' · ')}</span>
        {(guide || connections) && <span className="acct-row-meta">{[guide, connections].filter(Boolean).join(' · ')}</span>}
        {problem && pill.tone === 'warn' && <span className="acct-row-meta dash-problem" data-testid="dash-source-error">{problem}</span>}
      </span>
    </Focusable>
  )
}

function Problems({ data }: { data: AdminDashboard }) {
  const errors = data.errors
  return (
    <Section title="Recent problems" meta={errors.length || undefined} className="acct-group" testId="dash-errors">
      {errors.length === 0
        ? <Empty compact icon="check" title="No warnings or errors" hint="Nothing has gone wrong since the server started. Problems show here as they are logged." />
        : <>
          <p className="acct-note">The last {data.errors_capacity} warnings and errors since the server started, newest first. Passwords, tokens and keys are taken out.{data.errors_dropped > 0 ? ` ${data.errors_dropped} older ones have been dropped.` : ''}</p>
          <FocusGroup focusKey="dash:errors" className="acct-list" label="Recent problems">
            {/* Counted from the oldest, so a row keeps its key (and stays open) when newer ones arrive above it. */}
            {errors.map((e, i) => <ProblemRow key={errors.length + data.errors_dropped - i} e={e} index={errors.length + data.errors_dropped - i} />)}
          </FocusGroup>
        </>}
    </Section>
  )
}

function ProblemRow({ e, index }: { e: DashboardError; index: number }) {
  const [open, setOpen] = useState(false)
  const context = Object.entries(e.context ?? {})
  const more = !!e.exception || context.length > 0
  return (
    <Focusable focusKey={`dash:e:${index}`} className="acct-row dash-row dash-error fx-flat" role={more ? 'button' : 'group'}
      aria={more ? { expanded: open } : undefined} label={`${LEVEL[e.level]}: ${e.message}`} data-testid="dash-error" data={{ level: e.level }}
      onEnter={more ? () => setOpen(!open) : undefined}>
      <span className="acct-row-main">
        <span className="acct-row-title">
          <span className="ds-pill acct-pill" data-tone={e.level === 'warning' ? undefined : 'warn'}>{LEVEL[e.level]}</span>
          <span className="dash-message">{e.message}</span>
        </span>
        <span className="acct-row-meta">{[e.logger, ago(e.at), e.count > 1 ? `${e.count} times in a row` : null].filter(Boolean).join(' · ')}</span>
        {open && <span className="dash-detail">
          {e.exception && <code>{e.exception}</code>}
          {context.length > 0 && <span className="acct-row-meta">{context.map(([k, v]) => `${k}: ${v}`).join(' · ')}</span>}
        </span>}
      </span>
      {more && <span className="acct-row-end"><Icon name={open ? 'up' : 'down'} size={18} /></span>}
    </Focusable>
  )
}
