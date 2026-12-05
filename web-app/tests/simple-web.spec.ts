import { expect, test, type Browser, type Locator, type Page } from '@playwright/test'
import { activeFilter, closeLiveOptions, openFilters, openLiveOptions } from './helpers'

// Phase 2b: the app opens on content, on a phone, a tablet and a TV browser, by touch and by remote.
const PROFILES = {
  guest: { id: 'p2', name: 'Guest', avatar: null, is_admin: false, theme_id: 'midnight', languages: ['eng', 'spa'], has_pin: false, kids: false, disclaimer_accepted_version: '1.0' },
  owner: { id: 'p1', name: 'Owner', avatar: null, is_admin: true, theme_id: 'midnight', languages: ['eng'], has_pin: false, kids: false, disclaimer_accepted_version: '1.0' },
}
const PHONE = { viewport: { width: 390, height: 844 }, hasTouch: true, isMobile: true }

/** Start signed in, past the first-run notice. */
async function enter(page: Page, path = '/', who: keyof typeof PROFILES = 'guest') {
  await page.addInitScript((profile) => {
    sessionStorage.setItem('mock.accepted', JSON.stringify(['p1', 'p2', 'p3']))
    if (!localStorage.getItem('sh.session.v1')) localStorage.setItem('sh.session.v1', JSON.stringify({ access: `mock-access-${profile.id}`, refresh: `mock-refresh-${profile.id}`, profile }))
  }, PROFILES[who])
  await page.goto(path)
}
/** Answer one API path with fixed JSON, before the app boots. */
const stub = (page: Page, answers: Record<string, unknown>) => page.addInitScript((answers) => {
  const original = window.fetch.bind(window)
  window.fetch = async (input, init) => {
    const request = new Request(input, init)
    const answer = answers[new URL(request.url).pathname]
    return answer === undefined ? original(request) : Response.json(answer)
  }
}, answers)
async function other(browser: Browser, options: Parameters<Browser['newContext']>[0] = {}) {
  const context = await browser.newContext({ baseURL: test.info().project.use.baseURL, ...options })
  return { context, page: await context.newPage() }
}
const fits = (page: Page) => page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)
const bottom = async (target: Locator) => { const box = await target.boundingBox(); return box!.y + box!.height }
const middle = async (target: Locator) => { const box = await target.boundingBox(); return box!.y + box!.height / 2 }
const focused = (page: Page) => page.locator('.fx[data-focused="true"]').last()
async function walk(page: Page, key: string, target: Locator, limit = 16) {
  for (let i = 0; i < limit && (await target.getAttribute('data-focused')) !== 'true'; i++) await page.keyboard.press(key)
  await expect(target).toHaveAttribute('data-focused', 'true')
}

