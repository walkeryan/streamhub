import { expect, type Page } from '@playwright/test'

/** Mock mode: sign in as the "Guest" profile (no PIN) and accept the first-run notice. */
export async function signIn(page: Page, { accept = true }: { accept?: boolean } = {}) {
  await page.goto('/')
  await expect(page.getByTestId('profile-picker')).toBeVisible()
  await page.getByTestId('profile-card').filter({ hasText: 'Guest' }).click()
  await expect(page.getByTestId('disclaimer-gate')).toBeVisible()
  if (accept) {
    const btn = page.getByTestId('disclaimer-accept')
    await expect(btn).toHaveAttribute('aria-disabled', 'true')
    await expect(btn).not.toHaveAttribute('aria-disabled', 'true', { timeout: 6000 })
    await page.keyboard.press('Enter')
    await expect(page.getByTestId('home')).toBeVisible()
  }
}

/** The title page keeps its seldom-used actions (Watch together, Version, Trailer...) behind the ⋯ button. */
export async function titleMenu(page: Page, testId: string) {
  await page.getByTestId('title-more').click()
  await expect(page.getByTestId('title-more-menu')).toBeVisible()
  await page.getByTestId(testId).click()
}

/** Names the tests use for places whose menu entry reads differently. */
const NAV_NAMES: Record<string, string> = { Shows: 'TV Shows' }

/**
 * Go somewhere from the navigation. A phone's bar of five shows its entries. On a wider screen the left rail
 * opens its menu first (the menu icon); Profile, Sources, Users, Settings and Join a room are in the profile
 * row's submenu.
 */
export async function navTo(page: Page, name: string) {
  const rail = page.getByTestId('rail')
  const label = NAV_NAMES[name] ?? name
  const direct = rail.getByRole('link', { name: label, exact: true }).or(rail.getByRole('link', { name, exact: true })).first()
  if (await direct.isVisible()) { await direct.click(); return }
  if (await page.getByTestId('nav-more').isVisible()) {
    await page.getByTestId('nav-more').click()
    // The rail's menu slides open: give its entries a moment before looking elsewhere.
    if (await direct.waitFor({ state: 'visible', timeout: 1500 }).then(() => true, () => false)) { await direct.click(); return }
    // the phone's More sheet, or the rail's profile submenu
    if (await page.getByTestId('more-menu').isVisible()) {
      await page.getByTestId('more-menu').getByRole('link', { name, exact: true }).click()
      return
    }
  }
  await page.getByTestId('nav-profile').click()
  await page.getByTestId('profile-menu').getByRole('menuitem', { name, exact: true }).click()
}

/** Sports, Requests, Sources and Settings: the rail's menu (or its profile submenu), the More sheet on a phone. */
export async function openMore(page: Page, name: string) {
  await navTo(page, name)
}

/** The search box: a field in the top bar of a wide screen, a field at the top of the search page on a phone. */
export const searchBox = (page: Page) => page.getByRole('textbox', { name: 'Search', exact: true })
/** Type a query the way a viewer does: into the box of the top bar, or on a phone after opening the Search tab. */
export async function search(page: Page, text: string) {
  if (!(await searchBox(page).count())) await page.getByTestId('nav-search').click()
  await searchBox(page).fill(text)
  await expect(page).toHaveURL(text.trim() ? /\/search\?q=/ : /\/search$/)
}

/** The metadata catalog (titles no source has) is reached from the search page before anything is typed. */
export async function openDiscover(page: Page, section: 'movies' | 'shows' = 'movies') {
  await page.getByTestId('nav-search').click()
  // In the top bar the box only takes the caret; Enter with nothing typed opens the page.
  if (!(await page.getByTestId('search-idle').count())) await page.keyboard.press('Enter')
  await page.getByRole('button', { name: section === 'movies' ? 'Popular movies' : 'Popular shows', exact: true }).click()
  await expect(page.getByTestId('discover')).toBeVisible()
}

