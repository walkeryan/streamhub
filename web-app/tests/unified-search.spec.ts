import { expect, test, type Locator, type Page } from '@playwright/test'
import { focusBarEntry, focusedLabel, searchBox, mouseMovesFocus } from './helpers'

// One search: a small box in the top bar (the Search tab's page on a phone), and one page of results
// with up to three sections: On TV, Channels, Movies & Shows. Fixture queries: "harbor" finds all three,
// "sunday league" all three with a channel named exactly that, "metro" a channel only, "velvet" a title
// no source has, "zzzz" nothing.
const profile = (id: string, name: string, is_admin = false) => ({ id, name, avatar: null, is_admin, theme_id: 'midnight', languages: ['eng'], has_pin: false, kids: false, disclaimer_accepted_version: '1.0' })
const WHO = { owner: profile('p1', 'Owner', true), guest: profile('p2', 'Guest'), kids: profile('p3', 'Kids') }
const PHONE = { viewport: { width: 390, height: 844 }, hasTouch: true, isMobile: true }

/** Start signed in, past the first-run notice. */
async function enter(page: Page, path = '/', who: keyof typeof WHO = 'guest') {
  await page.addInitScript((profile) => {
    sessionStorage.setItem('mock.accepted', JSON.stringify(['p1', 'p2', 'p3']))
    if (!localStorage.getItem('sh.session.v1')) localStorage.setItem('sh.session.v1', JSON.stringify({ access: `mock-access-${profile.id}`, refresh: `mock-refresh-${profile.id}`, profile }))
  }, WHO[who])
  await page.goto(path)
}
const results = (page: Page) => page.getByTestId('search-results')
const sections = (page: Page) => results(page).locator('section')
const sectionNames = (page: Page) => sections(page).evaluateAll((all) => all.map((s) => s.getAttribute('aria-label')))
const fits = (page: Page) => page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)
const rect = (target: Locator) => target.evaluate((e) => e.getBoundingClientRect().toJSON() as DOMRect)
const focused = (page: Page) => page.locator('.fx[data-focused="true"]').last()
const searches = (page: Page) => page.evaluate(() => JSON.parse(sessionStorage.getItem('test.searches') ?? '[]') as string[])
/** Note every search the page sends, to count them. */
const recordSearches = (page: Page) => page.addInitScript(() => {
  const original = window.fetch.bind(window)
  window.fetch = async (input, init) => {
    const request = new Request(input, init), url = new URL(request.url)
    if (url.pathname === '/api/v1/search') sessionStorage.setItem('test.searches', JSON.stringify([...(JSON.parse(sessionStorage.getItem('test.searches') ?? '[]') as string[]), url.search]))
    return original(request)
  }
})

test('the top bar has one search control; typing in it shows results and keeps the caret', async ({ page }) => {
  await recordSearches(page)
  await enter(page)
  await expect(page.getByTestId('hero-play')).toHaveAttribute('data-focused', 'true')
  const bar = page.getByTestId('rail')
  await expect(bar.getByRole('textbox')).toHaveCount(1)
  await expect(page.getByRole('textbox')).toHaveCount(1)
  await expect(bar.getByRole('link', { name: 'Search', exact: true })).toHaveCount(0)
  const box = searchBox(page)
  // The box sits after the names, with More and the profile: using it takes room from the gap before it,
  // and no name in the row moves.
  const field = await rect(page.getByTestId('nav-search'))
  expect(field.x).toBeGreaterThan((await rect(page.getByTestId('nav-my-list'))).x)
  expect(field.x).toBeLessThan((await rect(page.getByTestId('nav-more'))).x)
  const names = async () => Promise.all(['nav-home', 'nav-my-list'].map(async (id) => (await rect(page.getByTestId(id))).x))
  const before = await names()
  await box.click()
  await expect(page).toHaveURL(/\/search$/)
  await expect(box).toBeFocused()
  // A click puts the caret in the field. The microphone is its own button and stays off.
  await expect(box).toHaveAttribute('placeholder', 'Search')
  expect(await names()).toEqual(before)
  expect(await fits(page)).toBe(true)

  // Typing asks once the viewer pauses, not on every letter, and the caret stays in the box.
  await page.keyboard.type('harbor', { delay: 40 })
  await expect(page).toHaveURL(/\/search\?q=harbor$/)
  await expect(page.getByTestId('search-titles').getByTestId('tile')).toHaveAttribute('aria-label', 'Harbor Lights')
  await expect(box).toBeFocused()
  await expect(box).toHaveValue('harbor')
  await expect(page.getByTestId('nav-search-clear')).toBeVisible()
  expect(await names()).toEqual(before)
  // Only the finished word was asked for: once for what the hub holds, once for what the provider adds
  // (the development build mounts twice, so each may be seen twice here).
  expect((await searches(page)).every((query) => query.includes('q=harbor&'))).toBe(true)
  expect((await searches(page)).length).toBeLessThanOrEqual(4)
  await expect(page.getByTestId('nav-search')).toHaveAttribute('aria-current', 'page')

  // More letters replace the entry: one Back leaves search for where the viewer was.
  await page.keyboard.type(' li')
  await expect(page).toHaveURL(/\/search\?q=harbor%20li$/)
  await expect(page.getByTestId('search-titles').getByTestId('tile')).toHaveCount(1)
  await page.goBack()
  await expect(page).toHaveURL(/\/$/)
  await expect(page.getByTestId('home')).toBeVisible()
  await expect(searchBox(page)).toHaveValue('')
})

