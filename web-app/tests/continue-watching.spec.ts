import { expect, test, type Page } from '@playwright/test'
import { signIn } from './helpers'

// Continue Watching lists what to watch next: a film left partway, and for a series the episode to carry on
// with or the next one after the last finished. The hub sends an episode as its series' card (the series'
// name and poster) with "S2 · E4 · Thunder" as its subtitle.

/** The mock's Home with the hub's Continue Watching row: a next episode, and a film left partway. */
const withContinueWatching = (page: Page) => page.addInitScript(() => {
  const original = window.fetch.bind(window)
  type T = { id: string; kind: string; title: string; subtitle?: string | null; progress_pct?: number | null; [k: string]: unknown }
  window.fetch = async (input, init) => {
    const request = new Request(input, init)
    if (new URL(request.url).pathname !== '/api/v1/home' || request.method !== 'GET') return original(request)
    const home = await (await original(request)).json() as { rows: Array<{ id: string; title: string; layout: string; tiles: T[] }> }
    const films = home.rows.flatMap((row) => row.tiles).filter((t) => t.kind === 'movie')
    const hidden = JSON.parse(sessionStorage.getItem('test.hidden') ?? '[]') as string[]
    const tiles: T[] = [
      { ...films[0]!, id: 'lib:plex:chosen-s2e4', kind: 'episode', title: 'The Chosen', subtitle: 'S2 · E4 · Thunder', year: null, progress_pct: null },
      { ...films[1]!, progress_pct: 40 },
    ]
    home.rows = [{ id: 'continue_watching', title: 'Continue Watching', layout: 'landscape', tiles: tiles.filter((t) => !hidden.includes(t.id)) },
      ...home.rows.filter((row) => row.id !== 'continue')]
    return Response.json(home)
  }
})

const row = (page: Page) => page.locator('[data-row="continue_watching"]')

test('a poster in Continue Watching says which episode it stands for', async ({ page }) => {
  await withContinueWatching(page)
  await signIn(page)
  const tiles = row(page).getByTestId('tile')
  await expect(tiles).toHaveCount(2)
  // The episode: the series' poster, its place in the series written at the foot whether focused or not.
  const episode = tiles.nth(0)
  await expect(episode).toHaveAccessibleName('The Chosen, S2 · E4 · Thunder')
  await expect(episode.getByTestId('tile-meta')).toHaveText('S2 · E4 · Thunder')
  await expect(episode.locator('.cap')).toHaveCSS('opacity', '1')
  await expect(episode).toHaveAttribute('href', `/title/${encodeURIComponent('lib:plex:chosen-s2e4')}`)
  // A film is its poster and its progress, as anywhere.
  await expect(tiles.nth(1).getByTestId('tile-meta')).toHaveCount(0)
  await expect(tiles.nth(1).getByRole('progressbar')).toHaveCount(1)
  await expect(episode.getByRole('progressbar')).toHaveCount(0) // a next episode: nothing of it watched yet

  // Focus resting on it: the billboard names the series and says which episode.
  await episode.focus()
  await expect(page.getByTestId('hero-title')).toHaveText('The Chosen')
  await expect(page.getByTestId('hero-episode')).toHaveText('S2 · E4 · Thunder')
  await expect(episode.locator('.cap')).toHaveCSS('opacity', '1')
})

test('a next episode can be removed from Continue Watching, and put back', async ({ page }) => {
  await withContinueWatching(page)
  await signIn(page)
  const episode = row(page).getByTestId('tile').nth(0)
  const sent: string[] = []
  page.on('request', (request) => {
    const url = new URL(request.url())
    if (url.pathname === '/api/v1/history/continue-watching') sent.push(`${request.method()} ${url.searchParams.get('id')} hidden=${url.searchParams.get('hidden')}`)
  })
  // Holding OK on the poster opens its actions; leaving Continue Watching is one of them.
  await episode.focus()
  await page.keyboard.down('Enter')
  await page.waitForTimeout(900)
  await page.keyboard.up('Enter')
  const remove = page.getByRole('button', { name: 'Remove from Continue Watching' })
  await expect(remove).toBeVisible()
  await page.evaluate(() => sessionStorage.setItem('test.hidden', JSON.stringify(['lib:plex:chosen-s2e4'])))
  await remove.click()
  await expect(page.locator('.continue-undo')).toContainText('Removed The Chosen from Continue Watching.')
  await expect(row(page).getByTestId('tile')).toHaveCount(1)
  expect(sent).toEqual(['PUT lib:plex:chosen-s2e4 hidden=true'])
  await page.evaluate(() => sessionStorage.removeItem('test.hidden'))
  await page.getByRole('button', { name: 'Undo' }).click()
  await expect(row(page).getByTestId('tile')).toHaveCount(2)
  expect(sent[1]).toBe('PUT lib:plex:chosen-s2e4 hidden=false')
})