test.describe('on a phone', () => {
  test.use(PHONE)

  test('Home has five labelled destinations and reaches a poster row without scrolling', async ({ page }) => {
    await enter(page)
    await expect(page.getByTestId('home')).toBeVisible()
    const bar = page.getByTestId('rail')
    await expect(bar.locator('.rail-item .lbl')).toHaveText(['Home', 'Search', 'Live TV', 'Library', 'More'])
    for (const label of await bar.locator('.rail-item .lbl').all()) await expect(label).toBeVisible()
    await expect(bar.locator('.rail-item svg')).toHaveCount(5)
    // The app download is not a content shortcut any more.
    await expect(page.getByTestId('android-download')).toHaveCount(0)
    await expect(page.getByTestId('home').getByRole('button', { name: 'Sports', exact: true })).toHaveCount(0)
    const top = (await bar.boundingBox())!.y
    expect(await bottom(page.locator('[data-row="shelf:movies:New Releases"] .tile-poster').first())).toBeLessThanOrEqual(top)
    expect(await fits(page)).toBe(true)
  })

  test('Library opens Movies on shelves: the switch and Filter on one line, three shelves on the first screen', async ({ page }) => {
    await enter(page)
    await page.getByTestId('nav-library').tap()
    await expect(page).toHaveURL(/\/browse\/movies$/)
    const browse = page.getByTestId('browse')
    await expect(browse).toHaveAttribute('data-view', 'shelves')
    const rows = page.getByTestId('row')
    await expect(rows.first()).toHaveAttribute('aria-label', 'New Releases')
    // Before the first poster: the Movies/Shows switch and Filter, on one line. Nothing else, and no search
    // of its own: titles are found from the Search tab.
    await expect(page.getByRole('group', { name: 'Library', exact: true }).getByRole('button')).toHaveText(['Movies', 'Shows'])
    await expect(browse.locator('.browse-head').getByRole('button')).toHaveCount(3)
    await expect(browse.getByRole('textbox')).toHaveCount(0)
    expect(Math.abs((await middle(page.getByRole('button', { name: 'Movies', exact: true }))) - (await middle(page.getByTestId('browse-filter'))))).toBeLessThan(4)
    const head = (await browse.locator('.browse-head').boundingBox())!
    expect(head.height).toBeLessThan(80)
    const top = (await page.getByTestId('rail').boundingBox())!.y
    for (const i of [0, 1, 2]) expect(await bottom(rows.nth(i).locator('.tile-poster').first())).toBeLessThanOrEqual(top)
    expect(new Set(await rows.evaluateAll((all) => all.slice(0, 3).map((row) => row.getAttribute('aria-label')))).size).toBe(3)
    expect(await fits(page)).toBe(true)

    // The last tile of a shelf lists all of it; Back returns to the shelves.
    const drama = page.locator('[data-row="shelf:Drama"]')
    await drama.getByTestId('see-all').scrollIntoViewIfNeeded()
    await expect(drama.getByTestId('see-all')).toContainText('7 titles')
    await drama.getByTestId('see-all').tap()
    await expect(page).toHaveURL(/\/browse\/movies\?category=Drama$/)
    await expect(browse).toHaveAttribute('data-view', 'grid')
    await expect(activeFilter(page, 'Category: Drama')).toBeVisible()
    await expect(browse.getByTestId('tile')).toHaveCount(7)
    expect(await fits(page)).toBe(true)
    await page.goBack()
    await expect(browse).toHaveAttribute('data-view', 'shelves')

    await page.getByRole('button', { name: 'Shows', exact: true }).tap()
    await expect(page).toHaveURL(/\/browse\/shows$/)
    await expect(rows.first()).toHaveAttribute('aria-label', 'TV Shows')
  })

  test('Filter is a bottom sheet; a filter in force is named under the switch and clears in one tap', async ({ page }) => {
    await enter(page, '/browse/movies')
    await expect(page.getByTestId('row').first()).toBeVisible()
    await page.getByTestId('browse-filter').tap()
    const sheet = page.getByTestId('browse-filters')
    await expect(sheet).toBeVisible()
    const box = (await sheet.boundingBox())!
    expect([box.x, box.width, Math.round(box.y + box.height)]).toEqual([0, 390, 844])
    await sheet.getByRole('button', { name: 'Rating', exact: true }).tap()
    await sheet.getByRole('button', { name: 'Done', exact: true }).tap()
    await expect(sheet).toHaveCount(0)
    await expect(page.getByTestId('browse')).toHaveAttribute('data-view', 'grid')
    await expect(activeFilter(page, 'Sort: Rating')).toBeVisible()
    await expect(page.getByTestId('browse').getByTestId('tile').first()).toHaveAttribute('aria-label', 'Neon Cartographers')
    await page.getByRole('button', { name: 'Clear filters', exact: true }).tap()
    await expect(page.getByTestId('browse')).toHaveAttribute('data-view', 'shelves')
    await expect(page.getByTestId('active-filter')).toHaveCount(0)
  })

  test('title page: Play and the glass buttons on one row, the rest in the ⋯ sheet, audio and version from it', async ({ page }) => {
    await enter(page, '/title/tmdb%3Amovie%3A103')
    const play = page.getByTestId('title-play'), list = page.getByRole('button', { name: 'My List', exact: true }), more = page.getByTestId('title-more')
    // Resume: the minutes left are under the picture; the button keeps them in its label.
    await expect(play).toContainText('Resume')
    await expect(play).toHaveAttribute('aria-label', /Resume · \d+ min left/)
    const line = await middle(play)
    for (const button of [page.getByRole('button', { name: 'Start over', exact: true }), page.getByRole('button', { name: 'Mark watched', exact: true }), list, more]) {
      expect(Math.abs((await middle(button)) - line)).toBeLessThan(2)
    }
    // The seldom-used actions and the audio and version pickers are not on the page itself.
    await expect(page.getByTestId('title-detail').getByRole('button', { name: /Trailer|favorites|Watch together/ })).toHaveCount(0)
    await expect(page.getByTestId('title-audio-tracks')).toHaveCount(0)
    expect(await fits(page)).toBe(true)

    await more.tap()
    const menu = page.getByTestId('title-more-menu')
    await expect(menu.getByRole('menuitem')).toContainText(['Add to favorites', 'Audio · English · 5.1 · AC-3', 'Version · Plex', 'Show trailer'])
    await menu.getByRole('menuitem', { name: 'Add to favorites', exact: true }).tap()
    await expect(menu.getByRole('menuitem', { name: 'Remove from favorites', exact: true })).toBeVisible()
    await menu.getByRole('menuitem', { name: /^Audio · / }).tap()
    await expect(menu).toHaveCount(0)
    const dialog = page.getByRole('dialog', { name: 'Audio & version', exact: true })
    await expect(dialog.getByTestId('title-audio-tracks')).toBeVisible()
    await expect(dialog.getByRole('button', { name: /^Plex · / })).toBeVisible()
    await dialog.getByRole('button', { name: 'French · Stereo · AAC', exact: true }).tap()
    await dialog.getByRole('button', { name: 'Cancel', exact: true }).tap()
    await more.tap()
    await expect(menu.getByRole('menuitem', { name: 'Audio · French · Stereo · AAC', exact: true })).toBeVisible()
    await menu.getByRole('button', { name: 'Close', exact: true }).tap()
    await expect(menu).toHaveCount(0)
    await list.tap()
    await expect(list).toHaveAttribute('aria-pressed', 'true')
  })

  test('Live TV: groups in one scrolling row, no preview pane, a tap plays the channel', async ({ page }) => {
    await enter(page, '/live')
    await expect(page.getByTestId('channel-row').first()).toBeVisible()
    await expect(page.getByTestId('live-preview')).toHaveCount(0)
    await expect(page.getByRole('button', { name: 'Watch full screen', exact: true })).toHaveCount(0)
    const groups = page.getByRole('group', { name: 'Channel groups', exact: true })
    await expect(groups.getByRole('button')).toHaveText(['All', 'Favorites', 'News', 'Sports', 'Movies', 'Kids', 'Music', 'Local'])
    // One line that scrolls sideways; the page itself does not.
    expect(await groups.evaluate((row) => row.scrollWidth > row.clientWidth && new Set(Array.from(row.children, (chip) => chip.getBoundingClientRect().top)).size === 1)).toBe(true)
    expect(await fits(page)).toBe(true)
    await groups.getByRole('button', { name: 'Favorites', exact: true }).tap()
    await expect(page.getByTestId('channel-row')).toHaveText([/Metro Sports 1/, /Static Radio TV/])
    await groups.getByRole('button', { name: 'Kids', exact: true }).scrollIntoViewIfNeeded()
    await groups.getByRole('button', { name: 'Kids', exact: true }).tap()
    await expect(groups.getByRole('button', { name: 'Favorites', exact: true })).toHaveAttribute('aria-pressed', 'false')
    await expect(page.getByTestId('channel-row').first()).toContainText('Little Orbit')
    await page.getByTestId('channel-row').first().tap()
    await expect(page).toHaveURL(/\/play\/ch/)
  })

  test('More holds My List, the remaining destinations and the profile', async ({ page }) => {
    await enter(page)
    await page.getByTestId('nav-more').tap()
    const menu = page.getByTestId('more-menu')
    await expect(menu.getByRole('link')).toHaveText(['My List', 'Sports', 'For You', 'Requests', 'Recordings', 'Settings', /Guest$/])
    const box = (await menu.boundingBox())!
    expect([box.x, box.width, Math.round(box.y + box.height)]).toEqual([0, 390, 844])
    await menu.getByRole('link', { name: 'My List', exact: true }).tap()
    await expect(page).toHaveURL(/\/favorites$/)
    await expect(page.getByRole('heading', { name: 'My List', exact: true })).toBeVisible()
    await expect(page.getByTestId('nav-more')).toHaveAttribute('aria-current', 'page')
  })
})

