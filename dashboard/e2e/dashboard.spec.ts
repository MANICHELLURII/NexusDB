import { expect, test } from '@playwright/test';
import { readFile } from 'node:fs/promises';

test('an owner can search, version, compare, download and roll back a real object', async ({ page, request }) => {
  const username = 'dash-' + Date.now().toString(36);
  const password = 'nexus-smoke-' + crypto.randomUUID();
  await page.goto('/');
  await page.getByRole('button', { name: 'Create an account' }).click();
  await page.getByLabel('Username').fill(username);
  await page.getByLabel('Password').fill(password);
  await page.getByRole('button', { name: 'Create account', exact: true }).click();
  await expect(page.getByText('Account created.', { exact: false })).toBeVisible();
  await page.getByLabel('Username').fill(username);
  await page.getByLabel('Password').fill(password);
  await page.getByRole('button', { name: 'Sign in', exact: true }).click();
  await expect(page.getByRole('heading', { name: 'Objects', exact: true })).toBeVisible();
  await expect(page.getByRole('button', { name: 'Operations' })).toHaveCount(0);

  const login = await request.post('/api/v1/auth/login', { data: { username, password } });
  expect(login.ok()).toBeTruthy();
  const bearer = { Authorization: 'Bearer ' + (await login.json()).accessToken };
  expect((await request.get('/actuator/metrics', { headers: bearer })).status()).toBe(403);
  for (let index = 0; index < 10; index++) {
    const response = await request.post('/api/v1/objects', { headers: bearer, data: { name: `fixture-${index}` } });
    expect(response.status()).toBe(201);
  }
  await page.getByRole('button', { name: 'New object' }).click();
  await page.getByLabel('Object name').fill('report');
  await page.getByRole('button', { name: 'Create object', exact: true }).click();
  await expect(page.getByRole('heading', { name: 'report', exact: true })).toBeVisible();
  const browser = page.getByRole('region', { name: 'Object list' });
  await browser.getByRole('button', { name: 'Next page', exact: true }).click();
  await expect(browser.getByText('Page 2')).toBeVisible();
  await page.getByRole('textbox', { name: 'Search by name' }).fill('report');
  await page.getByRole('button', { name: 'Search', exact: true }).click();
  await expect(page.getByRole('button', { name: /^report/ })).toBeVisible();
  await expect(page.getByRole('button', { name: /^fixture-/ })).toHaveCount(0);

  async function upload(content: string) {
    await page.getByRole('button', { name: 'Upload', exact: true }).click();
    await page.getByLabel('File', { exact: true }).setInputFiles({
      name: 'release.txt', mimeType: 'text/plain', buffer: Buffer.from(content),
    });
    await page.getByRole('button', { name: 'Upload version' }).click();
    await expect(page.getByRole('status').filter({ hasText: 'Version uploaded.' })).toBeVisible();
  }

  await upload('NexusDB first version');
  await expect(page.getByText('Revision 1', { exact: true })).toBeVisible();
  await upload('NexusDB second version');
  await expect(page.getByText('Revision 2', { exact: true })).toBeVisible();
  await page.getByRole('button', { name: 'Compare', exact: true }).click();
  await page.getByRole('button', { name: 'Compare versions' }).click();
  await expect(page.getByLabel('Comparison result')).toContainText('changed');
  await page.getByRole('button', { name: 'History', exact: true }).click();
  const [download] = await Promise.all([page.waitForEvent('download'), page.getByRole('button', { name: 'Download revision 1' }).click()]);
  expect((await readFile((await download.path())!)).toString()).toBe('NexusDB first version');
  await page.getByRole('button', { name: 'Rollback', exact: true }).click();
  await page.getByRole('button', { name: 'Confirm rollback' }).click();
  await expect(page.getByText('Revision 3', { exact: true })).toBeVisible();
  await page.getByRole('button', { name: 'Light theme' }).click();
  await expect(page.locator('html')).toHaveAttribute('data-theme', 'light');
  await page.getByRole('button', { name: 'Sign out' }).click();
  await expect(page.getByRole('heading', { name: 'Sign in' })).toBeVisible();
});

test('an operator sees live topology, accounting and health on mobile', async ({ page }) => {
  const { NEXUS_SMOKE_ADMIN, NEXUS_SMOKE_PASSWORD } = process.env;
  if (!NEXUS_SMOKE_ADMIN || !NEXUS_SMOKE_PASSWORD) throw new Error('Set the isolated smoke operator credentials');
  await page.setViewportSize({ width: 390, height: 844 });
  await page.goto('/');
  await page.getByLabel('Username').fill(NEXUS_SMOKE_ADMIN);
  await page.getByLabel('Password').fill(NEXUS_SMOKE_PASSWORD);
  await page.getByRole('button', { name: 'Sign in', exact: true }).click();
  await page.getByRole('button', { name: 'Operations' }).click();
  await expect(page.getByRole('heading', { name: 'Cluster topology' })).toBeVisible();
  for (const node of ['alpha', 'beta', 'gamma']) await expect(page.getByText(node, { exact: true }).first()).toBeVisible();
  await expect(page.getByText('Logical storage', { exact: true }).locator('..').locator('strong')).toHaveText(/\d/);
  await expect(page.getByRole('heading', { name: 'Replica health & repair' })).toBeVisible();
  expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(390);
});