test('the results page has no filters, chips or notes: sections of results and nothing else', async ({ page }) => {
  await enter(page, '/search?q=harbor')
  await expect(page.getByTestId('search-titles')).toBeVisible()
  // The box shows the query of the page.
  await expect(searchBox(page)).toHaveValue('harbor')
  const screen = page.getByTestId('search')
  await expect(screen.getByRole('textbox')).toHaveCount(0)
  await expect(screen.locator('.chip')).toHaveCount(0)
  await expect(screen.getByRole('button', { name: /language|filter|sort|source|room|popular/i })).toHaveCount(0)
  await expect(screen.getByRole('heading', { name: 'Search', level: 1 })).toHaveCount(1)
  await expect(screen.getByRole('button', { name: /^More actions for / }).first()).toBeVisible()
  // (On a TV the on-screen keyboard and recent searches sit beside the results.)
  for (const button of await results(page).getByRole('button').all()) await expect(button).toHaveAccessibleName(/^(More actions for |Show more)/i)
  await expect(screen.getByText(/coverage|metadata|not in your library|type at least/i)).toHaveCount(0)
  // Results start right under the bar.
  const bar = await rect(page.getByTestId('rail'))
  const first = await rect(sections(page).first())
  expect(first.y - bar.height).toBeLessThan(40)
  expect(await fits(page)).toBe(true)
})

test('real destinations retain browser link behavior without replacing app routing', async ({ page }) => {
  await enter(page, '/search?q=harbor')
  const home = page.getByTestId('nav-home')
  const title = page.getByTestId('search-titles').getByTestId('tile').first()
  await expect(home).toHaveAttribute('href', '/')
  await expect(title).toHaveAttribute('href', '/title/tmdb%3Amovie%3A101')

  const middleTabPromise = page.context().waitForEvent('page')
  await title.click({ button: 'middle' })
  const middleTab = await middleTabPromise
  await middleTab.waitForLoadState('domcontentloaded')
  await expect(middleTab).toHaveURL(/\/title\/tmdb%3Amovie%3A101$/)
  await expect(page).toHaveURL(/\/search\?q=harbor$/)
  await middleTab.close()

  const ctrlTabPromise = page.context().waitForEvent('page')
  await home.click({ modifiers: ['Control'] })
  const ctrlTab = await ctrlTabPromise
  await ctrlTab.waitForLoadState('domcontentloaded')
  await expect(ctrlTab).toHaveURL(/\/$/)
  await expect(page).toHaveURL(/\/search\?q=harbor$/)
  await ctrlTab.close()

  await title.click()
  await expect(page).toHaveURL(/\/title\/tmdb%3Amovie%3A101$/)
  await page.goBack()
  await expect(title).toHaveAttribute('data-focused', 'true')
})

test('live broadcasts and channels precede movies and series', async ({ page }) => {
  await enter(page, '/search?q=harbor')
  await expect(page.getByTestId('search-titles')).toBeVisible()
  expect(await sectionNames(page)).toEqual(['Live TV', 'Movies'])
  // Each heading is the section's name, then (quieter) how many it found.
  await expect(sections(page).locator('h2')).toHaveText(['Live TV', 'Movies'])
  // A broadcast says its title, when it is on and where; a channel its number, name and what is on.
  const broadcast = page.getByTestId('search-broadcast').first()
  await expect(broadcast).toContainText('Riverton Rovers vs Harbor City')
  await expect(broadcast).toContainText(/On now|Today|Tomorrow|Mon|Tue|Wed|Thu|Fri|Sat|Sun/)
  await expect(broadcast).toContainText(/\d+ · \w+/)
  const channel = page.getByTestId('search-channel')
  await expect(channel).toHaveCount(1)
  await expect(channel).toHaveAttribute('aria-label', /^1 Harbor News 24, now /)
  // A playable result carries the corner mark on the artwork.
  await expect(page.getByTestId('search-titles').getByTestId('tile-available').first()).toBeVisible()

  await searchBox(page).fill('sunday league')
  await expect(page.getByTestId('search-titles')).toContainText('Sunday League Legends')
  expect(await sectionNames(page)).toEqual(['Live TV', 'TV series'])
  await expect(page.getByTestId('search-channel')).toHaveAttribute('aria-label', /^14 Sunday League/)
  await expect(page.getByTestId('search-broadcast')).toContainText('Sunday League Live')
  await expect(page.getByTestId('search-broadcast')).toContainText(/(Tomorrow|Mon|Tue|Wed|Thu|Fri|Sat|Sun) \d+:00/)

  // A section with nothing in it is not shown at all.
  await searchBox(page).fill('metro')
  await expect.poll(() => sectionNames(page)).toEqual(['Live TV'])
  await expect(page.getByTestId('search-channel')).toHaveAttribute('aria-label', /^2 Metro Sports 1/)
  await searchBox(page).fill('velvet')
  await expect.poll(() => sectionNames(page)).toEqual(['Movies'])
})

test('a broadcast that is on now plays its channel; so does a channel', async ({ page }) => {
  // "the" is in enough listings that one of them is always on.
  await enter(page, '/search?q=the')
  const live = page.locator('[data-testid="search-broadcast"][data-live="true"]').first()
  await expect(live).toBeVisible()
  await expect(live).toContainText('On now')
  // On-now broadcasts come before the ones still to start.
  await expect(page.getByTestId('search-broadcast').first()).toHaveAttribute('data-live', 'true')
  const label = (await live.getAttribute('aria-label'))!
  await live.click()
  await expect(page).toHaveURL(/\/play\/ch%3A/)
  await expect(page.getByTestId('player')).toBeVisible()
  expect(label).toMatch(/, on now, channel \d+ /)
  await page.goBack()
  await expect(page).toHaveURL(/\/search\?q=the$/)

  await searchBox(page).fill('metro')
  await expect(page.getByTestId('search-channel')).toHaveCount(1)
  await expect(page.getByTestId('search-channel')).toHaveAttribute('aria-label', /^2 Metro Sports 1/)
  await page.getByTestId('search-channel').click()
  await expect(page).toHaveURL(/\/play\/ch%3As_xt%3A1002$/)
  await expect(page.getByTestId('player')).toBeVisible()
})

