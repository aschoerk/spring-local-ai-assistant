// Tests for the Angular settings page (ui/), built into static/angular and served
// under /angular/ by static-server.mjs, the same path Spring Boot serves it on.
//
// The /api mock is the same one the Alpine specs use, so both UIs are checked
// against the same server responses.
import { test, expect } from '@playwright/test';
import { createState, mockApi, trackErrors } from './helpers.js';

const UI = '/angular/settings';

test('the Angular settings page loads the LLM and tool settings', async ({ page }) => {
  const errors = trackErrors(page);
  const state = createState();
  await mockApi(page, state);
  await page.goto(UI);

  await expect(page.getByRole('heading', { name: /Settings/ })).toBeVisible();
  await expect(page.locator('input[placeholder^="https://"]')).toHaveValue('http://mock/v1');
  await expect(page.locator('input[name="active-model"][value="mock-model"]')).toBeChecked();
  await expect(page.locator('input[placeholder="/home/llmuser/shared"]')).toHaveValue('/tmp/shared');
  await expect(page.locator('input[placeholder^="http://localhost:8888"]')).toHaveValue(
    'http://localhost:8888',
  );
  expect(errors).toEqual([]);
});

test('the token field is prefilled, masked, revealable and sent as a bearer header', async ({ page }) => {
  const errors = trackErrors(page);
  const state = createState();
  await mockApi(page, state);
  await page.addInitScript(() => localStorage.setItem('apiToken', 'secret-token'));
  await page.goto(UI);

  const tokenInput = page.locator('input[placeholder="token from the first browser"]');
  await expect(tokenInput).toHaveValue('secret-token');
  await expect(tokenInput).toHaveAttribute('type', 'password');
  // The button sits inside the label, so its accessible name includes the label text.
  await page.locator('button', { hasText: /^Show$/ }).click();
  await expect(tokenInput).toHaveAttribute('type', 'text');

  const settingsCall = state.requests.find((r) => r.path === '/api/settings');
  expect(settingsCall.headers['authorization']).toBe('Bearer secret-token');
  expect(errors).toEqual([]);
});

test('saving the LLM connection sends the form and keeps the key in the browser', async ({ page }) => {
  const errors = trackErrors(page);
  const state = createState();
  await mockApi(page, state);
  await page.goto(UI);

  const baseUrl = page.locator('input[placeholder^="https://"]');
  await expect(baseUrl).toHaveValue('http://mock/v1');
  await baseUrl.fill('http://other/v1');
  // The key field is the password input next to the API key label.
  await page.locator('label', { hasText: 'API key' }).locator('input[type="password"]').fill('sk-new');
  await page.getByRole('button', { name: 'Save connection' }).click();

  await expect(page.getByText(/Saved Custom \/ mock-model/)).toBeVisible();
  const put = state.requests.find(
    (r) => r.method === 'PUT' && r.path === '/api/settings/connections/default',
  );
  // The key goes along to validate the connection; the server stores none.
  expect(put.body).toMatchObject({
    provider: 'custom',
    baseUrl: 'http://other/v1',
    model: 'mock-model',
    apiKey: 'sk-new',
  });
  // ... and this browser keeps it under the connection id.
  const stored = await page.evaluate(() => localStorage.getItem('providerKeys'));
  expect(JSON.parse(stored)).toEqual({ default: 'sk-new' });
  expect(errors).toEqual([]);
});

test('the model picker filters, adds and removes models', async ({ page }) => {
  const errors = trackErrors(page);
  const state = createState();
  await mockApi(page, state);
  await page.goto(UI);

  await page.getByRole('button', { name: /Add a model/ }).click();
  const filter = page.locator('input[placeholder="Filter models…"]');
  await expect(filter).toBeVisible();
  await filter.fill('mini');
  await expect(page.getByRole('button', { name: /mock-model-mini/ })).toBeVisible();
  await expect(page.getByRole('button', { name: /^mock-model$/ })).toHaveCount(0);
  await filter.press('Enter');

  // Added to the selected list, and the picker closed again.
  await expect(page.locator('input[name="active-model"][value="mock-model-mini"]')).toBeVisible();
  await expect(filter).toHaveCount(0);

  await page.locator('li', { has: page.locator('input[value="mock-model-mini"]') })
    .getByTitle('Remove from the list').click();
  await expect(page.locator('input[name="active-model"][value="mock-model-mini"]')).toHaveCount(0);
  expect(errors).toEqual([]);
});

test('the shell allowlist can be added and removed', async ({ page }) => {
  const errors = trackErrors(page);
  const state = createState();
  await mockApi(page, state);
  await page.goto(UI);

  await page.locator('input[placeholder^="e.g. mvn test"]').fill('mvn test');
  await page.getByRole('button', { name: 'Allow forever' }).click();
  await expect(page.getByText("Allowed 'mvn test' forever")).toBeVisible();
  const post = state.requests.find((r) => r.method === 'POST' && r.path === '/api/shell/allowlist');
  expect(post.body).toEqual({ prefix: 'mvn test', scope: 'forever' });
  expect(errors).toEqual([]);
});