test('keyboard only: the bar to Movies, along a shelf to See all and back, then the Filter panel', async ({ page }) => {
  await enter(page)
  await expect(page.getByTestId('hero-play')).toHaveAttribute('data-focused', 'true')
  const rail = page.getByTestId('rail')
  // Every place to watch is named before focus goes anywhere near the bar; at its end are the search
  // box and two icons with a name of their own.
  await expect(rail.locator('.rail-item .lbl')).toHaveText(['Home', 'Live TV', 'Sports', 'Movies', 'Shows', 'My List'])
  for (const label of await rail.locator('.rail-item .lbl').all()) await expect(label).toBeVisible()
  await expect(rail.locator('.rail-icon:not(.rail-search-action)')).toHaveCount(2)
  await expect(rail.getByRole('textbox', { name: 'Search', exact: true })).toBeVisible()
  await expect(rail.getByRole('button', { name: 'More', exact: true })).toBeVisible()
  await expect(rail.getByRole('link', { name: 'Profile Guest', exact: true })).toBeVisible()
  // Up lands on the section being shown; the bar is the same size with focus in it as without.
  const before = (await rail.boundingBox())!
  await page.keyboard.press('ArrowUp')
  await expect(page.getByTestId('nav-home')).toHaveAttribute('data-focused', 'true')
  expect(await rail.boundingBox()).toEqual(before)
  await walk(page, 'ArrowRight', page.getByTestId('nav-movies'))
  await page.keyboard.press('Enter')

  // Movies arrives on the first poster, not on a control.
  await expect(page).toHaveURL(/\/browse\/movies$/)
  await expect(page.locator('[data-row="shelf:New Releases"] [data-testid="tile"]').first()).toHaveAttribute('data-focused', 'true')
  await expect(rail.locator('[data-focused="true"]')).toHaveCount(0)
  await expect(page.getByTestId('nav-movies')).toHaveAttribute('aria-current', 'page')
  await page.keyboard.press('ArrowDown')
  const drama = page.locator('[data-row="shelf:Drama"]')
  await expect(drama.locator('.fx[data-focused="true"]')).toHaveCount(1)
  await walk(page, 'ArrowRight', drama.getByTestId('see-all'))
  await page.keyboard.press('Enter')
  await expect(page).toHaveURL(/\/browse\/movies\?category=Drama$/)
  await expect(page.getByTestId('browse').getByTestId('tile').first()).toHaveAttribute('data-focused', 'true')
  await page.keyboard.press('Escape')
  await expect(page).toHaveURL(/\/browse\/movies$/)
  await expect(drama.getByTestId('see-all')).toHaveAttribute('data-focused', 'true')

  // Up to the header and across to Filter; the panel opens on the current sort and closes back onto Filter.
  await page.keyboard.press('ArrowUp')
  await page.keyboard.press('ArrowUp')
  await walk(page, 'ArrowRight', page.getByTestId('browse-filter'), 4)
  await page.keyboard.press('Enter')
  const panel = page.getByTestId('browse-filters')
  await expect(panel.getByRole('button', { name: 'Recently added', exact: true })).toHaveAttribute('data-focused', 'true')
  const box = (await panel.boundingBox())!
  expect([Math.round(box.x + box.width), Math.round(box.height)]).toEqual([1280, 720]) // docked to the right edge
  await page.keyboard.press('ArrowRight')
  await page.keyboard.press('Enter')
  await expect(panel.getByRole('button', { name: 'Title', exact: true })).toHaveAttribute('aria-pressed', 'true')
  await page.keyboard.press('Escape')
  await expect(panel).toHaveCount(0)
  await expect(page.getByTestId('browse-filter')).toHaveAttribute('data-focused', 'true')
  await expect(activeFilter(page, 'Sort: Title')).toBeVisible()
  await expect(page.getByTestId('browse')).toHaveAttribute('data-view', 'grid')
  // Removing the only filter by its chip returns to the shelves and leaves focus on Filter.
  await page.keyboard.press('ArrowDown')
  await expect(focused(page)).toHaveAttribute('aria-label', 'Remove filter Sort: Title')
  await page.keyboard.press('Enter')
  await expect(page.getByTestId('browse')).toHaveAttribute('data-view', 'shelves')
  await expect(page.getByTestId('browse-filter')).toHaveAttribute('data-focused', 'true')
  await expect(page.locator('.fx[data-focused="true"]')).toHaveCount(1)
})

test('Home is composed from shelves: New Releases, shelves with See all, Recently Added last', async ({ page }) => {
  await enter(page)
  const rows = page.getByTestId('row')
  await expect(rows.first()).toBeVisible()
  const ids = await rows.evaluateAll((all) => all.map((row) => row.getAttribute('data-row')))
  expect(ids.slice(0, 5)).toEqual(['continue', 'onnow', 'shelf:movies:New Releases', 'shelf:shows:TV Shows', 'shelf:movies:Drama'])
  expect(ids.at(-1)).toBe('recent')
  // Every row is compact: posters for titles, a captioned wide tile for what is in progress.
  await expect(page.locator('.feature-card')).toHaveCount(0)
  await expect(page.locator('[data-row="continue"] .ds-still-cap').first()).toBeVisible()
  // The hero features the New Releases shelf, and says where its title plays the way a tile does.
  await expect(page.getByTestId('hero-title')).toHaveText('Neon Cartographers')
  await expect(page.getByTestId('hero').locator('.badge')).toHaveText(['In your library'])
  // First screen at 1280x720, under the bar: the hero, what is in progress, what is on, and the first shelf's
  // name over the top of its posters.
  const poster = (await page.locator('[data-row="shelf:movies:New Releases"] .tile-poster').first().boundingBox())!
  expect(poster.y).toBeLessThan(720)
  await expect(page.locator('[data-row="shelf:movies:New Releases"] .ds-section-title')).toBeInViewport({ ratio: 1 })
  await expect(page.locator('[data-row="shelf:shows:Netflix"]')).toHaveAttribute('aria-label', 'Netflix · Shows')
  await page.locator('[data-row="shelf:shows:Netflix"]').getByTestId('see-all').click()
  await expect(page).toHaveURL(/\/browse\/shows\?category=Netflix$/)
  await expect(page.getByTestId('browse').getByTestId('tile')).toHaveCount(4)
  await page.keyboard.press('Escape')
  await expect(page.getByTestId('home')).toBeVisible()
  await page.locator('[data-row="onnow"]').getByTestId('see-all').click()
  await expect(page).toHaveURL(/\/live$/)
})