test('a broadcast still to come opens the record sheet for who may record, and says when it starts for who may not', async ({ browser }) => {
  for (const who of ['owner', 'kids'] as const) {
    const context = await browser.newContext({ viewport: { width: 1280, height: 720 } })
    const page = await context.newPage()
    await enter(page, '/search?q=sunday%20league%20live', who)
    const upcoming = page.getByTestId('search-broadcast')
    await expect(upcoming).toHaveAttribute('data-live', 'false')
    await upcoming.click()
    await expect(page).toHaveURL(/\/search\?q=/)
    if (who === 'owner') {
      await expect(page.getByTestId('record-dialog')).toContainText('Sunday League Live')
      await page.getByTestId('record-one').click()
      await expect(page.getByTestId('record-dialog')).toHaveCount(0)
      await expect(upcoming.getByTestId('recording-badge')).toBeVisible()
    } else {
      await expect(page.getByTestId('record-dialog')).toHaveCount(0)
      await expect(page.getByRole('status').filter({ hasText: /Sunday League Live starts (Tomorrow|Mon|Tue|Wed|Thu|Fri|Sat|Sun) \d+:00.* on 2 Metro Sports 1/ })).toBeVisible()
    }
    await context.close()
  }
})

test('a title that can be requested says so on its tile, and shows its request once asked for', async ({ page }) => {
  await enter(page, '/search?q=velvet')
  const tile = page.getByTestId('search-titles').getByTestId('tile')
  await expect(tile).toHaveAttribute('aria-label', 'Velvet Antarctica')
  // A title that does not play here carries no status mark in its one card control.
  await expect(tile.getByTestId('tile-available')).toHaveCount(0)
  await expect(tile.locator('.tile-badges')).toHaveCount(0)
  const cardAction = page.getByTestId('search-titles').getByTestId('media-card-actions')
  await expect(cardAction.locator('.ds-glass-status')).toHaveCount(0)
  // An admin connects a request manager and the viewer asks for the title, as on its page.
  const api = (who: string, method: string, path: string, body: unknown) => page.evaluate(async ({ who, method, path, body }) => {
    const res = await fetch(`/api/v1${path}`, { method, headers: { authorization: `Bearer mock-access-${who}`, 'content-type': 'application/json' }, body: JSON.stringify(body) })
    return res.status
  }, { who, method, path, body })
  expect(await api('p1', 'PUT', '/settings/request_manager', { url: 'http://requests.example.test:5055', api_key: 'fixture-manager-key' })).toBe(200)
  expect(await api('p2', 'POST', '/requests', { media_type: 'movie', tmdb_id: 301 })).toBeLessThan(300)
  await page.reload()
  await expect(cardAction.locator('.ds-glass-status')).toHaveCount(0)
  await expect(tile.getByTestId('request-phase')).toHaveText(/Requested|Approved|Searching/)
  // Its page is where it is asked for and followed.
  await tile.click()
  await expect(page).toHaveURL(/\/title\/tmdb%3Amovie%3A301$/)
  await expect(page.getByTestId('title-request-state')).toBeVisible()
})

test('what the hub holds is on screen before the metadata provider answers, and nothing moves when it does', async ({ page }) => {
  await recordSearches(page)
  // The provider is slow: every search that asks it takes a second and a half longer.
  await page.addInitScript(() => {
    const original = window.fetch.bind(window)
    window.fetch = async (input, init) => {
      const request = new Request(input, init), url = new URL(request.url)
      if (url.pathname === '/api/v1/search' && url.searchParams.get('discover') !== 'false') await new Promise((done) => setTimeout(done, 1500))
      return original(request)
    }
  })
  await enter(page, '/search?q=the')
  const tiles = page.getByTestId('search-titles').getByTestId('tile')
  // The library's three titles, the channel and the broadcasts are there while the provider is still asked.
  await expect(tiles).toHaveCount(3)
  await expect(page.getByTestId('search-broadcast').first()).toBeVisible()
  await expect(page.getByTestId('search-channel')).toHaveCount(1)
  const waiting = page.getByTestId('search-discovering')
  await expect(waiting).toBeVisible()
  await expect(results(page)).not.toHaveAttribute('data-stale', 'true')
  const names = await tiles.evaluateAll((all) => all.map((tile) => tile.getAttribute('aria-label')))
  expect(names).toEqual(['The Quiet Meridian', 'The Understudy', 'The Understudies'])
  const place = async () => Promise.all([...(await tiles.all()).slice(0, 3), page.getByTestId('search-broadcast').first(), page.getByTestId('search-channel'), sections(page).last().locator('h2')].map(async (item) => { const r = await rect(item); return [r.x, r.y, r.width, r.height].map(Math.round) }))
  // Focus on a result while waiting: it stays where it is, too.
  await mouseMovesFocus(page)
  await tiles.nth(1).hover()
  await expect(tiles.nth(1)).toHaveAttribute('data-focused', 'true')
  await page.waitForTimeout(400) // the focus ring's own transition
  const before = await place()
  const scrolled = await page.evaluate(() => window.scrollY)

  // The provider's answer adds the title no source has, after the library's, where the placeholder was.
  await expect(tiles).toHaveCount(4, { timeout: 8000 })
  await expect(waiting).toHaveCount(0)
  expect(await tiles.evaluateAll((all) => all.map((tile) => tile.getAttribute('aria-label')))).toEqual([...names, 'The Tollgate Tapes'])
  expect(await place()).toEqual(before)
  await expect(page.getByRole('region', { name: 'TV series' }).getByTestId('tile').last()).toContainText('The Tollgate Tapes')
  await expect(tiles.nth(1)).toHaveAttribute('data-focused', 'true')
  expect(await page.evaluate(() => window.scrollY)).toBe(scrolled)
  const asked = await searches(page)
  expect(asked.some((query) => query.includes('discover=false'))).toBe(true)
  expect(asked.some((query) => !query.includes('discover=false') && query.includes('kinds=movie'))).toBe(true)

  // A provider answer for a query the viewer has moved on from is dropped: "the" never shows under "velvet".
  await page.goto('/search?q=the%20under')
  await expect(tiles).toHaveCount(2)
  await searchBox(page).fill('velvet')
  await expect(page.getByTestId('search-titles').getByRole('link', { name: 'Velvet Antarctica', exact: true })).toBeVisible({ timeout: 8000 })
  await expect(tiles).toHaveCount(1)
  await page.waitForTimeout(1800)
  await expect(tiles).toHaveCount(1)
  await expect(page.getByText('The Understudy')).toHaveCount(0)
})

