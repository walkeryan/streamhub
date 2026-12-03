import { expect, test } from '@playwright/test'
import { signIn } from './helpers'

test('a launch paints Home from the last snapshot before /home answers, and its art without a fade', async ({ page }) => {
  await signIn(page)
  await expect(page.getByTestId('tile').first()).toBeVisible()
  // The snapshot is written a moment after the cache changes.
  await expect.poll(() => page.evaluate(() => localStorage.getItem('sh.queries.v1')?.includes('"home"') ?? false)).toBe(true)
  await page.addInitScript(() => {
    const state = window as unknown as { homeAsked: number }
    state.homeAsked = 0
    const original = window.fetch.bind(window)
    window.fetch = async (input, init) => {
      const req = new Request(input, init)
      // The server is slow to answer Home this time: the screen must not wait for it.
      if (new URL(req.url).pathname === '/api/v1/home') { state.homeAsked++; await new Promise((r) => setTimeout(r, 30_000)) }
      return original(req)
    }
  })
  await page.reload()
  await expect(page.getByTestId('home')).toBeVisible()
  await expect(page.getByTestId('tile').first()).toBeVisible()
  // ...and Home is still asked for again, straight away.
  await expect.poll(() => page.evaluate(() => (window as unknown as { homeAsked: number }).homeAsked)).toBeGreaterThan(0)
  // A poster tile (the landscape stills never faded in).
  const art = page.locator('[data-testid="tile"] img.art[data-loaded]').first()
  await expect(art).toHaveAttribute('data-loaded', 'instant')
  await expect(art).toHaveCSS('opacity', '1')
})

test('signing out leaves no snapshot of the profile behind', async ({ page }) => {
  await signIn(page)
  await expect.poll(() => page.evaluate(() => localStorage.getItem('sh.queries.v1')?.includes('"home"') ?? false)).toBe(true)
  await page.evaluate(() => {
    localStorage.removeItem('sh.session.v1')
  })
  await page.reload()
  await expect(page.getByTestId('profile-picker')).toBeVisible()
  await expect.poll(() => page.evaluate(() => localStorage.getItem('sh.queries.v1')?.includes('"home"') ?? false)).toBe(false)
})
