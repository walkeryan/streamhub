import { expect, test, type Page } from '@playwright/test'
import { signIn } from './helpers'

// "Play on…" in the browser (every way in) and its absence inside the Android TV app, which only receives.
const FILM = 'tmdb:movie:110'

async function holdMouse(page: Page, testId: string, ms = 700) {
  const box = (await page.getByTestId(testId).boundingBox())!
  await page.mouse.move(box.x + box.width / 2, box.y + box.height / 2)
  await page.mouse.down()
  await page.waitForTimeout(ms)
  await page.mouse.up()
}

test.describe('in a browser', () => {
  test.beforeEach(async ({ page }) => {
    await signIn(page)
    await page.goto(`/title/${encodeURIComponent(FILM)}`)
    await expect(page.getByTestId('title-play')).toBeVisible()
  })

  test('a held mouse button opens the sheet instead of playing; this device is always listed', async ({ page }) => {
    await holdMouse(page, 'title-play')
    const sheet = page.getByTestId('play-on-sheet')
    await expect(sheet).toBeVisible()
    await expect(page).not.toHaveURL(/\/play\//)
    await expect(sheet.getByTestId('play-on-here')).toBeVisible()
    await expect(sheet.getByTestId('play-on-empty')).toBeVisible()
    // This device plays here, as a plain press would.
    await sheet.getByTestId('play-on-here').click()
    await expect(page).toHaveURL(/\/play\//)
  })

  test('a short click still plays here', async ({ page }) => {
    await holdMouse(page, 'title-play', 80)
    await expect(page).toHaveURL(/\/play\//)
    await expect(page.getByTestId('play-on-sheet')).toHaveCount(0)
  })

  test('right click, held OK and the menu entry each open it', async ({ page }) => {
    await page.getByTestId('title-play').click({ button: 'right' })
    await expect(page.getByTestId('play-on-sheet')).toBeVisible()
    await page.keyboard.press('Escape')
    await expect(page.getByTestId('play-on-sheet')).toHaveCount(0)

    await page.getByTestId('title-play').focus()
    await page.keyboard.down('Enter')
    await page.waitForTimeout(800)
    await page.keyboard.up('Enter')
    await expect(page.getByTestId('play-on-sheet')).toBeVisible()
    await expect(page).not.toHaveURL(/\/play\//)
    await page.keyboard.press('Escape')

    await page.getByTestId('title-more').click()
    await page.getByTestId('title-more-menu').getByTestId('play-on-item').click()
    await expect(page.getByTestId('play-on-sheet')).toBeVisible()
    await expect(page.getByTestId('play-on-title')).not.toBeEmpty()
  })
})

test('inside the TV app there is no Play on: a hold is the TV’s own, and Play hands over to its player', async ({ page }) => {
  await page.addInitScript(() => {
    const profile = { id: 'p2', name: 'Guest', avatar: null, is_admin: false, theme_id: 'midnight', languages: ['eng'], has_pin: false, kids: false, disclaimer_accepted_version: '1.0' }
    sessionStorage.setItem('mock.accepted', JSON.stringify(['p1', 'p2', 'p3']))
    if (!localStorage.getItem('sh.session.v1')) localStorage.setItem('sh.session.v1', JSON.stringify({ access: 'mock-access-p2', refresh: 'mock-refresh-p2', profile }))
    const plays: string[] = []
    Object.assign(window, {
      __plays: plays,
      StreamHubTV: {
        play: (json: string) => { plays.push(json); return true },
        signedOut: () => {},
        capabilities: () => JSON.stringify({ bridge: 1, shell: '1.2.0', native_playback: true }),
        deliverToken: () => {},
      },
    })
  })
  const syncs: string[] = []
  page.on('request', (r) => { if (/\/cast\/(receiver\/sync|targets|play)$/.test(new URL(r.url()).pathname) && r.method() !== 'GET') syncs.push(r.postData() ?? '') })
  await page.goto(`/title/${encodeURIComponent(FILM)}`)
  await expect(page.locator('html')).toHaveAttribute('data-shell', 'android-tv')
  await expect(page.getByTestId('title-play')).toBeVisible()
  await expect(page.locator('[data-play-on]')).toHaveCount(0)

  await page.getByTestId('title-play').click({ button: 'right' })
  await expect(page.getByTestId('play-on-sheet')).toHaveCount(0)
  await page.getByTestId('title-more').click()
  await expect(page.getByTestId('title-more-menu')).toBeVisible()
  await expect(page.getByTestId('play-on-item')).toHaveCount(0)
  await page.keyboard.press('Escape')

  await page.getByTestId('title-play').click()
  await expect.poll(() => page.evaluate(() => (window as unknown as { __plays: string[] }).__plays.length)).toBe(1)
  await expect(page.getByTestId('play-on-sheet')).toHaveCount(0)
  // Its web page never advertises itself as a browser receiver: the TV's own receiver does that.
  expect(syncs.filter((s) => s.includes('"browser"') || s.includes('"desktop"'))).toEqual([])
  await page.goto('/settings')
  await expect(page.getByTestId('profile-play-here')).toHaveCount(0)
})
