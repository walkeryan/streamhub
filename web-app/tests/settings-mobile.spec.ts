import { devices, expect, test, type Page } from '@playwright/test'

// Settings on touch screens: a phone, a portrait tablet and an unfolded foldable stack the sections (a list page, then
// one section full width with a way back); a landscape tablet keeps two panes with a narrower list. Renaming: the
// signed-in person renames themselves in Profile, the owner renames anyone from their page in Users, and the new
// name shows everywhere at once.
const owner = { id: 'p1', name: 'Ryan', avatar: null, is_admin: true, theme_id: 'midnight', languages: ['eng'], has_pin: false, kids: false, disclaimer_accepted_version: '1.0' }

/** A device to emulate in this project's Chrome (an iPad descriptor names WebKit). */
function device(name: string) {
  const { defaultBrowserType: _browser, ...rest } = devices[name]!
  return { ...rest, deviceScaleFactor: 1 }
}
const FOLD = devices['Galaxy Z Fold 6'] ? 'Galaxy Z Fold 6' : 'Galaxy Z Fold 7'

async function enter(page: Page, path: string) {
  // The dev server reports the offline store (public/offline/store.js, loaded by Playback's offline setting) as an
  // import it cannot transform; its overlay would sit over the page. Not what these tests are about.
  await page.addInitScript(() => document.addEventListener('DOMContentLoaded', () => {
    const style = document.createElement('style')
    style.textContent = 'vite-error-overlay { display: none !important; }'
    document.head.append(style)
  }))
  await page.addInitScript((profile) => {
    sessionStorage.setItem('mock.accepted', JSON.stringify(Array.from({ length: 40 }, (_, i) => `p${i + 1}`)))
    if (sessionStorage.getItem('spec.tab')) return
    sessionStorage.setItem('spec.tab', '1')
    localStorage.setItem('sh.session.v1', JSON.stringify({ access: `mock-access-${profile.id}`, refresh: `mock-refresh-${profile.id}`, profile }))
  }, owner)
  await page.goto(path)
}
const fits = (page: Page) => page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)
const settings = (page: Page) => page.getByTestId('settings')

/** "Add from Movies" names its chips from above them, never squeezed beside them into a sliver. */
async function addFromMoviesStacks(page: Page) {
  const field = page.getByTestId('home-shelves').locator('.acct-field').filter({ hasText: 'Add from Movies' })
  const label = (await field.locator('.acct-kicker').boundingBox())!
  const chips = (await field.locator('.acct-chips').boundingBox())!
  expect(label.y + label.height).toBeLessThanOrEqual(chips.y + 1)
  expect(label.width).toBeGreaterThan(80)
}

/** Everything a finger presses in the open section is at least 44 px tall. */
async function touchTargets(page: Page) {
  const small = await page.locator('[data-testid="settings"] :is(.btn, .chip, .field, .ds-glass, .px-m-row, .toggle)').evaluateAll((els) =>
    els.filter((e) => (e as HTMLElement).offsetParent !== null).map((e) => [e.className, Math.round(e.getBoundingClientRect().height)] as const).filter(([, h]) => h < 44))
  expect(small).toEqual([])
}

