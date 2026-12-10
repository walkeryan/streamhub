import { expect, test, type Page } from '@playwright/test'

// A browser keeps its stored session until the person signs out or the server ends it. Neither the
// profile's idle timeout (that is for a shared TV) nor a refresh that got no real answer signs it out.

async function signIn(page: Page) {
  await page.goto('/')
  await page.getByTestId('profile-card').filter({ hasText: 'Fixture Refresh' }).click()
  await expect(page.getByTestId('home')).toBeVisible()
  return page.evaluate(() => JSON.parse(localStorage.getItem('sh.session.v1')!) as { access: string; refresh: string; profile: { id: string } })
}
const stored = (page: Page) => page.evaluate(() => localStorage.getItem('sh.session.v1'))

test('a browser left idle past its profile timeout stays signed in', async ({ page }) => {
  const session = await signIn(page)
  const headers = { Authorization: 'Bearer ' + session.access }
  const prefs = `/api/v1/profiles/${session.profile.id}/prefs`
  let revoked = 0
  page.on('request', (request) => {
    if (request.method() === 'DELETE' && request.url().includes('/auth/sessions/')) revoked++
  })
  expect((await page.request.patch(prefs, { headers, data: { 'idleSignOutMinutes.v1': 1 } })).ok()).toBe(true)
  try {
    const loaded = page.waitForResponse((response) => new URL(response.url()).pathname === prefs && response.ok())
    await page.reload()
    await loaded
    await expect(page.getByTestId('home')).toBeVisible()
    // Two minutes pass with nobody at the keyboard, then the page wakes (a laptop lid opened).
    await page.evaluate(() => {
      const actualNow = Date.now
      Date.now = () => actualNow() + 125_000
      window.dispatchEvent(new Event('pageshow'))
      document.dispatchEvent(new Event('visibilitychange'))
      window.dispatchEvent(new Event('sh:playback-activity'))
    })
    await page.waitForTimeout(3000)
    await expect(page.getByTestId('home')).toBeVisible()
    await expect(page.getByTestId('profile-card')).toHaveCount(0)
    expect(await stored(page)).not.toBeNull()
    expect(revoked).toBe(0)
    expect(await page.evaluate(() => Object.keys(localStorage).filter((key) => key.startsWith('sh.idle.')))).toEqual([])
  } finally {
    expect((await page.request.patch(prefs, { headers, data: { 'idleSignOutMinutes.v1': 0 } })).ok()).toBe(true)
  }
})

test('a token refresh that gets no real answer keeps the session', async ({ page }) => {
  const session = await signIn(page)
  let answer: 'offline' | 'gateway' | 'busy' | 'server' = 'offline'
  let asked = 0
  await page.route('**/api/v1/auth/refresh', async (route) => {
    asked++
    if (answer === 'offline') await route.abort('internetdisconnected')
    else if (answer === 'gateway') await route.fulfill({ status: 502, contentType: 'text/html', body: '<h1>Bad gateway</h1>' })
    else if (answer === 'busy') await route.fulfill({ status: 429, contentType: 'application/json', body: '{"code":"rate_limited"}' })
    else await route.continue()
  })
  // The access token is no longer good (as after a night asleep), so the next request has to refresh.
  await page.evaluate(() => {
    const value = JSON.parse(localStorage.getItem('sh.session.v1')!)
    value.access = value.access.slice(0, -4) + (value.access.endsWith('AAAA') ? 'BBBB' : 'AAAA')
    localStorage.setItem('sh.session.v1', JSON.stringify(value))
  })
  for (const failing of ['offline', 'gateway', 'busy'] as const) {
    answer = failing
    const before = asked
    await page.reload()
    await expect.poll(() => asked).toBeGreaterThan(before)
    await page.waitForTimeout(500)
    const kept = await stored(page)
    expect(kept, `still stored after a refresh answered "${failing}"`).not.toBeNull()
    expect(JSON.parse(kept!).refresh).toBe(session.refresh)
    await expect(page.getByTestId('profile-card')).toHaveCount(0)
  }
  // The server answers again: the same stored session carries on, with nobody signing in.
  answer = 'server'
  await page.reload()
  await expect(page.getByTestId('home')).toBeVisible()
  await expect(page.getByTestId('profile-card')).toHaveCount(0)
  expect(JSON.parse((await stored(page))!).refresh).not.toBe(session.refresh)
})
