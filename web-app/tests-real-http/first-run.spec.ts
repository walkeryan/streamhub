import { expect, test } from '@playwright/test'

// A server just installed (no ADMIN_PASSWORD): the first person at home names the owner and chooses
// the password in the wizard, then walks through a source, the internet address and the TV.
const FRESH = 'http://127.0.0.1:5188'
test.use({ baseURL: FRESH })

test('the first-run wizard makes the owner and walks through the rest', async ({ page, request }) => {
  expect(await (await request.get('/api/v1/setup')).json()).toEqual({ required: true, allowed_here: true })

  await page.goto('/')
  const wizard = page.getByTestId('setup-wizard')
  await expect(wizard).toHaveAttribute('data-step', 'admin')
  await page.getByLabel('Your name', { exact: true }).fill('Fixture Owner')
  await page.getByLabel('Password', { exact: true }).fill('short')
  await page.getByLabel('Password again', { exact: true }).fill('short')
  await page.getByTestId('setup-admin-save').click()
  await expect(page.getByTestId('setup-error')).toBeVisible()

  const password = 'fixture-only-owner-passphrase'
  await page.getByLabel('Password', { exact: true }).fill(password)
  await page.getByLabel('Password again', { exact: true }).fill(password)
  await page.getByTestId('setup-admin-save').click()

  // The legal notice comes first, as for anyone's first sign-in; it counts down before it can be accepted.
  await expect(page.getByTestId('disclaimer-gate')).toBeVisible()
  await expect(page.getByTestId('disclaimer-accept')).toBeEnabled({ timeout: 15_000 })
  await page.getByTestId('disclaimer-accept').click()

  // Setup closed the moment the owner was made: a second claim is refused.
  expect(await (await request.get('/api/v1/setup')).json()).toMatchObject({ required: false })
  expect((await request.post('/api/v1/setup/admin', { data: { name: 'Someone Else', password: 'another-fixture-passphrase' } })).status()).toBe(409)

  await expect(wizard).toHaveAttribute('data-step', 'sources')
  await expect(page.getByTestId('sources')).toBeVisible()
  await expect(page.getByTestId('setup-next')).toHaveText('Skip for now')
  await page.getByTestId('setup-next').click()

  await expect(wizard).toHaveAttribute('data-step', 'address')
  await expect(page.getByTestId('setup-address-seen')).toContainText('198.51.100.23')
  // A reload goes on from the same step.
  await page.reload()
  await expect(wizard).toHaveAttribute('data-step', 'address')
  await page.getByTestId('setup-next').click()

  await expect(wizard).toHaveAttribute('data-step', 'tv')
  await expect(page.getByTestId('setup-host')).toHaveText('127.0.0.1:5188')
  const tv = await (await request.post('/api/v1/auth/device')).json() as { user_code: string }
  await page.getByLabel('TV code', { exact: true }).fill(tv.user_code)
  await page.getByTestId('pair-review').click()
  await page.getByTestId('pair-approve').click()
  await expect(page.getByTestId('pair-done')).toBeVisible()
  await page.getByTestId('setup-next').click()

  await expect(wizard).toHaveAttribute('data-step', 'done')
  await expect(page.getByTestId('setup-done')).toContainText('Fixture Owner')
  await page.getByTestId('setup-finish').click()
  await expect(wizard).toHaveCount(0)
  await expect(page).toHaveURL(`${FRESH}/`)
  expect(await page.evaluate(() => sessionStorage.getItem('sh.setup.v1'))).toBeNull()

  // The owner signs in with the password chosen in the wizard.
  const owner = await page.evaluate(() => (JSON.parse(localStorage.getItem('sh.session.v1')!) as { profile: { id: string } }).profile.id)
  expect((await request.post('/api/v1/auth/login', { data: { profile_id: owner, password } })).status()).toBe(200)
})
