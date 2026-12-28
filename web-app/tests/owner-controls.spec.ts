import { expect, test, type Page } from '@playwright/test'
import { navTo, signIn } from './helpers'

// The owner's controls on the Dashboard (People: who streams what, Stop stream, Send message) and what the
// other side sees: a message banner that only shows, and a clear notice when the owner stopped the stream.
const PROFILES = {
  guest: { id: 'p2', name: 'Guest', avatar: null, is_admin: false, theme_id: 'midnight', languages: ['eng', 'spa'], has_pin: false, kids: false, disclaimer_accepted_version: '1.0' },
  owner: { id: 'p1', name: 'Owner', avatar: null, is_admin: true, theme_id: 'midnight', languages: ['eng'], has_pin: false, kids: false, disclaimer_accepted_version: '1.0' },
}
type Call = { path: string; body: unknown }
type Seen = { posts: Call[]; resolves: string[]; refuse: boolean; ended: boolean }
const OWNER_STOPPED = 'The owner stopped this stream. Choose Try again to start it again.'

/** Records the owner's POSTs and every resolve; `refuse` makes resolve answer 403 stream_stopped. */
async function record(page: Page, refuse = false) {
  await page.addInitScript((refuse) => {
    const seen: Seen = { posts: [], resolves: [], refuse, ended: false }
    ;(window as unknown as { seen: Seen }).seen = seen
    const original = window.fetch.bind(window)
    window.fetch = async (input, init) => {
      const request = new Request(input, init)
      const path = new URL(request.url).pathname.replace('/api/v1', '')
      if (request.method === 'POST' && path.startsWith('/system/')) seen.posts.push({ path, body: await request.clone().json().catch(() => null) })
      if (seen.ended && /^\/system\/streams\/[^/]+\/stop$/.test(path)) return Response.json({ code: 'stream_not_found', message: 'No such stream' }, { status: 404 })
      if (path === '/playback/resolve') {
        seen.resolves.push(((await request.clone().json()) as { id: string }).id)
        if (seen.refuse) return Response.json({ code: 'stream_stopped', message: 'The owner stopped this stream.' }, { status: 403 })
      }
      return original(request)
    }
  }, refuse)
}
const seen = (page: Page) => page.evaluate(() => (window as unknown as { seen: Seen }).seen)

async function dashboard(page: Page, who: keyof typeof PROFILES = 'owner') {
  await record(page)
  await page.addInitScript((profile) => {
    sessionStorage.setItem('mock.accepted', JSON.stringify(['p1', 'p2', 'p3']))
    if (!localStorage.getItem('sh.session.v1')) localStorage.setItem('sh.session.v1', JSON.stringify({ access: `mock-access-${profile.id}`, refresh: `mock-refresh-${profile.id}`, profile }))
  }, PROFILES[who])
  await page.goto('/dashboard')
}
const person = (page: Page, name: string) => page.getByTestId('dash-person').filter({ has: page.locator('.person-row strong', { hasText: name }) })

test('People lists everyone: who streams what, from which service, and who does not', async ({ page }) => {
  await dashboard(page)
  const people = page.getByTestId('dash-person')
  await expect(people).toHaveCount(6)
  // People who stream come first, the longest-running stream at the top; the rest follow by name.
  await expect(people.locator('.person-row strong')).toHaveText(['Owner', 'Guest', 'Junko Hale', 'Kids', 'Priya', 'Theo Okafor'])

  const owner = person(page, 'Owner')
  await expect(owner).toHaveAttribute('data-streaming', 'true')
  await expect(owner.locator('.person-row')).toContainText('Streaming')
  await expect(owner.getByTestId('dash-person-seen')).toHaveText('App open on 2 screens')
  const stream = owner.getByTestId('dash-session')
  await expect(stream).toContainText('The Long Field')
  await expect(stream.getByTestId('dash-service')).toHaveText('Plex · Living room TV')
  await expect(stream.getByTestId('dash-delivery')).toContainText('Video encoded here to 1080p')
  await expect(stream).toContainText('started 12 min')
  await expect(person(page, 'Guest').getByTestId('dash-service')).toHaveText('IPTV (Panel) · Firefox on Linux')

  const idle = person(page, 'Priya')
  await expect(idle).toHaveAttribute('data-streaming', 'false')
  await expect(idle).toContainText('Not streaming')
  await expect(idle.getByTestId('dash-person-seen')).toContainText('Last seen')
  await expect(idle.getByTestId('dash-session')).toHaveCount(0)
  await expect(idle.getByTestId('dash-stop-person')).toHaveCount(0)
  await expect(idle.getByTestId('dash-message-person')).toBeVisible()
  await expect(person(page, 'Junko Hale')).toContainText('Never seen')
  await expect(person(page, 'Junko Hale')).toContainText('Waiting for approval')
  await expect(person(page, 'Theo Okafor')).toContainText('Suspended')
  // A title opened in another app is listed, but it is not a stream the server can stop.
  const kids = person(page, 'Kids')
  await expect(kids).toContainText('Not streaming')
  await expect(kids.getByTestId('dash-session')).toContainText('Opened in Netflix')
  await expect(kids.getByTestId('dash-stop-stream')).toHaveCount(0)
  await expect(kids.getByTestId('dash-stop-person')).toHaveCount(0)
})

