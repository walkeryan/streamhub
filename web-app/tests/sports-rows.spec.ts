import { expect, test, type Page } from '@playwright/test'
import { asOwner, pickSport, sportOptions, stubSports, type StubEvent } from './sports-helpers'

// Live sport only, replays in a row of their own, real games ahead of labels, and one button for the sport.
const feed = (id: string, number: number) => [{ id, number }]
const SLATE: StubEvent[] = [
  // The guide's order is by start: a label is on first, and a label is the first thing to come.
  { id: 'label-live', title: 'NFL Tonight', sport: 'American football', startMin: -40, feeds: feed('L1', 1) },
  { id: 'game-live', title: 'Rivermen at Highlanders', sport: 'American football', startMin: -10, home: 'Highlanders', away: 'Rivermen', feeds: feed('G1', 2) },
  { id: 'label-next', title: 'College Football', sport: 'American football', startMin: 30, feeds: feed('L2', 3) },
  { id: 'game-next', title: 'Otters at Herons', sport: 'American football', startMin: 60, home: 'Herons', away: 'Otters', feeds: feed('G2', 4) },
  { id: 'game-late', title: 'Owls at Foxes', sport: 'American football', startMin: 150, home: 'Foxes', away: 'Owls', feeds: feed('G3', 5) },
  { id: 'game-tomorrow', title: 'Elks at Wolves', sport: 'American football', startMin: 24 * 60 + 30, home: 'Wolves', away: 'Elks', feeds: feed('G4', 6) },
  { id: 'tennis', title: 'Championship Final', sport: 'Tennis', startMin: -20, lengthMin: 80, feeds: feed('T1', 7) },
  { id: 'replay-later', title: 'Replay: Kestrels at Badgers', sport: 'American football', startMin: 90, replay: true, home: 'Badgers', away: 'Kestrels', feeds: feed('R1', 8) },
  { id: 'replay-now', title: 'Cup encore', sport: 'American football', startMin: -15, replay: true, live: false, feeds: feed('R2', 9) },
  { id: 'replay-soon', title: 'Classic final', sport: 'Tennis', startMin: 45, replay: true, feeds: feed('R3', 10) },
]
const titles = (page: Page, section: string, sport?: string) => page.locator(`[data-testid="${section}"]${sport ? `[data-sport="${sport}"]` : ''}`).getByTestId('sports-listing').evaluateAll((tiles) => tiles.map((tile) => tile.querySelector('.sports-tile-title')?.textContent))
const queries = (page: Page) => page.evaluate(() => ((window as unknown as { sportsQueries?: string[] }).sportsQueries ?? []).map((search) => Object.fromEntries(new URLSearchParams(search))))
/** Noon, so "today" holds every game of the slate whenever the suite runs. */
const atNoon = async (page: Page) => { const noon = new Date(); noon.setHours(12, 0, 0, 0); await page.clock.setFixedTime(noon) }

test.beforeEach(async ({ page }) => { await atNoon(page); await asOwner(page) })