test('the shell tool checkbox reflects the server state', async ({ page }) => {
  const errors = trackErrors(page);
  const state = createState({ tools: { shellEnabled: true } });
  await mockApi(page, state);
  await page.goto(UI);

  await expect(page.getByText('shell enabled')).toBeVisible();
  const checkbox = page
    .locator('label', { hasText: 'Allow the shell tool' })
    .locator('input[type="checkbox"]');
  await expect(checkbox).toBeChecked();

  await checkbox.uncheck();
  await page.getByRole('button', { name: 'Save tool settings' }).click();
  await expect(page.getByText('Saved tool settings')).toBeVisible();
  const put = state.requests.find((r) => r.method === 'PUT' && r.path === '/api/settings/tools');
  expect(put.body).toMatchObject({ shellEnabled: false });
  expect(errors).toEqual([]);
});

test('a 401 is reported as an unauthorized status', async ({ page }) => {
  const state = createState({ unauthorized: true });
  await mockApi(page, state);
  await page.goto(UI);

  // The browser logs each rejected request as a console error; that is expected here.
  await expect(page.getByText(/Unauthorized \(401\)/)).toBeVisible();
});

test('a failed save shows the server error', async ({ page }) => {
  const state = createState();
  await mockApi(page, state);
  await page.goto(UI);

  await page.route('**/api/settings/connections/**', async (route) => {
    if (route.request().method() === 'PUT') {
      await route.fulfill({
        status: 400,
        contentType: 'application/json',
        body: JSON.stringify({ error: 'No model configured.' }),
      });
      return;
    }
    await route.fallback();
  });

  await page.getByRole('button', { name: 'Save connection' }).click();
  await expect(page.getByText('Save failed: HTTP 400: No model configured.')).toBeVisible();
});

test('a second connection can be added, activated and deleted', async ({ page }) => {
  const errors = trackErrors(page);
  const state = createState();
  await mockApi(page, state);
  await page.goto(UI);

  await page.getByRole('button', { name: '+ Add connection' }).click();
  await page.locator('input[placeholder="e.g. OpenRouter or Local Ollama"]').fill('Local Ollama');
  await page.locator('label', { hasText: 'Provider' }).locator('select').selectOption('custom');
  await page.locator('input[placeholder^="https://"]').fill('http://localhost:11434/v1');
  await page.locator('label', { hasText: 'API key' }).locator('input').fill('');
  await page.getByRole('button', { name: 'Add connection', exact: true }).click();

  await expect(page.getByText(/Saved Local Ollama/)).toBeVisible();
  const post = state.requests.find(
    (r) => r.method === 'POST' && r.path === '/api/settings/connections',
  );
  expect(post.body).toMatchObject({
    label: 'Local Ollama',
    baseUrl: 'http://localhost:11434/v1',
  });

  // The list now shows both connections, the new one is not active yet. (The first ul of
  // the section is the connection list; the second is the model list of the form.)
  const rows = page.locator('section').first().locator('ul').first().locator('li');
  await expect(rows).toHaveCount(2);
  await expect(rows.nth(1)).toContainText('Local Ollama');

  await rows.nth(1).getByRole('button', { name: 'Use' }).click();
  await expect(rows.nth(1)).toContainText('(active)');
  const activate = state.requests.find(
    (r) => r.method === 'PUT' && r.path === '/api/settings/connections/local-ollama/activate',
  );
  expect(activate).toBeTruthy();
  expect(state.settings.activeConnection).toBe('local-ollama');

  await rows.nth(0).getByRole('button', { name: 'Delete' }).click();
  await expect(rows).toHaveCount(1);
  expect(errors).toEqual([]);
});

test('the key of an old settings file is taken over into the browser once', async ({ page }) => {
  const errors = trackErrors(page);
  const state = createState({ legacyKey: 'sk-legacy' });
  await mockApi(page, state);
  await page.goto(UI);

  await expect(page.getByText(/moved into this browser/)).toBeVisible();
  const stored = await page.evaluate(() => localStorage.getItem('providerKeys'));
  expect(JSON.parse(stored)).toEqual({ default: 'sk-legacy' });
  // The server dropped it, so a second call hands nothing over.
  expect(state.legacyKey).toBe('');
  expect(errors).toEqual([]);
});

test('the test search shows the preview and its latency', async ({ page }) => {
  const state = createState();
  await mockApi(page, state);
  await page.goto(UI);

  await page.locator('input[placeholder^="Test query"]').fill('spring boot oshi');
  await page.getByRole('button', { name: 'Test search' }).click();
  await expect(page.locator('pre')).toContainText('ms');
});
