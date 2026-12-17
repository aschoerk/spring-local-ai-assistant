import { test, expect } from '@playwright/test';
import {
  createState,
  installCdnRoutes,
  mockApi,
  trackErrors,
  waitForApp,
} from './helpers.js';

test.beforeEach(async ({ page }) => {
  await installCdnRoutes(page);
});

test('the settings page loads the LLM and tool settings', async ({ page }) => {
  const errors = trackErrors(page);
  const state = createState();
  await mockApi(page, state);
  await page.goto('/settings.html');
  await waitForApp(page);

  await expect(page.getByRole('heading', { name: /Settings/ })).toBeVisible();
  await expect(page.locator('input[x-model="llmForm.baseUrl"]')).toHaveValue('http://mock/v1');
  await expect(page.locator('input[name="active-model"][value="mock-model"]')).toBeChecked();
  await expect(page.locator('input[x-model="toolsForm.allowedBasePath"]')).toHaveValue('/tmp/shared');
  await expect(page.locator('input[x-model="searchForm.searchBaseUrl"]')).toHaveValue('http://localhost:8888');
  expect(errors).toEqual([]);
});

test('the settings page shows the API token field and can reveal it', async ({ page }) => {
  const state = createState();
  await mockApi(page, state);
  await page.addInitScript(() => localStorage.setItem('apiToken', 'secret-token'));
  await page.goto('/settings.html');
  await waitForApp(page);

  const tokenInput = page.locator('input[x-model="apiToken"]');
  await expect(tokenInput).toHaveValue('secret-token');
  await expect(tokenInput).toHaveAttribute('type', 'password');
  await page.locator('button', { hasText: /^Show$/ }).click();
  await expect(tokenInput).toHaveAttribute('type', 'text');
});