test('movies and series with the same name have separate groups on older servers too', async ({ page }) => {
  await page.addInitScript(() => {
    const source = { source_id: 'lib', source_type: 'plex', name: 'Library', playable_in_app: true, kind: 'library' }
    const tile = (id: string, kind: string, title: string, year: number) => ({ id, kind, title, year, sources: [source], is_favorite: false })
    const original = window.fetch.bind(window)
    window.fetch = async (input, init) => {
      const request = new Request(input, init)
      if (new URL(request.url).pathname !== '/api/v1/search') return original(request)
      // The answer of a server from before the unified search: no programmes, sections or order.
      return Response.json({ results: [tile('tmdb:movie:71', 'movie', 'Harbour Lights', 1987), tile('tmdb:tv:72', 'show', 'Harbour Lights', 2005), tile('tmdb:movie:73', 'movie', 'Harbour Lights Forever', 2021)], play_here: [], open_in_app: [], channels: [], attribution: 'Availability data by JustWatch' })
    }
  })
  await enter(page, '/search?q=harbour%20lights')
  await expect(page.getByRole('region', { name: 'Movies', exact: true }).getByTestId('tile')).toHaveCount(2)
  await expect(page.getByRole('region', { name: 'TV series' }).getByTestId('tile')).toContainText('Harbour Lights')
  expect(await sectionNames(page)).toEqual(['Movies', 'TV series'])
  await expect(page.getByTestId('search-more-titles')).toHaveCount(0)
})

test('Movies and Shows have no search field of their own, and their header closes up', async ({ page }) => {
  for (const section of ['movies', 'shows']) {
    await enter(page, `/browse/${section}`)
    const browse = page.getByTestId('browse')
    await expect(page.getByTestId('row').first()).toBeVisible()
    await expect(browse.getByRole('textbox')).toHaveCount(0)
    await expect(browse.getByText(/search/i)).toHaveCount(0)
    // The title, its view pills and Filter on one line, and the first shelf right under them.
    const heading = await rect(browse.getByRole('heading', { level: 1 })), filter = await rect(page.getByTestId('browse-filter'))
    expect(Math.abs(heading.y + heading.height / 2 - (filter.y + filter.height / 2))).toBeLessThan(6)
    expect((await rect(page.getByTestId('row').first())).y - (filter.y + filter.height)).toBeLessThan(40)
  }
  // Nor does the metadata catalog.
  await page.goto('/discover/movies')
  await expect(page.getByTestId('discover')).toBeVisible()
  await expect(page.getByTestId('discover').getByRole('button', { name: /search/i })).toHaveCount(0)
  await expect(page.getByRole('textbox', { name: /search/i })).toHaveCount(1)
})

test('"/" puts the caret in the box from anywhere but another field or an open dialog', async ({ page }) => {
  await enter(page)
  await expect(page.getByTestId('hero-play')).toHaveAttribute('data-focused', 'true')
  await page.keyboard.press('/')
  await expect(searchBox(page)).toBeFocused()
  await expect(searchBox(page)).toHaveValue('')
  // In the box "/" is a character like any other.
  await page.keyboard.type('a/b')
  await expect(searchBox(page)).toHaveValue('a/b')
  // In another field it types; the box is not involved.
  await page.goto('/pair')
  const code = page.getByLabel('TV code', { exact: true })
  await code.click()
  await page.keyboard.press('/')
  await expect(code).toBeFocused()
  // Nor under an open dialog.
  await page.goto('/')
  await expect(page.getByTestId('hero-play')).toHaveAttribute('data-focused', 'true')
  await page.getByTestId('nav-more').click()
  await expect(page.getByTestId('more-menu')).toBeVisible()
  await page.keyboard.press('/')
  await expect(searchBox(page)).not.toBeFocused()
  await expect(page.getByTestId('more-menu')).toBeVisible()
})

test('Escape clears the box, then leaves search; in an empty box away from search it returns to the screen', async ({ page }) => {
  await enter(page)
  await expect(page.getByTestId('hero-play')).toHaveAttribute('data-focused', 'true')
  await page.keyboard.press('/')
  await page.keyboard.type('harbor')
  await expect(page.getByTestId('search-titles')).toBeVisible()
  await page.keyboard.press('Escape')
  await expect(searchBox(page)).toHaveValue('')
  await expect(searchBox(page)).toBeFocused()
  await expect(page).toHaveURL(/\/search$/)
  await expect(page.getByTestId('search-titles')).toHaveCount(0)
  await page.keyboard.press('Escape')
  await expect(page).toHaveURL(/\/$/)
  await expect(page.getByTestId('home')).toBeVisible()
  await expect(searchBox(page)).not.toBeFocused()
  await expect(page.getByTestId('hero-play')).toHaveAttribute('data-focused', 'true')
  // Nothing typed, not on search: Escape just gives the screen its focus back.
  await page.keyboard.press('/')
  await expect(searchBox(page)).toBeFocused()
  await page.keyboard.press('Escape')
  await expect(searchBox(page)).not.toBeFocused()
  await expect(page).toHaveURL(/\/$/)
  await expect(page.getByTestId('hero-play')).toHaveAttribute('data-focused', 'true')
  // The cross in the box clears it too, and leaves the caret there.
  await searchBox(page).fill('metro')
  await expect(page.getByTestId('search-channel')).toBeVisible()
  await page.getByRole('button', { name: 'Clear search', exact: true }).click()
  await expect(searchBox(page)).toHaveValue('')
  await expect(searchBox(page)).toBeFocused()
})