for (const [label, use, layout] of [
  ['a phone', device('Pixel 7'), 'phone'],
  ['an unfolded foldable', device(FOLD), 'tablet'],
] as const) {
  test.describe(label, () => {
    test.use(use)

    test('the sections are a list; a section opens full width, and Back, either one, returns to the list', async ({ page }) => {
      await enter(page, '/settings')
      await expect(page.locator('html')).toHaveAttribute('data-layout', layout)
      await expect(settings(page)).toHaveAttribute('data-view', 'list')
      await expect(page.getByRole('heading', { name: 'Settings', level: 1 })).toBeVisible()
      for (const group of ['Account', 'Experience', 'Family', 'Advanced', 'More']) await expect(page.getByRole('heading', { name: group, exact: true })).toBeVisible()
      await expect(page.getByTestId('tab-profiles')).toContainText('Ryan')
      await expect(page.getByTestId('settings-users')).toBeVisible()
      await expect(page.getByRole('tablist')).toHaveCount(0)
      await touchTargets(page)
      expect(await fits(page)).toBe(true)

      await page.getByTestId('tab-rows').tap()
      await expect(page).toHaveURL(/\/settings\?tab=rows$/)
      await expect(settings(page)).toHaveAttribute('data-view', 'section')
      await expect(page.getByRole('heading', { name: 'Home rows', level: 1 })).toBeVisible()
      await expect(page.getByTestId('home-shelves')).toBeVisible()
      await expect(page.getByTestId('row-pref').first()).toBeVisible()
      await addFromMoviesStacks(page)
      await touchTargets(page)
      expect(await fits(page)).toBe(true)
      // The browser's Back
      await page.goBack()
      await expect(settings(page)).toHaveAttribute('data-view', 'list')
      await expect(page).toHaveURL(/\/settings$/)

      // The header's back arrow, the same way
      await page.getByTestId('tab-playback').tap()
      await expect(page.getByRole('heading', { name: 'Playback', level: 1 })).toBeVisible()
      await expect(page.getByTestId('autoplay-setting')).toBeVisible()
      expect(await fits(page)).toBe(true)
      await page.getByTestId('settings-back').tap()
      await expect(settings(page)).toHaveAttribute('data-view', 'list')
      await expect(page).toHaveURL(/\/settings$/)
      // ...and Forward opens the section again: each section is its own page in the history.
      await page.goForward()
      await expect(page.getByRole('heading', { name: 'Playback', level: 1 })).toBeVisible()
    })

    test('a section opened from a link elsewhere goes back to the list, and every section fits the width', async ({ page }) => {
      await enter(page, '/settings?tab=profiles')
      await expect(page.getByRole('heading', { name: 'Profile', level: 1 })).toBeVisible()
      // iOS zooms into a field under 16 px
      expect(await page.locator('#prof-name').evaluate((e) => parseFloat(getComputedStyle(e).fontSize))).toBeGreaterThanOrEqual(16)
      await page.getByTestId('settings-back').tap()
      await expect(settings(page)).toHaveAttribute('data-view', 'list')
      for (const tab of ['profiles', 'devices', 'appearance', 'languages', 'rows', 'playback', 'services', 'parental', 'analysis', 'remote', 'about']) {
        await page.goto(`/settings?tab=${tab}`)
        await expect(settings(page)).toHaveAttribute('data-section', tab)
        await page.waitForTimeout(300)
        expect(await fits(page), tab).toBe(true)
      }
      // /settings/<section> is the same place
      await page.goto('/settings/languages')
      await expect(page).toHaveURL(/\/settings\?tab=languages$/)
      await expect(page.getByRole('heading', { name: 'Languages', level: 1 })).toBeVisible()
    })
  })
}

test.describe('a tablet in landscape', () => {
  test.use(device('iPad Pro 11 landscape'))

  test('keeps two panes, with a narrower list so the section has the room', async ({ page }) => {
    await enter(page, '/settings?tab=rows')
    await expect(page.locator('html')).toHaveAttribute('data-nav', 'side')
    await expect(page.getByTestId('tab-rows')).toHaveAttribute('aria-selected', 'true')
    const nav = (await page.locator('.px-set-nav').boundingBox())!
    const pane = (await page.locator('.px-set-pane').boundingBox())!
    expect(nav.width).toBeLessThanOrEqual(262)
    expect(pane.width).toBeGreaterThan(560)
    await addFromMoviesStacks(page)
    expect(await fits(page)).toBe(true)
    await page.getByTestId('tab-playback').tap()
    await expect(page).toHaveURL(/tab=playback/)
  })
})

test.describe('a desktop', () => {
  test('keeps its two panes; a long run of choices keeps its name above them', async ({ page }) => {
    await enter(page, '/settings?tab=rows')
    await expect(page.locator('html')).toHaveAttribute('data-layout', 'tv')
    await expect(page.getByRole('tablist', { name: 'Settings' })).toBeVisible()
    await expect(page.getByTestId('settings-back')).toHaveCount(0)
    expect((await page.locator('.px-set-nav').boundingBox())!.width).toBeCloseTo(19 * 16, -1)
    await addFromMoviesStacks(page)
    // A setting with two or three choices still reads as one row: its name beside them.
    await page.goto('/settings?tab=playback')
    const autoplay = page.getByTestId('autoplay-setting')
    const name = (await autoplay.locator('.acct-kicker').boundingBox())!
    const chips = (await autoplay.locator('.acct-chips').boundingBox())!
    expect(Math.abs(name.y - chips.y)).toBeLessThan(name.height)
  })
})

