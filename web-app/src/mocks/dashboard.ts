import { delay, http, HttpResponse } from 'msw'
import type { components } from '../api/schema'
import { refusedWithout } from './people'

/**
 * The administrator's dashboard (GET /system/dashboard): two people watching (one stream converted here, one
 * played straight from its source), a title opened in another app, three sources (one failing) and a few
 * logged problems, and everyone with an account (some of them idle). A spec empties it with sessionStorage
 * `mock.dashboard` = 'empty'. The owner's actions work on it: a stopped stream leaves the list until the page
 * is loaded again, a message answers how many screens are open. GET /inbox is empty unless a spec puts an Inbox
 * (JSON) in sessionStorage `mock.inbox`, which is then served once.
 */
const B = '/api/v1'
type Snapshot = components['schemas']['AdminDashboard']
type Inbox = components['schemas']['Inbox']
/** Streams the owner stopped on this page. */
const stopped = new Set<string>()
const fail = (status: number, code: string, message: string) => HttpResponse.json({ code, message }, { status })
const run = (status: 'ok' | 'error' | null, minutesAgo: number, message: string | null = null, failures = 0) => ({
  status, message, consecutive_failures: failures,
  started_at: status ? new Date(Date.now() - minutesAgo * 60_000 - 40_000).toISOString() : null,
  finished_at: status ? new Date(Date.now() - minutesAgo * 60_000).toISOString() : null,
})

export function dashboardSnapshot(): Snapshot {
  const now = Date.now()
  const at = (minutes: number) => new Date(now - minutes * 60_000).toISOString()
  if (sessionStorage.getItem('mock.dashboard') === 'empty') {
    return {
      generated_at: new Date(now).toISOString(), sessions: [], sources: [], errors: [], errors_dropped: 0, errors_capacity: 200,
      people: [{ user_id: 'u1', name: 'Owner', profile_id: 'p1', status: 'active', last_seen_at: at(0), screens_open: 1 }],
    }
  }
  const sessions: Snapshot['sessions'] = [
      {
        id: 'a1b2c3d4e5f60718', user_id: 'u1', user_name: 'Owner', profile_id: 'p1', profile_name: 'Owner',
        device_kind: 'android_tv', device_label: 'Living room TV', client: 'android_tv', content_id: 'm1', title: 'The Long Field',
        kind: 'movie', source_id: 's1', source_name: 'Plex', source_type: 'plex', can_stop: true, mode: 'hls', video: 'transcode', video_codec: 'h264',
        height: 1080, source_height: 2160, max_bitrate_kbps: 8000, handoff_service: null,
        address: '203.0.113.9', at_home: false, started_at: at(12), idle_s: 2,
      },
      {
        id: 'b2c3d4e5f6071829', user_id: 'u2', user_name: 'Guest', profile_id: 'p2', profile_name: 'Guest',
        device_kind: 'web', device_label: 'Firefox on Linux', client: 'web', content_id: 'ch1', title: 'BBC One HD',
        kind: 'channel', source_id: 's2', source_name: 'Panel', source_type: 'xtream', can_stop: true, mode: 'direct', video: null, video_codec: null,
        height: null, source_height: null, max_bitrate_kbps: null, handoff_service: null,
        address: '192.168.1.20', at_home: true, started_at: at(3), idle_s: 4,
      },
      {
        id: 'c3d4e5f607182930', user_id: 'u3', user_name: 'Kids', profile_id: 'p3', profile_name: 'Kids',
        device_kind: 'web', device_label: 'Safari on iPad', client: 'web', content_id: 't9', title: 'Harbor Lights',
        kind: 'show', source_id: null, source_name: null, source_type: null, can_stop: false, mode: 'handoff', video: null, video_codec: null,
        height: null, source_height: null, max_bitrate_kbps: null, handoff_service: 'netflix',
        address: '192.168.1.31', at_home: true, started_at: at(6), idle_s: null,
      },
  ]
  return {
    generated_at: new Date(now).toISOString(),
    sessions: sessions.filter((s) => !stopped.has(s.id)),
    // Every user, by name: two who stream, one with a title open in another app, and three who play nothing.
    people: [
      { user_id: 'u2', name: 'Guest', profile_id: 'p2', status: 'active', last_seen_at: at(0), screens_open: 1 },
      { user_id: 'u7', name: 'Junko Hale', profile_id: null, status: 'pending', last_seen_at: null, screens_open: 0 },
      { user_id: 'u3', name: 'Kids', profile_id: 'p3', status: 'active', last_seen_at: at(6), screens_open: 0 },
      { user_id: 'u1', name: 'Owner', profile_id: 'p1', status: 'active', last_seen_at: at(0), screens_open: 2 },
      { user_id: 'u4', name: 'Priya', profile_id: 'p4', status: 'active', last_seen_at: at(60 * 50), screens_open: 0 },
      { user_id: 'u6', name: 'Theo Okafor', profile_id: 'p6', status: 'suspended', last_seen_at: at(60 * 24 * 12), screens_open: 0 },
    ],
    sources: [
      {
        id: 's1', name: 'Plex', type: 'plex', enabled: true, status: 'ok', syncing: false, last_sync: at(50),
        next_sync: new Date(now + 310 * 60_000).toISOString(), last_error: null, catalog: run('ok', 50), epg: run(null, 0),
        consecutive_failures: 0, connections_in_use: 1, max_connections: null,
      },
      {
        id: 's2', name: 'Panel', type: 'xtream', enabled: true, status: 'error', syncing: false, last_sync: at(400),
        next_sync: at(40), last_error: 'Source answered 401 for player_api.php?username=***&password=***',
        catalog: run('error', 20, 'Source answered 401', 3), epg: run('ok', 400), consecutive_failures: 3,
        connections_in_use: 1, max_connections: 2,
      },
      {
        id: 's3', name: 'Free channels', type: 'm3u', enabled: false, status: 'ok', syncing: false, last_sync: at(60 * 30),
        next_sync: null, last_error: null, catalog: run('ok', 60 * 30), epg: run(null, 0), consecutive_failures: 0,
        connections_in_use: 0, max_connections: null,
      },
    ],
    errors: [
      {
        at: at(1), level: 'error', logger: 'app.services.sync', message: 'Catalog sync of Panel failed: Source answered 401',
        exception: 'SourceAuthError: Source answered 401 for player_api.php?username=***&password=***', context: { source: 's2' }, count: 3,
      },
      { at: at(9), level: 'warning', logger: 'app.proxy.stream_proxy', message: 'Upstream closed the stream after 41 s; reconnecting', exception: null, context: {}, count: 1 },
      { at: at(95), level: 'warning', logger: 'app.services.epg', message: 'Guide for 12 channels had no programmes', exception: null, context: {}, count: 1 },
    ],
    errors_dropped: 0,
    errors_capacity: 200,
  }
}

