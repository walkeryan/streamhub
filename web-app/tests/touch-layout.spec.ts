import { devices, expect, test, type Page } from '@playwright/test'

// A browser on a touch screen gets a touch layout: the phone's bar of five, or on anything wider (a tablet, an
// unfolded foldable) a labelled side navigation that a tap opens and that stays open until it is answered. A desktop
// keeps the TV's slim rail, with the page one gutter after it.
const PROFILE = { id: 'p1', name: 'Owner', avatar: null, is_admin: true, theme_id: 'midnight', languages: ['eng'], has_pin: false, kids: false, disclaimer_accepted_version: '1.0' }

/** A device to emulate in this project's Chrome (an iPad descriptor names WebKit). */
function device(name: string) {
  const { defaultBrowserType: _browser, ...rest } = devices[name]!
  return { ...rest, deviceScaleFactor: 1 }
}
const FOLD = devices['Galaxy Z Fold 6'] ? 'Galaxy Z Fold 6' : 'Galaxy Z Fold 7'

async function enter(page: Page, path = '/') {
  await page.addInitScript((profile) => {
    sessionStorage.setItem('mock.accepted', JSON.stringify(['p1', 'p2', 'p3']))
    if (!localStorage.getItem('sh.session.v1')) localStorage.setItem('sh.session.v1', JSON.stringify({ access: `mock-access-${profile.id}`, refresh: `mock-refresh-${profile.id}`, profile }))
  }, PROFILE)
  await page.goto(path)
}
const fits = (page: Page) => page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)
const box = async (page: Page, selector: string) => (await page.locator(selector).first().boundingBox())!
const layout = (page: Page) => page.evaluate(() => [document.documentElement.dataset.layout, document.documentElement.dataset.nav ?? null])

test.describe('an unfolded foldable', () => {
  test.use(device(FOLD))

  test('a tap opens the drawer and it stays open; an entry, the scrim, Escape, Back and the menu button close it', async ({ page }) => {
    await enter(page)
    await expect(page.getByTestId('home')).toBeVisible()
    expect(await layout(page)).toEqual(['tablet', 'drawer'])
    const menu = page.getByTestId('nav-more')
    const panel = page.getByTestId('nav-panel')
    await expect(panel).toHaveCount(0)

    // Open by tap: it stays open after the finger lifts and while nothing else happens.
    await menu.tap()
    await expect(panel).toBeVisible()
    await expect(menu).toHaveAttribute('aria-expanded', 'true')
    await page.waitForTimeout(800)
    await expect(panel).toBeVisible()
    // Every place is there by name, and an entry is tappable: it goes there and closes the drawer.
    for (const name of ['Home', 'My List', 'Movies', 'TV Shows', 'Live TV', 'Sports', 'For You', 'Requests', 'Sources', 'Users', 'Settings', 'Join a room']) {
      await expect(panel.getByText(name, { exact: true })).toBeVisible()
    }
    await panel.getByRole('link', { name: 'Live TV', exact: true }).tap()
    await expect(page).toHaveURL(/\/live$/)
    await expect(panel).toHaveCount(0)
    await expect(page.getByTestId('nav-where')).toHaveText('Live TV')
    // The drawer's own history entry was replaced, not left behind: Back returns to Home.
    await page.goBack()
    await expect(page).toHaveURL(/\/$/)

    // The scrim closes it, where it was.
    await menu.tap()
    await expect(panel).toBeVisible()
    await page.getByTestId('nav-scrim').tap({ position: { x: 600, y: 500 } })
    await expect(panel).toHaveCount(0)
    await expect(page).toHaveURL(/\/$/)

    // Escape closes it.
    await menu.tap()
    await expect(panel).toBeVisible()
    await page.keyboard.press('Escape')
    await expect(panel).toHaveCount(0)
    await expect(page).toHaveURL(/\/$/)

    // The phone's Back closes it and stays on the page.
    await menu.tap()
    await expect(panel).toBeVisible()
    await page.goBack()
    await expect(panel).toHaveCount(0)
    await expect(page).toHaveURL(/\/$/)
    await expect(page.getByTestId('home')).toBeVisible()

    // The menu button again.
    await menu.tap()
    await expect(panel).toBeVisible()
    await menu.tap()
    await expect(panel).toHaveCount(0)
  })

  test('the page starts one gutter from the edge, never scrolls sideways, and a tap shows no focus ring', async ({ page }) => {
    await enter(page)
    await expect(page.getByTestId('home')).toBeVisible()
    const tile = await box(page, '[data-testid="row"] .tile')
    expect(tile.x).toBeGreaterThanOrEqual(0)
    expect(tile.x).toBeLessThanOrEqual(24)
    expect((await box(page, '[data-testid="hero-title"]')).x).toBeLessThanOrEqual(24)
    expect(await fits(page)).toBe(true)
    // Play is in reach of a thumb (not hidden until a remote moves Up), and the control a screen focuses wears no ring.
    const play = page.getByTestId('hero-play')
    await expect(play).toBeVisible()
    await expect(play).toHaveAttribute('data-focused', 'true')
    expect(await play.evaluate((e) => getComputedStyle(e).outlineColor)).toBe('rgba(0, 0, 0, 0)')
    // A row scrolls sideways by itself, snapping to a card.
    expect(await page.locator('.tile-row > .ds-row').first().evaluate((e) => getComputedStyle(e).scrollSnapType)).toContain('x')
    for (const path of ['/live', '/title/tmdb%3Amovie%3A101', '/browse/movies', '/settings']) {
      await page.goto(path)
      await page.waitForTimeout(400)
      expect(await fits(page), path).toBe(true)
    }
  })

  test('the header reaches Search and the profile', async ({ page }) => {
    await enter(page)
    await expect(page.getByTestId('home')).toBeVisible()
    await page.getByTestId('nav-search').tap()
    await expect(page).toHaveURL(/\/search/)
    await page.getByTestId('nav-profile').tap()
    await expect(page).toHaveURL(/\/settings\?tab=profiles/)
  })
})

