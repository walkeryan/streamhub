import { expect, test } from '@playwright/test'
import { signIn } from './helpers'

// A desktop browser with a mouse and a keyboard (the project's Desktop Chrome): html[data-pointer='fine'].

test('a mouse points without moving focus or the rows, and the rows show a scrollbar', async ({ page }) => {
  await signIn(page)
  await expect(page.locator('html')).toHaveAttribute('data-pointer', 'fine')
  const play = page.getByTestId('hero-play')
  await expect(play).toHaveAttribute('data-focused', 'true')
  const row = page.getByTestId('row').first()
  const track = row.locator('.ds-row, .row-scroll').first()
  const scrolled = await track.evaluate((el) => el.scrollLeft)
  await row.getByTestId('tile').nth(1).hover()
  await page.waitForTimeout(300)
  await expect(play).toHaveAttribute('data-focused', 'true')
  expect(await track.evaluate((el) => el.scrollLeft)).toBe(scrolled)
  expect(await track.evaluate((el) => getComputedStyle(el).getPropertyValue('scrollbar-width'))).toBe('thin')
})

test('the hero names what it features without announcing every move', async ({ page }) => {
  await signIn(page)
  const hero = page.getByTestId('hero')
  await expect(hero).not.toHaveAttribute('aria-live', /.+/)
  await expect(hero).toHaveAttribute('aria-label', /^Featured: .+/)
})

test('the skip link takes the keys past the navigation, and Tab can leave the page', async ({ page }) => {
  await signIn(page)
  const skip = page.getByRole('link', { name: 'Skip to content', exact: true })
  await skip.focus()
  await expect(skip).toBeInViewport()
  await page.keyboard.press('Enter')
  const focused = page.locator('.fx[data-focused="true"]')
  await expect(focused).toHaveCount(1)
  expect(await focused.evaluate((el) => !!el.closest('main'))).toBe(true)
  // Shift+Tab from the skip link is the browser's own: the app does not take the key.
  await skip.focus()
  const taken = await page.evaluate(() => {
    const event = new KeyboardEvent('keydown', { key: 'Tab', shiftKey: true, bubbles: true, cancelable: true })
    document.activeElement!.dispatchEvent(event)
    return event.defaultPrevented
  })
  expect(taken).toBe(false)
})

test('an address with no screen says so and offers the way home', async ({ page }) => {
  await signIn(page)
  await page.goto('/no-such-page')
  await expect(page.getByTestId('not-found')).toContainText('Page not found')
  await expect(page.getByRole('button', { name: 'Go home', exact: true })).toHaveAttribute('data-focused', 'true')
  await page.keyboard.press('Enter')
  await expect(page).toHaveURL(/\/$/)
  await expect(page.getByTestId('home')).toBeVisible()
})
