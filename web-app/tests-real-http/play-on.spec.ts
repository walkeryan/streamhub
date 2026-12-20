import { expect, test, type BrowserContext, type Page } from '@playwright/test'

// "Play on…" between two signed-in browsers of one account, over the real hub: separate contexts, separate
// sessions, real cast links, commands and acknowledgments. Only the media bytes are stood in for: this
// harness serves no film, so each resolve answers with the app's own sample clip.
const FILM = 'tmdb:movie:140607'
const ORIGIN = 'http://127.0.0.1:5187'

async function sampleMedia(context: BrowserContext) {
  await context.route('**/*', async (route) => {
    const url = new URL(route.request().url())
    if (url.origin !== ORIGIN && !['data:', 'blob:'].includes(url.protocol)) return route.abort('blockedbyclient')
    if (url.pathname !== '/api/v1/playback/resolve') return route.continue()
    const response = await route.fetch()
    if (!response.ok()) return route.fulfill({ response })
    const body = await response.json()
    await route.fulfill({ response, json: { ...body, mode: 'direct', url: '/appearance/sample.mp4', mime: 'video/mp4', headers: {}, canvas: false, live: false } })
  })
}

async function signIn(page: Page) {
  await page.goto('/')
  await page.getByTestId('profile-card').filter({ hasText: 'Fixture English' }).click()
  await expect(page.getByTestId('home')).toBeVisible()
}

const receiverVideo = (page: Page) => page.locator('[data-testid="player"] video[data-testid="video"]')

