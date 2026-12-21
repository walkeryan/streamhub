import { expect, test, type Page } from '@playwright/test'

// Settings, Remote access: the public address, the check that runs through it, and the proxy snippets.
// The fake server answers the check as a proxy that passes everything but WebSocket upgrades.
const owner = { id: 'p1', name: 'Owner', avatar: null, is_admin: true, theme_id: 'midnight', languages: ['eng'], has_pin: false, kids: false, disclaimer_accepted_version: '1.0' }

async function enter(page: Page, path: string) {
  await page.addInitScript((profile) => {
    sessionStorage.setItem('mock.accepted', JSON.stringify(['p1', 'p2', 'p3']))
    if (!localStorage.getItem('sh.session.v1')) localStorage.setItem('sh.session.v1', JSON.stringify({ access: `mock-access-${profile.id}`, refresh: `mock-refresh-${profile.id}`, profile }))
  }, owner)
  await page.goto(path)
}

test('an administrator saves the public address and sees each check with its fix', async ({ page }) => {
  await enter(page, '/settings')
  const tab = page.getByTestId('tab-remote')
  await expect(tab).toHaveText('Remote access')
  await tab.click()
  await expect(page).toHaveURL(/tab=remote/)

  // Nothing set: the check says so and offers the address this browser is using.
  await page.getByTestId('remote-check').click()
  await expect(page.getByTestId('remote-public_url')).toHaveAttribute('data-status', 'problem')
  await expect(page.getByTestId('remote-reachable')).toHaveAttribute('data-status', 'skipped')
  await page.getByTestId('remote-use-detected').click()
  await expect(page.getByLabel('Public address')).toHaveValue('https://streamhub.example.com')

  await page.getByTestId('remote-check').click()
  await expect(page.getByTestId('remote-report')).toContainText('1 problem to fix.')
  await expect(page.getByTestId('remote-report')).toContainText('about 42.5 Mbps')
  await expect(page.getByTestId('remote-throughput')).toHaveAttribute('data-status', 'ok')
  await expect(page.getByTestId('remote-websocket')).toHaveAttribute('data-status', 'problem')
  await expect(page.getByTestId('remote-websocket')).toContainText('Fix: Pass WebSocket upgrades')
})

test('the snippets follow the address and the proxy chosen, by remote too', async ({ page }) => {
  await enter(page, '/settings?tab=remote')
  await page.getByLabel('Public address').fill('https://watch.example.org')
  await expect(page.getByTestId('remote-snippet')).toContainText('watch.example.org {')
  await page.getByTestId('remote-proxy-nginx').click()
  const snippet = page.getByTestId('remote-snippet')
  await expect(snippet).toContainText('server_name watch.example.org;')
  await expect(snippet).toContainText('proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;')
  await expect(snippet).toContainText('proxy_set_header Upgrade $http_upgrade;')
  await expect(page.getByTestId('remote-proxy-nginx')).toHaveAttribute('data-focused', 'true')
  await page.keyboard.press('ArrowRight')
  await expect(page.getByTestId('remote-proxy-traefik')).toHaveAttribute('data-focused', 'true')
  await page.keyboard.press('Enter')
  await expect(page.getByTestId('remote-proxy-traefik')).toHaveAttribute('aria-pressed', 'true')
  await expect(snippet).toContainText('Host(`watch.example.org`)')
})