/** Movies and Shows keep sort, category, genre, source and language behind one Filter button. */
export async function openFilters(page: Page) {
  await page.getByTestId('browse-filter').click()
  await expect(page.getByTestId('browse-filters')).toBeVisible()
}
export async function closeFilters(page: Page) {
  await page.getByTestId('browse-filters').getByRole('button', { name: 'Done', exact: true }).click()
  await expect(page.getByTestId('browse-filters')).toHaveCount(0)
}
/** A filter in force is named under the title line, also while the Filter panel is closed. */
export const activeFilter = (page: Page, text: string) => page.getByTestId('active-filter').filter({ hasText: text })

/** Keyboard only: Left from the content opens the left rail's menu, Up/Down walk it to an entry. */
export async function focusBarEntry(page: Page, testId: string) {
  const bar = page.getByTestId('rail')
  for (let i = 0; i < 10 && (await bar.locator('[data-focused="true"]').count()) === 0; i++) await page.keyboard.press('ArrowLeft')
  await expect(bar.locator('[data-focused="true"]')).toHaveCount(1)
  const item = page.getByTestId(testId)
  for (let i = 0; i < 14 && (await item.getAttribute('data-focused')) !== 'true'; i++) await page.keyboard.press('ArrowUp')
  for (let i = 0; i < 14 && (await item.getAttribute('data-focused')) !== 'true'; i++) await page.keyboard.press('ArrowDown')
  await expect(item).toHaveAttribute('data-focused', 'true')
}

export const focusedLabel = (page: Page) => page.locator('.fx[data-focused="true"]').last().getAttribute('aria-label')

/** Live TV keeps what is rarely changed (the guide's schedules choice, language, region, source) behind one Options button. */
export async function openLiveOptions(page: Page) {
  await page.getByTestId('live-options').click()
  const sheet = page.getByTestId('live-options-sheet')
  await expect(sheet).toBeVisible()
  return sheet
}
export async function closeLiveOptions(page: Page) {
  await page.getByTestId('live-options-sheet').getByRole('button', { name: 'Done', exact: true }).click()
  await expect(page.getByTestId('live-options-sheet')).toHaveCount(0)
}
/** One choice in Live TV's Options, by the name on its chip. */
export async function chooseLiveOption(page: Page, ...names: string[]) {
  const sheet = await openLiveOptions(page)
  for (const name of names) await sheet.getByRole('button', { name, exact: true }).click()
  await closeLiveOptions(page)
}
/** Live TV's search is an icon until it is asked for, and a field for as long as it holds text. */
export async function searchLive(page: Page, text: string) {
  const field = page.getByLabel('Search channels or number')
  if (!(await field.count())) await page.getByTestId('live-search-open').click()
  await field.fill(text)
}
/** A choice made in Options that is not the usual one is named beside the Options button. */
export const liveChoice = (page: Page, text: string) => page.getByTestId('live-choice').filter({ hasText: text })
/** A Live TV group that has children is one chip: it opens a menu of "All <group>" and each child, and choosing there filters. */
export async function chooseLiveGroup(page: Page, group: string, choice = `All ${group}`) {
  await page.getByRole('group', { name: 'Channel groups', exact: true }).getByRole('button', { name: new RegExp(`^${group}( · |$)`) }).click()
  await page.getByRole('menu', { name: group, exact: true }).getByRole('menuitemradio', { name: new RegExp(`^${choice} \\(`) }).click()
  await expect(page.getByRole('menu')).toHaveCount(0)
}

/**
 * A desktop browser's mouse points without moving focus (html[data-pointer='fine'], lib/layout.ts). Specs that
 * drive focus by pointing, as a mouse on the TV setup does, call this after the page has loaded.
 */
export async function mouseMovesFocus(page: Page) {
  await page.evaluate(() => { delete document.documentElement.dataset.pointer })
}