test('tap plays here; long-press plays on another open browser, which this one then controls', async ({ browser }) => {
  // Two signed-in browsers, a real load on the receiver and three acknowledged commands: on a busy CI runner this
  // takes longer than the suite's 45 seconds even when every step works.
  test.setTimeout(90_000)
  const phone = await browser.newContext({ baseURL: ORIGIN, viewport: { width: 1280, height: 800 }, serviceWorkers: 'block' })
  const laptop = await browser.newContext({ baseURL: ORIGIN, viewport: { width: 1280, height: 800 }, serviceWorkers: 'block' })
  // What the receiver told the hub and heard back, printed with the test so a failure shows where a command stopped.
  const started = Date.now()
  const syncs: string[] = []
  try {
    await sampleMedia(phone)
    await sampleMedia(laptop)
    const sender = await phone.newPage()
    const receiver = await laptop.newPage()
    receiver.on('requestfinished', (request) => {
      if (!request.url().endsWith('/cast/receiver/sync')) return
      const sent = request.postDataJSON() as { ack?: number; playback?: { playing?: boolean } } | null
      void request.response().then((r) => r?.json()).then((answer: { session?: { last_ack?: number }; command?: { seq?: number; action?: string } | null } | undefined) => {
        syncs.push(`${Date.now() - started}ms (took ${Math.round(request.timing().responseEnd)}ms) sent ack=${sent?.ack ?? '-'} playing=${sent?.playback?.playing ?? '-'} -> last_ack=${answer?.session?.last_ack ?? '-'} command=${answer?.command ? `${answer.command.seq}:${answer.command.action}` : '-'}`)
      }).catch(() => syncs.push(`${Date.now() - started}ms answer unreadable`))
    })
    // And what the remote asked the hub, and when (or whether) it heard back.
    const remoteCall = (url: string) => url.includes('/cast/session') || url.endsWith('/cast/commands')
    sender.on('request', (request) => {
      if (remoteCall(request.url())) syncs.push(`${Date.now() - started}ms remote ${request.method()} ${new URL(request.url()).pathname.split('/cast/')[1]} sent`)
    })
    sender.on('requestfinished', (request) => {
      if (!remoteCall(request.url())) return
      void request.response().then((r) => r?.json()).then((answer: { seq?: number; session?: { last_ack?: number; playback?: { playing?: boolean } } | null } | undefined) => {
        syncs.push(`${Date.now() - started}ms remote ${request.method()} answered${answer?.seq !== undefined ? ` seq=${answer.seq}` : ''}${answer?.session ? ` last_ack=${answer.session.last_ack} playing=${answer.session.playback?.playing}` : ''}`)
      }).catch(() => syncs.push(`${Date.now() - started}ms remote answer unreadable`))
    })
    sender.on('requestfailed', (request) => {
      if (remoteCall(request.url())) syncs.push(`${Date.now() - started}ms remote ${request.method()} failed: ${request.failure()?.errorText ?? 'unknown'}`)
    })
    receiver.on('requestfailed', (request) => {
      if (request.url().endsWith('/cast/receiver/sync')) syncs.push(`${Date.now() - started}ms failed: ${request.failure()?.errorText ?? 'unknown'}`)
    })
    await signIn(receiver)
    await signIn(sender)

    // The receiver is renamed, and is listed by that name from then on.
    await receiver.goto('/settings')
    await expect(receiver.getByTestId('receive-settings')).toBeVisible()
    await receiver.getByLabel('Device name').fill('Living room laptop')
    await receiver.getByTestId('receive-name-save').click()

    // A plain press still plays on this device, exactly as before.
    await sender.goto(`/title/${encodeURIComponent(FILM)}`)
    await sender.getByTestId('title-play').click()
    await expect(sender).toHaveURL(/\/play\//)
    await expect(sender.getByTestId('player')).toBeVisible()
    await expect(sender.getByTestId('play-on-sheet')).toHaveCount(0)
    await sender.goBack()
    await expect(sender.getByTestId('title-play')).toBeVisible()

    // A long press (a held mouse button here) offers the account's other devices instead.
    const play = sender.getByTestId('title-play')
    const box = (await play.boundingBox())!
    await sender.mouse.move(box.x + box.width / 2, box.y + box.height / 2)
    await sender.mouse.down()
    await sender.waitForTimeout(700)
    await sender.mouse.up()
    const sheet = sender.getByTestId('play-on-sheet')
    await expect(sheet).toBeVisible()
    await expect(sender).not.toHaveURL(/\/play\//)
    await expect(sheet.getByTestId('play-on-here')).toContainText('This device')
    const target = sheet.getByTestId('play-on-target').filter({ hasText: 'Living room laptop' })
    await expect(target).toBeVisible({ timeout: 15_000 })
    await expect(target).toHaveAttribute('data-online', 'true')
    await expect(target).toHaveAttribute('data-kind', 'desktop')
    await sender.screenshot({ path: test.info().outputPath('play-on-sheet.png') })
    await target.click()

    // The other browser plays it in its own player; this one stays where it was and becomes the remote.
    await expect(receiver).toHaveURL(new RegExp(`/play/${encodeURIComponent(FILM)}`), { timeout: 15_000 })
    await expect.poll(() => receiverVideo(receiver).evaluate((v) => !(v as HTMLVideoElement).paused), { timeout: 20_000 }).toBe(true)
    // The stand-in clip lasts six seconds, less than the steps below on a busy runner: a film would not end
    // under them, so neither does the clip.
    await receiverVideo(receiver).evaluate((v) => { (v as HTMLVideoElement).loop = true })
    await expect(sender).toHaveURL(new RegExp(`/title/${encodeURIComponent(FILM)}`))
    const remote = sender.getByTestId('play-on-remote')
    await expect(remote).toBeVisible()
    await expect(remote).toContainText('Living room laptop')
    await expect(remote).toHaveAttribute('data-state', 'playing', { timeout: 15_000 })
    await sender.screenshot({ path: test.info().outputPath('play-on-remote.png') })

    await sender.getByTestId('play-on-remote-toggle').click()
    await expect.poll(() => receiverVideo(receiver).evaluate((v) => (v as HTMLVideoElement).paused), { timeout: 15_000 }).toBe(true)
    await expect(remote).toHaveAttribute('data-state', 'paused', { timeout: 15_000 })
    await sender.getByTestId('play-on-remote-toggle').click()
    await expect.poll(() => receiverVideo(receiver).evaluate((v) => !(v as HTMLVideoElement).paused), { timeout: 15_000 }).toBe(true)
    // The remote holds its buttons until the receiver acknowledges the play, which can come a poll after the video starts.
    await expect(sender.getByTestId('play-on-remote-stop')).toBeEnabled({ timeout: 15_000 })

    // Stop ends playback there; letting go removes the remote here.
    await sender.getByTestId('play-on-remote-stop').click()
    await expect(receiver).not.toHaveURL(/\/play\//, { timeout: 15_000 })
    await sender.getByTestId('play-on-remote-disconnect').click()
    await expect(remote).toHaveCount(0)

    // With the remote gone, a plain press plays here again.
    await sender.getByTestId('title-play').click()
    await expect(sender).toHaveURL(/\/play\//)
  } finally {
    console.log(`receiver syncs and remote calls, last 60:\n${syncs.slice(-60).join('\n')}`)
    await phone.close()
    await laptop.close()
  }
})
