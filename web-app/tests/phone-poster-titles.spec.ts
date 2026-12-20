import { expect, test } from '@playwright/test'
import { signIn } from './helpers'

// A phone's posters are too small to read the name in their art, and a finger never focuses one:
// in the library each poster says its name over its foot, on a dark fade. A wide screen is unchanged.
test.describe('the library on a phone', () => {
  test.use({ viewport: { width: 390, height: 844 }, hasTouch: true })

  test('every poster in the rows and in the grid shows its name', async ({ page }) => {
    await signIn(page)
    await page.goto('/browse/movies')
    await expect(page.getByTestId('browse')).toHaveAttribute('data-view', 'shelves')
    const first = page.getByTestId('row').first().locator('.tile-poster .cap').first()
    await expect(first).toHaveCSS('opacity', '1')
    await expect(first).toContainText(/\S/)
    // Not one poster in view is left without its name.
    const hidden = () => page.locator('.tile-poster .cap').evaluateAll((caps) => caps.filter((c) => getComputedStyle(c).opacity !== '1').length)
    expect(await hidden()).toBe(0)

    await page.goto('/browse/movies?category=Drama')
    await expect(page.getByTestId('browse')).toHaveAttribute('data-view', 'grid')
    const cap = page.locator('.grid-tiles .cap', { hasText: 'Tidal Hymn' })
    await expect(cap).toHaveCSS('opacity', '1')
    await expect(cap).toHaveText('Tidal Hymn (2024)')
    expect(await hidden()).toBe(0)
    // The name sits inside the poster, at its foot.
    const [poster, name] = await Promise.all([cap.locator('xpath=..').boundingBox(), cap.boundingBox()])
    expect(Math.abs(poster!.y + poster!.height - (name!.y + name!.height))).toBeLessThan(2)
  })
})

test('on a wide screen the grid keeps its captions under the posters and the rows stay bare', async ({ page }) => {
  await signIn(page)
  await page.goto('/browse/movies?category=Drama')
  await expect(page.locator('.grid-tiles .ds-cap-below').first()).toBeVisible()
  await expect(page.locator('.grid-tiles .cap')).toHaveCount(0)
  await page.goto('/browse/movies')
  await expect(page.getByTestId('row').first()).toBeVisible()
  // The mouse rests on nothing: no poster in a row is captioned.
  await page.mouse.move(700, 5)
  await page.keyboard.press('Tab')
  const shown = await page.locator('[data-testid=row] .tile-poster .cap').evaluateAll((caps) => caps.filter((c) => getComputedStyle(c).opacity === '1').length)
  expect(shown).toBe(0)
})
