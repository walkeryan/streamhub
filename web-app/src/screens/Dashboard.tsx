import { useEffect, useState } from 'react'
import { Navigate } from 'react-router'
import { useQuery } from '@tanstack/react-query'
import { api, unwrap } from '../api/client'
import { useAccess } from '../api/me'
import { can } from '../lib/can'
import type { AdminDashboard, DashboardError, DashboardPerson, DashboardSession, DashboardSource } from '../api/types'
import { Button, Empty, ErrorState, Skeleton } from '../components/ui'
import { Icon } from '../components/Icon'
import { ConfirmStop, MessageDialog, type MessageTarget, type StopTarget } from '../components/OwnerControls'
import { GlassIconButton, PageHeader, Section } from '../ds'
import { FocusGroup, Focusable } from '../nav/Focusable'
import { useGo, useRestoreFocus } from '../nav/back'
import { doesFocusableExist, getCurrentFocusKey, setFocus } from '../nav/spatial'
import { STATUS, ago } from '../lib/people'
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
/** The service a stream comes from, in plain words. Both kinds of IPTV source read "IPTV". */
const SERVICE: Record<string, string> = { plex: 'Plex', jellyfin: 'Jellyfin', xtream: 'IPTV', m3u: 'IPTV' }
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

/** Where a stream comes from: "Plex", "IPTV (Panel)". The source's own name follows when it adds something. */
export function serviceLine(s: Pick<DashboardSession, 'source_type' | 'source_name'>): string | null {
  const service = s.source_type ? SERVICE[s.source_type] : undefined
  const name = s.source_name?.trim() || null
  if (!service) return name
  return name && name.toLowerCase() !== service.toLowerCase() ? `${service} (${name})` : service
}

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
 * The administrator's dashboard (system.manage): every person and what they stream now (from which service, on
 * which device, how it reaches them), with Stop stream and Send message; how every source is doing; and the
 * server's recent warnings and errors. Asks again every five seconds while it is open.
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
  const [message, setMessage] = useState<MessageTarget | null>(null)
  const [stop, setStop] = useState<StopTarget | null>(null)
  // After an action the page asks again at once.
  const acted = () => void snapshot.refetch()
  // A row can go while the cursor is on one of its buttons: its stream was stopped, or it ended by itself.
  // The cursor then goes to Refresh. Without this nothing has focus, and the arrow keys and a TV remote are dead.
  // This runs after the page has drawn the new answer, so the row is really gone when it looks.
  const drawn = snapshot.data
  useEffect(() => {
    const key = getCurrentFocusKey()
    if (drawn && key?.startsWith('dash:') && !doesFocusableExist(key)) setFocus('dash:refresh')
  }, [drawn])
  if (known && !allowed) return <Navigate to="/" replace />
  const data = snapshot.data
  const streams = data?.sessions.filter((s) => s.mode !== 'handoff') ?? []
  const failing = data?.sources.filter((s) => s.consecutive_failures > 0 || s.status === 'error' || s.status === 'unauthenticated') ?? []
  return (
    <div className="page-pad acct-page" data-testid="dashboard">
      <PageHeader title="Dashboard" meta={data ? `Updated ${ago(data.generated_at)}` : undefined}>
        <FocusGroup focusKey="dash:tools" className="row-actions">
          {data && <Button focusKey="dash:message-all" className="btn-chip" onEnter={() => setMessage({ everyone: true })} testId="dash-message-all">Message everyone</Button>}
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
            <People data={data} message={setMessage} stop={setStop} />
            <Sources sources={data.sources} openSources={() => go('/sources')} />
            <Problems data={data} />
          </>}
      </div>
      <MessageDialog target={message} onClose={() => setMessage(null)} onDone={acted} />
      <ConfirmStop target={stop} onClose={() => setStop(null)} onDone={acted} />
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

type Ask = { message: (t: MessageTarget) => void; stop: (t: StopTarget) => void }

type PersonGroup = { person: DashboardPerson; sessions: DashboardSession[]; gone?: boolean }

/**
 * Everyone, people who stream first (the longest-running stream at the top), then the rest by name as the server
 * lists them. A stream of a user who is not in the list (deleted a moment ago) still gets a row of its own
 * (`gone`), so every stream that is counted is also shown and can be stopped.
 */
export function peopleInOrder(people: DashboardPerson[], sessions: DashboardSession[]): PersonGroup[] {
  const rows: PersonGroup[] = people.map((person) => ({ person, sessions: sessions.filter((s) => s.user_id === person.user_id) }))
  const known = new Set(people.map((p) => p.user_id))
  for (const s of sessions) {
    if (known.has(s.user_id)) continue
    known.add(s.user_id)
    rows.push({
      person: { user_id: s.user_id, name: s.user_name ?? 'Someone', profile_id: null, status: 'active', last_seen_at: null, screens_open: 0 },
      sessions: sessions.filter((x) => x.user_id === s.user_id),
      gone: true,
    })
  }
  const since = (r: (typeof rows)[number]) => Math.min(...r.sessions.filter((s) => s.mode !== 'handoff').map((s) => Date.parse(s.started_at)))
  // Array.sort is stable: people who do not stream keep the server's order.
  return rows.sort((a, b) => {
    const x = since(a), y = since(b)
    return x === y ? 0 : x < y ? -1 : 1
  })
}

