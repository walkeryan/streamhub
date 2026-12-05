import { expect, test, type Page } from '@playwright/test'
import { openMore } from './helpers'

// Inside the Android TV app (a fake window.StreamHubTV here, added before the page loads, as the TV's
// WebView does) the web app is the whole interface and the TV's own player plays.
const FILM = 'tmdb:movie:110'

declare global {
  interface Window { streamhubShell?: { back: () => boolean; token: (id: string, rejected: string | null) => void; playbackEnded: () => void } }
}

type Shell = { plays: string[]; signedOut: string[]; tokens: Array<{ id: string; json: string }>; accept: boolean }
const shellState = (page: Page) => page.evaluate(() => (window as unknown as { __shell: Shell }).__shell)

async function enter(page: Page, { bridge = true, session = true }: { bridge?: boolean; session?: boolean } = {}) {
  const resolves: string[] = []
  page.on('request', (r) => { if (new URL(r.url()).pathname.endsWith('/playback/resolve')) resolves.push(r.url()) })
  await page.addInitScript(({ bridge, session }) => {
    const profile = { id: 'p2', name: 'Guest', avatar: null, is_admin: false, theme_id: 'midnight', languages: ['eng'], has_pin: false, kids: false, disclaimer_accepted_version: '1.0' }
    sessionStorage.setItem('mock.accepted', JSON.stringify(['p1', 'p2', 'p3']))
    if (session && !localStorage.getItem('sh.session.v1')) localStorage.setItem('sh.session.v1', JSON.stringify({ access: 'mock-access-p2', refresh: 'mock-refresh-p2', profile }))
    if (!bridge) return
    const state: Shell = { plays: [], signedOut: [], tokens: [], accept: sessionStorage.getItem('test.refuse') !== '1' }
    const w = window as unknown as { __shell: Shell; StreamHubTV: unknown }
    w.__shell = state
    w.StreamHubTV = {
      play: (json: string) => { state.plays.push(json); return state.accept },
      signedOut: (reason: string) => { state.signedOut.push(reason) },
      capabilities: () => JSON.stringify({ bridge: 1, shell: '1.2.0', native_playback: true }),
      deliverToken: (id: string, json: string) => { state.tokens.push({ id, json }) },
    }
  }, { bridge, session })
  return resolves
}

test('Play hands the title to the TV with what the web player would have used, and no web player starts', async ({ page }) => {
  const resolves = await enter(page)
  await page.goto(`/title/${encodeURIComponent(FILM)}`)
  await expect(page.getByTestId('title-play')).toBeVisible()
  await expect(page.locator('html')).toHaveAttribute('data-shell', 'android-tv')
  await page.getByTestId('title-play').click()
  await expect.poll(async () => (await shellState(page)).plays.length).toBe(1)
  const play = JSON.parse((await shellState(page)).plays[0]!)
  expect(play).toMatchObject({ v: 1, kind: 'title', id: FILM })
  expect(play.url).toBeUndefined()
  // The page stays where it was: same screen, the Play button still focused, no player, no resolve of its own.
  await expect(page).toHaveURL(new RegExp(`/title/${encodeURIComponent(FILM)}`))
  await expect(page.getByTestId('player')).toHaveCount(0)
  await expect(page.getByTestId('title-play')).toHaveAttribute('data-focused', 'true')
  expect(resolves).toEqual([])
  // The TV's player closed: the page reads progress again and is still on the same screen.
  await page.evaluate(() => window.streamhubShell!.playbackEnded())
  await expect(page).toHaveURL(new RegExp(`/title/${encodeURIComponent(FILM)}`))
})

