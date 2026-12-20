import { test, expect } from '@playwright/test';
import {
  MONACO_LOADER_URL,
  createState,
  installCdnRoutes,
  installMonacoStub,
  mockApi,
  trackErrors,
  waitForApp,
} from './helpers.js';

const changedFiles = [
  {
    path: 'src/main/Foo.java',
    status: 'modified',
    existed: true,
    capturedAt: '2026-01-02T03:04:05.678Z',
  },
  {
    path: 'notes.md',
    status: 'added',
    existed: false,
    capturedAt: '2026-01-02T03:05:00.000Z',
  },
];

const diffs = {
  'src/main/Foo.java': {
    path: 'src/main/Foo.java',
    status: 'modified',
    original: 'class Foo { int a = 1; }',
    modified: 'class Foo { int a = 2; }',
    language: 'java',
  },
  'notes.md': {
    path: 'notes.md',
    status: 'added',
    original: '',
    modified: '# Notes\n',
    language: 'markdown',
  },
};

// Fresh copies per test: the mock removes accepted files and their diffs, and
// the fixtures above are shared between tests.
const withChanges = (overrides = {}) =>
  createState({
    changes: {
      files: changedFiles.map((f) => ({ ...f })),
      diffs: Object.fromEntries(
        Object.entries(diffs).map(([path, d]) => [path, { ...d }])),
    },
    ...overrides,
  });

test.beforeEach(async ({ page }) => {
  await installCdnRoutes(page);
  await installMonacoStub(page);
  // The token is required by the real server; the mock accepts any request.
  await page.addInitScript(() => localStorage.setItem('apiToken', 'test-token'));
});

test('the page asks the pinned CDN for the Monaco AMD loader', async ({ page }) => {
  const requested = [];
  page.on('request', (r) => {
    if (r.url().includes('monaco')) {
      requested.push(r.url());
    }
  });
  await mockApi(page, withChanges());

  await page.goto('/changes.html');
  await waitForApp(page);
  await page.waitForFunction(
    () => window.__monaco && window.__monaco.config.length > 0);

  expect(requested).toContain(MONACO_LOADER_URL);
  const calls = await page.evaluate(() => window.__monaco);
  expect(calls.config).toEqual([
    { paths: { vs: 'https://cdn.jsdelivr.net/npm/monaco-editor@0.52.2/min/vs' } },
  ]);
  expect(calls.require).toEqual([['vs/editor/editor.main']]);
});

test('the changed files are listed with their status and capture time', async ({ page }) => {
  const errors = trackErrors(page);
  await mockApi(page, withChanges());

  await page.goto('/changes.html');
  await waitForApp(page);

  await expect(page.getByText('src/main/Foo.java')).toBeVisible();
  await expect(page.getByText('modified · 2026-01-02 03:04:05')).toBeVisible();
  await expect(page.getByText('notes.md')).toBeVisible();
  await expect(page.getByText('added by the assistant · 2026-01-02 03:05:00')).toBeVisible();
  expect(errors).toEqual([]);
});

test('the token from localStorage is sent as a bearer header', async ({ page }) => {
  const state = withChanges();
  await mockApi(page, state);

  await page.goto('/changes.html');
  await waitForApp(page);

  const list = state.requests.find((r) => r.path === '/api/changes');
  expect(list.headers.authorization).toBe('Bearer test-token');
});