test('arrows: Down from the box into the first result, through every section, Up back to the box; Back from a title restores results, focus and scroll', async ({ page }) => {
  await page.setViewportSize({ width: 1280, height: 500 })
  await enter(page)
  await expect(page.getByTestId('hero-play')).toHaveAttribute('data-focused', 'true')
  await focusBarEntry(page, 'nav-search')
  await page.keyboard.press('Enter')
  await page.keyboard.type('harbor')
  await expect(page.getByTestId('search-titles')).toBeVisible()
  await page.keyboard.press('ArrowDown')
  await expect(page.getByTestId('search-broadcast').first()).toHaveAttribute('data-focused', 'true')
  await expect(searchBox(page)).not.toBeFocused()
  // Up returns to the box, as a stop: the caret is the viewer's to ask for.
  await page.keyboard.press('ArrowUp')
  await expect(page.getByTestId('nav-search')).toHaveAttribute('data-focused', 'true')
  await expect(searchBox(page)).not.toBeFocused()
  await page.keyboard.press('ArrowDown')
  await expect(page.getByTestId('search-broadcast').first()).toHaveAttribute('data-focused', 'true')
  await page.keyboard.press('ArrowRight')
  await expect(page.getByTestId('search-broadcast').nth(1)).toHaveAttribute('data-focused', 'true')
  // Down the page: the rest of On TV, its Show more, the channel, then the poster.
  const seen: string[] = []
  for (let i = 0; i < 8 && !(await page.getByTestId('search-titles').locator('.fx[data-focused="true"]').count()); i++) {
    await page.keyboard.press('ArrowDown')
    seen.push((await focused(page).getAttribute('data-testid')) ?? '')
  }
  expect(seen).toContain('search-more-programmes')
  expect(seen).toContain('search-channel')
  expect(seen.at(-1)).toBe('tile')
  expect(await focusedLabel(page)).toBe('Harbor Lights')
  const scrolled = await page.evaluate(() => window.scrollY)
  expect(scrolled).toBeGreaterThan(0)
  await page.keyboard.press('Enter')
  await expect(page).toHaveURL(/\/title\/tmdb%3Amovie%3A101$/)
  await expect(searchBox(page)).toHaveValue('')
  // Backspace is Back, like Escape.
  await page.keyboard.press('Backspace')
  await expect(page).toHaveURL(/\/search\?q=harbor$/)
  await expect(searchBox(page)).toHaveValue('harbor')
  await expect(page.getByTestId('search-titles').getByTestId('tile')).toHaveAttribute('data-focused', 'true')
  // (OK may nudge the page by the poster's grown focus ring before it opens: where it was left, give or take that.)
  await expect.poll(async () => Math.abs(await page.evaluate(() => window.scrollY) - scrolled)).toBeLessThan(14)
  await expect(page.locator('.fx[data-focused="true"]')).toHaveCount(1)
})

test('Tab walks the bar into the results in page order, and types in the box when it lands there', async ({ page }) => {
  await enter(page, '/search?q=sunday%20league')
  await expect(page.getByTestId('search-titles')).toBeVisible()
  await expect(page.getByTestId('search-broadcast')).toHaveAttribute('data-focused', 'true')
  await expect(page.getByTestId('search-titles').getByTestId('tile')).toBeVisible()
  const stops: string[] = []
  for (let i = 0; i < 16; i++) {
    await page.keyboard.press('Tab')
    stops.push((await focused(page).getAttribute('data-testid')) ?? '')
    if (stops.at(-1) === 'nav-search') break
  }
  expect(stops).toEqual(['search-channel', 'tile', 'media-card-actions', 'nav-home', 'nav-live-tv', 'nav-sports', 'nav-movies', 'nav-shows', 'nav-my-list', 'nav-search'])
  await expect(page.getByTestId('nav-search')).toHaveAttribute('data-focused', 'true')
  await expect(searchBox(page)).toBeFocused()
  await page.keyboard.press('Control+a')
  await page.keyboard.type('metro')
  await expect(page.getByTestId('search-channel')).toHaveAttribute('aria-label', /Metro Sports 1/)
  await page.keyboard.press('Tab')
  await expect(focused(page)).toHaveAttribute('data-testid', 'nav-search-clear')
  await expect(searchBox(page)).not.toBeFocused()
})

test('Show more extends a section in place and moves focus to the first row it added', async ({ page }) => {
  await recordSearches(page)
  await enter(page, '/search?q=the')
  const rows = page.getByTestId('search-broadcast')
  await expect(rows).toHaveCount(6)
  const first = await rows.first().getAttribute('aria-label')
  await page.evaluate(() => window.scrollTo(0, 120))
  const more = page.getByTestId('search-more-programmes')
  await more.click()
  await expect.poll(() => rows.count()).toBeGreaterThan(24)
  expect(await rows.first().getAttribute('aria-label')).toBe(first)
  await expect(rows.nth(6)).toHaveAttribute('data-focused', 'true')
  await expect(more).toHaveCount(0)
  // The page did not jump to the top to do it.
  expect(await page.evaluate(() => window.scrollY)).toBeGreaterThan(0)
  expect((await searches(page)).some((query) => query.includes('expand=programmes'))).toBe(true)
  // The other sections are as they were.
  await expect(page.getByTestId('search-titles')).toBeVisible()
  // A new query starts at the top again, on its first few rows.
  await searchBox(page).fill('harbor')
  await expect(page.getByTestId('search-titles').getByTestId('tile')).toHaveCount(1)
  await expect(page.getByTestId('search-titles').getByTestId('tile')).toHaveAttribute('aria-label', 'Harbor Lights')
  await expect(rows).toHaveCount(6)
  await expect.poll(() => page.evaluate(() => window.scrollY)).toBe(0)
})

test('nothing found says so with a hint; loading shows skeletons in the page, not a blank screen', async ({ page }) => {
  await page.addInitScript(() => {
    const original = window.fetch.bind(window)
    window.fetch = async (input, init) => {
      const request = new Request(input, init)
      if (new URL(request.url).pathname === '/api/v1/search') await new Promise((done) => setTimeout(done, 900))
      return original(request)
    }
  })
  await enter(page, '/search?q=zzzz')
  await expect(page.getByTestId('search-loading')).toBeVisible()
  await expect(page.getByTestId('rail')).toBeVisible()
  await expect(page.getByRole('heading', { name: 'No results for “zzzz”', exact: true })).toBeVisible()
  await expect(page.getByTestId('search').getByText('Check the spelling, or try fewer words.')).toBeVisible()
  await expect(page.getByTestId('search-loading')).toHaveCount(0)
  await expect(sections(page)).toHaveCount(0)
  await expect(results(page).getByRole('button')).toHaveCount(0)
  // While the next query loads, the answer on screen stays up instead of flashing empty.
  await searchBox(page).fill('harbor')
  await expect(page.getByTestId('search-titles')).toBeVisible()
  await searchBox(page).fill('metro')
  await expect(results(page)).toHaveAttribute('data-stale', 'true')
  await expect(page.getByTestId('search-titles')).toBeVisible()
  await expect.poll(() => sectionNames(page)).toEqual(['Live TV'])
  await expect(results(page)).not.toHaveAttribute('data-stale', 'true')
})