test('Settings, Home rows: the owner chooses the shelves on Home and their order; an unknown name is flagged; Automatic resets', async ({ page, browser }) => {
  const shelfRows = () => page.getByTestId('row').evaluateAll((all) => all.map((row) => row.getAttribute('data-row')).filter((id) => id?.startsWith('shelf:')))
  await enter(page, '/', 'owner')
  await expect(page.getByTestId('row').first()).toBeVisible()
  const automatic = await shelfRows()
  // What the app last saved to the settings, read before the fake server answers.
  await page.addInitScript(() => {
    const original = window.fetch.bind(window)
    window.fetch = async (input, init) => {
      const request = new Request(input, init)
      if (request.method === 'PATCH' && new URL(request.url).pathname === '/api/v1/settings') (window as unknown as { saved: unknown }).saved = await request.clone().json()
      return original(request)
    }
  })
  const saved = () => page.evaluate(() => (window as unknown as { saved?: unknown }).saved)

  await page.goto('/settings?tab=rows')
  const section = page.getByTestId('home-shelves')
  const entries = section.getByTestId('home-shelf')
  await expect(section.getByTestId('home-shelves-auto')).toContainText('Automatic. Home chooses its shelves.')
  await expect(page.getByTestId('home-shelves-reset')).toHaveAttribute('aria-disabled', 'true')
  // New Releases always leads Home, so it is not on offer. A shelf one side has goes in by name; one both have, per side.
  await expect(section.getByRole('button', { name: 'Add New Releases from Movies', exact: true })).toHaveCount(0)
  await section.getByRole('button', { name: 'Add Thriller from Movies', exact: true }).click()
  await expect(entries).toHaveCount(1)
  await section.getByRole('button', { name: 'Add Comedy from Shows', exact: true }).click()
  await expect(entries).toHaveCount(2)
  await expect(section.getByRole('button', { name: 'Add Comedy from Shows', exact: true })).toHaveCount(0)
  await expect(section.getByRole('button', { name: 'Add Comedy from Movies', exact: true })).toBeVisible()
  // A name typed by hand that no source has (yet).
  await page.getByLabel('Shelf name', { exact: true }).fill(' Westerns ')
  await page.keyboard.press('Enter')
  await expect(entries).toHaveCount(3)
  await expect(entries.nth(0)).toContainText('1. Thriller')
  await expect(entries.nth(0)).toContainText('Movies')
  await expect(entries.nth(1)).toContainText('2. Comedy')
  await expect(entries.nth(1)).toContainText('Shows only')
  await expect(entries.nth(2)).toContainText('3. Westerns')
  await expect(entries.nth(2).getByTestId('home-shelf-unknown')).toContainText('No such shelf')
  await expect(section.getByTestId('home-shelf-unknown')).toHaveCount(1)

  // Reordering by remote: the focused arrow goes with its shelf, so it can be pressed again.
  await section.getByRole('button', { name: 'Move Westerns up', exact: true }).click()
  await expect(entries.nth(1)).toContainText('2. Westerns')
  await expect(section.getByRole('button', { name: 'Move Westerns up', exact: true })).toHaveAttribute('data-focused', 'true')
  await page.keyboard.press('Enter')
  await expect(entries.nth(0)).toContainText('1. Westerns')
  await expect(entries.nth(0).getByTestId('home-shelf-unknown')).toBeVisible()
  await expect.poll(saved).toEqual({ home_shelves: ['Westerns', 'Thriller', 'shows:Comedy'] })

  // Home shows New Releases, then the list in its order; the unknown name is skipped.
  await page.getByTestId('nav-home').click()
  await expect(page.getByTestId('row').first()).toBeVisible()
  await expect.poll(shelfRows).toEqual(['shelf:movies:New Releases', 'shelf:movies:Thriller', 'shelf:shows:Comedy'])

  // Automatic: asked first, then Home chooses again.
  await page.goto('/settings?tab=rows')
  await entries.nth(0).getByTestId('home-shelf-remove').click()
  await expect(entries).toHaveCount(2)
  await expect(section.getByTestId('home-shelf-unknown')).toHaveCount(0)
  await page.getByTestId('home-shelves-reset').click()
  await expect(page.getByTestId('home-shelves-reset-confirm')).toContainText('Your list of 2 shelves is cleared')
  await expect(page.getByRole('button', { name: 'Keep my list', exact: true })).toHaveAttribute('data-focused', 'true')
  await page.keyboard.press('ArrowRight')
  await page.keyboard.press('Enter')
  await expect(section.getByTestId('home-shelves-auto')).toBeVisible()
  await expect.poll(saved).toEqual({ home_shelves: [] })
  await page.getByTestId('nav-home').click()
  await expect(page.getByTestId('row').first()).toBeVisible()
  await expect.poll(shelfRows).toEqual(automatic)

  // Someone without system.manage has only this browser's own row order.
  const guest = await other(browser)
  await enter(guest.page, '/settings?tab=rows')
  await expect(guest.page.getByRole('heading', { name: 'Home rows', exact: true })).toBeVisible()
  await expect(guest.page.getByTestId('home-shelves')).toHaveCount(0)
  await guest.context.close()

  // On a phone the list and its three buttons fit.
  const phone = await other(browser, PHONE)
  await enter(phone.page, '/settings?tab=rows', 'owner')
  await phone.page.getByRole('button', { name: 'Add Documentaries from Shows', exact: true }).tap()
  await expect(phone.page.getByTestId('home-shelf')).toHaveCount(1)
  expect(await fits(phone.page)).toBe(true)
  const row = (await phone.page.getByTestId('home-shelf').boundingBox())!
  expect(row.x + row.width).toBeLessThanOrEqual(390)
  await phone.context.close()
})

