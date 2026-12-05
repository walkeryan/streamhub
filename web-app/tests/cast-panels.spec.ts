import { expect, test, type Page } from '@playwright/test'

const profile = { id: 'p1', name: 'Owner', avatar: null, is_admin: true, theme_id: 'midnight', languages: ['eng'], has_pin: false, kids: false, disclaimer_accepted_version: '1.0' }

async function signedIn(page: Page) {
  await page.addInitScript((current) => {
    sessionStorage.setItem('mock.accepted', JSON.stringify([current.id]))
    localStorage.setItem('sh.session.v1', JSON.stringify({ access: `mock-access-${current.id}`, refresh: `mock-refresh-${current.id}`, profile: current }))
  }, profile)
}
const focused = (page: Page) => page.evaluate(() => Array.from(document.querySelectorAll('[data-focused="true"]')).at(-1)?.getAttribute('data-focus-key'))
const bg = (page: Page) => page.evaluate(() => { const el = Array.from(document.querySelectorAll('.cast-sheet [data-focused="true"]')).at(-1); return el ? getComputedStyle(el).backgroundColor : null })

async function openSettings(page: Page) {
  await page.goto('/')
  await expect(page.getByTestId('home')).toBeVisible()
  await page.evaluate(() => { history.pushState({}, '', '/settings?tab=profiles'); dispatchEvent(new PopStateEvent('popstate')) })
  await page.getByTestId('cast-settings').waitFor()
}

test('phone controller: TV list and playback controls use the near-black panel and walk with the D-pad', async ({ page }) => {
  await signedIn(page)
  await page.setViewportSize({ width: 1920, height: 1080 })
  await openSettings(page)
  await page.evaluate(() => {
    const original = window.fetch.bind(window)
    const w = window as unknown as { __cast: { connected: boolean; commands: string[] } }
    w.__cast = { connected: false, commands: [] }
    const session = () => ({ id: 'cast-1', target_name: 'Living Room TV', status: 'connected', playback: { id: 'tmdb:movie:104', title: 'Northern Lights', poster: null, playing: true, position_ms: 600_000, duration_ms: 6_000_000, live: false }, last_ack: 0, last_error: null })
    window.fetch = async (input, init) => {
      const url = input instanceof Request ? input.url : String(input)
      if (url.includes('/api/v1/cast/connect')) { w.__cast.connected = true; return Response.json({ session: session() }) }
      if (url.includes('/api/v1/cast/session')) return Response.json({ session: w.__cast.connected ? session() : null })
      if (url.includes('/api/v1/cast/targets')) return Response.json({ targets: [{ id: 'tv1', name: 'Living Room TV' }, { id: 'tv2', name: 'Bedroom TV' }] })
      if (url.includes('/api/v1/cast/commands')) { const body = JSON.parse(String(init?.body ?? '{}')); w.__cast.commands.push(body.action); return Response.json({ ok: true, seq: w.__cast.commands.length }) }
      return original(input, init)
    }
  })
  await page.getByTestId('cast-settings').click()
  const panel = page.getByTestId('cast-panel')
  await expect(panel).toBeVisible()
  await expect(panel.getByRole('button', { name: 'Bedroom TV' })).toBeVisible()
  expect(await panel.evaluate((el) => getComputedStyle(el).backgroundColor)).toBe('rgba(13, 14, 18, 0.98)')
  expect(await panel.evaluate((el) => getComputedStyle(el).backdropFilter)).toBe('none')
  expect(await focused(page)).toBe('cast:close')
  await expect.poll(() => bg(page)).toBe('rgb(255, 255, 255)')
  await page.keyboard.press('ArrowUp')
  await expect.poll(() => focused(page)).toMatch(/^cast:target:tv/)
  await expect.poll(() => bg(page)).toBe('rgb(255, 255, 255)')
  await page.waitForTimeout(400)
  await page.screenshot({ path: test.info().outputPath('cast-targets.png') })
  await page.keyboard.press('Enter')
  await expect(page.getByRole('dialog', { name: 'Living Room TV' })).toBeVisible()
  await expect(panel.locator('.cast-progress i')).toHaveCount(1)
  await expect.poll(() => focused(page)).toBe('cast:play')
  await page.keyboard.press('Enter')
  await expect.poll(() => page.evaluate(() => (window as unknown as { __cast: { commands: string[] } }).__cast.commands.length)).toBe(1)
  await expect(panel.getByRole('status')).toHaveText('Waiting for the TV…')
  await page.keyboard.press('ArrowDown')
  await expect.poll(() => focused(page)).toMatch(/^cast:(close|disconnect)$/)
  await page.waitForTimeout(400)
  await page.screenshot({ path: test.info().outputPath('cast-playback.png') })
})