test('opening a file creates the diff editor after the container is visible', async ({ page }) => {
  const errors = trackErrors(page);
  const state = withChanges();
  await mockApi(page, state);

  await page.goto('/changes.html');
  await waitForApp(page);

  await page.getByText('src/main/Foo.java').click();

  await expect.poll(() => state.requests.some((r) => r.path === '/api/changes/diff'))
    .toBe(true);

  // open() is async: it fetches the diff, waits for #diff to be shown, then
  // creates the editor. Poll instead of reading the stub right after the click.
  await expect.poll(async () => (await page.evaluate(() => window.__monaco))
    .createDiffEditor.length).toBe(1);

  const calls = await page.evaluate(() => window.__monaco);
  expect(calls.createDiffEditor).toHaveLength(1);
  // The regression this guards: the editor was created while #diff was still
  // display:none, so Monaco measured a 0x0 container.
  expect(calls.createDiffEditor[0].visible).toBe(true);
  expect(calls.createDiffEditor[0].options).toMatchObject({
    readOnly: true,
    renderSideBySide: true,
    automaticLayout: true,
    originalEditable: false,
  });
  expect(calls.createModel).toEqual([
    { value: 'class Foo { int a = 1; }', language: 'java' },
    { value: 'class Foo { int a = 2; }', language: 'java' },
  ]);
  expect(calls.setModel).toEqual([
    { original: 'class Foo { int a = 1; }', modified: 'class Foo { int a = 2; }' },
  ]);
  expect(errors).toEqual([]);
});

test('the Monaco editor and models are kept out of Alpine reactive data', async ({ page }) => {
  await mockApi(page, withChanges());

  await page.goto('/changes.html');
  await waitForApp(page);
  await page.getByText('src/main/Foo.java').click();
  await expect(page.locator('h2', { hasText: 'src/main/Foo.java' })).toBeVisible();

  // Regression: assigning the editor or a model to a component property makes
  // Alpine wrap it in a Proxy, and Monaco's internal reads then go through
  // Alpine's get trap and hang setModel on a large file (README.md).
  const component = await page.evaluate(() => {
    const root = document.querySelector('[x-data]');
    const data = root._x_dataStack[0];
    return {
      hasEditor: 'editor' in data,
      hasOriginalModel: 'originalModel' in data,
      hasModifiedModel: 'modifiedModel' in data,
      // The stub's editor is a plain object; Alpine's proxy would expose
      // __v_raw and __v_isReactive on it.
      editorIsProxied: !!(data.editor && data.editor.__v_isReactive),
    };
  });
  expect(component).toEqual({
    hasEditor: false,
    hasOriginalModel: false,
    hasModifiedModel: false,
    editorIsProxied: false,
  });
});

test('the header shows the file, its status and the language', async ({ page }) => {
  await mockApi(page, withChanges());

  await page.goto('/changes.html');
  await waitForApp(page);
  await page.getByText('src/main/Foo.java').click();

  await expect(page.locator('h2', { hasText: 'src/main/Foo.java' })).toBeVisible();
  await expect(page.getByText('modified · java')).toBeVisible();
});

test('switching files reuses the editor and replaces both models', async ({ page }) => {
  await mockApi(page, withChanges());

  await page.goto('/changes.html');
  await waitForApp(page);

  await page.getByText('src/main/Foo.java').click();
  await page.getByText('notes.md').click();

  await expect.poll(async () => (await page.evaluate(() => window.__monaco))
    .setModel.length).toBe(2);

  const calls = await page.evaluate(() => window.__monaco);
  expect(calls.createDiffEditor).toHaveLength(1);
  expect(calls.createModel).toHaveLength(4);
  // The two models of the first file were disposed before the new ones were set.
  expect(calls.disposed.filter((d) => d === 'model')).toHaveLength(2);
  expect(calls.setModel).toHaveLength(2);
  expect(calls.setModel[1]).toEqual({ original: '', modified: '# Notes\n' });
  expect(calls.createModel[2].language).toBe('markdown');
});

test('the view toggle updates renderSideBySide on the existing editor', async ({ page }) => {
  await mockApi(page, withChanges());

  await page.goto('/changes.html');
  await waitForApp(page);
  await page.getByText('src/main/Foo.java').click();

  await page.getByRole('button', { name: 'Inline view' }).click();

  await expect.poll(async () => (await page.evaluate(() => window.__monaco))
    .updateOptions.length).toBe(1);

  const calls = await page.evaluate(() => window.__monaco);
  expect(calls.createDiffEditor).toHaveLength(1);
  expect(calls.updateOptions).toEqual([{ renderSideBySide: false }]);
  await expect(page.getByRole('button', { name: 'Side-by-side view' })).toBeVisible();
});