test('More offers only what the profile may use, and closes back onto its opener', async ({ page, browser }) => {
  await enter(page)
  await page.getByTestId('nav-more').click()
  const menu = page.getByTestId('more-menu')
  // Family may use recordings, and recording is on; Sources and Users are the owner's.
  await expect(menu.getByRole('link')).toHaveText(['For You', 'Requests', 'Recordings', 'Settings'])
  await expect(page.locator('.fx[data-focused="true"]')).toHaveText('For You')
  await page.keyboard.press('Enter')
  await expect(page).toHaveURL(/\/for-you$/)
  await expect(page.getByTestId('nav-more')).toHaveAttribute('aria-current', 'page')
  await page.getByTestId('nav-more').click()
  // Back belongs to the menu once it has taken focus.
  await expect(page.locator('.fx[data-focused="true"]')).toHaveText('For You')
  await page.keyboard.press('Escape')
  await expect(menu).toHaveCount(0)
  await expect(page.getByTestId('nav-more')).toHaveAttribute('data-focused', 'true')
  // The old destinations still open by address.
  for (const [path, id] of [['/sources', 'sources'], ['/favorites', 'favorites'], ['/guide', 'guide'], ['/discover/movies', 'discover'], ['/pair', 'pair']] as const) {
    await page.goto(path)
    await expect(page.getByTestId(id)).toBeVisible()
  }

  const owner = await other(browser)
  await enter(owner.page, '/', 'owner')
  await owner.page.getByTestId('nav-more').click()
  await expect(owner.page.getByTestId('more-menu').getByRole('link')).toHaveText(['For You', 'Requests', 'Recordings', 'Sources', 'Users', 'Settings'])
  await owner.context.close()
})

test('a tablet without hover reads every section name in the bar, on one row', async ({ browser }) => {
  const tablet = await other(browser, { viewport: { width: 820, height: 1180 }, hasTouch: true, isMobile: true })
  await enter(tablet.page)
  const rail = tablet.page.getByTestId('rail')
  await expect(rail.locator('.rail-item .lbl').first()).toBeVisible()
  expect(await tablet.page.evaluate(() => matchMedia('(hover: none)').matches)).toBe(true)
  await expect(rail.locator('.rail-item .lbl')).toHaveText(['Home', 'Live TV', 'Sports', 'Movies', 'Shows', 'My List'])
  for (const label of await rail.locator('.rail-item .lbl').all()) await expect(label).toBeVisible()
  const bar = (await rail.boundingBox())!
  expect([bar.x, bar.y, bar.width]).toEqual([0, 0, 820])
  const entries = await rail.locator('.rail-item').evaluateAll((all) => all.map((e) => e.getBoundingClientRect().toJSON() as DOMRect))
  expect(new Set(entries.map((e) => Math.round(e.y))).size).toBe(1)
  for (const e of entries) expect(e.x + e.width).toBeLessThanOrEqual(820)
  expect(await fits(tablet.page)).toBe(true)
  const rows = tablet.page.getByTestId('row')
  for (const i of [0, 1, 2, 3]) expect(await bottom(rows.nth(i))).toBeLessThanOrEqual(1180)
  await tablet.context.close()
})

test('Live TV leaves out a language or region row that offers one choice', async ({ page, browser }) => {
  // One channel language, and every channel this profile lists is in one region.
  await stub(page, { '/api/v1/channels/languages': [{ code: 'eng', name: 'English', count: 22 }] })
  await enter(page, '/live', 'owner')
  await expect(page.getByTestId('channel-row').first()).toHaveAttribute('data-focused', 'true')
  await expect(page.getByTestId('live')).toContainText('22 channels')
  await expect(page.getByTestId('live').getByText(/Region uses|sync with this profile/)).toHaveCount(0)
  await expect(page.getByTestId('live-preview')).toBeVisible() // wide screens keep the preview pane
  // Language, region and source are choices in Options: none of them is offered here.
  const options = await openLiveOptions(page)
  await expect(options.getByRole('group', { name: 'Guide channels', exact: true })).toBeVisible()
  await expect(options.getByRole('group', { name: 'Language', exact: true })).toHaveCount(0)
  await expect(options.getByRole('group', { name: 'Region', exact: true })).toHaveCount(0)
  await expect(options.getByRole('button', { name: /^Source:/ })).toHaveCount(0)
  await closeLiveOptions(page)

  // Several languages and regions: both rows are back.
  const mixed = await other(browser)
  await enter(mixed.page, '/live')
  const offered = await openLiveOptions(mixed.page)
  await expect(offered.getByRole('group', { name: 'Language', exact: true })).toBeVisible()
  await expect(offered.getByRole('group', { name: 'Region', exact: true })).toBeVisible()
  await mixed.context.close()
})

test('a one-language catalog is not hidden from a profile that prefers another language', async ({ page }) => {
  await stub(page, {
    '/api/v1/browse/movies/languages': [{ code: 'und', name: 'Unknown', count: 12 }],
    '/api/v1/browse/movies/shelves': { shelves: [] },
  })
  const asked: string[] = []
  page.on('request', (request) => { if (new URL(request.url()).pathname === '/api/v1/browse/movies') asked.push(new URL(request.url()).searchParams.get('language') ?? '') })
  await enter(page, '/browse/movies')
  // No shelves (a library without categories): the grid, with nothing in force.
  await expect(page.getByTestId('browse')).toHaveAttribute('data-view', 'grid')
  await expect(page.getByTestId('browse').getByTestId('tile')).toHaveCount(12)
  await expect(page.getByTestId('active-filter')).toHaveCount(0)
  await expect.poll(() => asked.at(-1)).toBe('all')
})

test('the Filter panel leaves out source and language when either has one value', async ({ page, browser }) => {
  await stub(page, { '/api/v1/sources': [{ id: 's_plex', type: 'plex', name: 'Den Plex', enabled: true, priority: 1, region: 'US', status: 'ok', last_sync: null, counts: { movies: 12 }, service_key: null, config_summary: {} }] })
  await enter(page, '/browse/movies')
  await openFilters(page)
  const panel = page.getByTestId('browse-filters')
  await expect(panel.getByRole('button', { name: /^Category:/ })).toBeVisible()
  await expect(panel.getByRole('button', { name: /^Genre:/ })).toBeVisible()
  await expect(panel.getByRole('button', { name: /^Source:/ })).toHaveCount(0)
  await expect(panel.getByRole('group', { name: 'Language', exact: true })).toHaveCount(0)

  const mixed = await other(browser)
  await stub(mixed.page, { '/api/v1/browse/movies/languages': [{ code: 'eng', name: 'English', count: 10 }, { code: 'spa', name: 'Spanish', count: 2 }] })
  await enter(mixed.page, '/browse/movies')
  await openFilters(mixed.page)
  await expect(mixed.page.getByTestId('browse-filters').getByRole('button', { name: 'Source: All sources', exact: true })).toBeVisible()
  await expect(mixed.page.getByTestId('browse-filters').getByRole('group', { name: 'Language', exact: true })).toBeVisible()
  await mixed.context.close()
})

