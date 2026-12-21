import { expect, test, type Browser, type Page } from '@playwright/test'

// Settings, Previews & intros: the administrator's switches for the hub's background scrub previews and
// intro detection, and a live status that is asked for only while the section is open and the tab visible.
const PROFILES = {
  guest: { id: 'p2', name: 'Guest', avatar: null, is_admin: false, theme_id: 'midnight', languages: ['eng', 'spa'], has_pin: false, kids: false, disclaimer_accepted_version: '1.0' },
  owner: { id: 'p1', name: 'Owner', avatar: null, is_admin: true, theme_id: 'midnight', languages: ['eng'], has_pin: false, kids: false, disclaimer_accepted_version: '1.0' },
}
const PHONE = { viewport: { width: 390, height: 844 }, hasTouch: true, isMobile: true }

type Seen = { gets: number; patches: unknown[] }
/** Signed in, past the first-run notice, counting status requests and keeping what PATCH /settings was sent. */
async function enter(page: Page, path: string, who: keyof typeof PROFILES = 'owner') {
  await page.addInitScript((profile) => {
    sessionStorage.setItem('mock.accepted', JSON.stringify(['p1', 'p2', 'p3']))
    if (!localStorage.getItem('sh.session.v1')) localStorage.setItem('sh.session.v1', JSON.stringify({ access: `mock-access-${profile.id}`, refresh: `mock-refresh-${profile.id}`, profile }))
    const seen = { gets: 0, patches: [] as unknown[] }
    ;(window as unknown as { seen: typeof seen }).seen = seen
    const original = window.fetch.bind(window)
    window.fetch = async (input, init) => {
      const request = new Request(input, init)
      const path = new URL(request.url).pathname
      if (path === '/api/v1/settings/media_analysis') {
        seen.gets++
        // The fake server answers inside the page's service worker; a spec slows or breaks it here.
        const mode = sessionStorage.getItem('spec.ma')
        if (mode) await new Promise((r) => setTimeout(r, 800))
        if (mode === 'fail') return Response.json({ code: 'unavailable', message: 'down' }, { status: 503 })
      }
      if (request.method === 'PATCH' && path === '/api/v1/settings') seen.patches.push(await request.clone().json())
      return original(request)
    }
  }, PROFILES[who])
  await page.goto(path)
}
const seen = (page: Page) => page.evaluate(() => (window as unknown as { seen: Seen }).seen)
async function other(browser: Browser, options: Parameters<Browser['newContext']>[0] = {}) {
  const context = await browser.newContext({ baseURL: test.info().project.use.baseURL, ...options })
  return { context, page: await context.newPage() }
}

test('an administrator finds Previews & intros under Advanced, with the status counts', async ({ page }) => {
  await enter(page, '/settings')
  const tab = page.getByTestId('tab-analysis')
  await expect(tab).toHaveText('Previews & intros')
  // grouped under Advanced, before Remote access and About
  const group = page.locator('.px-set-group').filter({ has: tab })
  await expect(group.locator('.px-set-group-head')).toHaveText('Advanced')
  await expect(group.getByRole('tab')).toHaveText(['Previews & intros', 'Remote access', 'About'])

  await tab.click()
  await expect(page).toHaveURL(/tab=analysis/)
  await expect(page.getByTestId('ma-previews')).toHaveAttribute('aria-pressed', 'true')
  await expect(page.getByTestId('ma-intro')).toHaveAttribute('aria-pressed', 'true')
  await expect(page.getByTestId('ma-counts-previews')).toContainText(/\d+ done · \d+ queued · 3 failed · 61 not needed/)
  await expect(page.getByTestId('ma-counts-intro')).toContainText(/\d+ done · \d+ queued · 9 waiting for the rest of their season · 2 failed/)
  await expect(page.getByTestId('ma-kind-previews').getByRole('progressbar')).toHaveAttribute('aria-valuenow', /\d+/)
  await expect(page.getByTestId('ma-fingerprint')).toContainText('Chromaprint')
  await expect(page.getByTestId('ma-storage')).toContainText(/^1\.2 GB of 2 GB/)
  await expect(page.getByTestId('ma-running')).toContainText(/Making scrub previews for|Listening for the intro in/)

  // Recent problems start folded away.
  await expect(page.getByTestId('ma-failure')).toHaveCount(0)
  await page.getByTestId('ma-failures-toggle').click()
  await expect(page.getByTestId('ma-failures-toggle')).toHaveAttribute('aria-expanded', 'true')
  await expect(page.getByTestId('ma-failure')).toHaveCount(3)
  await expect(page.getByTestId('ma-failure').first()).toContainText('The file could not be read past 41 minutes')
})

