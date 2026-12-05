import { expect, test, type Page } from '@playwright/test'

// The title page of a series, a season and an episode (mock fixtures): where an episode sits, Back climbing
// to its season and show, the season strip, the household's activity and More like this.
const PROFILES = {
  owner: { id: 'p1', name: 'Owner', avatar: null, is_admin: true, theme_id: 'midnight', languages: ['eng'], has_pin: false, kids: false, disclaimer_accepted_version: '1.0' },
  kids: { id: 'p3', name: 'Kids', avatar: null, is_admin: false, theme_id: 'oled', languages: ['eng'], has_pin: true, kids: true, disclaimer_accepted_version: '1.0' },
}
const SHOW = '/title/tmdb%3Atv%3A201'
const SEASON = '/title/tmdb%3Aseason%3A201%3A1'
const EPISODE = '/title/tmdb%3Aepisode%3A201%3A1%3A2'

async function enter(page: Page, path: string, who: keyof typeof PROFILES = 'owner') {
  await page.addInitScript((profile) => {
    sessionStorage.setItem('mock.accepted', JSON.stringify(['p1', 'p2', 'p3']))
    if (!localStorage.getItem('sh.session.v1')) localStorage.setItem('sh.session.v1', JSON.stringify({ access: `mock-access-${profile.id}`, refresh: `mock-refresh-${profile.id}`, profile }))
  }, PROFILES[who])
  await page.goto(path)
  await expect(page.getByTestId('title-detail')).toBeVisible()
}

test('an episode names its show and season, and Back climbs to the season, then the show', async ({ page }) => {
  await enter(page, EPISODE)
  const detail = page.getByTestId('title-detail')
  await expect(page.getByRole('heading', { level: 1 })).toHaveText('Low Tide')
  await expect(page.getByTestId('title-show-link')).toHaveAttribute('role', 'link')
  await expect(detail.locator('.tp-sub')).toHaveText('Slack Water')
  await expect(page.getByTestId('title-season-link')).toHaveText('Season 1')
  await expect(detail.locator('.tp-se')).toContainText('Episode 2 of 6')
  await expect(detail.locator('.tp-rating')).toHaveText('TV-14')
  // The strip outlines this episode; the first one carries a watched tick.
  const strip = page.getByTestId('episodes')
  await expect(strip.getByTestId('episode')).toHaveCount(6)
  await expect(strip.locator('[aria-current="page"]')).toContainText('Slack Water')
  await expect(strip.getByTestId('episode').first().locator('.ds-tick')).toHaveCount(1)
  // Opened directly (no title page before it): Back goes up, not out.
  await page.keyboard.press('Escape')
  await expect(page).toHaveURL(new RegExp(`${SEASON}$`))
  await expect(page.getByTestId('title-detail').locator('.tp-sub')).toHaveText('Season 1')
  await page.keyboard.press('Escape')
  await expect(page).toHaveURL(new RegExp(`${SHOW}$`))
  await expect(page.getByRole('heading', { level: 1 })).toHaveText('Low Tide')
})

test('from the show, an episode opens its page and Back returns to the show; the links lead up too', async ({ page }) => {
  await enter(page, SHOW)
  const third = page.getByTestId('episodes').getByTestId('episode').nth(2)
  await expect(third).toHaveAttribute('href', '/title/tmdb%3Aepisode%3A201%3A1%3A3')
  const tabOpened = page.context().waitForEvent('page')
  await third.click({ modifiers: ['Control'] })
  const tab = await tabOpened
  await expect(tab).toHaveURL(/tmdb%3Aepisode%3A201%3A1%3A3$/)
  await tab.close()
  await expect(page).toHaveURL(new RegExp(`${SHOW}$`))
  await third.click()
  await expect(page).toHaveURL(/tmdb%3Aepisode%3A201%3A1%3A3$/)
  await expect(page.getByTestId('title-detail').locator('.tp-sub')).toHaveText('What the Net Held')
  await third.click()
  // The arrows only move between cards: holding OK fans the card's actions out as round icons, the key
  // coming up presses none of them, and closing the fan puts focus back on the card.
  const opener = third.locator('..').getByTestId('media-card-actions')
  await page.keyboard.down('Enter')
  const fan = page.getByRole('toolbar', { name: /^More actions for / })
  await expect(fan.getByRole('button', { name: 'Thumbs up', exact: true })).toBeVisible()
  await page.keyboard.up('Enter')
  const save = fan.getByRole('button', { name: /^(Add to|Remove from) My List$/ })
  await expect(save).toHaveAttribute('data-focused', 'true')
  await expect(opener).toHaveAttribute('aria-expanded', 'true')
  await page.keyboard.press('Escape')
  await expect(third).toBeFocused()
  await expect(opener).toHaveAttribute('aria-expanded', 'false')
  // Along the strip: the next episode replaces this one, so Back still returns to the show.
  await page.getByTestId('episodes').getByTestId('episode').nth(3).click()
  await expect(page).toHaveURL(/tmdb%3Aepisode%3A201%3A1%3A4$/)
  await page.keyboard.press('Escape')
  await expect(page).toHaveURL(new RegExp(`${SHOW}$`))
  // The season chip and the show name are links.
  await page.goto(EPISODE)
  await page.getByTestId('title-season-link').click()
  await expect(page).toHaveURL(new RegExp(`${SEASON}$`))
  await page.getByTestId('title-show-link').click()
  await expect(page).toHaveURL(new RegExp(`${SHOW}$`))
})