test('TV receiver: the request opens on Decline, Left reaches Allow, and both panels share the new look', async ({ page }) => {
  await signedIn(page)
  await page.setViewportSize({ width: 1920, height: 1080 })
  await page.addInitScript(() => {
    localStorage.setItem('sh.cast.receiver:p1', 'on')
    ;(window as unknown as { StreamHubTV: Record<string, unknown> }).StreamHubTV = {
      play: () => true, signedOut: () => undefined, deliverToken: () => undefined,
      capabilities: () => JSON.stringify({ bridge: 1, shell: 1, native_playback: true }),
      castState: () => '{}', castCommand: () => true,
    }
  })
  await page.goto('/')
  await expect(page.getByTestId('home')).toBeVisible()
  await page.evaluate(() => {
    const original = window.fetch.bind(window)
    const w = window as unknown as { __accepted?: boolean }
    window.fetch = async (input, init) => {
      const url = input instanceof Request ? input.url : String(input)
      if (url.includes('/api/v1/cast/receiver/decision')) { w.__accepted = (input instanceof Request ? await input.clone().json() : JSON.parse(String(init?.body))).accept; return Response.json({ ok: true }) }
      if (url.includes('/api/v1/cast/receiver/sync')) {
        const session = { id: 'receiver-1', target_name: 'This TV', status: w.__accepted ? 'connected' : 'pending', playback: { id: null, title: '', poster: null, playing: false, position_ms: 0, duration_ms: null, live: false }, last_ack: 0, last_error: null }
        return Response.json({ session, controller_name: 'Ryan’s phone', command: null })
      }
      return original(input, init)
    }
  })
  const ask = page.getByTestId('receiver-ask')
  await expect(ask).toBeVisible()
  await expect.poll(() => focused(page)).toBe('cast:decline')
  await expect.poll(() => bg(page)).toBe('rgb(255, 255, 255)')
  await page.waitForTimeout(400)
  await page.screenshot({ path: test.info().outputPath('receiver-ask.png') })
  await page.keyboard.press('ArrowLeft')
  await expect.poll(() => focused(page)).toBe('cast:accept')
  await page.keyboard.press('Enter')
  await expect.poll(() => page.evaluate(() => (window as unknown as { __accepted?: boolean }).__accepted)).toBe(true)
  await expect(ask).toHaveCount(0)
  await page.evaluate(() => { history.pushState({}, '', '/settings?tab=profiles'); dispatchEvent(new PopStateEvent('popstate')) })
  await page.getByTestId('cast-settings').click()
  const panel = page.getByTestId('receiver-panel')
  await expect(panel).toBeVisible()
  await expect(panel.getByText('Controlled by Ryan’s phone')).toBeVisible()
  expect(await panel.evaluate((el) => getComputedStyle(el).backgroundColor)).toBe('rgba(13, 14, 18, 0.98)')
  await expect.poll(() => focused(page)).toBe('cast:receiver:on')
  await page.keyboard.press('ArrowDown')
  await expect.poll(() => focused(page)).toMatch(/^cast:receiver:(close|remove)$/)
  await page.waitForTimeout(400)
  await page.screenshot({ path: test.info().outputPath('receiver-panel.png') })
})