test('the screen asks for live sport only, and a replay is in no list but Replays', async ({ page }) => {
  await stubSports(page, SLATE)
  await page.goto('/sports')
  await expect(page.getByTestId('sports-replays').getByTestId('sports-listing')).toHaveCount(3)
  await expect(page.getByTestId('sports-row')).toHaveCount(2)
  // Counted without replays: seven listings, not ten.
  await expect(page.getByTestId('sports-sport')).toHaveText('All sports · 7')
  for (const section of ['sports-live', 'sports-also-on', 'sports-row']) await expect(page.getByTestId(section).filter({ hasText: /encore|Replay|Classic/ })).toHaveCount(0)
  await expect(page.getByTestId('sports-hero')).not.toContainText(/encore|Replay|Classic/)
  const asked = await queries(page)
  // The day's page, Live now and each sport's row leave replays out; one request asks for them alone.
  expect(asked.filter((query) => query.status !== 'replay').map((query) => query.replays)).toEqual(asked.filter((query) => query.status !== 'replay').map(() => 'false'))
  expect(asked.filter((query) => query.status !== 'replay').length).toBeGreaterThanOrEqual(4)
  const replays = asked.filter((query) => query.status === 'replay')
  expect(replays.length).toBeGreaterThanOrEqual(1)
  expect(replays[0]).toMatchObject({ status: 'replay', days: '2', limit: '40', offset: '0', language: 'eng' })
  expect(replays[0]).not.toHaveProperty('replays')
  expect(replays[0]!.date).toBe(asked[0]!.date)
  // A sport picked, and a search: the list view and the Replays request follow both.
  await pickSport(page, 'Tennis')
  await expect(page.getByTestId('sports-replays').getByTestId('sports-listing')).toHaveCount(1)
  await expect(page.getByTestId('sports-live').getByTestId('sports-listing')).toHaveCount(1)
  await expect(page.getByTestId('sports-upcoming')).not.toContainText('Classic final')
  const narrowed = (await queries(page)).filter((query) => query.sport === 'Tennis' && query.limit === '100' || query.status === 'replay' && query.sport === 'Tennis')
  expect(narrowed.map((query) => query.replays ?? query.status).sort()).toEqual(['false', 'replay'])
  await page.getByTestId('sports-filters').click()
  await page.getByLabel('Search games, teams or channels').fill('classic')
  await page.getByRole('button', { name: 'Done', exact: true }).click()
  await expect(page.getByTestId('sports-replays').getByTestId('sports-listing')).toHaveCount(1)
  await expect(page.getByTestId('sports-listing')).toHaveCount(1)
  expect((await queries(page)).some((query) => query.status === 'replay' && query.q === 'classic' && query.sport === 'Tennis')).toBe(true)
})

test('an older server that still sends replays among the games has them dropped from the live lists', async ({ page }) => {
  await page.addInitScript(() => { (window as unknown as { oldSportsServer: boolean }).oldSportsServer = true })
  await stubSports(page, SLATE)
  await page.goto('/sports')
  await expect(page.getByTestId('sports-replays').getByTestId('sports-listing')).toHaveCount(3)
  await expect(page.locator('[data-testid="sports-row"][data-sport="American football"]').getByTestId('sports-listing')).toHaveCount(6)
  expect(await titles(page, 'sports-row', 'American football')).toEqual(['Rivermen at Highlanders', 'NFL Tonight', 'Otters at Herons', 'Owls at Foxes', 'College Football', 'Elks at Wolves'])
  expect(await titles(page, 'sports-row', 'Tennis')).toEqual(['Championship Final'])
  await expect(page.getByTestId('sports-also-on')).toHaveCount(0)
  for (const title of ['Cup encore', 'Classic final', 'Replay: Kestrels at Badgers']) await expect(page.getByTestId('sports-listing').filter({ hasText: title })).toHaveCount(1)
  // The list view of one sport is guarded the same way.
  await pickSport(page, 'Football')
  await expect(page.getByTestId('sports-replays').getByTestId('sports-listing')).toHaveCount(2)
  await expect(page.getByTestId('sports-live')).not.toContainText('Cup encore')
  await expect(page.getByTestId('sports-also-on')).toHaveCount(0)
  await expect(page.getByTestId('sports-upcoming')).not.toContainText('Replay: Kestrels at Badgers')
})

test('Replays is one row at the foot: on now first, then to come in time order; a tile watches or opens its sheet', async ({ page }) => {
  await stubSports(page, SLATE, [{ id: 'N1', name: 'Example Sports 1', number: 901 }])
  await page.goto('/sports')
  const row = page.getByTestId('sports-replays')
  await expect(row).toHaveAttribute('aria-label', 'Replays')
  await expect(row.getByRole('heading', { name: 'Replays', exact: true })).toBeVisible()
  expect(await titles(page, 'sports-replays')).toEqual(['Cup encore', 'Classic final', 'Replay: Kestrels at Badgers'])
  // Under the sport rows, above the always-on channels.
  const order = await page.evaluate(() => Array.from(document.querySelectorAll('[data-testid=sports-row], [data-testid=sports-replays], [data-testid=sports-channels]'), (el) => el.getAttribute('data-testid')))
  expect(order).toEqual(['sports-row', 'sports-row', 'sports-replays', 'sports-channels'])
  const now = row.getByRole('button', { name: /Cup encore/ }), later = row.getByRole('button', { name: /Classic final/ })
  await expect(now).toContainText('Replay')
  await expect(now).toHaveAttribute('aria-label', 'Watch Cup encore, American football, replay, on Channel R2')
  // A replay to come opens its sheet, and Back returns to its tile; the remote moves along the row like any other.
  await later.click()
  await expect(page.getByTestId('sports-sheet')).toContainText('Classic final')
  await expect(page.getByTestId('sports-sheet').getByRole('button', { name: /Watch|Join/ })).toHaveCount(0)
  await page.keyboard.press('Escape')
  await expect(later).toHaveAttribute('data-focused', 'true')
  await page.keyboard.press('ArrowLeft')
  await expect(now).toHaveAttribute('data-focused', 'true')
  await page.keyboard.press('Enter')
  await expect(page).toHaveURL(/\/play\/ch%3Afixture%3AR2$/)
})