test('the remote reaches the show link and the season chip above the actions', async ({ page }) => {
  // The episode is navigable while its season and show requests are in flight.
  await page.addInitScript(() => {
    const fetch = window.fetch.bind(window)
    const waiting = new Promise<void>(resolve =>
      window.addEventListener('release-season', () => resolve(), { once: true }))
    window.fetch = async (input, init) => {
      const url = input instanceof Request ? input.url : String(input)
      if (/\/titles\/tmdb:(season|tv):201(?:[:/?]|$)/.test(decodeURIComponent(url))) await waiting
      return fetch(input, init)
    }
  })
  await enter(page, EPISODE)
  await expect(page.getByTestId('title-play')).toHaveAttribute('data-focused', 'true')
  await page.keyboard.press('ArrowUp')
  await expect(page.getByTestId('title-season-link')).toHaveAttribute('data-focused', 'true')
  await page.keyboard.press('ArrowUp')
  await expect(page.getByTestId('title-show-link')).toHaveAttribute('data-focused', 'true')
  await page.keyboard.press('ArrowDown')
  await page.keyboard.press('ArrowDown')
  await expect(page.getByTestId('title-play')).toHaveAttribute('data-focused', 'true')
  // Down from the actions reaches the season strip even when cards arrive after the keypress.
  await page.keyboard.press('ArrowDown')
  await page.evaluate(() => window.dispatchEvent(new Event('release-season')))
  await expect(page.getByTestId('episode').first()).toBeVisible()
  await expect(page.locator('[data-focused="true"]')).toHaveAttribute('data-focus-key', /^(season:|episodes::)/)
})

test('activity, cast and more like this; a kids profile sees only the kids', async ({ page, browser }) => {
  await enter(page, SHOW)
  // One line under the actions names who; OK on it opens the detail in a panel, Back closes it.
  await expect(page.getByTestId('title-activity-line')).toContainText('Activity by you, Guest and Kids')
  await page.getByTestId('title-activity-line').click()
  const activity = page.getByTestId('title-activity')
  await expect(activity.getByTestId('activity-entry')).toHaveCount(3)
  await expect(activity.getByTestId('activity-entry').nth(0)).toContainText('You')
  await expect(activity.getByTestId('activity-entry').nth(0)).toContainText('Watching S1 · E2 · 33 min left')
  await expect(activity.getByTestId('activity-entry').nth(1)).toContainText('Finished Season 1')
  await expect(activity.getByTestId('activity-entry').nth(2)).toContainText('Added to My List')
  await page.keyboard.press('Escape')
  await expect(page.getByTestId('title-activity-line')).toBeFocused()
  await expect(page.getByTestId('title-cast').getByRole('link')).toHaveCount(6)
  const similar = page.getByTestId('title-similar')
  await expect(similar.getByTestId('tile').first()).toBeVisible()
  await expect(similar.getByTestId('tile-available').first()).toBeVisible()
  // An episode's page shows the series' activity and recommendations.
  await page.goto(EPISODE)
  await page.getByTestId('title-activity-line').click()
  await expect(page.getByTestId('title-activity').getByTestId('activity-entry')).toHaveCount(3)

  const kids = await browser.newContext()
  const kid = await kids.newPage()
  await enter(kid, SHOW, 'kids')
  await kid.getByTestId('title-activity-line').click()
  await expect(kid.getByTestId('title-activity').getByTestId('activity-entry')).toHaveCount(1)
  await expect(kid.getByTestId('title-activity')).toContainText('You')
  await expect(kid.getByTestId('title-activity')).not.toContainText('Guest')
  await kids.close()
})