test('My List gathers favorites, watchlist and history as tabs', async ({ page }) => {
  await enter(page)
  await page.getByTestId('nav-my-list').click()
  await expect(page).toHaveURL(/\/favorites$/)
  await expect(page.getByRole('heading', { name: 'My List', exact: true })).toBeVisible()
  const list = page.getByTestId('favorites')
  await expect(list.getByRole('tablist').getByRole('tab')).toHaveText(['Favorites', 'Watchlist', 'History'])
  await expect(page.getByTestId('mylist-favorites')).toHaveAttribute('data-focused', 'true')
  await expect(list.getByTestId('tile')).toHaveText([/Metro Sports 1/, /Static Radio TV/, /Harbor Lights/])
  await page.keyboard.press('ArrowRight')
  await page.keyboard.press('Enter')
  await expect(page).toHaveURL(/\/favorites\?tab=watchlist$/)
  await expect(page.getByTestId('mylist-watchlist')).toHaveAttribute('data-focused', 'true')
  await expect(list.getByTestId('tile')).toHaveText([/Field Notes from Mars/, /Tidal Hymn/, /Signal Fire/])
  await page.getByTestId('mylist-history').click()
  await expect(page).toHaveURL(/\/favorites\?tab=history$/)
  await expect(list.getByTestId('tile')).toHaveText([/Harbor Lights/, /Neon Cartographers/])
  // Home's Watchlist row links to its tab.
  await page.goto('/favorites?tab=watchlist')
  await expect(page.getByTestId('mylist-watchlist')).toHaveAttribute('aria-selected', 'true')
})

test('Search lists a title no source has in the same grid, marked as such; the empty search page leads to the metadata catalog', async ({ page }) => {
  await enter(page, '/search')
  // Nothing typed yet: the page says what the box finds, and offers the catalog of titles nobody has.
  await expect(page.getByTestId('search-idle')).toBeVisible()
  await page.getByRole('textbox', { name: 'Search', exact: true }).fill('velvet')
  const titles = page.getByTestId('search-titles')
  // Films and series are listed apart, each under its own heading: this one is a film, and no series matched.
  await expect(titles.getByRole('heading', { name: 'Movies', exact: true })).toBeVisible()
  await expect(titles.getByRole('heading', { name: 'TV series', exact: true })).toHaveCount(0)
  await expect(titles.getByTestId('tile')).toHaveAttribute('aria-label', 'Velvet Antarctica')
  // In search a tile says one thing: a tick when it plays here. This one does not.
  await expect(titles.getByTestId('tile').getByTestId('tile-available')).toHaveCount(0)
  await expect(page.getByTestId('search-idle')).toHaveCount(0)
  await page.getByRole('textbox', { name: 'Search', exact: true }).fill('')
  await page.getByRole('button', { name: 'Popular movies', exact: true }).click()
  await expect(page).toHaveURL(/\/discover\/movies$/)
  await expect(page.getByTestId('discover')).toBeVisible()
})

test('TV browser at 1920x1080: Movies shows three shelves on the first screen and the title page keeps its action row', async ({ browser }) => {
  const tv = await other(browser, { viewport: { width: 1920, height: 1080 } })
  await enter(tv.page, '/browse/movies')
  const rows = tv.page.getByTestId('row')
  await expect(rows.first()).toBeVisible()
  // The title and Filter share the one line above the shelves; the only search is the box in the bar.
  const line = await middle(tv.page.getByRole('heading', { name: 'Movies', exact: true }))
  expect(Math.abs((await middle(tv.page.getByTestId('browse-filter'))) - line)).toBeLessThan(6)
  await expect(tv.page.getByTestId('browse').getByRole('textbox')).toHaveCount(0)
  await expect(tv.page.getByRole('textbox', { name: /search/i })).toHaveCount(1)
  for (const i of [0, 1]) expect(await bottom(rows.nth(i).locator('.tile-poster').first())).toBeLessThanOrEqual(1080)
  const third = (await rows.nth(2).locator('.tile-poster').first().boundingBox())!
  expect(third.y + third.height / 3).toBeLessThan(1080) // under the bar: the third shelf's name and a third of its posters
  expect(await fits(tv.page)).toBe(true)

  await tv.page.goto('/title/tmdb%3Amovie%3A103')
  await expect(tv.page.getByTestId('title-play')).toHaveAttribute('data-focused', 'true')
  await expect(tv.page.getByTestId('title-play')).toHaveText(/Resume · \d+ min left/)
  // Icon-only glass buttons beside Play, reached with the remote; the focused one names itself.
  await tv.page.keyboard.press('ArrowRight')
  await expect(tv.page.getByRole('button', { name: 'Start over', exact: true })).toHaveAttribute('data-focused', 'true')
  await expect(tv.page.locator('.ds-glass-wrap:has([data-focused="true"]) .ds-glass-tip')).toHaveText('Start over')
  for (let i = 0; i < 3; i++) await tv.page.keyboard.press('ArrowRight')
  await expect(tv.page.getByTestId('title-more')).toHaveAttribute('data-focused', 'true')
  await tv.page.keyboard.press('Enter')
  await expect(tv.page.getByTestId('title-more-menu')).toBeVisible()
  await expect(tv.page.getByTestId('title-together')).toHaveAttribute('data-focused', 'true')
  await tv.page.keyboard.press('Escape')
  await expect(tv.page.getByTestId('title-more-menu')).toHaveCount(0)
  await expect(tv.page.getByTestId('title-more')).toHaveAttribute('data-focused', 'true')
  // The picture sits beside the text, not a screen-width away from it.
  const picture = (await tv.page.locator('.tp-pic-art').boundingBox())!, head = (await tv.page.getByRole('heading', { level: 1 }).boundingBox())!
  expect(head.x - (picture.x + picture.width)).toBeLessThan(60)
  expect(await fits(tv.page)).toBe(true)
  await tv.context.close()
})