test('a narrow bar shows the magnifier alone; the box opens over the bar while it is in use', async ({ page }) => {
  await page.setViewportSize({ width: 900, height: 700 })
  await enter(page)
  await expect(page.getByTestId('hero-play')).toHaveAttribute('data-focused', 'true')
  const control = page.getByTestId('nav-search')
  const idle = await rect(control)
  expect(idle.width).toBeLessThan(48)
  await expect(page.getByTestId('nav-my-list')).toBeVisible()
  expect(await fits(page)).toBe(true)
  await control.click()
  await expect(searchBox(page)).toBeFocused()
  const open = await rect(control)
  expect(open.width).toBeGreaterThan(700)
  expect(open.x + open.width).toBeLessThanOrEqual(900)
  expect(open.y + open.height).toBeLessThanOrEqual((await rect(page.getByTestId('rail'))).height)
  expect(await fits(page)).toBe(true)
  await page.keyboard.type('harbor')
  await expect(page.getByTestId('search-titles')).toBeVisible()
  await expect(searchBox(page)).toBeFocused()
  // Down into the results closes it again: the names are back.
  await page.keyboard.press('ArrowDown')
  await expect(page.getByTestId('search-broadcast').first()).toHaveAttribute('data-focused', 'true')
  expect((await rect(control)).width).toBeLessThan(48)
  await expect(page.getByTestId('nav-my-list')).toBeVisible()
  // From 1000 px the field is always there.
  await page.setViewportSize({ width: 1001, height: 700 })
  expect((await rect(control)).width).toBeGreaterThan(120)
  await expect(searchBox(page)).toHaveValue('harbor')
  expect(await fits(page)).toBe(true)
})