test('Stop stream asks first, stops that one stream and the row goes', async ({ page }) => {
  await dashboard(page)
  const guest = person(page, 'Guest')
  await guest.getByTestId('dash-stop-stream').click()
  const dialog = page.getByRole('dialog', { name: 'Stop this stream?' })
  await expect(dialog).toContainText('BBC One HD')
  await expect(dialog).toContainText('This is not a ban.')
  await expect(dialog).toContainText('The server asks the player to stop.')
  await expect(dialog.getByRole('button', { name: 'Cancel', exact: true })).toHaveAttribute('data-focused', 'true')
  await page.keyboard.press('Enter')
  await expect(dialog).toHaveCount(0)
  expect((await seen(page)).posts).toEqual([])

  await guest.getByTestId('dash-stop-stream').click()
  await page.getByTestId('owner-stop-confirm').click()
  await expect(page.getByText('Stopped 1 stream.', { exact: true })).toBeVisible()
  await expect(guest.getByTestId('dash-session')).toHaveCount(0)
  await expect(guest).toHaveAttribute('data-streaming', 'false')
  await expect(page.getByTestId('dash-session')).toHaveCount(2)
  expect((await seen(page)).posts).toEqual([{ path: '/system/streams/b2c3d4e5f6071829/stop', body: null }])
})

test('a stream that ended in the meantime says so', async ({ page }) => {
  await dashboard(page)
  const owner = person(page, 'Owner')
  await expect(owner.getByTestId('dash-stop-stream')).toBeVisible()
  await page.evaluate(() => { (window as unknown as { seen: Seen }).seen.ended = true })
  await owner.getByTestId('dash-stop-stream').click()
  await page.getByTestId('owner-stop-confirm').click()
  await expect(page.getByText('That stream has already ended.', { exact: true })).toBeVisible()
  await expect(page.getByTestId('owner-stop-dialog')).toHaveCount(0)
})

test('Stop all of their streams stops every stream of that person', async ({ page }) => {
  await dashboard(page)
  const owner = person(page, 'Owner')
  await owner.getByTestId('dash-stop-person').click()
  await expect(page.getByRole('dialog', { name: "Stop all of Owner's streams?" })).toBeVisible()
  await page.getByTestId('owner-stop-confirm').click()
  await expect(page.getByText('Stopped 1 stream.', { exact: true })).toBeVisible()
  await expect(owner.getByTestId('dash-session')).toHaveCount(0)
  await expect(owner.getByTestId('dash-stop-person')).toHaveCount(0)
  expect((await seen(page)).posts).toEqual([{ path: '/system/users/u1/streams/stop', body: null }])
})

