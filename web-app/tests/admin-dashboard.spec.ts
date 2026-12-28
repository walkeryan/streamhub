import { expect, test, type Page } from '@playwright/test'

// The administrator's dashboard: everyone and how each of their streams reaches them, how the sources are doing,
// and the hub's recent warnings and errors. The owner's actions on it are in owner-controls.spec.ts. Asked for again every few seconds while it is open.
const PROFILES = {
  guest: { id: 'p2', name: 'Guest', avatar: null, is_admin: false, theme_id: 'midnight', languages: ['eng', 'spa'], has_pin: false, kids: false, disclaimer_accepted_version: '1.0' },
  owner: { id: 'p1', name: 'Owner', avatar: null, is_admin: true, theme_id: 'midnight', languages: ['eng'], has_pin: false, kids: false, disclaimer_accepted_version: '1.0' },
}

/** Signed in, past the first-run notice, counting dashboard requests. */
async function enter(page: Page, path: string, who: keyof typeof PROFILES = 'owner', empty = false) {
  await page.addInitScript(([profile, empty]) => {
    sessionStorage.setItem('mock.accepted', JSON.stringify(['p1', 'p2', 'p3']))
    if (empty) sessionStorage.setItem('mock.dashboard', 'empty')
    if (!localStorage.getItem('sh.session.v1')) localStorage.setItem('sh.session.v1', JSON.stringify({ access: `mock-access-${profile.id}`, refresh: `mock-refresh-${profile.id}`, profile }))
    const seen = { gets: 0 }
    ;(window as unknown as { seen: typeof seen }).seen = seen
    const original = window.fetch.bind(window)
    window.fetch = async (input, init) => {
      const request = new Request(input, init)
      if (new URL(request.url).pathname === '/api/v1/system/dashboard') seen.gets++
      return original(request)
    }
  }, [PROFILES[who], empty] as const)
  await page.goto(path)
}
const gets = (page: Page) => page.evaluate(() => (window as unknown as { seen: { gets: number } }).seen.gets)

test('an administrator sees who is watching, how, the sources and recent problems', async ({ page }) => {
  await enter(page, '/dashboard')
  await expect(page.getByRole('heading', { name: 'Dashboard', level: 1 })).toBeVisible()
  const sessions = page.getByTestId('dash-people').getByTestId('dash-session')
  await expect(sessions).toHaveCount(3)
  const converted = sessions.filter({ hasText: 'The Long Field' })
  await expect(converted).toHaveAttribute('data-mode', 'hls')
  await expect(converted).toContainText('Converted')
  await expect(converted.getByTestId('dash-delivery')).toHaveText('Video encoded here to 1080p H.264, up to 8 Mbps, from 2160p')
  await expect(converted).toContainText('203.0.113.9 (away)')
  await expect(converted).toContainText('Living room TV')
  await expect(sessions.filter({ hasText: 'BBC One HD' })).toContainText('Direct')
  await expect(sessions.filter({ hasText: 'Harbor Lights' }).getByTestId('dash-delivery')).toContainText('Opened in Netflix')

  const sources = page.getByTestId('dash-source')
  await expect(sources).toHaveCount(3)
  await expect(sources.filter({ hasText: 'Panel' })).toContainText('Failed 3 times in a row')
  await expect(sources.filter({ hasText: 'Panel' })).toContainText('1 of 2 connections in use')
  await expect(sources.filter({ hasText: 'Free channels' })).toContainText('Off')
  await expect(page.getByTestId('dash-totals').locator('div').filter({ hasText: 'Sources with problems' }).locator('dd')).toHaveText('1')

  const problems = page.getByTestId('dash-error')
  await expect(problems).toHaveCount(3)
  await expect(problems.first()).toContainText('3 times in a row')
  await problems.first().click()
  await expect(problems.first()).toHaveAttribute('aria-expanded', 'true')
  await expect(problems.first()).toContainText('SourceAuthError')
})

test('it asks again while open, and is reached by keyboard', async ({ page }) => {
  await enter(page, '/dashboard')
  await expect(page.getByTestId('dash-refresh')).toHaveAttribute('data-focused', 'true')
  await expect.poll(() => gets(page), { timeout: 15_000 }).toBeGreaterThanOrEqual(2)
  await page.keyboard.press('ArrowDown')
  await expect(page.getByTestId('dash-people').locator('.fx[data-focused="true"]')).toHaveCount(1)
})

test('a quiet hub says so in each section', async ({ page }) => {
  await enter(page, '/dashboard', 'owner', true)
  await expect(page.getByTestId('dash-person')).toHaveCount(1)
  await expect(page.getByTestId('dash-person')).toContainText('Not streaming')
  await expect(page.getByTestId('dash-session')).toHaveCount(0)
  await expect(page.getByText('No sources connected')).toBeVisible()
  await expect(page.getByText('No warnings or errors')).toBeVisible()
})

test('someone without system.manage is sent home and is not offered the page', async ({ page }) => {
  await enter(page, '/dashboard', 'guest')
  await expect(page).toHaveURL(/\/$/)
  await expect(page.getByTestId('dashboard')).toHaveCount(0)
  expect(await gets(page)).toBe(0)
})