test('with no replay listed there is no Replays row', async ({ page }) => {
  await stubSports(page, SLATE.filter((event) => !event.replay))
  await page.goto('/sports')
  await expect(page.getByTestId('sports-row')).toHaveCount(2)
  await expect(page.getByTestId('sports-replays')).toHaveCount(0)
  await expect(page.getByTestId('sports')).not.toContainText('Replays')
})

test('a sport row leads with live games, then what is to come; in both, a game with two sides is ahead of a label', async ({ page }) => {
  await stubSports(page, SLATE)
  await page.goto('/sports')
  await expect(page.locator('[data-testid="sports-row"][data-sport="American football"]').getByTestId('sports-listing')).toHaveCount(6)
  // Today before tomorrow: the label still to come today is ahead of tomorrow's game.
  expect(await titles(page, 'sports-row', 'American football')).toEqual(['Rivermen at Highlanders', 'NFL Tonight', 'Otters at Herons', 'Owls at Foxes', 'College Football', 'Elks at Wolves'])
  const kinds = await page.locator('[data-testid="sports-row"][data-sport="American football"]').getByTestId('sports-listing').evaluateAll((tiles) => tiles.map((tile) => (tile as HTMLElement).dataset.kind))
  expect(kinds).toEqual(['live', 'live', 'upcoming', 'upcoming', 'upcoming', 'upcoming'])
  // The next real game is on the screen beside the live one, not behind what else is on.
  const next = page.getByTestId('sports-row').getByRole('button', { name: /Otters at Herons/ })
  const box = (await next.boundingBox())!
  expect(box.x + box.width).toBeLessThanOrEqual(1280)
})