test.describe('renaming', () => {
  test('the signed-in person renames themselves; the top bar, the profile list and Users follow without a reload', async ({ page }) => {
    await enter(page, '/settings?tab=profiles')
    const field = page.getByRole('textbox', { name: 'Name', exact: true })
    await expect(field).toHaveValue('Ryan')
    await expect(page.getByTestId('profile-name-save')).toHaveAttribute('aria-disabled', 'true')
    // Refused before asking: nothing but spaces
    await field.fill('   ')
    await page.getByTestId('profile-name-save').click()
    await expect(page.getByTestId('profile-name-error')).toHaveText('Enter a name.')
    // Refused by the server: someone else in the household already has it
    await field.fill('guest')
    await page.getByTestId('profile-name-save').click()
    await expect(page.getByTestId('profile-name-error')).toContainText('already called guest')
    await field.fill('  Ryan   Walker ')
    await page.getByTestId('profile-name-save').click()
    await expect(page.getByText("You're now Ryan Walker.")).toBeVisible()
    await expect(field).toHaveValue('Ryan Walker')
    await expect(page.getByRole('heading', { name: 'Signed in as Ryan Walker' })).toBeVisible()
    await expect(page.getByTestId('nav-profile')).toHaveAttribute('aria-label', /Ryan Walker/)
    const listed = await page.evaluate(async () => (await (await fetch('/api/v1/profiles', { headers: { authorization: 'Bearer mock-access-p1' } })).json()) as Array<{ id: string; name: string }>)
    expect(listed.find((p) => p.id === 'p1')?.name).toBe('Ryan Walker')
    const me = await page.evaluate(async () => (await (await fetch('/api/v1/auth/me', { headers: { authorization: 'Bearer mock-access-p1' } })).json()) as { user: { display_name: string } })
    expect(me.user.display_name).toBe('Ryan Walker')
    // A theme change afterwards sends only the theme: the new name stays.
    await page.goto('/settings?tab=appearance')
    await page.getByTestId('theme-oled').click()
    await page.goto('/users')
    await expect(page.getByTestId('user-row').filter({ hasText: 'You' })).toContainText('Ryan Walker')
  })

  test('the owner renames someone else from their page in Users', async ({ page }) => {
    await enter(page, '/users')
    await page.getByTestId('user-row').filter({ hasText: 'Guest' }).click()
    await expect(page.getByTestId('user-detail')).toBeVisible()
    await page.getByTestId('user-rename').click()
    const dialog = page.getByTestId('user-rename-dialog')
    await expect(dialog).toBeVisible()
    const field = dialog.getByRole('textbox', { name: 'Name', exact: true })
    await expect(field).toHaveValue('Guest')
    await field.fill('Kids')
    await dialog.getByTestId('user-rename-save').click()
    await expect(dialog.getByTestId('user-rename-error')).toContainText('already called Kids')
    await field.fill('Grandma')
    await dialog.getByTestId('user-rename-save').click()
    await expect(dialog).toHaveCount(0)
    await expect(page.getByRole('heading', { name: 'Grandma', level: 1 })).toBeVisible()
    await page.getByTestId('user-back').click()
    await expect(page.getByTestId('user-row').filter({ hasText: 'Grandma' })).toBeVisible()
    await page.goto('/users?tab=activity')
    await expect(page.getByText('renamed Guest to Grandma')).toBeVisible()
  })

  test.describe('on a phone', () => {
    test.use(device('Pixel 7'))

    test('Profile, rename, and the list shows the new name on the way back', async ({ page }) => {
      await enter(page, '/settings')
      await page.getByTestId('tab-profiles').tap()
      const field = page.getByRole('textbox', { name: 'Name', exact: true })
      await field.fill('R. Walker')
      await page.getByTestId('profile-name-save').tap()
      await expect(page.getByText("You're now R. Walker.")).toBeVisible()
      await page.getByTestId('settings-back').tap()
      await expect(page.getByTestId('tab-profiles')).toContainText('R. Walker')
    })
  })
})