export const dashboardHandlers = [
  http.get(`${B}/system/dashboard`, async ({ request }) => {
    const refused = refusedWithout(request, 'system.manage')
    if (refused) return refused
    await delay(80)
    return HttpResponse.json(dashboardSnapshot(), { headers: { 'Cache-Control': 'private, no-store' } })
  }),
  http.post(`${B}/system/streams/:id/stop`, ({ request, params }) => {
    const refused = refusedWithout(request, 'system.manage')
    if (refused) return refused
    const stream = dashboardSnapshot().sessions.find((s) => s.id === params.id && s.can_stop)
    if (!stream) return fail(404, 'stream_not_found', 'No such stream')
    stopped.add(stream.id)
    return HttpResponse.json({ stopped: 1 })
  }),
  http.post(`${B}/system/users/:id/streams/stop`, ({ request, params }) => {
    const refused = refusedWithout(request, 'system.manage')
    if (refused) return refused
    const snapshot = dashboardSnapshot()
    if (!snapshot.people.some((p) => p.user_id === params.id)) return fail(404, 'not_found', 'Not found')
    const theirs = snapshot.sessions.filter((s) => s.user_id === params.id && s.can_stop)
    for (const s of theirs) stopped.add(s.id)
    return HttpResponse.json({ stopped: theirs.length })
  }),
  http.post(`${B}/system/messages`, async ({ request }) => {
    const refused = refusedWithout(request, 'system.manage')
    if (refused) return refused
    const body = (await request.json()) as components['schemas']['OwnerMessageRequest']
    const text = typeof body.text === 'string' ? body.text.trim() : ''
    if (!text || text.length > 200 || (body.user_id && body.stream_id)) return fail(422, 'validation_error', 'Invalid message')
    const snapshot = dashboardSnapshot()
    const person = body.user_id ? snapshot.people.find((p) => p.user_id === body.user_id) : null
    if (body.user_id && !person) return fail(404, 'not_found', 'Not found')
    if (body.stream_id && !snapshot.sessions.some((s) => s.id === body.stream_id && s.can_stop)) return fail(404, 'stream_not_found', 'No such stream')
    const screens = person ? person.screens_open : body.stream_id ? 1 : snapshot.people.reduce((n, p) => n + p.screens_open, 0)
    return HttpResponse.json({ id: 'mock0000message1', expires_at: new Date(Date.now() + 120_000).toISOString(), screens })
  }),
  http.get(`${B}/inbox`, () => {
    let inbox: Inbox = { poll_s: 10, messages: [], stopped: [] }
    const waiting = sessionStorage.getItem('mock.inbox')
    if (waiting) {
      sessionStorage.removeItem('mock.inbox')
      try { inbox = { ...inbox, ...(JSON.parse(waiting) as Partial<Inbox>) } } catch { /* a spec wrote something else: nothing waits */ }
    }
    return HttpResponse.json(inbox, { headers: { 'Cache-Control': 'private, no-store' } })
  }),
]