test('Send message: to a person, to one screen and to everyone, 200 characters at most', async ({ page }) => {
  await dashboard(page)
  await person(page, 'Owner').getByTestId('dash-message-person').click()
  const dialog = page.getByTestId('owner-message-dialog')
  await expect(dialog).toHaveAccessibleName('Message to Owner')
  const send = page.getByTestId('owner-message-send')
  await expect(send).toHaveAttribute('aria-disabled', 'true')
  const field = dialog.getByRole('textbox', { name: 'Message', exact: true })
  await field.fill('   ')
  await expect(send).toHaveAttribute('aria-disabled', 'true')
  await field.fill('x'.repeat(230))
  await expect(field).toHaveValue('x'.repeat(200))
  await expect(page.getByTestId('owner-message-count')).toHaveText('200 / 200')
  await field.fill('  Dinner in 5 minutes ')
  await expect(page.getByTestId('owner-message-count')).toHaveText('22 / 200')
  await send.click()
  await expect(page.getByText('Sent to 2 screens.', { exact: true })).toBeVisible()
  await expect(dialog).toHaveCount(0)

  // Nobody has the app open: the owner is told the message waits.
  await person(page, 'Priya').getByTestId('dash-message-person').click()
  await dialog.getByRole('textbox', { name: 'Message', exact: true }).fill('Call me')
  await page.keyboard.press('Enter')
  await expect(page.getByText('No screen is open right now. The message waits for 2 minutes.', { exact: true })).toBeVisible()

  await person(page, 'Guest').getByTestId('dash-message-stream').click()
  await expect(dialog).toHaveAccessibleName("Message to Guest's Firefox on Linux")
  await dialog.getByRole('textbox', { name: 'Message', exact: true }).fill('Too loud')
  await send.click()
  await expect(page.getByText('Sent to 1 screen.', { exact: true })).toBeVisible()

  await page.getByTestId('dash-message-all').click()
  await expect(dialog).toHaveAccessibleName('Message everyone')
  await dialog.getByRole('textbox', { name: 'Message', exact: true }).fill('Server restarts at 9')
  await send.click()
  await expect(page.getByText('Sent to 3 screens.', { exact: true })).toBeVisible()

  expect((await seen(page)).posts).toEqual([
    { path: '/system/messages', body: { text: 'Dinner in 5 minutes', user_id: 'u1' } },
    { path: '/system/messages', body: { text: 'Call me', user_id: 'u4' } },
    { path: '/system/messages', body: { text: 'Too loud', stream_id: 'b2c3d4e5f6071829' } },
    { path: '/system/messages', body: { text: 'Server restarts at 9' } },
  ])
})

