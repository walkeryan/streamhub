import { expect, test } from '@playwright/test'

// "Switch Profile" in the Android TV app's own menu: the TV moves this page to `/?who=1` (tv-app
// WebRoutes.kt, openRouteScript, copied here) and the page asks to be in front of the TV's screens.
// The page was on its own Home behind them, so the picker opens over Home, and the remote must be on
// the picker: a cursor left on Home cannot be seen, and nobody can be chosen.
const openRoute = (route: string) => `(function(r){var b=location.pathname+location.search;if(b===r)return b;var s=history.state||{};` +
  `var i=(typeof s.idx==='number'?s.idx:0)+1;history.pushState({usr:null,key:Math.random().toString(36).slice(2,10),idx:i},'',r);` +
  `window.dispatchEvent(new PopStateEvent('popstate',{state:history.state}));return b})(${JSON.stringify(route)})`

test("Switch Profile from the TV's own menu puts the remote on the picker, every time", async ({ page, browser }) => {
  await page.goto('/')
  await page.getByTestId('profile-card').filter({ hasText: 'Admin' }).first().click()
  await page.getByLabel('Password', { exact: true }).fill('fixture-only-admin-password')
  await page.keyboard.press('Enter')
  const accept = page.getByRole('button', { name: 'I accept', exact: true })
  await expect(accept.or(page.getByTestId('home')).first()).toBeVisible()
  if (await accept.isVisible()) await accept.click()
  await expect(page.getByTestId('home')).toBeVisible()
  const auth = await page.evaluate(() => JSON.parse(localStorage.getItem('sh.session.v1')!).access)
  // A shared household TV, paired for Fixture Clean.
  const code = await (await page.request.post('/api/v1/auth/device')).json()
  expect((await page.request.post('/api/v1/auth/device/approve', {
    headers: { Authorization: 'Bearer ' + auth },
    data: { user_code: code.user_code, profile_id: 'fixture-clean', shared_device: true },
  })).status()).toBe(204)
  const token = await page.request.post('/api/v1/auth/device/poll', { data: { device_code: code.device_code } })
  expect(token.status()).toBe(200)
  const tokens = await token.json()

  const tv = await browser.newContext({ baseURL: 'http://127.0.0.1:5187', viewport: { width: 1920, height: 1080 } })
  try {
    await tv.addInitScript(({ access, refresh, profile }) => {
      if (!localStorage.getItem('sh.session.v1')) localStorage.setItem('sh.session.v1', JSON.stringify({ access, refresh, profile }))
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
    }, { access: tokens.access_token, refresh: tokens.refresh_token, profile: tokens.profile })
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
