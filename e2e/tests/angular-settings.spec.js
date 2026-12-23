// Tests for the Angular settings page (ui/), built into static/angular and served
// under /angular/ by static-server.mjs, the same path Spring Boot serves it on.
//
// The /api mock is the same one the Alpine specs use, so both UIs are checked
// against the same server responses.
import { test, expect } from '@playwright/test';
import { createState, mockApi, trackErrors } from './helpers.js';

const UI = '/angular/settings';

/**
 * The settings page shows one area at a time; the sidebar switches it. The sidebar
 * button carries the label plus a hint, so the name is matched by its start.
 */
async function openSection(page, label) {
  await page.getByRole('button', { name: new RegExp('^' + label) }).click();
}

test('the sidebar switches between the settings areas', async ({ page }) => {
  const errors = trackErrors(page);
  const state = createState();
  await mockApi(page, state);
  await page.goto(UI);

  // LLM connections is the area the page opens with; the others are not rendered.
  await expect(page.getByRole('heading', { name: 'LLM connections' })).toBeVisible();
  await expect(page.getByRole('heading', { name: 'Web search (SearXNG)' })).toHaveCount(0);

  await openSection(page, 'API token');
  await expect(page.getByRole('heading', { name: 'API token' })).toBeVisible();
  await expect(page.getByRole('heading', { name: 'LLM connections' })).toHaveCount(0);

  await openSection(page, 'Web search');
  await expect(page.getByRole('heading', { name: 'Web search (SearXNG)' })).toBeVisible();

  await openSection(page, 'Fetch tool');
  await expect(page.getByRole('heading', { name: 'Fetch tool (read a web page)' })).toBeVisible();

  await openSection(page, 'Shell and files');
  await expect(page.getByRole('heading', { name: 'Shell and file tools' })).toBeVisible();

  await openSection(page, 'LLM connections');
  await expect(page.getByRole('heading', { name: 'LLM connections' })).toBeVisible();
  expect(errors).toEqual([]);
});

test('the Angular settings page loads the LLM and tool settings', async ({ page }) => {
  const errors = trackErrors(page);
  const state = createState();
  await mockApi(page, state);
  await page.goto(UI);

  await expect(page.getByRole('heading', { name: /Settings/ })).toBeVisible();
  await expect(page.locator('input[placeholder^="https://"]')).toHaveValue('http://mock/v1');
  await expect(page.locator('input[name="active-model"][value="mock-model"]')).toBeChecked();
  await openSection(page, 'Shell and files');
  await expect(page.locator('input[placeholder="/home/llmuser/shared"]')).toHaveValue('/tmp/shared');
  await openSection(page, 'Web search');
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
  await openSection(page, 'API token');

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
  // The picker is the scrolling list under the filter field; the per-model list of the
  // form carries the same model names, so the locator is scoped to the picker.
  const picker = page.locator('div.max-h-64');
  await expect(picker.getByRole('button', { name: /mock-model-mini/ })).toBeVisible();
  await expect(picker.getByRole('button', { name: /^mock-model$/ })).toHaveCount(0);
  await filter.press('Enter');

  // Added to the selected list, and the picker closed again.
  await expect(page.locator('input[name="active-model"][value="mock-model-mini"]')).toBeVisible();
  await expect(filter).toHaveCount(0);

  await page.locator('li', { has: page.locator('input[value="mock-model-mini"]') })
    .getByTitle('Remove from the list').click();
  await expect(page.locator('input[name="active-model"][value="mock-model-mini"]')).toHaveCount(0);
  expect(errors).toEqual([]);
});

test('the model picker shows modalities and price and marks an image model as such', async ({ page }) => {
  const errors = trackErrors(page);
  const state = createState({
    settings: { models: ['mock-model', 'mock-model-mini', 'meta/muse-image-2'] },
    modelDetails: {
      'mock-model': {
        input: ['text', 'image'],
        output: ['text'],
        imageInput: true,
        imageOutput: false,
        price: '$3/M in, $15/M out',
      },
      'mock-model-mini': {
        input: ['text'],
        output: ['text'],
        imageInput: false,
        imageOutput: false,
        price: '$0.1/M in, $0.4/M out',
      },
      'meta/muse-image-2': {
        input: ['text', 'image'],
        output: ['image'],
        imageInput: true,
        imageOutput: true,
        price: '$0.04 / image',
      },
    },
  });
  await mockApi(page, state);
  await page.goto(UI);

  await page.getByRole('button', { name: /Add a model/ }).click();
  const filter = page.locator('input[placeholder="Filter models…"]');
  const picker = page.locator('div.max-h-64');
  // Modalities and price are shown under the model id.
  await expect(picker.getByRole('button', { name: /meta\/muse-image-2/ }))
    .toContainText('text+image → image · $0.04 / image');
  await expect(picker.getByRole('button', { name: /^mock-model text/ }))
    .toContainText('text+image → text · $3/M in, $15/M out');

  // The filter also matches the modalities, so "image" narrows the list to image models.
  await filter.fill('image');
  await expect(picker.getByRole('button', { name: /meta\/muse-image-2/ })).toBeVisible();
  await expect(picker.getByRole('button', { name: /mock-model-mini/ })).toHaveCount(0);
  await filter.fill('muse');
  await filter.press('Enter');

  // Adding the image model marks it as an image generator in its per-model layer, so the
  // chat page sends to the image endpoint instead of the text one.
  await page.getByRole('button', { name: 'Save connection' }).click();
  await expect(page.getByText(/Saved Custom \/ mock-model/)).toBeVisible();
  const put = state.requests.find(
    (r) => r.method === 'PUT' && r.path === '/api/settings/connections/default',
  );
  expect(put.body.modelSettings['meta/muse-image-2'].imageOutput).toBe('yes');
  expect(put.body.modelSettings['meta/muse-image-2'].imageInput).toBe('yes');
  expect(errors).toEqual([]);
});

