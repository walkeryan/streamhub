import { expect, test, type BrowserContext, type Page } from '@playwright/test'

// "Switch Profile" in the Android TV app's own menu: the TV moves this page to `/?who=1` (tv-app
// WebRoutes.kt, openRouteScript, copied here) and the page asks to be in front of the TV's screens.
// The page was on its own Home behind them, so the picker opens over Home, and the remote must be on
// the picker: a cursor left on Home cannot be seen, and nobody can be chosen.
const openRoute = (route: string) => `(function(r){var b=location.pathname+location.search;if(b===r)return b;var s=history.state||{};` +
  `var i=(typeof s.idx==='number'?s.idx:0)+1;history.pushState({usr:null,key:Math.random().toString(36).slice(2,10),idx:i},'',r);` +
  `window.dispatchEvent(new PopStateEvent('popstate',{state:history.state}));return b})(${JSON.stringify(route)})`

interface Tokens { access_token: string; refresh_token: string; profile: { id: string; name: string } }
const SESSION = 'sh.session.v1'

/** Sign in as the fixture's owner in this page; answers their access token. */
async function signInAsAdmin(page: Page): Promise<string> {
  await page.goto('/')
  await page.getByTestId('profile-card').filter({ hasText: 'Admin' }).first().click()
  await page.getByLabel('Password', { exact: true }).fill('fixture-only-admin-password')
  await page.keyboard.press('Enter')
  const accept = page.getByRole('button', { name: 'I accept', exact: true })
  await expect(accept.or(page.getByTestId('home')).first()).toBeVisible()
  if (await accept.isVisible()) await accept.click()
  await expect(page.getByTestId('home')).toBeVisible()
  return page.evaluate((key) => JSON.parse(localStorage.getItem(key)!).access as string, SESSION)
}

/** Pair a device for Fixture Clean, as a shared household device or a personal one; answers its session. */
async function pair(page: Page, admin: string, shared = true): Promise<Tokens> {
  const code = await (await page.request.post('/api/v1/auth/device')).json()
  expect((await page.request.post('/api/v1/auth/device/approve', {
    headers: { Authorization: 'Bearer ' + admin },
    data: { user_code: code.user_code, profile_id: 'fixture-clean', shared_device: shared },
  })).status()).toBe(204)
  const token = await page.request.post('/api/v1/auth/device/poll', { data: { device_code: code.device_code } })
  expect(token.status()).toBe(200)
  return await token.json() as Tokens
}

/** The page as the Android TV app holds it: the app's bridge, and the session the app gave it (kept across reloads). */
async function asTvApp(context: BrowserContext, tokens: Tokens, bridge = true) {
  await context.addInitScript(({ key, access, refresh, profile, bridge }) => {
    if (!localStorage.getItem(key)) localStorage.setItem(key, JSON.stringify({ access, refresh, profile }))
    if (!bridge) return
    const asked: Array<[string, boolean]> = []
    Object.assign(window, {
      __attention: asked,
      StreamHubTV: {
        play: () => true, signedOut: () => {}, deliverToken: () => {},
        capabilities: () => JSON.stringify({ bridge: 1, shell: '1.10.2', native_playback: true }),
        castReceiverNative: () => true,
        attention: (kind: string, on: boolean) => { asked.push([kind, on]) },
      },
    })
  }, { key: SESSION, access: tokens.access_token, refresh: tokens.refresh_token, profile: tokens.profile, bridge })
}

/** Past the disclaimer, if this person still has to accept it, to Home. */
async function toHome(page: Page) {
  const disclaimer = page.getByRole('button', { name: 'I accept', exact: true })
  await expect(disclaimer.or(page.getByTestId('home')).first()).toBeVisible()
  if (await disclaimer.isVisible()) await disclaimer.click()
  await expect(page.getByTestId('home')).toBeVisible()
}

test("Switch Profile from the TV's own menu puts the remote on the picker, every time", async ({ page, browser }) => {
  // A shared household TV, paired for Fixture Clean.
  const tokens = await pair(page, await signInAsAdmin(page))

  const tv = await browser.newContext({ baseURL: 'http://127.0.0.1:5187', viewport: { width: 1920, height: 1080 } })
  try {
    await asTvApp(tv, tokens)
    const receiver = await tv.newPage()
    const picker = receiver.getByTestId('who-is-watching')
    const cards = picker.getByTestId('who-card')
    const current = cards.filter({ hasText: 'Fixture Clean' })
    const cursor = receiver.locator('.fx[data-focused="true"]')
    const lastAsk = () => receiver.evaluate(() => (window as unknown as { __attention: Array<[string, boolean]> }).__attention.at(-1))
    await receiver.goto('/')
    // The picker the TV starts on.
    await expect(picker).toHaveAttribute('data-mandatory', 'true')
    await expect(current).toHaveAttribute('data-focused', 'true')
    await receiver.keyboard.press('Enter')
    const disclaimer = receiver.getByRole('button', { name: 'I accept', exact: true })
    await expect(disclaimer.or(receiver.getByTestId('home')).first()).toBeVisible()
    if (await disclaimer.isVisible()) await disclaimer.click()
    await expect(receiver.getByTestId('home')).toBeVisible()
    await expect(picker).toHaveCount(0)
    // Home has put its own cursor down, as it has on the TV long before the menu is used.
    await expect(cursor).toHaveCount(1)
    expect(await lastAsk()).toEqual(['gate', false])
    expect(await cards.count()).toBe(0)

    for (const time of ['first', 'second']) {
      await receiver.evaluate(openRoute('/?who=1'))
      await expect(picker, `${time} time`).toHaveAttribute('data-mandatory', 'false')
      await expect(receiver).toHaveURL(/\/$/)
      expect(await lastAsk()).toEqual(['gate', true])
      // The cursor is on the person watching, and is still there once the screen behind has settled.
      await expect(current).toHaveAttribute('data-focused', 'true')
      await receiver.waitForTimeout(700)
      await expect(current).toHaveAttribute('data-focused', 'true')
      await expect(cursor).toHaveCount(1)
      // The arrows move between the people and the picker's own buttons, never through the screen behind.
      const people = await cards.count()
      expect(people).toBeGreaterThan(1)
      for (const key of ['ArrowRight', 'ArrowLeft', 'ArrowLeft', 'ArrowDown', 'ArrowUp']) {
        await receiver.keyboard.press(key)
        await expect(picker.locator('.fx[data-focused="true"]'), `${time} time, after ${key}`).toHaveCount(1)
        await expect(cursor).toHaveCount(1)
      }
      await receiver.keyboard.press('ArrowDown')
      await expect(receiver.getByTestId('who-manage').or(receiver.getByTestId('who-close')).and(cursor)).toHaveCount(1)
      // Back on the remote closes the picker, and the page stops asking to be in front.
      expect(await receiver.evaluate(() => (window as unknown as { streamhubShell: { back: () => boolean } }).streamhubShell.back())).toBe(true)
      await expect(picker).toHaveCount(0)
      expect(await lastAsk()).toEqual(['gate', false])
      await expect(cursor).toHaveCount(1)
    }
  } finally {
    await tv.close()
  }
})