test('accepting a file posts to /api/changes/accept and clears the diff', async ({ page }) => {
  const state = withChanges();
  await mockApi(page, state);
  const posted = [];
  page.on('request', (r) => {
    if (r.method() === 'POST') {
      posted.push(r.url());
    }
  });

  await page.goto('/changes.html');
  await waitForApp(page);
  await page.getByText('src/main/Foo.java').click();
  await page.getByRole('button', { name: '✓ Accept' }).click();

  expect(posted).toHaveLength(1);
  expect(posted[0]).toContain('/api/changes/accept?path=src%2Fmain%2FFoo.java');

  await expect(page.getByText('src/main/Foo.java')).toHaveCount(0);
  await expect(page.getByText('notes.md')).toBeVisible();
  await expect(page.getByText('Pick a file on the left to see its diff.')).toBeVisible();
});

test('resetting a file posts to /api/changes/reset', async ({ page }) => {
  const state = withChanges();
  await mockApi(page, state);
  const posted = [];
  page.on('request', (r) => {
    if (r.method() === 'POST') {
      posted.push(r.url());
    }
  });

  await page.goto('/changes.html');
  await waitForApp(page);
  await page.getByText('notes.md').click();
  await page.getByRole('button', { name: '⟲ Reset' }).click();

  expect(posted).toHaveLength(1);
  expect(posted[0]).toContain('/api/changes/reset?path=notes.md');
  await expect(page.getByText('notes.md')).toHaveCount(0);
});

test('a failed accept shows the server error and keeps the file', async ({ page }) => {
  const state = withChanges();
  await mockApi(page, state);
  await page.route('**/api/changes/accept**', (route) =>
    route.fulfill({
      status: 404,
      contentType: 'application/json',
      body: JSON.stringify({ error: 'Not a tracked file: src/main/Foo.java' }),
    }));

  await page.goto('/changes.html');
  await waitForApp(page);
  await page.getByText('src/main/Foo.java').click();
  await page.getByRole('button', { name: '✓ Accept' }).click();

  await expect(page.getByText('Could not accept src/main/Foo.java: '
    + 'Not a tracked file: src/main/Foo.java')).toBeVisible();
  await expect(page.getByText('src/main/Foo.java').first()).toBeVisible();
});

test('a failed list request is reported', async ({ page }) => {
  await mockApi(page, withChanges());
  await page.route('**/api/changes', (route) =>
    route.fulfill({ status: 500, contentType: 'application/json', body: '{}' }));

  await page.goto('/changes.html');
  await waitForApp(page);

  await expect(page.getByText('Could not load the changes: HTTP 500')).toBeVisible();
});

test('a failed diff request is reported and leaves no editor behind', async ({ page }) => {
  await mockApi(page, withChanges());
  await page.route('**/api/changes/diff**', (route) =>
    route.fulfill({ status: 404, contentType: 'application/json', body: '{}' }));

  await page.goto('/changes.html');
  await waitForApp(page);
  await page.getByText('src/main/Foo.java').click();

  await expect(page.getByText('Could not load the diff: HTTP 404')).toBeVisible();
  const calls = await page.evaluate(() => window.__monaco);
  expect(calls.createDiffEditor).toEqual([]);
});

test('without the Monaco loader the page says so instead of showing a blank box', async ({ page }) => {
  // Drop the stub route: the loader request now fails, as it does offline.
  await page.unroute(MONACO_LOADER_URL);
  await page.route(MONACO_LOADER_URL, (route) => route.abort());
  await mockApi(page, withChanges());

  await page.goto('/changes.html');
  await waitForApp(page);

  await expect(page.getByText(/Could not load the Monaco editor/)).toBeVisible();
});

test('without an API token the page asks for one', async ({ page }) => {
  await page.addInitScript(() => localStorage.removeItem('apiToken'));
  await mockApi(page, withChanges());

  await page.goto('/changes.html');
  await waitForApp(page);

  // The section is shown whenever no token is stored (x-show="!apiToken").
  await expect(page.locator('section', { hasText: 'API token' })).toBeVisible();
});