test('someone without system.manage does not get the page or its actions', async ({ page }) => {
  await dashboard(page, 'guest')
  await expect(page).toHaveURL(/\/$/)
  await expect(page.getByTestId('dash-people')).toHaveCount(0)
  const refused = await page.evaluate(async () => {
    const token = JSON.parse(localStorage.getItem('sh.session.v1')!).access as string
    const post = (path: string, body?: unknown) => fetch(`/api/v1${path}`, { method: 'POST', headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' }, body: body ? JSON.stringify(body) : undefined }).then((r) => r.status)
    return [await post('/system/streams/a1b2c3d4e5f60718/stop'), await post('/system/users/u1/streams/stop'), await post('/system/messages', { text: 'hi' })]
  })
  expect(refused).toEqual([403, 403, 403])
})

test('with the keyboard: after a stop the cursor is not lost, it goes to Refresh', async ({ page }) => {
  await dashboard(page)
  const stop = person(page, 'Owner').getByTestId('dash-stop-stream')
  await expect(page.getByTestId('dash-refresh')).toHaveAttribute('data-focused', 'true')
  // Refresh -> the owner's row -> their stream's row -> its Stop button.
  for (const key of ['ArrowDown', 'ArrowDown', 'ArrowRight']) await page.keyboard.press(key)
  await expect(stop).toHaveAttribute('data-focused', 'true')
  await page.keyboard.press('Enter')
  await expect(page.getByRole('dialog', { name: 'Stop this stream?' })).toBeVisible()
  await page.keyboard.press('ArrowRight')
  await expect(page.getByTestId('owner-stop-confirm')).toHaveAttribute('data-focused', 'true')
  await page.keyboard.press('Enter')
  await expect(page.getByText('Stopped 1 stream.', { exact: true })).toBeVisible()
  await expect(stop).toHaveCount(0)
  // The button the cursor was on is gone with its row. The remote must still work.
  await expect(page.getByTestId('dash-refresh')).toHaveAttribute('data-focused', 'true')
  await page.keyboard.press('ArrowDown')
  await expect(page.locator('[data-testid="dash-people"] .fx[data-focused="true"]')).toHaveCount(1)
})

test('a stream of someone who is no longer in the list is still shown and can be stopped', async ({ page }) => {
  // The owner deleted the user a moment ago; their stream is still counted.
  await page.addInitScript(() => {
    const original = window.fetch.bind(window)
    window.fetch = async (input, init) => {
      const response = await original(input, init)
      const request = new Request(input, init)
      if (request.method !== 'GET' || !new URL(request.url).pathname.endsWith('/system/dashboard') || !response.ok) return response
      const body = await response.json()
      body.people = body.people.filter((p: { user_id: string }) => p.user_id !== 'u2')
      return Response.json(body)
    }
  })
  await dashboard(page)
  await expect(page.getByTestId('dash-totals')).toContainText('Watching2')
  await expect(page.getByTestId('dash-person')).toHaveCount(6)
  const guest = person(page, 'Guest')
  await expect(guest).toHaveAttribute('data-streaming', 'true')
  await expect(guest.getByTestId('dash-person-seen')).toHaveText('No longer has an account')
  await expect(guest.getByTestId('dash-session')).toContainText('BBC One HD')
  // Nobody to message and no user to stop by id: the stream's own button does it.
  await expect(guest.getByTestId('dash-message-person')).toHaveCount(0)
  await expect(guest.getByTestId('dash-stop-person')).toHaveCount(0)
  await guest.getByTestId('dash-stop-stream').click()
  await page.getByTestId('owner-stop-confirm').click()
  await expect(page.getByText('Stopped 1 stream.', { exact: true })).toBeVisible()
  expect((await seen(page)).posts).toEqual([{ path: '/system/streams/b2c3d4e5f6071829/stop', body: null }])
})

test('inside the TV app the page does not ask the inbox: the app asks, and each item is given once', async ({ page }) => {
  const asked: string[] = []
  page.on('request', (r) => { if (new URL(r.url()).pathname.endsWith('/api/v1/inbox')) asked.push(r.url()) })
  await page.addInitScript((inbox) => {
    sessionStorage.setItem('mock.inbox', inbox)
    ;(window as unknown as { StreamHubTV: unknown }).StreamHubTV = {
      play: () => false, signedOut: () => {}, deliverToken: () => {},
      capabilities: () => JSON.stringify({ bridge: 1, shell: '1.2.0', native_playback: true }),
    }
  }, JSON.stringify({ messages: [{ id: 'm1', text: 'For the TV app', from_name: 'Owner', sent_at: new Date().toISOString() }] }))
  await signIn(page)
  await expect(page.locator('html')).toHaveAttribute('data-shell', 'android-tv')
  // Long enough for the first ask, which a browser makes at once.
  await page.waitForTimeout(1500)
  expect(asked).toEqual([])
  await expect(page.getByTestId('owner-message')).toHaveCount(0)
  // The item is still waiting on the server for the app.
  expect(await page.evaluate(() => sessionStorage.getItem('mock.inbox'))).not.toBeNull()
})

const message = (text: string) => JSON.stringify({ messages: [{ id: 'm1', text, from_name: 'Owner', sent_at: new Date().toISOString() }] })

test('a message from the owner shows once at the top and takes no focus', async ({ page }) => {
  await page.addInitScript((inbox) => { if (!sessionStorage.getItem('mock.inbox.done')) { sessionStorage.setItem('mock.inbox', inbox); sessionStorage.setItem('mock.inbox.done', '1') } }, message('Dinner in 5 minutes'))
  await signIn(page)
  const banner = page.getByTestId('owner-message')
  await expect(banner).toBeVisible()
  await expect(banner).toContainText('Message from Owner')
  await expect(banner).toContainText('Dinner in 5 minutes')
  // It only shows: the cursor stays where it was, and a click goes through it.
  expect(await banner.evaluate((el) => el.contains(document.activeElement) || !!el.querySelector('.fx'))).toBe(false)
  expect(await banner.evaluate((el) => getComputedStyle(el.parentElement!).pointerEvents)).toBe('none')
  await expect(page.locator('.fx[data-focused="true"]').first()).toBeVisible()
  await expect(banner).toHaveCount(0, { timeout: 20_000 })
  // The next answers are empty: it does not come back.
  await page.waitForResponse((r) => r.url().endsWith('/api/v1/inbox'), { timeout: 20_000 })
  await expect(banner).toHaveCount(0)
})

test('a message shows over the open player and playback goes on', async ({ page }) => {
  await record(page)
  await signIn(page)
  await navTo(page, 'Live TV')
  await page.getByTestId('channel-row').first().click()
  const player = page.getByTestId('player')
  await expect(player).toBeVisible()
  await expect.poll(async () => (await seen(page)).resolves.length).toBeGreaterThan(0)
  await expect(player).toHaveAttribute('data-state', 'playing')
  const resolves = (await seen(page)).resolves.length
  await page.evaluate((inbox) => sessionStorage.setItem('mock.inbox', inbox), message('Bedtime in 10 minutes'))
  const banner = page.getByTestId('owner-message')
  await expect(banner).toContainText('Bedtime in 10 minutes', { timeout: 20_000 })
  // Above the player, which stays open and is not asked to start again.
  const [bannerZ, playerZ] = await Promise.all([
    banner.evaluate((el) => Number(getComputedStyle(el.parentElement!).zIndex)),
    player.evaluate((el) => { let z = 0; for (let n: Element | null = el; n; n = n.parentElement) z = Math.max(z, Number(getComputedStyle(n).zIndex) || 0); return z }),
  ])
  expect(bannerZ).toBeGreaterThan(playerZ)
  await expect(player).toBeVisible()
  await expect(player).toHaveAttribute('data-state', 'playing')
  expect((await seen(page)).resolves.length).toBe(resolves)
})

test('the owner stopped this stream: the player says so and does not start again by itself', async ({ page }) => {
  await record(page)
  await signIn(page)
  await navTo(page, 'Live TV')
  await page.getByTestId('channel-row').first().click()
  const player = page.getByTestId('player')
  await expect(player).toBeVisible()
  await expect.poll(async () => (await seen(page)).resolves.length).toBeGreaterThan(0)
  const playing = (await seen(page)).resolves[0]!
  // A stop for another title is not for this player.
  await page.evaluate(() => sessionStorage.setItem('mock.inbox', JSON.stringify({ stopped: [{ content_ids: ['ch:someone-else'], at: new Date().toISOString() }] })))
  await page.waitForResponse((r) => r.url().endsWith('/api/v1/inbox'), { timeout: 20_000 })
  await expect(page.getByText(OWNER_STOPPED, { exact: true })).toHaveCount(0)

  await page.evaluate((id) => sessionStorage.setItem('mock.inbox', JSON.stringify({ stopped: [{ content_ids: [id, 'alias:1'], at: new Date().toISOString() }] })), playing)
  await expect(page.getByText(OWNER_STOPPED, { exact: true })).toBeVisible({ timeout: 20_000 })
  await expect(player).toHaveAttribute('data-state', 'error')
  const before = (await seen(page)).resolves.length
  // Long enough for a reconnect or a feed switch to have asked again, had there been one.
  await page.waitForTimeout(8_000)
  expect((await seen(page)).resolves.length).toBe(before)
  await expect(page.getByText('Connection lost. Reconnecting…', { exact: true })).toHaveCount(0)
  // Try again is the viewer's own choice.
  await page.getByRole('button', { name: 'Try again', exact: true }).click()
  await expect.poll(async () => (await seen(page)).resolves.length).toBe(before + 1)
})

test('a resolve refused with stream_stopped shows the same notice and is not retried', async ({ page }) => {
  await record(page, true)
  await signIn(page)
  await navTo(page, 'Live TV')
  await page.getByTestId('channel-row').first().click()
  await expect(page.getByTestId('player')).toHaveAttribute('data-state', 'error')
  await expect(page.getByText(OWNER_STOPPED, { exact: true })).toBeVisible()
  const before = (await seen(page)).resolves.length
  await page.waitForTimeout(8_000)
  expect((await seen(page)).resolves.length).toBe(before)
  await page.getByRole('button', { name: 'Try again', exact: true }).click()
  await expect.poll(async () => (await seen(page)).resolves.length).toBe(before + 1)
  await expect(page.getByText(OWNER_STOPPED, { exact: true })).toBeVisible()
})