test.describe('on a phone', () => {
  test.use(PHONE)

  test('the Search tab opens the same results page with the box at its top; nothing scrolls sideways', async ({ page }) => {
    await enter(page)
    await expect(page.getByTestId('home')).toBeVisible()
    await expect(page.getByRole('textbox')).toHaveCount(0)
    await page.getByTestId('nav-search').tap()
    await expect(page).toHaveURL(/\/search$/)
    const box = searchBox(page)
    await expect(box).toBeFocused()
    await expect(page.getByRole('textbox')).toHaveCount(1)
    await expect(page.getByTestId('search-idle')).toBeVisible()
    // The box is the first thing on the page.
    expect((await rect(page.getByRole('search'))).y).toBeLessThan(40)
    expect(await fits(page)).toBe(true)
    await box.fill('harbor')
    await expect(page).toHaveURL(/\/search\?q=harbor$/)
    await expect(page.getByTestId('search-titles')).toBeVisible()
    await expect(box).toBeFocused()
    expect(await sectionNames(page)).toEqual(['Live TV', 'Movies'])
    // A phone opens the live sections on three rows each.
    await expect(page.getByTestId('search-broadcast')).toHaveCount(3)
    expect(await fits(page)).toBe(true)
    for (const row of await page.locator('[data-testid="search-broadcast"], [data-testid="search-channel"], [data-testid="search-titles"] [data-testid="tile"]').all()) {
      const r = await rect(row)
      expect(r.x).toBeGreaterThanOrEqual(0)
      expect(r.x + r.width).toBeLessThanOrEqual(390)
    }
    await expect(page.getByTestId('search').locator('.chip')).toHaveCount(0)
    await page.getByTestId('search-more-programmes').tap()
    await expect.poll(() => page.getByTestId('search-broadcast').count()).toBeGreaterThan(3)
    expect(await fits(page)).toBe(true)

    // Open the poster and come back: the same query and results.
    await page.getByTestId('search-titles').getByTestId('tile').tap()
    await expect(page).toHaveURL(/\/title\//)
    await page.goBack()
    await expect(page).toHaveURL(/\/search\?q=harbor$/)
    await expect(searchBox(page)).toHaveValue('harbor')
    await expect(page.getByTestId('search-titles')).toBeVisible()
    // And Back once more leaves search for Home.
    await page.goBack()
    await expect(page.getByTestId('home')).toBeVisible()

    for (const [query, heading] of [['zzzz', 'No results for “zzzz”'], ['metro', 'Live TV']] as const) {
      await page.getByTestId('nav-search').tap()
      await expect(page).toHaveURL(/\/search$/)
      await expect(searchBox(page)).toHaveValue('')
      await searchBox(page).fill(query)
      await expect(page.getByTestId('search').getByRole('heading', { name: heading, exact: true })).toBeVisible()
      expect(await fits(page)).toBe(true)
    }
  })
})

for (const form of ['desktop', 'phone'] as const) {
  test(`the search field types and its microphone button listens on ${form}`, async ({ page }) => {
    if (form === 'phone') await page.setViewportSize(PHONE.viewport)
    await page.addInitScript(() => {
      Object.assign(window, { SpeechRecognition: class { start() {} abort() {} } })
    })
    await enter(page)
    if (form === 'phone') await page.getByTestId('nav-search').click()
    // The field is a text field: clicking it never turns the microphone on. Its button does.
    await searchBox(page).click()
    await expect(searchBox(page)).toHaveAttribute('placeholder', 'Search')
    await expect(searchBox(page)).toBeFocused()
    await page.getByRole('button', { name: 'Search by voice', exact: true }).click()
    await expect(searchBox(page)).toHaveAttribute('placeholder', 'Listening…')
    await expect(page.getByRole('button', { name: 'Stop listening', exact: true })).toHaveAttribute('aria-pressed', 'true')
    // Going back to the field to type turns the microphone off.
    await searchBox(page).click()
    await expect(searchBox(page)).toHaveAttribute('placeholder', 'Search')
    await page.keyboard.type('Harbor')
    await expect(page).toHaveURL(/search\?q=Harbor$/)
    await page.keyboard.type(' Lights')
    await expect(searchBox(page)).toHaveValue('Harbor Lights')
    await expect(searchBox(page)).toBeFocused()
    await expect(page).toHaveURL(/search\?q=Harbor%20Lights$/)
  })
}

async function installVoiceBridge(page: Page, inlineVoice = true) {
  await page.addInitScript((inline) => {
    Object.assign(window, { StreamHubTV: {
      play: () => true, signedOut() {}, deliverToken() {},
      capabilities: () => JSON.stringify({ voice_search: true, inline_voice_search: inline }),
      message: (raw: string) => {
        const m = JSON.parse(raw)
        if (m.kind === 'voice_command') sessionStorage.setItem('test.voice', m.command)
        return true
      },
    } })
  }, inlineVoice)
}

test('physical typing takes over TV voice search and keeps multiword input across query updates', async ({ page }) => {
  await installVoiceBridge(page)
  await enter(page)
  await expect(page.getByTestId('hero-play')).toBeVisible()
  await focusBarEntry(page, 'nav-search')
  await page.keyboard.press('Enter')
  await expect(searchBox(page)).toHaveAttribute('placeholder', 'Listening…')
  await page.keyboard.type('Harbor')
  await expect(searchBox(page)).toHaveValue('Harbor')
  await expect(page).toHaveURL(/search\?q=Harbor$/)
  await page.evaluate(() => {
    const shell = window.streamhubShell as unknown as { message: (json: string) => boolean }
    shell.message(JSON.stringify({ v: 1, kind: 'voice', state: 'final', text: 'stale speech' }))
  })
  await page.keyboard.type(' Lights')
  await expect(searchBox(page)).toHaveValue('Harbor Lights')
  await expect(page).toHaveURL(/search\?q=Harbor%20Lights$/)
})

test('a hardware keyboard can type on the focused TV search field before activating the microphone', async ({ page }) => {
  await installVoiceBridge(page)
  await enter(page)
  await expect(page.getByTestId('hero-play')).toHaveAttribute('data-focused', 'true')
  await focusBarEntry(page, 'nav-search')
  await page.keyboard.type('Sunday League')
  await expect(page).toHaveURL(/search\?q=Sunday%20League$/)
  await expect(searchBox(page)).toHaveValue('Sunday League')
  expect(await page.evaluate(() => sessionStorage.getItem('test.voice'))).toBeNull()
})

test('a second activation of the TV search field opens typing and keeps the keyboard focused', async ({ page }) => {
  await installVoiceBridge(page)
  await enter(page)
  await searchBox(page).click()
  await expect(searchBox(page)).toHaveAttribute('placeholder', 'Listening…')
  await searchBox(page).click()
  await expect(searchBox(page)).toBeEditable()
  await expect(searchBox(page)).toBeFocused()
  await page.keyboard.type('Harbor Lights')
  await expect(searchBox(page)).toHaveValue('Harbor Lights')
})

test('activating the TV search field listens inline, shows partial speech and submits the final words', async ({ page }) => {
  await installVoiceBridge(page)
  await enter(page)
  await expect(page.getByTestId('hero-play')).toBeVisible()
  await focusBarEntry(page, 'nav-search')
  expect(await page.evaluate(() => sessionStorage.getItem('test.voice'))).toBeNull()
  await page.keyboard.press('Enter')
  await expect(searchBox(page)).toHaveAttribute('placeholder', 'Listening…')
  expect(await page.evaluate(() => sessionStorage.getItem('test.voice'))).toBe('start')
  const say = (state: string, text: string) => page.evaluate(({ state, text }) => {
    const shell = window.streamhubShell as unknown as { message: (json: string) => boolean }
    shell.message(JSON.stringify({ v: 1, kind: 'voice', state, text }))
  }, { state, text })
  await say('partial', 'harb')
  await expect(searchBox(page)).toHaveValue('harb')
  await say('final', 'harbor')
  await expect(page).toHaveURL(/search\?q=harbor$/)
  await expect(page.getByTestId('search-results').getByRole('region', { name: 'Movies', exact: true }).getByTestId('tile')).toContainText('Harbor Lights')
  await searchBox(page).click()
  await expect(searchBox(page)).toBeEditable()
  await searchBox(page).fill('Netflix')
  await page.getByRole('link', { name: 'Netflix', exact: true }).click()
  await expect(page.getByRole('heading', { name: 'Netflix' })).toBeVisible()
})

test('an actor opens their movies and TV series and Back returns to the query', async ({ page }) => {
  await enter(page, '/search?q=Casey')
  await page.getByRole('link', { name: 'Casey Vale' }).click()
  await expect(page.getByRole('heading', { name: 'Casey Vale' })).toBeVisible()
  const filmography = page.getByRole('region', { name: 'Filmography', exact: true })
  await expect(filmography.getByRole('link', { name: /Harbor Lights/ })).toBeVisible()
  await page.getByRole('button', { name: 'TV series', exact: true }).click()
  await expect(filmography.getByRole('link', { name: /Low Tide/ })).toBeVisible()
  await expect(filmography.getByRole('link', { name: /Harbor Lights/ })).toHaveCount(0)
  await page.goBack()
  await expect(page.getByRole('link', { name: 'Casey Vale' })).toBeVisible()
})

test('a result can be saved and removed without losing the query, scroll or opener', async ({ page }) => {
  await enter(page, '/search?q=harbor')
  const opener = page.getByRole('button', { name: 'More actions for Harbor Lights', exact: true })
  await opener.scrollIntoViewIfNeeded()
  const top = await page.evaluate(() => scrollY)
  await opener.click()
  // The actions fan out beside the corner button as round icons, each named for what it will do.
  const menu = page.getByRole('toolbar', { name: 'More actions for Harbor Lights' })
  const action = menu.getByRole('button', { name: /^(Add to|Remove from) My List$/ })
  await expect(action).toBeVisible()
  const savedBefore = (await action.getAttribute('aria-label'))!.startsWith('Remove')
  await action.click()
  await expect(page.getByRole('status').filter({ hasText: savedBefore ? 'Removed from My List.' : 'Added to My List.' })).toBeVisible()
  await page.keyboard.press('Escape')
  await expect(menu).toBeHidden()
  await expect(opener).toHaveAttribute('aria-expanded', 'false')
  await expect(page).toHaveURL(/search\?q=harbor$/)
  expect(await page.evaluate(() => scrollY)).toBe(top)
  await opener.click()
  await menu.getByRole('button', { name: savedBefore ? 'Add to My List' : 'Remove from My List' }).click()
  await page.keyboard.press('Escape')
  await expect(menu).toBeHidden()
})

test('TV remote opens voice then the keyboard using only the search field', async ({ page }) => {
  await installVoiceBridge(page)
  await enter(page)
  await expect(page.getByTestId('hero-play')).toHaveAttribute('data-focused', 'true')
  await expect(page.getByRole('button', { name: /^(Type search|Search by voice|Stop listening)$/ })).toHaveCount(0)
  await focusBarEntry(page, 'nav-search')
  await page.keyboard.press('Enter')
  await expect(searchBox(page)).toHaveAttribute('placeholder', 'Listening…')
  await page.keyboard.press('Enter')
  await expect(searchBox(page)).toBeFocused()
  await expect(searchBox(page)).toBeEditable()
  expect(await page.evaluate(() => sessionStorage.getItem('test.voice'))).toBe('stop')
  await page.keyboard.type('Harbor Lights')
  await expect(page).toHaveURL(/search\?q=Harbor%20Lights$/)
})

test('Search has a named phone landmark, page title and heading', async ({ page }) => {
  await page.setViewportSize(PHONE.viewport)
  await enter(page, '/search')
  await expect(page).toHaveTitle('Search · StreamHub')
  const search = page.getByRole('main', { name: 'Search' })
  await expect(search.getByRole('heading', { level: 1, name: 'Search', exact: true })).toBeAttached()
  await expect(search.getByRole('textbox', { name: 'Search', exact: true })).toBeVisible()
})

test('settings help describes three input methods and returns focus to its opener', async ({ page }) => {
  await enter(page, '/settings?tab=appearance')
  const tab = page.getByRole('tab', { name: 'Appearance' })
  await expect(tab).toHaveAttribute('aria-selected', 'true')
  await expect(page.getByRole('tabpanel', { name: 'Appearance' })).toBeVisible()
  const radios = page.getByRole('radiogroup', { name: 'Theme' })
  await expect(radios.getByRole('radio', { checked: true })).toHaveCount(1)
  const oled = page.getByTestId('theme-oled')
  await oled.press('Space')
  await expect(oled).toHaveAttribute('aria-checked', 'true')
  await expect(radios.getByRole('radio', { checked: true })).toHaveCount(1)
  for (const control of await page.getByRole('tablist', { name: 'Settings' }).getByRole('tab').all()) {
    const pair = await control.evaluate(el => document.getElementById(el.getAttribute('aria-controls')!)?.getAttribute('aria-labelledby') === el.id)
    expect(pair).toBe(true)
  }
  const opener = page.getByRole('button', { name: 'Controls and shortcuts' })
  await opener.click()
  const help = page.getByRole('dialog', { name: 'Controls and shortcuts' })
  await help.getByRole('tab', { name: 'Touch' }).click()
  await expect(help.getByRole('tabpanel', { name: 'Touch' })).toContainText('double-tap the left half')
  await help.getByRole('tab', { name: 'Remote' }).click()
  await expect(help.getByRole('tabpanel', { name: 'Remote' })).toContainText('Back')
  await page.keyboard.press('Escape')
  await expect(opener).toBeFocused()
  await page.keyboard.press('Shift+?')
  await expect(help).toBeVisible()
  await help.getByRole('tab', { name: 'Keyboard' }).click()
  await expect(help.getByRole('tabpanel', { name: 'Keyboard' })).toContainText('Type a search')
})

test('source labels focus their inputs and validation describes and focuses the first error', async ({ page }) => {
  await enter(page, '/sources', 'owner')
  await page.getByRole('button', { name: 'Add Jellyfin' }).click()
  const dialog = page.getByRole('dialog', { name: 'Add Jellyfin' })
  await dialog.locator('label').filter({ hasText: 'Password' }).click()
  await expect(dialog.getByLabel('Password')).toBeFocused()
  await dialog.getByRole('button', { name: 'Add source' }).click()
  const name = dialog.getByRole('textbox', { name: 'Name', exact: true })
  await expect(name).toBeFocused()
  await expect(name).toHaveAttribute('aria-invalid', 'true')
  await expect(name).toHaveAccessibleDescription('Give the source a name')
})


test('a TV without inline voice offers a focused editable keyboard action', async ({ page }) => {
  await installVoiceBridge(page, false)
  await enter(page)
  await expect(page.getByRole('button', { name: 'Search by voice' })).toHaveCount(0)
  await searchBox(page).click()
  await expect(searchBox(page)).toBeEditable()
  await expect(searchBox(page)).toBeFocused()
  await expect(page.getByRole('status').filter({ hasText: 'Typing' })).toBeAttached()
})

test('Space toggles each service state and viewing progress announces its subject', async ({ page }) => {
  await enter(page, '/sources', 'owner')
  const service = page.getByRole('switch', { name: 'Netflix', exact: true })
  await expect(service).toBeVisible()
  const before = await service.getAttribute('aria-checked')
  expect(['true', 'false']).toContain(before)
  await service.press('Space')
  await expect(service).toHaveAttribute('aria-checked', before === 'true' ? 'false' : 'true')
  await service.press('Space')
  await expect(service).toHaveAttribute('aria-checked', before!)
  await page.goto('/')
  const bars = page.getByRole('progressbar')
  await expect(bars.first()).toBeAttached()
  for (const bar of await bars.all()) {
    await expect(bar).toHaveAccessibleName(/(Programme|Viewing) progress · .+/)
    await expect(bar).toHaveAttribute('aria-valuenow', /^\d+$/)
  }
})