// Two things real data showed up: channel logos of any shape sat under the channel's text, and a
// catalog with one source repeated that source on every tile.
test.describe('review of the first pass', () => {
  /** The mock's home feed, with On Now logos of awkward shapes and one row of tiles with chosen sources. */
  const realistic = (page: Page) => page.addInitScript(() => {
    const original = window.fetch.bind(window)
    const svg = (w: number, h: number) => `data:image/svg+xml;utf8,${encodeURIComponent(`<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ${w} ${h}"><rect width="${w}" height="${h}" fill="#fff"/></svg>`)}`
    const iptv = (id: string, name: string) => ({ source_id: id, source_type: 'xtream', name, playable_in_app: true, kind: 'vod' })
    const title = (n: number, name: string, sources: unknown[]) => ({ id: `tmdb:movie:${n}`, kind: 'movie', title: name, year: 2024, poster: null, backdrop: null, sources })
    window.fetch = async (input, init) => {
      const request = new Request(input, init)
      if (new URL(request.url).pathname !== '/api/v1/home') return original(request)
      const home = await (await original(request)).json() as { rows: Array<{ id: string; title: string; layout: string; tiles: Array<Record<string, unknown>> }> }
      const shapes = [svg(640, 80), svg(90, 400), svg(300, 300), null]
      for (const row of home.rows) if (row.id === 'onnow') row.tiles.forEach((tile, i) => {
        tile.logo = shapes[i % shapes.length]
        if (i === 0) { tile.title = 'International Documentary Channel HD Plus One'; (tile.now_playing as { title: string }).title = 'An Unusually Long Programme Title About Rivers, Maps And The People Who Draw Them' }
      })
      home.rows.splice(2, 0, { id: 'sources', title: 'Badge cases', layout: 'poster', tiles: [
        title(901, 'One Source', [iptv('s_xt', 'IPTV')]),
        title(902, 'Two Sources', [iptv('s_xt', 'IPTV'), iptv('s_x2', 'Second IPTV')]),
        title(903, 'Owned', [{ source_id: 's_plex', source_type: 'plex', name: 'Plex', playable_in_app: true, kind: 'library' }]),
        title(904, 'Owned Too', [iptv('s_xt', 'IPTV'), { source_id: 's_jf', source_type: 'jellyfin', name: 'Jellyfin', playable_in_app: true, kind: 'library' }]),
        title(905, 'Elsewhere', [{ source_id: 's_nf', source_type: 'streaming_service', name: 'Netflix', playable_in_app: false, kind: 'flatrate' }]),
        title(906, 'Nowhere', []),
      ] })
      return Response.json(home)
    }
  })
  const apart = (a: { x: number; y: number; width: number; height: number }, b: typeof a) =>
    a.x + a.width <= b.x + 0.5 || b.x + b.width <= a.x + 0.5 || a.y + a.height <= b.y + 0.5 || b.y + b.height <= a.y + 0.5
  const inside = (inner: { x: number; y: number; width: number; height: number }, outer: typeof inner) =>
    inner.x >= outer.x - 0.5 && inner.y >= outer.y - 0.5 && inner.x + inner.width <= outer.x + outer.width + 0.5 && inner.y + inner.height <= outer.y + outer.height + 0.5

  for (const [name, options] of [['a phone', PHONE], ['a TV browser', { viewport: { width: 1920, height: 1080 } }]] as const) {
    test(`On Now on ${name}: the channel logo and the channel's text never overlap`, async ({ browser }) => {
      const { context, page } = await other(browser, options)
      await realistic(page)
      await enter(page)
      const cards = page.locator('[data-row="onnow"] .tile-channel')
      await expect(cards.first()).toBeVisible()
      await expect(cards.first().locator('.channel-logo img')).toBeVisible()
      const count = Math.min(await cards.count(), 4)
      expect(count).toBe(4)
      for (let i = 0; i < count; i++) {
        const card = cards.nth(i)
        await card.scrollIntoViewIfNeeded()
        const [tile, logo, copy] = await Promise.all([card.boundingBox(), card.locator('.channel-logo').boundingBox(), card.locator('.channel-copy').boundingBox()])
        expect(apart(logo!, copy!), `card ${i}: logo and text`).toBe(true)
        expect(inside(logo!, tile!), `card ${i}: logo in card`).toBe(true)
        expect(inside(copy!, tile!), `card ${i}: text in card`).toBe(true)
        // The picture itself stays in its box whatever its shape; the words are cut, not spilled.
        const drawn = card.locator('.channel-logo img')
        if (await drawn.count()) expect(inside((await drawn.boundingBox())!, logo!), `card ${i}: image in box`).toBe(true)
        for (const line of await card.locator('.channel-copy > *').all()) expect(inside((await line.boundingBox())!, copy!), `card ${i}: line in text box`).toBe(true)
      }
      await expect(cards.first().locator('.channel-name')).toHaveText('2 · International Documentary Channel HD Plus One')
      await expect(cards.nth(3).getByTestId('img-fallback')).toBeVisible()
      expect(await fits(page)).toBe(true)
      await context.close()
    })
  }

  test('a tile names a source only when that says something', async ({ page }) => {
    await realistic(page)
    await enter(page)
    const tile = (title: string) => page.locator('[data-row="sources"]').getByRole('link', { name: title, exact: true })
    await expect(tile('One Source')).toBeVisible()
    // A tile says one thing: the folded corner when the title plays here, whichever source has it, and
    // words only when no source has it at all. Which source is the hero's to say.
    for (const playable of ['One Source', 'Two Sources', 'Owned', 'Owned Too']) {
      await expect(tile(playable).getByTestId('tile-available')).toBeVisible()
      await expect(tile(playable).locator('.badge')).toHaveCount(0)
    }
    await expect(tile('Elsewhere').getByTestId('tile-available')).toHaveCount(0)
    await expect(tile('Elsewhere').locator('.badge')).toHaveCount(0)
    await expect(tile('Nowhere').getByTestId('tile-available')).toHaveCount(0)
    await expect(tile('Nowhere').locator('.badge')).toHaveText('Not available here')

    // The hero follows the focused tile and the same rule: nothing for one ordinary source, never "Available · <library>".
    const hero = page.getByTestId('hero')
    await walk(page, 'ArrowDown', tile('One Source'))
    for (const [title, badges] of [['One Source', []], ['Two Sources', ['Available · IPTV', 'Available · Second IPTV']], ['Owned', ['In your library']], ['Owned Too', ['In your library']], ['Elsewhere', ['Open · Netflix']], ['Nowhere', []]] as const) {
      await expect(tile(title)).toHaveAttribute('data-focused', 'true')
      await expect(page.getByTestId('hero-title')).toHaveText(title)
      await expect(hero.locator('.badge')).toHaveText([...badges])
      await page.keyboard.press('ArrowRight')
    }
  })

  test('Settings, Profile: the signed-in person and a way to Users; no profiles are added or deleted here', async ({ page, browser }) => {
    await enter(page, '/settings?tab=profiles', 'owner')
    await expect(page.getByTestId('tab-profiles')).toHaveText('Profile')
    await expect(page.getByRole('heading', { name: /^Signed in as / })).toBeVisible()
    await expect(page.getByRole('button', { name: 'Add profile', exact: true })).toHaveCount(0)
    await expect(page.getByLabel('Profile name', { exact: true })).toHaveCount(0)
    await expect(page.getByRole('button', { name: 'Delete', exact: true })).toHaveCount(0)
    // By remote: from the tab across into its section, then down to Open Users.
    await page.keyboard.press('ArrowRight')
    await walk(page, 'ArrowDown', page.getByTestId('open-users'))
    await page.keyboard.press('Enter')
    await expect(page.getByTestId('users')).toBeVisible()
    await page.keyboard.press('Escape')
    await expect(page.getByTestId('open-users')).toHaveAttribute('data-focused', 'true')
    // Their own preferences are still theirs to set.
    await page.getByTestId('tab-appearance').click()
    await expect(page.getByTestId('theme-oled')).toBeVisible()
    await page.getByTestId('tab-languages').click()
    await expect(page.getByRole('heading', { name: 'Preferred languages', exact: true })).toBeVisible()

    const guest = await other(browser)
    await enter(guest.page, '/settings?tab=profiles')
    await expect(guest.page.getByRole('heading', { name: 'Signed in as Guest', exact: true })).toBeVisible()
    await expect(guest.page.getByTestId('open-users')).toHaveCount(0)
    await expect(guest.page.getByTestId('prof-pin-set')).toBeVisible()
    await guest.context.close()
  })

  test('Settings, Profile: a PIN can be chosen as an arrow pattern and is sent as its keypad digits', async ({ page }) => {
    await enter(page, '/settings?tab=profiles')
    await page.getByTestId('prof-pin-set').click()
    await page.getByTestId('secret-kind-arrows').click()
    const dialog = page.getByTestId('arrow-pin-dialog')
    await expect(dialog.getByRole('heading', { name: 'Arrow pattern for Guest', exact: true })).toBeVisible()
    for (const key of ['ArrowLeft', 'ArrowLeft', 'ArrowRight', 'ArrowRight', 'ArrowDown', 'ArrowUp']) await page.keyboard.press(key)
    await expect(dialog.getByTestId('arrow-entered')).toHaveText('←←→→↓↑')
    await page.keyboard.press('Enter')
    await expect(dialog).toHaveCount(0)
    // The mock answers in the page, so what it stored is read back the way the app reads profiles.
    const stored = await page.evaluate(async () => (await (await fetch('/api/v1/profiles', { headers: { authorization: 'Bearer mock-access-p2' } })).json() as Array<{ id: string; has_pin: boolean; pin_kind?: string | null; pin_arrows?: number | null }>).find((p) => p.id === 'p2'))
    expect([stored?.has_pin, stored?.pin_kind, stored?.pin_arrows]).toEqual([true, 'arrows', 6])
    await expect(page.getByTestId('prof-pin-kind')).toHaveText('Signs in with an arrow pattern of 6 arrows')
  })

  test('the bar and the phone menu show the person, not only an initial: a picture, else their avatar', async ({ page, browser }) => {
    const picture = `data:image/svg+xml;utf8,${encodeURIComponent('<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 8 8"><rect width="8" height="8" fill="#888"/></svg>')}`
    const withPicture = (url: string) => page.evaluate((url) => {
      const db = JSON.parse(localStorage.getItem('mock.people.v1')!) as { users: Array<{ id: string; picture: string | null }> }
      db.users.find((u) => u.id === 'u2')!.picture = url
      localStorage.setItem('mock.people.v1', JSON.stringify(db))
    }, url)
    await enter(page)
    const entry = page.getByTestId('nav-profile')
    // No picture and no avatar: the initial.
    await expect(entry.locator('img')).toHaveCount(0)
    await expect(entry).toContainText('G')
    await withPicture(picture)
    await page.reload()
    await expect(entry.locator('img')).toHaveAttribute('src', picture)
    const face = (await entry.locator('img').boundingBox())!
    expect([Math.round(face.width), Math.round(face.height)]).toEqual([28, 28])
    // A picture that will not load falls back quietly.
    await withPicture('/api/v1/images/refused-token')
    await page.reload()
    await expect(entry).toBeVisible()
    await expect(entry.locator('img')).toHaveCount(0)

    // Kids was given the fox, and has no picture; on a phone the entry sits in More.
    const phone = await other(browser, PHONE)
    await phone.page.addInitScript(() => {
      sessionStorage.setItem('mock.accepted', JSON.stringify(['p1', 'p2', 'p3']))
      localStorage.setItem('sh.session.v1', JSON.stringify({ access: 'mock-access-p3', refresh: 'mock-refresh-p3', profile: { id: 'p3', name: 'Kids', avatar: null, is_admin: false, theme_id: 'midnight', languages: ['eng'], has_pin: true, kids: true, disclaimer_accepted_version: '1.0' } }))
    })
    await phone.page.goto('/')
    await phone.page.getByTestId('nav-more').tap()
    await expect(phone.page.getByTestId('more-menu').getByTestId('nav-profile').locator('[data-avatar="fox"]')).toBeVisible()
    await phone.context.close()
  })
})