test('the switches are reached by remote and persist through PATCH /settings', async ({ page }) => {
  await enter(page, '/settings?tab=analysis')
  await expect(page.getByTestId('tab-analysis')).toHaveAttribute('data-focused', 'true')
  await page.keyboard.press('ArrowRight')
  await expect(page.getByTestId('ma-previews')).toHaveAttribute('data-focused', 'true')
  await page.keyboard.press('Enter')
  await expect(page.getByTestId('ma-previews')).toHaveAttribute('aria-pressed', 'false')
  await expect.poll(async () => (await seen(page)).patches).toEqual([{ scrub_previews: false }])
  await expect(page.getByTestId('ma-kind-previews')).toContainText('Off')

  await page.keyboard.press('ArrowDown')
  await expect(page.getByTestId('ma-intro')).toHaveAttribute('data-focused', 'true')
  await page.keyboard.press('Enter')
  await expect.poll(async () => (await seen(page)).patches).toEqual([{ scrub_previews: false }, { intro_detection: false }])
  await expect(page.getByTestId('ma-intro')).toHaveAttribute('aria-pressed', 'false')
  // Down again reaches the folded list of problems.
  await page.keyboard.press('ArrowDown')
  await expect(page.getByTestId('ma-failures-toggle')).toHaveAttribute('data-focused', 'true')

  // What the server keeps is what the page shows after a reload.
  await page.reload()
  await expect(page.getByTestId('ma-previews')).toHaveAttribute('aria-pressed', 'false')
  await expect(page.getByTestId('ma-intro')).toHaveAttribute('aria-pressed', 'false')
  await page.getByTestId('ma-previews').click()
  await expect(page.getByTestId('ma-previews')).toHaveAttribute('aria-pressed', 'true')
  await expect.poll(async () => (await seen(page)).patches).toEqual([{ scrub_previews: true }])
})

test('someone without system.manage has no Previews & intros section and never asks for the status', async ({ page }) => {
  await enter(page, '/settings?tab=analysis', 'guest')
  await expect(page.getByTestId('tab-about')).toBeVisible()
  await expect(page.getByTestId('tab-analysis')).toHaveCount(0)
  await expect(page.getByTestId('media-analysis')).toHaveCount(0)
  // the unknown tab falls back to the first one
  await expect(page.getByTestId('tab-profiles')).toHaveAttribute('aria-selected', 'true')
  expect((await seen(page)).gets).toBe(0)
})

test('the status is polled while the section is open and the tab visible, and not after leaving', async ({ page }) => {
  await enter(page, '/settings?tab=analysis')
  await expect(page.getByTestId('ma-counts-previews')).toBeVisible()
  await expect.poll(async () => (await seen(page)).gets, { timeout: 12_000 }).toBeGreaterThanOrEqual(2)

  // A hidden tab: no more requests.
  await page.evaluate(() => {
    Object.defineProperty(document, 'visibilityState', { configurable: true, get: () => 'hidden' })
    document.dispatchEvent(new Event('visibilitychange'))
  })
  const hidden = (await seen(page)).gets
  await page.waitForTimeout(6_000)
  expect((await seen(page)).gets).toBe(hidden)
  await page.evaluate(() => {
    Object.defineProperty(document, 'visibilityState', { configurable: true, get: () => 'visible' })
    document.dispatchEvent(new Event('visibilitychange'))
  })
  await expect.poll(async () => (await seen(page)).gets, { timeout: 8_000 }).toBeGreaterThan(hidden)

  // Another section: the status is no longer asked for.
  await page.getByTestId('tab-about').click()
  await expect(page.getByTestId('about')).toBeVisible()
  const left = (await seen(page)).gets
  await page.waitForTimeout(6_000)
  expect((await seen(page)).gets).toBe(left)
})

test('a skeleton while the status loads, and a quiet note when it cannot be had', async ({ page }) => {
  await page.addInitScript(() => { if (!sessionStorage.getItem('spec.ma')) sessionStorage.setItem('spec.ma', 'slow') })
  await enter(page, '/settings?tab=analysis')
  await expect(page.getByTestId('ma-skeleton')).toBeVisible()
  await expect(page.getByTestId('ma-counts-previews')).toBeVisible()
  await page.evaluate(() => sessionStorage.setItem('spec.ma', 'fail'))
  await page.reload()
  await expect(page.getByTestId('ma-error')).toContainText("Couldn't get the status")
  await expect(page.getByRole('alert')).toHaveCount(0)
  // the switches still work without the status
  await expect(page.getByTestId('ma-previews')).toHaveAttribute('aria-pressed', 'true')
})

test('on a phone the section is a chip tab and fits the width', async ({ browser }) => {
  const phone = await other(browser, PHONE)
  await enter(phone.page, '/settings', 'owner')
  await phone.page.getByTestId('tab-analysis').tap()
  await expect(phone.page.getByTestId('ma-counts-intro')).toBeVisible()
  await phone.page.getByTestId('ma-intro').tap()
  await expect(phone.page.getByTestId('ma-intro')).toHaveAttribute('aria-pressed', 'false')
  expect(await phone.page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true)
  await phone.context.close()
})
