import { delay, http, HttpResponse } from 'msw'
import type { components } from '../api/schema'
import { refusedWithout } from './people'

/**
 * The administrator's dashboard (GET /system/dashboard): two people watching (one stream converted here, one
 * played straight from its source), a title opened in another app, three sources (one failing) and a few
 * logged problems. A spec empties it with sessionStorage `mock.dashboard` = 'empty'.
 */
const B = '/api/v1'
type Snapshot = components['schemas']['AdminDashboard']
const run = (status: 'ok' | 'error' | null, minutesAgo: number, message: string | null = null, failures = 0) => ({
  status, message, consecutive_failures: failures,
  started_at: status ? new Date(Date.now() - minutesAgo * 60_000 - 40_000).toISOString() : null,
  finished_at: status ? new Date(Date.now() - minutesAgo * 60_000).toISOString() : null,
})

export function dashboardSnapshot(): Snapshot {
  const now = Date.now()
  const at = (minutes: number) => new Date(now - minutes * 60_000).toISOString()
  if (sessionStorage.getItem('mock.dashboard') === 'empty') {
    return { generated_at: new Date(now).toISOString(), sessions: [], sources: [], errors: [], errors_dropped: 0, errors_capacity: 200 }
  }
  return {
    generated_at: new Date(now).toISOString(),
    sessions: [
      {
        id: 'a1b2c3d4e5f60718', user_id: 'u1', user_name: 'Owner', profile_id: 'p1', profile_name: 'Owner',
        device_kind: 'android_tv', device_label: 'Living room TV', client: 'android_tv', content_id: 'm1', title: 'The Long Field',
        kind: 'movie', source_id: 's1', source_name: 'Plex', mode: 'hls', video: 'transcode', video_codec: 'h264',
        height: 1080, source_height: 2160, max_bitrate_kbps: 8000, handoff_service: null,
        address: '203.0.113.9', at_home: false, started_at: at(12), idle_s: 2,
      },
      {
        id: 'b2c3d4e5f6071829', user_id: 'u2', user_name: 'Guest', profile_id: 'p2', profile_name: 'Guest',
        device_kind: 'web', device_label: 'Firefox on Linux', client: 'web', content_id: 'ch1', title: 'BBC One HD',
        kind: 'channel', source_id: 's2', source_name: 'Panel', mode: 'direct', video: null, video_codec: null,
        height: null, source_height: null, max_bitrate_kbps: null, handoff_service: null,
        address: '192.168.1.20', at_home: true, started_at: at(3), idle_s: 4,
      },
      {
        id: 'c3d4e5f607182930', user_id: 'u3', user_name: 'Kids', profile_id: 'p3', profile_name: 'Kids',
        device_kind: 'web', device_label: 'Safari on iPad', client: 'web', content_id: 't9', title: 'Harbor Lights',
        kind: 'show', source_id: null, source_name: null, mode: 'handoff', video: null, video_codec: null,
        height: null, source_height: null, max_bitrate_kbps: null, handoff_service: 'netflix',
        address: '192.168.1.31', at_home: true, started_at: at(6), idle_s: null,
      },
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
]