test.describe('an iPad held upright', () => {
  test.use(device('iPad Pro 11'))

  test('has the drawer too, and the page one gutter in', async ({ page }) => {
    await enter(page)
    await expect(page.getByTestId('home')).toBeVisible()
    expect(await layout(page)).toEqual(['tablet', 'drawer'])
    expect((await box(page, '[data-testid="row"] .tile')).x).toBeLessThanOrEqual(24)
    await page.getByTestId('nav-more').tap()
    await page.getByTestId('nav-panel').getByRole('link', { name: 'Movies', exact: true }).tap()
    await expect(page).toHaveURL(/\/browse\/movies/)
    expect(await fits(page)).toBe(true)
  })
})

test.describe('an iPad in landscape', () => {
  test.use(device('iPad Pro 11 landscape'))

  test('keeps the labelled navigation open beside the page, which starts one gutter after it', async ({ page }) => {
    await enter(page)
    await expect(page.getByTestId('home')).toBeVisible()
    expect(await layout(page)).toEqual(['tablet', 'side'])
    const panel = page.getByTestId('nav-panel')
    await expect(panel).toBeVisible()
    await expect(page.getByTestId('nav-scrim')).toHaveCount(0)
    const edge = (await panel.boundingBox())!
    const tile = await box(page, '[data-testid="row"] .tile')
    expect(tile.x - (edge.x + edge.width)).toBeGreaterThanOrEqual(0)
    expect(tile.x - (edge.x + edge.width)).toBeLessThanOrEqual(24)
    expect(await fits(page)).toBe(true)
    await panel.getByRole('link', { name: 'Live TV', exact: true }).tap()
    await expect(page).toHaveURL(/\/live$/)
    await expect(panel).toBeVisible()
    await panel.getByRole('link', { name: 'Settings', exact: true }).tap()
    await expect(page).toHaveURL(/\/settings$/)
    await panel.getByTestId('nav-join-room').tap()
    await expect(page.getByRole('dialog')).toBeVisible()
  })
})

test.describe('a phone', () => {
  test.use(device('Pixel 7'))

  test('the bar of five goes where it says; More holds the rest; the header on Home has the profile', async ({ page }) => {
    await enter(page)
    await expect(page.getByTestId('home')).toBeVisible()
    expect(await layout(page)).toEqual(['phone', null])
    const bar = page.getByTestId('rail')
    await expect(bar.locator('.rail-item .lbl')).toHaveText(['Home', 'Search', 'Live TV', 'Library', 'More'])
    await expect(page.getByTestId('phone-top-title')).toHaveText('StreamHub')
    expect(await fits(page)).toBe(true)
    expect((await box(page, '[data-testid="row"] .tile')).x).toBeLessThanOrEqual(16)
    await bar.getByRole('link', { name: 'Live TV', exact: true }).tap()
    await expect(page).toHaveURL(/\/live$/)
    // Every other screen opens on its own title line.
    await expect(page.getByTestId('phone-top')).toHaveCount(0)
    await bar.getByRole('link', { name: 'Library', exact: true }).tap()
    await expect(page).toHaveURL(/\/browse\/movies/)
    expect(await fits(page)).toBe(true)
    await bar.getByRole('link', { name: 'Search', exact: true }).tap()
    await expect(page).toHaveURL(/\/search/)
    await page.getByTestId('nav-more').tap()
    const more = page.getByTestId('more-menu')
    for (const name of ['My List', 'Sports', 'For You', 'Requests', 'Sources', 'Users', 'Settings', 'Join a room']) await expect(more.getByText(name, { exact: true })).toBeVisible()
    await more.getByRole('link', { name: 'Settings', exact: true }).tap()
    await expect(page).toHaveURL(/\/settings$/)
    await bar.getByRole('link', { name: 'Home', exact: true }).tap()
    await page.getByTestId('phone-top-profile').tap()
    await expect(page).toHaveURL(/\/settings\?tab=profiles/)
  })
})

for (const width of [1024, 1280, 1440, 1920]) {
  test.describe(`a desktop window ${width} px wide`, () => {
    test.use({ viewport: { width, height: Math.round(width * 9 / 16) } })

    test('keeps the slim rail, and the page starts one gutter after its icons', async ({ page }) => {
      await enter(page)
      await expect(page.getByTestId('home')).toBeVisible()
      expect(await layout(page)).toEqual(['tv', null])
      const icon = await box(page, '.nr-item[data-slim="true"]')
      const rail = await box(page, '[data-testid="rail"]')
      const tile = await box(page, '[data-testid="row"] .tile')
      const rem = await page.evaluate(() => parseFloat(getComputedStyle(document.documentElement).fontSize))
      expect(tile.x).toBeGreaterThan(rail.x + rail.width)
      // A gutter after the icons, not a TV's overscan margin: at most 2.75 rem (44 px at 1280).
      expect(tile.x - (icon.x + icon.width)).toBeLessThanOrEqual(2.75 * rem + 1)
      expect(await fits(page)).toBe(true)
    })
  })
}