function People({ data, message, stop }: { data: AdminDashboard } & Ask) {
  const rows = peopleInOrder(data.people, data.sessions)
  return (
    <Section title="People" meta={rows.length || undefined} className="acct-group" testId="dash-people">
      {rows.length === 0
        ? <Empty compact icon="play" title="Nobody here yet" hint="Everyone with an account shows here, with what they are streaming now." />
        : <FocusGroup focusKey="dash:people" className="acct-list" role="list" label="People">
          {rows.map((r) => <PersonRow key={r.person.user_id} person={r.person} sessions={r.sessions} gone={r.gone} message={message} stop={stop} />)}
        </FocusGroup>}
    </Section>
  )
}

function PersonRow({ person: p, sessions, gone, message, stop }: { person: DashboardPerson; sessions: DashboardSession[]; gone?: boolean } & Ask) {
  const streams = sessions.filter((s) => s.mode !== 'handoff')
  const stoppable = streams.filter((s) => s.can_stop)
  // No account behind this row any more: there is nobody to message. Each stream keeps its own Stop button.
  const seen = gone ? 'No longer has an account' : p.screens_open > 0 ? `App open on ${p.screens_open} screen${p.screens_open === 1 ? '' : 's'}`
    : p.last_seen_at ? `Last seen ${ago(p.last_seen_at)}` : 'Never seen'
  const count = streams.length > 1 ? `${streams.length} streams` : null
  return (
    <div className="dash-person" role="listitem" data-testid="dash-person" data-streaming={streams.length > 0}>
      <div className="acct-row person-row">
        <span className="who">
          <span className="acct-row-title">
            <strong>{p.name}</strong>
            {streams.length > 0 ? <span className="ds-pill acct-pill" data-tone="ok">Streaming</span>
              : <span className="ds-pill acct-pill">Not streaming</span>}
            {p.status !== 'active' && <span className="ds-pill acct-pill" data-tone={p.status === 'suspended' ? 'warn' : undefined}>{STATUS[p.status] ?? p.status}</span>}
          </span>
          <span className="acct-row-meta" data-testid="dash-person-seen">{[count, seen].filter(Boolean).join(' · ')}</span>
        </span>
        {!gone && <span className="row-actions">
          <Button focusKey={`dash:p:${p.user_id}:msg`} className="btn-chip" label={`Send a message to ${p.name}`} testId="dash-message-person"
            onEnter={() => message({ user_id: p.user_id, name: p.name })}>Send message</Button>
          {stoppable.length > 0 && <Button focusKey={`dash:p:${p.user_id}:stop`} className="btn-chip" danger label={`Stop all of ${p.name}'s streams`} testId="dash-stop-person"
            onEnter={() => stop({ user_id: p.user_id, name: p.name })}>Stop all of their streams</Button>}
        </span>}
      </div>
      {sessions.length > 0 && <div className="dash-person-streams">
        {sessions.map((s) => <SessionRow key={s.id} s={s} message={message} stop={stop} />)}
      </div>}
    </div>
  )
}

function SessionRow({ s, message, stop }: { s: DashboardSession } & Ask) {
  const title = s.title ?? 'A private title'
  const who = [s.user_name ?? 'Someone', s.profile_name && s.profile_name !== s.user_name ? s.profile_name : null].filter(Boolean).join(' · ')
  const device = s.device_label ?? (s.client === 'android_tv' ? 'TV' : s.client === 'web' ? 'Browser' : null)
  const where = s.address ? `${s.address}${s.at_home === true ? ' (home)' : s.at_home === false ? ' (away)' : ''}` : null
  const idle = s.idle_s != null && s.idle_s >= 15 ? `quiet for ${s.idle_s} s` : null
  const screen = device ? `${who}'s ${device}` : `${who}'s screen`
  return (
    <div className="acct-row dash-row" role="group" aria-label={`${title}, ${who}, ${MODE[s.mode]}`} data-testid="dash-session" data-mode={s.mode}>
      <span className="dash-icon" aria-hidden="true"><Icon name={s.mode === 'handoff' ? 'external' : s.kind === 'channel' ? 'tv' : 'play'} /></span>
      <span className="acct-row-main">
        <span className="acct-row-title">
          <strong>{title}</strong>
          <span className="ds-pill acct-pill dash-mode" data-mode={s.mode}>{MODE[s.mode]}</span>
          {s.at_home === false && <span className="ds-pill acct-pill" data-tone="warn">Away</span>}
        </span>
        <span className="acct-row-meta" data-testid="dash-service">{[serviceLine(s), device].filter(Boolean).join(' · ')}</span>
        <span className="acct-row-meta dash-delivery" data-testid="dash-delivery">{deliveryLine(s)}</span>
        <span className="acct-row-meta">{[where, `${s.mode === 'handoff' ? 'opened' : 'started'} ${ago(s.started_at)}`, idle].filter(Boolean).join(' · ')}</span>
      </span>
      {s.can_stop && <span className="row-actions">
        <Button focusKey={`dash:s:${s.id}:msg`} className="btn-chip" label={`Send a message to ${screen}`} testId="dash-message-stream"
          onEnter={() => message({ stream_id: s.id, name: screen })}>Send message</Button>
        <Button focusKey={`dash:s:${s.id}:stop`} className="btn-chip" danger label={`Stop ${title} on ${screen}`} testId="dash-stop-stream"
          onEnter={() => stop({ stream: s, who: screen })}>Stop stream</Button>
      </span>}
    </div>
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
