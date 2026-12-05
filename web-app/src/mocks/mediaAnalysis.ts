import { delay, http, HttpResponse } from 'msw'
import type { components } from '../api/schema'
import { refusedWithout } from './people'

/**
 * The hub's background scrub previews and intro detection (GET /settings/media_analysis), and the two
 * switches in /settings that turn them on and off. The switches are kept for the tab, like the other
 * fixtures a spec changes; the work moves on a little at every look, as a busy hub's would.
 */
const B = '/api/v1'
const KEY = 'mock.media_analysis'
type Switches = { scrub_previews: boolean; intro_detection: boolean }

export function analysisSwitches(): Switches {
  try { return { scrub_previews: true, intro_detection: true, ...(JSON.parse(sessionStorage.getItem(KEY) ?? '{}') as Partial<Switches>) } } catch { return { scrub_previews: true, intro_detection: true } }
}
/** Takes the two switches out of a PATCH /settings body, keeps them, and gives back the rest. */
export function takeAnalysisSwitches(body: Record<string, unknown>): Record<string, unknown> {
  const { scrub_previews, intro_detection, ...rest } = body
  const next = { ...analysisSwitches() }
  if (typeof scrub_previews === 'boolean') next.scrub_previews = scrub_previews
  if (typeof intro_detection === 'boolean') next.intro_detection = intro_detection
  sessionStorage.setItem(KEY, JSON.stringify(next))
  return rest
}

const RUNNING = [
  { kind: 'previews' as const, title: 'The Long Field' },
  { kind: 'intro' as const, title: 'Harbor Lights · S2 E4' },
  { kind: 'previews' as const, title: 'Quiet Signals' },
  { kind: 'intro' as const, title: 'Harbor Lights · S2 E5' },
]
let looks = 0

export function mediaAnalysisStatus(): components['schemas']['MediaAnalysisStatus'] {
  const on = analysisSwitches()
  // A few titles finish between looks while a kind is on, never past what was queued.
  const step = Math.min(looks++, 30)
  const moved = (queued: number, enabled: boolean) => (enabled ? Math.min(queued, step) : 0)
  const pq = moved(38, on.scrub_previews), iq = moved(52, on.intro_detection)
  const job = RUNNING[step % RUNNING.length]!
  const running = (job.kind === 'previews' ? on.scrub_previews : on.intro_detection) ? job : null
  const now = Date.now()
  return {
    available: true,
    fingerprint: 'chromaprint',
    previews: { enabled: on.scrub_previews, states: { done: 214 + pq, queued: 38 - pq, running: running?.kind === 'previews' ? 1 : 0, failed: 3, skipped: 61 } },
    intro: { enabled: on.intro_detection, states: { done: 486 + iq, queued: 52 - iq, running: running?.kind === 'intro' ? 1 : 0, fingerprinted: 9, failed: 2, skipped: 140 } },
    running: running && { ...running, started_at: new Date(now - 47_000).toISOString() },
    cache_bytes: Math.round((1.2 + step * 0.004) * 1024 ** 3),
    cache_max_bytes: 2 * 1024 ** 3,
    recent_failures: [
      { kind: 'previews', error: 'The file could not be read past 41 minutes', at: new Date(now - 26 * 60_000).toISOString() },
      { kind: 'intro', error: 'Too little audio in common with the rest of the season', at: new Date(now - 3 * 3600_000).toISOString() },
      { kind: 'previews', error: 'The source stopped answering', at: new Date(now - 20 * 3600_000).toISOString() },
    ],
  }
}

export const mediaAnalysisHandlers = [
  http.get(`${B}/settings/media_analysis`, async ({ request }) => {
    const refused = refusedWithout(request, 'system.manage')
    if (refused) return refused
    await delay(120)
    return HttpResponse.json(mediaAnalysisStatus())
  }),
]
