import { expect, test, type Page } from '@playwright/test'

// Live TV (IPTV) per person: a switch and a stream cap on the user's page, independent of their role,
// each saying whether it is the role default or the person's own and offering a reset to the role.
const owner = { id: 'p1', name: 'Ryan', avatar: null, is_admin: true, theme_id: 'midnight', languages: ['eng'], has_pin: false, kids: false, disclaimer_accepted_version: '1.0' }

async function enter(page: Page, path: string) {
  await page.addInitScript((session) => {
    sessionStorage.setItem('mock.accepted', JSON.stringify(Array.from({ length: 40 }, (_, i) => `p${i + 1}`)))
    if (sessionStorage.getItem('spec.tab')) return
    sessionStorage.setItem('spec.tab', '1')
    localStorage.setItem('sh.session.v1', JSON.stringify({ access: `mock-access-${session.id}`, refresh: `mock-refresh-${session.id}`, profile: session }))
  }, owner)
  await page.goto(path)
}
const asOwner = (page: Page, path: string) => page.evaluate(async (path) => {
  const response = await fetch(`/api/v1${path}`, { headers: { authorization: 'Bearer mock-access-p1' } })
  return response.json()
}, path)

test('the owner switches live TV off for one person and caps their IPTV streams', async ({ page }) => {
  await enter(page, '/users/u4')
  const section = page.getByTestId('user-iptv')
  await expect(section.getByRole('heading', { name: 'Live TV (IPTV)' })).toBeVisible()
  const allowance = section.getByTestId('iptv-allowance')
  const toggle = section.getByTestId('iptv-switch')
  await expect(toggle).toHaveAttribute('aria-pressed', 'true')
  await expect(toggle.getByTestId('toggle-note')).toHaveText('From role')
  await expect(section.getByTestId('iptv-cap-value')).toHaveText('—')
  await expect(section.getByTestId('iptv-cap-none')).toHaveAttribute('aria-pressed', 'true')
  await expect(section.getByTestId('iptv-cap-hint')).toContainText('Role default: on, no cap.')

  // A cap of their own: the stepper counts up from one, and the role default stays visible beside it.
  await section.getByTestId('iptv-cap-more').click()
  await expect(section.getByTestId('iptv-cap-value')).toHaveText('1')
  await section.getByTestId('iptv-cap-more').click()
  await expect(section.getByTestId('iptv-cap-value')).toHaveText('2')
  await expect(section.locator('[data-limit="max_iptv_streams"]')).toHaveAttribute('data-overridden', 'true')
  await expect(section.getByTestId('iptv-cap-hint')).toContainText('At most 2 of their streams can come from IPTV providers at once')
  await section.getByTestId('iptv-cap-less').click()
  await expect(section.getByTestId('iptv-cap-value')).toHaveText('1')
  await expect(section.getByTestId('iptv-cap-less')).toHaveAttribute('aria-disabled', 'true')

  // Live TV off: an override, saved at once.
  await toggle.click()
  await expect(toggle).toHaveAttribute('aria-pressed', 'false')
  await expect(toggle.getByTestId('toggle-note')).toHaveText('Overridden')
  await expect(allowance).toHaveAttribute('data-iptv', 'off')
  await expect.poll(async () => (await asOwner(page, '/users/u4')).limit_overrides).toEqual({ max_iptv_streams: 1, iptv: false })
  await section.screenshot({ path: test.info().outputPath('iptv-section.png') })

  // The resets put each back to the role.
  await section.getByTestId('iptv-reset-iptv').click()
  await expect(toggle).toHaveAttribute('aria-pressed', 'true')
  await section.getByTestId('iptv-reset-max_iptv_streams').click()
  await expect(section.getByTestId('iptv-cap-value')).toHaveText('—')
  await expect.poll(async () => (await asOwner(page, '/users/u4')).limit_overrides).toEqual({})
})

test('a role carries its own live TV default, shown in the roles list', async ({ page }) => {
  await enter(page, '/users?tab=roles')
  await page.getByTestId('role-new').click()
  const editor = page.getByTestId('role-editor')
  await editor.getByRole('textbox', { name: 'Role name' }).fill('No live TV')
  await editor.getByTestId('iptv-switch').click()
  await expect(editor.getByTestId('iptv-switch')).toHaveAttribute('aria-pressed', 'false')
  await editor.getByTestId('role-save').click()
  await expect(page.getByTestId('role-row').filter({ hasText: 'No live TV' })).toContainText('live TV off')
})
