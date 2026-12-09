import { expect, test, type Page } from '@playwright/test'
import { signIn } from './helpers'

// Chromecast: Google's sender library is stood in for by a fake with one device, "Living Room TV".
const FILM = 'tmdb:movie:110'

type Fake = { loads: { url: string; type: string; currentTime?: number; title?: string }[]; seeks: number[]; picks: number; finish: () => void }

async function fakeCast(page: Page, { devices = true } = {}) {
  await page.addInitScript((devices) => {
    type Loaded = { contentId: string; contentType: string; metadata?: { title?: string } }
    const w = window as unknown as Record<string, unknown> & { chrome?: Record<string, unknown> }
    const fake = { loads: [] as unknown[], seeks: [] as number[], picks: 0, finish: () => undefined as void }
    w.__fakeCast = fake
    const hear: (() => void)[] = []
    const fire = () => hear.forEach((h) => h())
    const player = { isConnected: false, isMediaLoaded: false, isPaused: false, playerState: null as string | null, currentTime: 0, duration: 0, mediaInfo: null as unknown }
    const media = { idleReason: null as string | null, playerState: 'PLAYING' }
    let session: unknown = null
    const made = {
      getCastDevice: () => ({ friendlyName: 'Living Room TV' }),
      getMediaSession: () => (player.isMediaLoaded ? media : null),
      loadMedia: async (request: { media: Loaded; currentTime?: number }) => {
        fake.loads.push({ url: request.media.contentId, type: request.media.contentType, currentTime: request.currentTime, title: request.media.metadata?.title })
        Object.assign(player, { isMediaLoaded: true, isPaused: false, playerState: 'PLAYING', currentTime: request.currentTime ?? 0, duration: 30, mediaInfo: request.media })
        media.idleReason = null
        fire()
        return undefined
      },
    }
    const unload = (reason: string) => {
      media.idleReason = reason
      Object.assign(player, { isMediaLoaded: false, playerState: 'IDLE', mediaInfo: null })
      fire()
    }
    fake.finish = () => { player.currentTime = 30; fire(); unload('FINISHED') }
    const context = {
      setOptions: () => undefined,
      getCastState: () => (session ? 'CONNECTED' : devices ? 'NOT_CONNECTED' : 'NO_DEVICES_AVAILABLE'),
      getCurrentSession: () => session,
      requestSession: async () => { fake.picks += 1; session = made; player.isConnected = true; fire(); return undefined },
      endCurrentSession: () => { session = null; Object.assign(player, { isConnected: false, isMediaLoaded: false, mediaInfo: null }); fire() },
      addEventListener: (_type: string, handler: () => void) => { hear.push(handler) },
    }
    w.cast = {
      framework: {
        CastContext: { getInstance: () => context },
        RemotePlayer: function () { return player },
        RemotePlayerController: function () {
          return {
            playOrPause: () => { player.isPaused = !player.isPaused; player.playerState = player.isPaused ? 'PAUSED' : 'PLAYING'; fire() },
            stop: () => unload('CANCELLED'),
            seek: () => { fake.seeks.push(player.currentTime); fire() },
            addEventListener: (_type: string, handler: () => void) => { hear.push(handler) },
          }
        },
        CastContextEventType: { CAST_STATE_CHANGED: 'caststatechanged', SESSION_STATE_CHANGED: 'sessionstatechanged' },
        RemotePlayerEventType: { ANY_CHANGE: 'anyChanged' },
        CastState: { NO_DEVICES_AVAILABLE: 'NO_DEVICES_AVAILABLE', NOT_CONNECTED: 'NOT_CONNECTED', CONNECTING: 'CONNECTING', CONNECTED: 'CONNECTED' },
      },
    }
    w.chrome = w.chrome ?? {}
    w.chrome.cast = {
      AutoJoinPolicy: { ORIGIN_SCOPED: 'origin_scoped' },
      Image: function (this: { url: string }, url: string) { this.url = url },
      media: {
        DEFAULT_MEDIA_RECEIVER_APP_ID: 'CC1AD845',
        StreamType: { BUFFERED: 'BUFFERED', LIVE: 'LIVE' },
        MediaInfo: function (this: Record<string, unknown>, contentId: string, contentType: string) { this.contentId = contentId; this.contentType = contentType },
        GenericMediaMetadata: function () { /* fields are set by the app */ },
        LoadRequest: function (this: Record<string, unknown>, media: unknown) { this.media = media },
      },
    }
  }, devices)
}
const fake = (page: Page) => page.evaluate(() => { const f = (window as unknown as { __fakeCast: Fake }).__fakeCast; return { loads: f.loads, seeks: f.seeks, picks: f.picks } })