test('a player address reached directly is handed over too, with its choices, and the page goes back', async ({ page }) => {
  const resolves = await enter(page)
  await page.goto('/')
  await expect(page.getByTestId('home')).toBeVisible()
  await page.goto(`/play/${encodeURIComponent('ch:1')}?catchup=${encodeURIComponent('prog:9')}`)
  await expect.poll(async () => (await shellState(page)).plays.length).toBe(1)
  expect(JSON.parse((await shellState(page)).plays[0]!)).toEqual({ v: 1, kind: 'title', id: 'ch:1', catchup_programme_id: 'prog:9' })
  await expect(page.getByTestId('player')).toHaveCount(0)
  await expect(page).not.toHaveURL(/\/play\//)
  expect(resolves).toEqual([])
})

test('a refused hand-off is said, and still no web player starts', async ({ page }) => {
  await enter(page)
  await page.goto('/')
  await page.evaluate(() => sessionStorage.setItem('test.refuse', '1'))
  await page.goto(`/title/${encodeURIComponent(FILM)}`)
  await page.getByTestId('title-play').click()
  await expect(page.getByText('The TV could not start this.')).toBeVisible()
  await expect(page.getByTestId('player')).toHaveCount(0)
})

test('Trailer asks the TV for the trailer, which it opens in its YouTube app; no browser window opens', async ({ page }) => {
  await enter(page)
  await page.goto(`/title/${encodeURIComponent(FILM)}`)
  await expect(page.getByTestId('title-play')).toBeVisible()
  const opened: string[] = []
  page.on('popup', (p) => opened.push(p.url()))
  await page.getByTestId('title-trailer').click()
  await expect.poll(async () => (await shellState(page)).plays.length).toBe(1)
  expect(JSON.parse((await shellState(page)).plays[0]!)).toEqual({ v: 1, kind: 'title', id: `trailer:${FILM}` })
  await expect(page).toHaveURL(new RegExp(`/title/${encodeURIComponent(FILM)}`))
  expect(opened).toEqual([])
})

test('Back from the TV remote closes an open dialog first, goes back next, and says no on the home screen', async ({ page }) => {
  await enter(page)
  await page.goto('/')
  await expect(page.getByTestId('home')).toBeVisible()
  // The left rail's menu is the dialog here: Back closes it first.
  await page.getByTestId('nav-more').click()
  await expect(page.getByTestId('rail')).toHaveAttribute('data-open', 'true')
  expect(await page.evaluate(() => window.streamhubShell!.back())).toBe(true)
  await expect(page.getByTestId('rail')).not.toHaveAttribute('data-open', 'true')

  await openMore(page, 'Settings')
  await expect(page).toHaveURL(/\/settings/)
  // The address changes before the page is drawn (Home stays on screen until then): wait for Settings itself.
  await expect(page.getByTestId('tab-profiles')).toBeVisible()
  await expect(page.getByTestId('home')).toHaveCount(0)
  // Focus may still be in the top bar: Back walks out of it, then back to Home. Back says yes at once and the
  // page follows a moment later, so Back is asked again only while the page is still on Settings: asked once
  // more on Home it would say no.
  const answers: boolean[] = []
  await expect.poll(async () => {
    if (await page.evaluate(() => location.pathname !== '/')) answers.push(await page.evaluate(() => window.streamhubShell!.back()))
    return page.getByTestId('home').isVisible()
  }, { intervals: [300] }).toBe(true)
  expect(answers.length).toBeLessThanOrEqual(2)
  expect(answers).not.toContain(false)
  await expect(page).toHaveURL(/\/$/)
  await page.keyboard.press('ArrowDown')
  // Nothing left to close or go back to: the TV leaves the app.
  let answer = true
  for (let i = 0; i < 3 && answer; i++) answer = await page.evaluate(() => window.streamhubShell!.back())
  expect(answer).toBe(false)
  await expect(page.getByTestId('home')).toBeVisible()
})

test('the TV asks for a token: it gets the current one, and a fresh one for a token the server refused', async ({ page }) => {
  await enter(page)
  const refreshes: string[] = []
  page.on('request', (r) => { if (new URL(r.url()).pathname.endsWith('/auth/refresh')) refreshes.push(r.postData() ?? '') })
  await page.goto('/')
  await expect(page.getByTestId('home')).toBeVisible()
  await page.evaluate(() => window.streamhubShell!.token('a'.repeat(32), null))
  await expect.poll(async () => (await shellState(page)).tokens.length).toBe(1)
  const first = (await shellState(page)).tokens[0]!
  expect(first.id).toBe('a'.repeat(32))
  const current = JSON.parse(first.json)
  expect(current.profile.id).toBe('p2')
  expect(typeof current.access).toBe('string')
  expect(refreshes).toEqual([])
  await page.evaluate((rejected) => window.streamhubShell!.token('b'.repeat(32), rejected), current.access)
  await expect.poll(async () => (await shellState(page)).tokens.length).toBe(2)
  const second = JSON.parse((await shellState(page)).tokens[1]!.json)
  // The page refreshed (it alone holds the refresh token) and answers with the pair it now keeps.
  expect(refreshes).toHaveLength(1)
  expect(second.profile.id).toBe('p2')
  const stored = await page.evaluate(() => JSON.parse(localStorage.getItem('sh.session.v1')!))
  expect(stored.access).toBe(second.access)
})

test('a page with no session hands the TV back to its pairing screen', async ({ page }) => {
  await enter(page, { session: false })
  await page.goto('/')
  await expect.poll(async () => (await shellState(page)).signedOut.length).toBeGreaterThan(0)
})

test('an ordinary browser is untouched: no shell, and Play opens the web player', async ({ page }) => {
  const resolves = await enter(page, { bridge: false })
  await page.goto(`/play/${encodeURIComponent(FILM)}`)
  await expect(page.getByTestId('player')).toBeVisible()
  await expect.poll(() => resolves.length).toBeGreaterThan(0)
  expect(await page.evaluate(() => ({ shell: document.documentElement.dataset.shell ?? null, bridge: typeof window.streamhubShell }))).toEqual({ shell: null, bridge: 'undefined' })
  expect(await page.locator('meta[name="viewport"]').getAttribute('content')).toBe('width=device-width, initial-scale=1, viewport-fit=cover')
})

test.describe('on a TV WebView that reports 960×540 CSS pixels', () => {
  test.use({ viewport: { width: 960, height: 540 }, deviceScaleFactor: 2, isMobile: true, hasTouch: false })

  test('the shell lays out what a 1920×1080 desktop browser shows', async ({ page }) => {
    await enter(page)
    await page.goto('/')
    await expect(page.getByTestId('home')).toBeVisible()
    await expect.poll(() => page.evaluate(() => window.innerWidth)).toBe(1920)
    // The wide layout: the left rail and its menu button, not the phone's bottom bar.
    await expect(page.getByTestId('nav-more')).toBeVisible()
    expect(await page.evaluate(() => getComputedStyle(document.documentElement).fontSize)).toBe('24px')
  })

  test('without the bridge the same screen keeps its own width', async ({ page }) => {
    await enter(page, { bridge: false })
    await page.goto('/')
    await expect(page.getByTestId('home')).toBeVisible()
    expect(await page.evaluate(() => window.innerWidth)).toBe(960)
  })
})

test('a remote always has a cursor: focus that goes missing is put back on the control that had it', async ({ page }) => {
  await enter(page)
  await page.goto(`/title/${encodeURIComponent(FILM)}`)
  await expect(page.getByTestId('title-play')).toHaveAttribute('data-focused', 'true')
  // Whatever takes focus away (a list rebuilt under it, the TV's player closing), the page has none.
  await page.evaluate(async () => { const path = '/src/nav/spatial.ts'; const { setFocus } = await import(/* @vite-ignore */ path); await setFocus('nowhere') })
  await expect(page.locator('.fx[data-focused="true"]')).toHaveCount(0)
  await expect(page.getByTestId('title-play')).toHaveAttribute('data-focused', 'true')
  await page.keyboard.press('ArrowRight')
  await expect(page.locator('.fx[data-focused="true"]')).toHaveCount(1)
  await expect(page.getByTestId('title-play')).toHaveAttribute('data-focused', 'false')
})