test('the sport is one button that opens the list: a remote opens it, Back leaves the sport as it was, OK picks', async ({ page }) => {
  await stubSports(page, SLATE)
  await page.goto('/sports')
  const sport = page.getByTestId('sports-sport'), options = page.getByTestId('sports-sport-option')
  await expect(page.getByTestId('sports-chip')).toHaveCount(0)
  await expect(page.getByTestId('sports-sport')).toHaveCount(1)
  await expect(sport).toHaveText('All sports · 7')
  await expect(sport).toHaveAttribute('aria-label', 'Sport: All sports (7)')
  await expect(sport).toHaveAttribute('aria-haspopup', 'menu')
  await expect(sport).toHaveAttribute('aria-expanded', 'false')
  // The day controls are beside it, on its line.
  const at = (await sport.boundingBox())!, today = (await page.getByRole('button', { name: 'Today', exact: true }).boundingBox())!
  expect(Math.abs((at.y + at.height / 2) - (today.y + today.height / 2))).toBeLessThan(4)
  expect(today.x).toBeGreaterThan(at.x + at.width)
  // Up from the first game is the button; OK opens the list on the sport in force.
  await expect(page.getByTestId('sports-live').getByTestId('sports-listing').first()).toHaveAttribute('data-focused', 'true')
  await page.keyboard.press('ArrowUp')
  await expect(sport).toHaveAttribute('data-focused', 'true')
  await expect(options).toHaveCount(0)
  await page.keyboard.press('Enter')
  await expect(sport).toHaveAttribute('aria-expanded', 'true')
  expect(await sportOptions(page)).toEqual(['All sports (7)', 'Football (6)', 'Tennis (1)'])
  await expect(options.nth(0)).toHaveAttribute('data-focused', 'true')
  await expect(options.nth(0)).toHaveAttribute('aria-checked', 'true')
  await expect(options.nth(1)).toHaveAttribute('aria-checked', 'false')
  // The arrows stay in the list.
  await page.keyboard.press('ArrowUp')
  await expect(options.nth(0)).toHaveAttribute('data-focused', 'true')
  await page.keyboard.press('ArrowDown')
  await page.keyboard.press('ArrowRight')
  await expect(options.nth(1)).toHaveAttribute('data-focused', 'true')
  // Back: closed, nothing chosen, focus on the button.
  await page.keyboard.press('Escape')
  await expect(options).toHaveCount(0)
  await expect(sport).toHaveAttribute('data-focused', 'true')
  await expect(sport).toHaveText('All sports · 7')
  await expect(page.getByTestId('sports-row')).toHaveCount(2)
  // OK on a sport: closed, filtered as the chips did, focus on the button, which now names it.
  await page.keyboard.press('Enter')
  await expect(options.nth(0)).toHaveAttribute('data-focused', 'true')
  await page.keyboard.press('ArrowDown')
  await page.keyboard.press('ArrowDown')
  await expect(options.nth(2)).toHaveAttribute('data-focused', 'true')
  await page.keyboard.press('Enter')
  await expect(options).toHaveCount(0)
  await expect(sport).toHaveText('Tennis · 1')
  await expect(sport).toHaveAttribute('aria-pressed', 'true')
  await expect(sport).toHaveAttribute('data-focused', 'true')
  await expect(page.getByTestId('sports-row')).toHaveCount(0)
  await expect(page.getByTestId('sports-live').getByTestId('sports-listing')).toHaveCount(1)
  // Opened again, the list starts on the sport in force.
  await page.keyboard.press('Enter')
  await expect(options.nth(2)).toHaveAttribute('data-focused', 'true')
  await expect(options.nth(2)).toHaveAttribute('aria-checked', 'true')
  await page.keyboard.press('Escape')
  await expect(page.locator('.fx[data-focused="true"]')).toHaveCount(1)
})

test('a saved sport with no games on a day is still the picked value, and All sports clears it', async ({ page }) => {
  await stubSports(page, SLATE)
  await page.goto('/sports')
  await pickSport(page, 'Tennis')
  const sport = page.getByTestId('sports-sport')
  await expect(sport).toHaveText('Tennis · 1')
  // Two days on there is no tennis (and nothing else).
  await page.getByRole('button', { name: 'Next day', exact: true }).click()
  await page.getByRole('button', { name: 'Next day', exact: true }).click()
  await expect(sport).toHaveText('Tennis · 0')
  await expect(sport).toHaveAttribute('aria-pressed', 'true')
  await sport.click()
  expect(await sportOptions(page)).toEqual(['All sports (0)', 'Tennis (0)'])
  await expect(page.getByRole('menuitemradio', { name: 'Tennis (0)', exact: true })).toHaveAttribute('aria-checked', 'true')
  await page.getByRole('menuitemradio', { name: 'All sports (0)', exact: true }).click()
  await expect(sport).toHaveText('All sports · 0')
  await expect(sport).toHaveAttribute('aria-pressed', 'false')
  await page.getByRole('button', { name: 'Today', exact: true }).click()
  await expect(sport).toHaveText('All sports · 7')
  await expect(page.getByTestId('sports-row')).toHaveCount(2)
})

test('on a phone the list is the bottom sheet, and nothing scrolls sideways', async ({ page }) => {
  await stubSports(page, SLATE)
  await page.setViewportSize({ width: 390, height: 844 })
  await page.goto('/sports')
  const sport = page.getByTestId('sports-sport')
  await expect(sport).toHaveText('All sports · 7')
  await expect(sport).toHaveAttribute('aria-haspopup', 'dialog')
  await sport.click()
  const sheet = page.getByTestId('sports-sport-list')
  await expect(sheet.getByTestId('sports-sport-option')).toHaveCount(3)
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true)
  await sheet.getByRole('menuitemradio', { name: 'Football (6)', exact: true }).click()
  await expect(sheet).toHaveCount(0)
  await expect(sport).toHaveText('Football · 6')
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true)
})