async function progressReports(page: Page) {
  const seen: { id: string; state: string; position_ms: number; duration_ms: number | null }[] = []
  page.on('request', (r) => { if (r.url().endsWith('/playback/progress') && r.method() === 'POST') seen.push(r.postDataJSON()) })
  return seen
}

test('a film plays on the Chromecast chosen in the Play on… sheet, and this browser is its remote', async ({ page }) => {
  await fakeCast(page)
  const reports = await progressReports(page)
  await signIn(page)
  await page.goto(`/title/${encodeURIComponent(FILM)}`)
  await page.getByTestId('title-play').click({ button: 'right' })
  const row = page.getByTestId('play-on-chromecast')
  await expect(row).toContainText('Chromecast')
  await row.click()

  // The device was given an address it can fetch by itself, and nothing started here.
  const bar = page.getByTestId('chromecast-bar')
  await expect(bar).toContainText('Living Room TV')
  await expect(page.getByTestId('play-on-sheet')).toHaveCount(0)
  await expect(page).not.toHaveURL(/\/play\//)
  await expect.poll(async () => (await fake(page)).loads.length).toBe(1)
  const load = (await fake(page)).loads[0]!
  expect(load.url).toMatch(/^http:\/\/localhost:\d+\/mock\//)
  expect(load.title).toBeTruthy()
  await expect(page.getByTestId('chromecast-title')).toHaveText(load.title!)
  await expect(bar).toHaveAttribute('data-state', 'playing')

  // Pause is said to the device and kept as the place to resume.
  await page.getByTestId('chromecast-toggle').click()
  await expect(page.getByTestId('chromecast-status')).toContainText('Paused')
  await expect.poll(() => reports.some((r) => r.id === FILM && r.state === 'paused')).toBe(true)

  await page.getByTestId('chromecast-forward').click()
  await expect.poll(async () => (await fake(page)).seeks.length).toBe(1)
  expect((await fake(page)).seeks[0]).toBeGreaterThanOrEqual(10)

  // Connected: the sheet names the device, and choosing it again asks nothing.
  await page.getByTestId('title-play').click({ button: 'right' })
  await expect(page.getByTestId('play-on-chromecast')).toContainText('Living Room TV')
  await page.keyboard.press('Escape')

  // The film ends on the device: it is marked watched to the end.
  await page.evaluate(() => (window as unknown as { __fakeCast: Fake }).__fakeCast.finish())
  await expect(page.getByTestId('chromecast-status')).toHaveText('Nothing playing')
  await expect.poll(() => reports.some((r) => r.state === 'stopped' && r.duration_ms != null && r.position_ms === r.duration_ms)).toBe(true)

  await page.getByTestId('chromecast-disconnect').click()
  await expect(bar).toHaveCount(0)
  expect((await fake(page)).picks).toBe(1)
})

test('from the player, the Chromecast takes over where this device was and this device pauses', async ({ page }) => {
  await fakeCast(page)
  await signIn(page)
  await page.goto(`/play/${encodeURIComponent(FILM)}`)
  await expect(page.locator('video')).toHaveJSProperty('paused', false)
  await page.mouse.move(400, 300)
  await page.getByTestId('player-play-on').click()
  await page.getByTestId('play-on-chromecast').click()
  await expect.poll(async () => (await fake(page)).loads.length).toBe(1)
  await expect(page.locator('video')).toHaveJSProperty('paused', true)
})

test('no Chromecast row when the browser finds no Cast device', async ({ page }) => {
  await fakeCast(page, { devices: false })
  await signIn(page)
  await page.goto(`/title/${encodeURIComponent(FILM)}`)
  await page.getByTestId('title-play').click({ button: 'right' })
  await expect(page.getByTestId('play-on-here')).toBeVisible()
  await expect(page.getByTestId('play-on-empty')).toBeVisible()
  await expect(page.getByTestId('play-on-chromecast')).toHaveCount(0)
})
