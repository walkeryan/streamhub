import { expect, test, type Browser, type BrowserContextOptions, type Page } from '@playwright/test'

// The same Android app on a phone or a tablet (a Galaxy Z Fold folded or open): capabilities() says
// host "phone" or "tablet" and native_playback false. The page then wears the touch layouts a phone's
// browser gets and plays in its own player, telling the app with web_player messages. The TV's shell
// (tests/shell.spec.ts) is unchanged by any of this.
const FILM = 'tmdb:movie:110'
const SHOTS = process.env.STREAMHUB_TOUCH_SHOTS

// Fold 5 sizes in CSS px: the cover screen, and the inner screen open.
const PHONE_PORTRAIT = { viewport: { width: 344, height: 882 }, hasTouch: true, isMobile: true, deviceScaleFactor: 2.625 }
const PHONE_LANDSCAPE = { viewport: { width: 882, height: 344 }, hasTouch: true, isMobile: true, deviceScaleFactor: 2.625 }
const FOLD_INNER = { viewport: { width: 882, height: 1104 }, hasTouch: true, isMobile: true, deviceScaleFactor: 2.05 }

type Shell = { plays: string[]; messages: string[]; prepares: string[]; signedOut: string[] }
const shellState = (page: Page) => page.evaluate(() => (window as unknown as { __shell: Shell }).__shell)
const webPlayerMessages = async (page: Page) =>
  (await shellState(page)).messages.map((m) => JSON.parse(m) as { kind: string; active?: boolean; playing?: boolean }).filter((m) => m.kind === 'web_player')

async function open(browser: Browser, options: BrowserContextOptions, host: 'phone' | 'tablet' = 'phone') {
  const context = await browser.newContext(options)
  const page = await context.newPage()
  const resolves: string[] = []
  page.on('request', (r) => { if (new URL(r.url()).pathname.endsWith('/playback/resolve')) resolves.push(r.url()) })
  await page.addInitScript((host) => {
    const profile = { id: 'p2', name: 'Guest', avatar: null, is_admin: false, theme_id: 'midnight', languages: ['eng'], has_pin: false, kids: false, disclaimer_accepted_version: '1.0' }
    sessionStorage.setItem('mock.accepted', JSON.stringify(['p1', 'p2', 'p3']))
    if (!localStorage.getItem('sh.session.v1')) localStorage.setItem('sh.session.v1', JSON.stringify({ access: 'mock-access-p2', refresh: 'mock-refresh-p2', profile }))
    const state: Shell = { plays: [], messages: [], prepares: [], signedOut: [] }
    const w = window as unknown as { __shell: Shell; StreamHubTV: unknown }
    w.__shell = state
    w.StreamHubTV = {
      play: (json: string) => { state.plays.push(json); return true },
      prepare: (json: string) => { state.prepares.push(json); return true },
      signedOut: (reason: string) => { state.signedOut.push(reason) },
      capabilities: () => JSON.stringify({ bridge: 1, shell: '1.10.0', host, native_playback: false, mini_player: false, voice_search: true }),
      deliverToken: () => undefined,
      message: (json: string) => { state.messages.push(json); return true },
      openNative: () => true,
      // The app sets these on <html> from the system bars (TouchShell.kt safeAreaScript).
    }
    document.addEventListener('DOMContentLoaded', () => {
      const s = document.documentElement.style
      s.setProperty('--shell-inset-top', '28px'); s.setProperty('--shell-inset-bottom', '20px')
    })
  }, host)
  return { context, page, resolves }
}

async function shot(page: Page, name: string) {
  if (SHOTS) await page.screenshot({ path: `${SHOTS}/${name}.png` })
}

test('phone, portrait: the phone layout with its bottom bar, at the device width, no TV focus ring', async ({ browser }) => {
  const { context, page } = await open(browser, PHONE_PORTRAIT)
  await page.goto('/')
  await expect(page.getByTestId('home')).toBeVisible()
  const root = page.locator('html')
  await expect(root).toHaveAttribute('data-shell', 'android-touch')
  await expect(root).toHaveAttribute('data-shell-host', 'phone')
  await expect(root).toHaveAttribute('data-layout', 'phone')
  await expect(root).toHaveAttribute('data-input', 'touch')
  expect(await page.locator('meta[name="viewport"]').getAttribute('content')).toBe('width=device-width, initial-scale=1, viewport-fit=cover')
  expect(await page.evaluate(() => window.innerWidth)).toBe(344)
  // The bottom bar sits above the navigation bar the app reported.
  const bar = (await page.getByTestId('rail').boundingBox())!
  expect(bar.y + bar.height).toBeLessThanOrEqual(882)
  expect(await page.getByTestId('rail').evaluate((el) => parseFloat(getComputedStyle(el).paddingBottom))).toBeGreaterThanOrEqual(20)
  await shot(page, 'phone-portrait-home')
  await page.goto(`/title/${encodeURIComponent(FILM)}`)
  await expect(page.getByTestId('title-play')).toBeVisible()
  // Nothing is prepared for a TV's player that this device does not use.
  await page.waitForTimeout(600)
  expect((await shellState(page)).prepares).toEqual([])
  await shot(page, 'phone-portrait-title')
  await context.close()
})