// "Switch Profile" with the TV's own picker (tv-app MainActivity, WhoIsWatchingScreen): the person is
// chosen there, PIN and all, the server hands the device to them, and the TV gives this page its new
// session and loads it again (ShellProtocol.kt seedScript, ShellWebView.show). The page used to take
// that load for a start of the app and ask "Who's watching?" a second time, with the PIN again.
test("after the TV's own Switch Profile the page does not ask who is watching a second time", async ({ page, browser }) => {
  const admin = await signInAsAdmin(page)
  const tokens = await pair(page, admin)
  /** What the TV does with a session: written where the page keeps it, and the page loaded again. */
  const handOver = async (to: Page, t: Tokens) => {
    await to.evaluate(([key, session]) => localStorage.setItem(key!, session!), [SESSION, JSON.stringify({ access: t.access_token, refresh: t.refresh_token, profile: t.profile })])
    await to.reload()
  }
  const profileName = (of: Page) => of.evaluate((key) => JSON.parse(localStorage.getItem(key)!).profile.name as string, SESSION)
  const asked = (of: Page) => of.evaluate(() => (window as unknown as { __attention: Array<[string, boolean]> }).__attention)

  const tv = await browser.newContext({ baseURL: 'http://127.0.0.1:5187', viewport: { width: 1920, height: 1080 } })
  const laptop = await browser.newContext({ baseURL: 'http://127.0.0.1:5187', viewport: { width: 1280, height: 720 } })
  try {
    await asTvApp(tv, tokens)
    const receiver = await tv.newPage()
    const picker = receiver.getByTestId('who-is-watching')
    await receiver.goto('/')
    // A start of the TV app asks, as before.
    await expect(picker).toHaveAttribute('data-mandatory', 'true')
    await expect(picker.getByTestId('who-card').filter({ hasText: 'Fixture Clean' })).toHaveAttribute('data-focused', 'true')
    await receiver.keyboard.press('Enter')
    await toHome(receiver)
    await expect(picker).toHaveCount(0)

    // Someone else in the household is chosen in the TV's own picker.
    const added = await page.request.post('/api/v1/users', { headers: { Authorization: 'Bearer ' + admin }, data: { name: 'Fixture Sibling', role_id: 'family' } })
    expect(added.status()).toBe(201)
    const access = await receiver.evaluate((key) => JSON.parse(localStorage.getItem(key)!).access as string, SESSION)
    const switched = await receiver.request.post('/api/v1/auth/switch', { headers: { Authorization: 'Bearer ' + access }, data: { user_id: (await added.json()).id } })
    expect(switched.status()).toBe(200)
    await handOver(receiver, await switched.json() as Tokens)
    await toHome(receiver)
    expect(await profileName(receiver)).toBe('Fixture Sibling')
    await expect(picker).toHaveCount(0)
    expect((await asked(receiver)).at(-1)).toEqual(['gate', false])
    // The page loaded again for any other reason (it stopped answering, a TV setting changed): the same.
    await receiver.reload()
    await expect(receiver.getByTestId('home')).toBeVisible()
    await expect(picker).toHaveCount(0)
    expect(await asked(receiver)).not.toContainEqual(['gate', true])

    // The TV paired again is another device session: whoever approved it is not who is watching.
    await handOver(receiver, await pair(page, admin))
    await expect(picker).toHaveAttribute('data-mandatory', 'true')
    expect((await asked(receiver)).at(-1)).toEqual(['gate', true])

    // In a browser a load of the page is a start of the app, and every start asks.
    await asTvApp(laptop, await pair(page, admin), false)
    const tab = await laptop.newPage()
    const tabPicker = tab.getByTestId('who-is-watching')
    await tab.goto('/')
    await expect(tabPicker).toHaveAttribute('data-mandatory', 'true')
    await tabPicker.getByTestId('who-card').filter({ hasText: 'Fixture Clean' }).click()
    await expect(tab.getByTestId('home')).toBeVisible()
    await tab.reload()
    await expect(tabPicker).toHaveAttribute('data-mandatory', 'true')
  } finally {
    await tv.close()
    await laptop.close()
  }
})
