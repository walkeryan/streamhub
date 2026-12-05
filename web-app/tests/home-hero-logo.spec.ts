import { expect, test, type Page } from '@playwright/test'
import { signIn } from './helpers'

// The hub now puts a title's clear logo on its tiles (the one its title page shows), so the Home hero shows the
// title treatment as focus moves through the rows, not only on the title page.
const LOGO = `data:image/svg+xml;utf8,${encodeURIComponent('<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 400 120"><rect width="400" height="120" fill="#fff"/></svg>')}`

/** The mock's Home feed with a clear logo on every film tile and none on the series, the way the hub sends it. */
const withLogos = (page: Page, logo: string) => page.addInitScript((src) => {
  const original = window.fetch.bind(window)
  type T = { kind: string; logo?: string | null; [k: string]: unknown }
  window.fetch = async (input, init) => {
    const request = new Request(input, init)
    if (new URL(request.url).pathname !== '/api/v1/home') return original(request)
    const home = await (await original(request)).json() as { hero: T[]; rows: Array<{ tiles: T[] }> }
    const mark = (t: T) => { if (t.kind === 'movie') t.logo = src }
    home.hero.forEach(mark)
    home.rows.forEach((row) => row.tiles.forEach(mark))
    return Response.json(home)
  }
}, logo)

test('the Home hero shows the clear logo a tile carries', async ({ page }) => {
  await withLogos(page, LOGO)
  await signIn(page)
  const title = page.getByTestId('hero-title')
  await expect(title).toHaveAttribute('data-logo', 'true')
  const logo = page.getByTestId('hero-logo')
  await expect(logo).toBeVisible()
  await expect(logo).toHaveAttribute('src', LOGO)
  // The name is still there for a screen reader (and the title's accessible name), just not drawn.
  await expect(title).toHaveText(/\S/)
  await expect(title.locator('.sr-only')).toHaveCount(1)
})

test('a logo that fails to load falls back to the name in type', async ({ page }) => {
  await withLogos(page, '/__missing__/logo.png')
  await signIn(page)
  const title = page.getByTestId('hero-title')
  await expect(title).toHaveAttribute('data-logo', 'false')
  await expect(page.getByTestId('hero-logo')).toHaveCount(0)
  await expect(title.locator('span:not(.sr-only)')).toHaveText(/\S/)
})