test('phone: Play opens the web player, the app is told it is full screen and playing, and told when it closes', async ({ browser }) => {
  const { context, page, resolves } = await open(browser, PHONE_PORTRAIT)
  await page.goto(`/title/${encodeURIComponent(FILM)}`)
  await page.getByTestId('title-play').tap()
  await expect(page.getByTestId('player')).toBeVisible()
  // No hand-off to the TV's player: this page resolves and plays the title itself.
  expect((await shellState(page)).plays).toEqual([])
  await expect.poll(() => resolves.length).toBeGreaterThan(0)
  await expect.poll(async () => (await webPlayerMessages(page)).some((m) => m.active === true)).toBe(true)
  // The app turns the screen and hides the bars: this player offers neither full screen nor picture-in-picture.
  await expect(page.getByRole('button', { name: 'Full screen' })).toHaveCount(0)
  await expect(page.getByTestId('player-pip')).toHaveCount(0)
  await page.waitForTimeout(400)
  await shot(page, 'phone-portrait-player')
  // Back (the system gesture) closes what the player shows, then leaves it for the title page.
  await expect.poll(async () => {
    if (await page.getByTestId('player').count()) expect(await page.evaluate(() => window.streamhubShell!.back())).toBe(true)
    return page.getByTestId('player').count()
  }, { intervals: [400] }).toBe(0)
  await expect(page).toHaveURL(new RegExp(`/title/${encodeURIComponent(FILM)}`))
  await expect.poll(async () => (await webPlayerMessages(page)).at(-1)).toEqual({ v: 1, kind: 'web_player', active: false, playing: false })
  await context.close()
})

test('phone: Back goes back through the pages, then says no at home (the app goes to the background)', async ({ browser }) => {
  const { context, page } = await open(browser, PHONE_PORTRAIT)
  await page.goto('/')
  await expect(page.getByTestId('home')).toBeVisible()
  await page.goto(`/title/${encodeURIComponent(FILM)}`)
  await expect(page.getByTestId('title-play')).toBeVisible()
  expect(await page.evaluate(() => window.streamhubShell!.back())).toBe(true)
  await expect(page.getByTestId('home')).toBeVisible()
  let answer = true
  for (let i = 0; i < 3 && answer; i++) answer = await page.evaluate(() => window.streamhubShell!.back())
  expect(answer).toBe(false)
  await context.close()
})

test('phone: Settings offers Watch on a TV and the app\'s own settings, not phone control of this device', async ({ browser }) => {
  const { context, page } = await open(browser, PHONE_PORTRAIT)
  await page.goto('/settings')
  // A phone's Settings opens on its list of sections; the TV controls are in Profile.
  await page.getByTestId('tab-profiles').click()
  const panel = page.getByTestId('profile-tv-controls')
  await expect(panel).toBeVisible()
  await expect(panel).toContainText('Watch on a TV')
  await expect(panel).not.toContainText('Phone control for this TV')
  await expect(page.getByTestId('tv-settings')).toHaveText('App settings')
  await context.close()
})

test('phone, landscape: the wider touch layout with its menu drawer', async ({ browser }) => {
  const { context, page } = await open(browser, PHONE_LANDSCAPE)
  await page.goto('/')
  await expect(page.getByTestId('home')).toBeVisible()
  await expect(page.locator('html')).toHaveAttribute('data-layout', 'tablet')
  await expect(page.locator('html')).toHaveAttribute('data-nav', 'drawer')
  await shot(page, 'phone-landscape-home')
  await page.goto(`/title/${encodeURIComponent(FILM)}`)
  await page.getByTestId('title-play').tap()
  await expect(page.getByTestId('player')).toBeVisible()
  await page.waitForTimeout(400)
  await shot(page, 'phone-landscape-player')
  await context.close()
})

test('Fold, open: the tablet layout, its drawer opening from the menu button', async ({ browser }) => {
  const { context, page } = await open(browser, FOLD_INNER)
  await page.goto('/')
  await expect(page.getByTestId('home')).toBeVisible()
  await expect(page.locator('html')).toHaveAttribute('data-layout', 'tablet')
  await expect(page.locator('html')).toHaveAttribute('data-nav', 'drawer')
  await shot(page, 'fold-inner-home')
  await page.getByTestId('nav-more').tap()
  await expect(page.getByTestId('nav-panel')).toBeVisible()
  await shot(page, 'fold-inner-drawer')
  await context.close()
})

test('a tablet host gets the same touch layouts', async ({ browser }) => {
  const { context, page } = await open(browser, { viewport: { width: 1280, height: 800 }, hasTouch: true, isMobile: true }, 'tablet')
  await page.goto('/')
  await expect(page.getByTestId('home')).toBeVisible()
  await expect(page.locator('html')).toHaveAttribute('data-shell-host', 'tablet')
  await expect(page.locator('html')).toHaveAttribute('data-layout', 'tablet')
  await expect(page.locator('html')).toHaveAttribute('data-nav', 'side')
  await context.close()
})