test('mark watched and unwatched from the glass button', async ({ page }) => {
  await enter(page, '/title/tmdb%3Amovie%3A104')
  const watched = page.getByRole('button', { name: 'Mark watched', exact: true })
  await watched.click()
  const unwatch = page.getByRole('button', { name: 'Mark unwatched', exact: true })
  await expect(unwatch).toHaveAttribute('aria-pressed', 'true')
  await unwatch.click()
  await expect(page.getByRole('button', { name: 'Mark watched', exact: true })).toHaveAttribute('aria-pressed', 'false')
})

test('remembering a non-default edition saves its own selected audio track', async ({ page }) => {
  await enter(page, '/title/tmdb%3Amovie%3A103?choose=1')
  await page.getByRole('group', { name: 'Remember my next verified edition and audio choice' }).getByRole('button', { name: 'On', exact: true }).click()
  await page.getByRole('button', { name: /^Audio for IPTV/ }).click()
  await page.getByRole('dialog').last().getByRole('button', { name: /French/ }).click()
  const saved = page.waitForRequest(req => req.method() === 'PUT' && req.url().includes('/playback/preference'))
  await page.locator('.source-choice').filter({ hasText: 'IPTV' }).click()
  const query = new URL((await saved).url()).searchParams
  expect(query.get('variant_id')).toBe('mock:s_xt:tmdb:movie:103')
  expect(query.get('audio_track')).toBe('1')
  await expect(page).toHaveURL(/audio=1/)
})

test('coming back up to Play with the remote shows the page from its top again', async ({ page }) => {
  await enter(page, SHOW)
  const play = page.getByTestId('title-play')
  await expect(play).toHaveAttribute('data-focused', 'true')
  for (let i = 0; i < 12 && await page.evaluate(() => window.scrollY) < 200; i++) await page.keyboard.press('ArrowDown')
  expect(await page.evaluate(() => window.scrollY)).toBeGreaterThan(200)
  for (let i = 0; i < 12 && await play.getAttribute('data-focused') !== 'true'; i++) await page.keyboard.press('ArrowUp')
  await expect(play).toHaveAttribute('data-focused', 'true')
  // The title and the artwork sit above Play: they are back on screen, not cut off under the bar.
  await expect.poll(() => page.evaluate(() => window.scrollY)).toBe(0)
  await expect(page.getByRole('heading', { level: 1 })).toBeInViewport({ ratio: 1 })
})

// Picture and sound badges and the critics' scores (fixtures in src/mocks/fixtures.ts, titleExtras).
const FILM = '/title/tmdb%3Amovie%3A101'

test('a film shows its picture and sound badges and fresh critic and audience scores', async ({ page }) => {
  await enter(page, FILM)
  const meta = page.getByTestId('title-meta')
  // Year, runtime, genres, then the boxed rating; the copy's picture and sound sit at the end of the actions line.
  await expect(meta).toContainText('2024')
  await expect(meta).toContainText('1h 58m')
  await expect(meta.locator('.tp-rating')).toHaveText('PG-13')
  await expect(page.getByTestId('title-format-video')).toHaveText('4K Dolby Vision')
  await expect(page.getByTestId('title-format-audio')).toContainText('English (AC3 5.1)')
  // Critic scores replace TMDB's star.
  await expect(meta.locator('.ds-star')).toHaveCount(0)
  const scores = page.getByTestId('title-ratings').locator('.tp-score')
  // IMDb, critics, audience, Metacritic, then TMDB's own vote.
  await expect(scores).toHaveCount(5)
  await expect(scores.nth(0)).toHaveAttribute('aria-label', 'IMDb 7.8 out of 10')
  await expect(scores.nth(1)).toHaveAttribute('data-source', 'rt_critics')
  await expect(scores.nth(1)).toHaveAttribute('data-fresh', 'true')
  await expect(scores.nth(1)).toContainText('93%')
  await expect(scores.nth(1)).toHaveAttribute('aria-label', 'Rotten Tomatoes critics 93%, fresh')
  await expect(scores.nth(2)).toContainText('85%')
  await expect(scores.nth(3).locator('.tp-score-meta')).toHaveAttribute('data-band', 'good')
  await expect(scores.nth(4)).toHaveAttribute('data-source', 'tmdb')
  // Nothing new takes focus: the remote still starts on Play and moves along the actions.
  await expect(page.getByTestId('title-play')).toBeFocused()
  // The version picker says what each copy is.
  await page.goto(`${FILM}?choose=1`)
  await expect(page.locator('.source-choice').first()).toContainText('4K · Dolby Vision · Atmos')
})

