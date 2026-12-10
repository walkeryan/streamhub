import { expect, test, type Page } from '@playwright/test'

// Inside the Android TV app with native browsing, "Switch Profile" in the TV's own menu opens "Who's
// watching?" here: the TV moves this page to `/?who=1` (tv-app WebRoutes.kt, openRouteScript, copied
// below) and the page asks to be in front of the native screens (the bridge's `attention`). The page was
// on a screen of its own behind them, so the picker opens over that screen.
const openRoute = (route: string) => `(function(r){var b=location.pathname+location.search;if(b===r)return b;var s=history.state||{};` +
  `var i=(typeof s.idx==='number'?s.idx:0)+1;history.pushState({usr:null,key:Math.random().toString(36).slice(2,10),idx:i},'',r);` +
  `window.dispatchEvent(new PopStateEvent('popstate',{state:history.state}));return b})(${JSON.stringify(route)})`

declare global {
  interface Window { streamhubShell?: { back: () => boolean; token: (id: string, rejected: string | null) => void; playbackEnded: () => void } }
}

const picker = (page: Page) => page.getByTestId('who-is-watching')
const card = (page: Page, name: string) => picker(page).getByTestId('who-card').filter({ hasText: name })
const cursor = (page: Page) => page.locator('.fx[data-focused="true"]')
const attention = (page: Page) => page.evaluate(() => (window as unknown as { __attention: Array<[string, boolean]> }).__attention)
const profileName = (page: Page) => page.evaluate(() => JSON.parse(localStorage.getItem('sh.session.v1')!).profile.name as string)

/** A shared household TV signed in as Guest, past the picker it starts on, with this page's Home behind the TV's screens. */
async function start(page: Page) {
  await page.addInitScript(() => {
    sessionStorage.setItem('mock.accepted', JSON.stringify(Array.from({ length: 40 }, (_, i) => `p${i + 1}`)))
    localStorage.setItem('mock.device', 'shared')
    if (!sessionStorage.getItem('spec.tab')) {
      sessionStorage.setItem('spec.tab', '1')
      const profile = { id: 'p2', name: 'Guest', avatar: null, is_admin: false, theme_id: 'midnight', languages: ['eng'], has_pin: false, kids: false, disclaimer_accepted_version: '1.0' }
      localStorage.setItem('sh.session.v1', JSON.stringify({ access: 'mock-access-p2', refresh: 'mock-refresh-p2', profile }))
    }
    const asked: Array<[string, boolean]> = []
    const w = window as unknown as { __attention: Array<[string, boolean]>; StreamHubTV: unknown }
    w.__attention = asked
    w.StreamHubTV = {
      play: () => true,
      signedOut: () => {},
      capabilities: () => JSON.stringify({ bridge: 1, shell: '1.10.2', native_playback: true }),
      deliverToken: () => {},
      castReceiverNative: () => true,
      attention: (kind: string, on: boolean) => { asked.push([kind, on]) },
    }
  })
  await page.goto('/')
  await expect(picker(page)).toHaveAttribute('data-mandatory', 'true')
  await expect(card(page, 'Guest')).toHaveAttribute('data-focused', 'true')
  await page.keyboard.press('Enter')
  await expect(page.getByTestId('home')).toBeVisible()
  await expect(picker(page)).toHaveCount(0)
  // The screen behind has put its own cursor down, as it has on the TV long before the menu is used.
  await expect(cursor(page)).toHaveCount(1)
  // The picker it started on asked to be in front, and no longer does.
  expect(await attention(page)).toContainEqual(['gate', true])
  expect((await attention(page)).at(-1)).toEqual(['gate', false])
}

/** The cursor is on that person's card, and stays there once the screen behind has settled. */
async function staysOn(page: Page, name: string) {
  await expect(card(page, name)).toHaveAttribute('data-focused', 'true')
  await page.waitForTimeout(700)
  await expect(card(page, name)).toHaveAttribute('data-focused', 'true')
  await expect(cursor(page)).toHaveCount(1)
}

test("Switch Profile from the TV's menu: the remote is on the picker, each time it is opened", async ({ page }) => {
  await start(page)

  await page.evaluate(openRoute('/?who=1'))
  await expect(picker(page)).toHaveAttribute('data-mandatory', 'false')
  await expect(page).toHaveURL(/\/$/)
  expect((await attention(page)).at(-1)).toEqual(['gate', true])
  await staysOn(page, 'Guest')
  // The arrows move between the people, not through the screen behind them.
  await page.keyboard.press('ArrowRight')
  await expect(card(page, 'Kids')).toHaveAttribute('data-focused', 'true')
  await page.keyboard.press('ArrowLeft')
  await page.keyboard.press('ArrowLeft')
  await expect(card(page, 'Ryan')).toHaveAttribute('data-focused', 'true')
  await page.keyboard.press('ArrowRight')
  await page.keyboard.press('ArrowRight')
  await expect(card(page, 'Kids')).toHaveAttribute('data-focused', 'true')
  // OK on Kids asks for their PIN, and the TV is theirs.
  await page.keyboard.press('Enter')
  const pin = page.getByTestId('pin-dialog')
  await expect(pin.getByRole('heading', { name: 'PIN for Kids' })).toBeVisible()
  for (const digit of '1234') await pin.getByRole('button', { name: digit, exact: true }).click()
  await page.getByTestId('pin-ok').click()
  await expect(picker(page)).toHaveCount(0)
  await expect(page.getByTestId('home')).toBeVisible()
  expect(await profileName(page)).toBe('Kids')
  expect((await attention(page)).at(-1)).toEqual(['gate', false])

  // Again, now as Kids: the picker opens on them, and Back on the remote closes it.
  await expect(cursor(page)).toHaveCount(1)
  await page.evaluate(openRoute('/?who=1'))
  await expect(picker(page)).toHaveAttribute('data-mandatory', 'false')
  await staysOn(page, 'Kids')
  await page.keyboard.press('ArrowLeft')
  await expect(card(page, 'Guest')).toHaveAttribute('data-focused', 'true')
  expect(await page.evaluate(() => window.streamhubShell!.back())).toBe(true)
  await expect(picker(page)).toHaveCount(0)
  expect((await attention(page)).at(-1)).toEqual(['gate', false])
  expect(await profileName(page)).toBe('Kids')
})

test('a cursor that goes missing while the picker is open comes back inside the picker', async ({ page }) => {
  await start(page)
  const behind = await cursor(page).getAttribute('data-focus-key')
  await page.evaluate(openRoute('/?who=1'))
  await staysOn(page, 'Guest')
  // Something puts the cursor on the screen behind, and then it is lost altogether.
  const setFocus = (key: string) => page.evaluate(async (key) => { const path = '/src/nav/spatial.ts'; const nav = await import(/* @vite-ignore */ path); await nav.setFocus(key) }, key)
  await setFocus(behind!)
  await expect(card(page, 'Guest')).toHaveAttribute('data-focused', 'false')
  await page.waitForTimeout(900)
  await setFocus('nowhere')
  await expect(cursor(page)).toHaveCount(0)
  await expect(picker(page).locator('.fx[data-focused="true"]')).toHaveCount(1)
  await page.keyboard.press('ArrowRight')
  await expect(picker(page).locator('.fx[data-focused="true"]')).toHaveCount(1)
})