test('the shell allowlist can be added and removed', async ({ page }) => {
  const errors = trackErrors(page);
  const state = createState();
  await mockApi(page, state);
  await page.goto(UI);
  await openSection(page, 'Shell and files');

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
  await openSection(page, 'Shell and files');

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
  await openSection(page, 'Web search');

  await page.locator('input[placeholder^="Test query"]').fill('spring boot oshi');
  await page.getByRole('button', { name: 'Test search' }).click();
  await expect(page.locator('pre')).toContainText('ms');
});

test('a temperature set for one model survives a reload and leaves the other model alone', async ({ page }) => {
  const errors = trackErrors(page);
  const state = createState();
  await mockApi(page, state);
  await page.goto(UI);

  // The per-model list is the last list of the LLM connections section (the two before
  // it are the connection list and the selected-models list of the form).
  const perModel = page.locator('section').first().locator('ul').last();
  const miniRow = perModel.locator('li', { hasText: 'mock-model-mini' });
  await miniRow.getByRole('button').first().click();
  await miniRow.getByRole('spinbutton', { name: /^Temperature/ }).fill('0.2');

  await page.getByRole('button', { name: 'Save connection' }).click();
  await expect(page.getByText(/Saved Custom \/ mock-model/)).toBeVisible();

  const put = state.requests.find(
    (r) => r.method === 'PUT' && r.path === '/api/settings/connections/default',
  );
  expect(put.body.modelSettings['mock-model-mini'].temperature).toBe(0.2);
  // Only the model that was edited carries a layer.
  expect(put.body.modelSettings['mock-model']).toBeUndefined();

  // A reload reads the layer back; the other model's temperature is still empty.
  await page.reload();
  const perModelAfter = page.locator('section').first().locator('ul').last();
  const miniAfter = perModelAfter.locator('li', { hasText: 'mock-model-mini' });
  await miniAfter.getByRole('button').first().click();
  await expect(miniAfter.getByRole('spinbutton', { name: /^Temperature/ })).toHaveValue('0.2');

  const other = perModelAfter.locator('li').first();
  await other.getByRole('button').first().click();
  await expect(other.getByRole('spinbutton', { name: /^Temperature/ })).toHaveValue('');
  expect(errors).toEqual([]);
});

test('a max context window set for one model is sent and read back', async ({ page }) => {
  const errors = trackErrors(page);
  const state = createState();
  await mockApi(page, state);
  await page.goto(UI);

  const perModel = page.locator('section').first().locator('ul').last();
  const miniRow = perModel.locator('li', { hasText: 'mock-model-mini' });
  await miniRow.getByRole('button').first().click();
  await miniRow.getByRole('spinbutton', { name: /^Max context window/ }).fill('128000');

  await page.getByRole('button', { name: 'Save connection' }).click();
  await expect(page.getByText(/Saved Custom \/ mock-model/)).toBeVisible();

  const put = state.requests.find(
    (r) => r.method === 'PUT' && r.path === '/api/settings/connections/default',
  );
  expect(put.body.modelSettings['mock-model-mini'].maxContextWindow).toBe(128000);
  // The model that was not edited carries no layer, so it gets no context window either.
  expect(put.body.modelSettings['mock-model']).toBeUndefined();

  await page.reload();
  const perModelAfter = page.locator('section').first().locator('ul').last();
  const miniAfter = perModelAfter.locator('li', { hasText: 'mock-model-mini' });
  await miniAfter.getByRole('button').first().click();
  await expect(miniAfter.getByRole('spinbutton', { name: /^Max context window/ })).toHaveValue(
    '128000',
  );
  expect(errors).toEqual([]);
});

test('a tool switch for one model is sent with the connection', async ({ page }) => {
  const errors = trackErrors(page);
  const state = createState();
  await mockApi(page, state);
  await page.goto(UI);

  const perModel = page.locator('section').first().locator('ul').last();
  const row = perModel.locator('li').first();
  await row.getByRole('button').first().click();
  await row.locator('label', { hasText: 'runShellCommand' }).locator('input').uncheck();

  await page.getByRole('button', { name: 'Save connection' }).click();
  await expect(page.getByText(/Saved Custom \/ mock-model/)).toBeVisible();

  const put = state.requests.find(
    (r) => r.method === 'PUT' && r.path === '/api/settings/connections/default',
  );
  expect(put.body.modelSettings['mock-model'].tools).toEqual({ runShellCommand: false });
  expect(errors).toEqual([]);
});

test('the machine settings file is named with the host id and can be reset', async ({ page }) => {
  const errors = trackErrors(page);
  const state = createState({
    tools: {
      host: {
        id: 'laptop',
        file: '/tmp/host-settings.laptop.json',
        available: true,
        exists: true,
        overriddenKeys: ['allowedBasePath'],
      },
    },
  });
  await mockApi(page, state);
  await page.goto(UI);
  await openSection(page, 'Shell and files');

  await expect(page.getByText('/tmp/host-settings.laptop.json')).toBeVisible();
  await expect(page.getByText('laptop', { exact: true })).toBeVisible();
  await expect(page.getByText('this machine only').first()).toBeVisible();

  await page.getByRole('button', { name: 'Reset machine settings' }).click();
  await expect(page.getByText(/shared values apply again/)).toBeVisible();
  const del = state.requests.find(
    (r) => r.method === 'DELETE' && r.path === '/api/settings/host',
  );
  expect(del).toBeTruthy();
  await expect(page.getByRole('button', { name: 'Reset machine settings' })).toHaveCount(0);
  expect(errors).toEqual([]);
});