test('rotten scores, plain HD and surround read as such; without scores the TMDB star stays', async ({ page }) => {
  await enter(page, '/title/tmdb%3Amovie%3A104')
  await expect(page.getByTestId('title-format-video')).toHaveText('1080p HDR10')
  const critics = page.getByTestId('title-ratings').locator('[data-source="rt_critics"]')
  await expect(critics).toHaveAttribute('data-fresh', 'false')
  await expect(critics).toHaveAttribute('aria-label', 'Rotten Tomatoes critics 41%, rotten')
  await expect(page.getByTestId('title-ratings').locator('.tp-score-meta')).toHaveAttribute('data-band', 'bad')
  await page.goto('/title/tmdb%3Amovie%3A107')
  await expect(page.getByTestId('title-detail')).toBeVisible()
  // SDR at 720p: only the resolution is worth saying.
  await expect(page.getByTestId('title-format-video')).toHaveText('720p')
  await expect(page.getByTestId('title-ratings')).toHaveCount(0)
  await expect(page.getByTestId('title-meta').locator('.ds-star')).toContainText('7.4')
})

test('on a phone the badges and scores wrap inside the page', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 })
  await enter(page, FILM)
  await expect(page.getByTestId('title-ratings')).toBeVisible()
  const overflow = await page.evaluate(() => document.documentElement.scrollWidth - window.innerWidth)
  expect(overflow).toBeLessThanOrEqual(0)
  const box = await page.getByTestId('title-ratings').boundingBox()
  expect(box && box.x + box.width).toBeLessThanOrEqual(390)
})

test('an episode in focus shows its number, name and brief summary under the strip, at a fixed height', async ({ page }) => {
  await enter(page, EPISODE)
  const spot = page.getByTestId('episode-spotlight')
  // By default: this page's own episode.
  await expect(spot).toContainText('S1 · E2 · Slack Water')
  await expect(spot).toContainText('pulls up a net that is not theirs')
  const height = (await spot.boundingBox())!.height
  const cards = page.getByTestId('episodes').getByTestId('episode')
  // A mouse over a card spotlights it; the long summary is clamped to three lines and the area keeps its height.
  await cards.nth(2).hover()
  await expect(spot).toContainText('S1 · E3 · What the Net Held')
  const summary = page.getByTestId('episode-spotlight-summary')
  await expect(summary).toContainText('A body in the catch')
  const lines = await summary.evaluate((el) => Math.round(el.getBoundingClientRect().height / parseFloat(getComputedStyle(el).lineHeight)))
  expect(lines).toBeLessThanOrEqual(3)
  expect((await spot.boundingBox())!.height).toBe(height)
  // The arrows move it along; an episode with no summary shows its name alone, the area still the same height.
  await page.keyboard.press('ArrowRight')
  await page.keyboard.press('ArrowRight')
  await page.keyboard.press('ArrowRight')
  await expect(spot).toContainText('S1 · E6 · Spring Tide')
  await expect(summary).toHaveCount(0)
  expect((await spot.boundingBox())!.height).toBe(height)
  // A desktop card carries no summary of its own; there is no Full plot any more.
  await expect(page.getByTestId('still-summary')).toHaveCount(0)
  await expect(page.getByText(/full plot/i)).toHaveCount(0)
})

test('a series page spotlights the next episode to watch', async ({ page }) => {
  await enter(page, SHOW)
  const spot = page.getByTestId('episode-spotlight')
  // The first episode is watched (it carries the tick), so the second is the next one.
  await expect(spot).toContainText('S1 · E2 · Slack Water')
})

test('on a touch screen each episode card carries two lines of its summary instead', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 })
  await enter(page, SHOW)
  await expect(page.getByTestId('episode-spotlight')).toHaveCount(0)
  const third = page.getByTestId('episodes').getByTestId('episode').nth(2)
  const summary = third.getByTestId('still-summary')
  await expect(summary).toContainText('A body in the catch')
  const lines = await summary.evaluate((el) => Math.round(el.getBoundingClientRect().height / parseFloat(getComputedStyle(el).lineHeight)))
  expect(lines).toBeLessThanOrEqual(2)
  await expect(page.getByTestId('episodes').getByTestId('episode').nth(5).getByTestId('still-summary')).toHaveCount(0)
  await page.goto(FILM)
  await expect(page.getByTestId('title-detail')).toBeVisible()
  await expect(page.getByText(/full plot/i)).toHaveCount(0)
})
