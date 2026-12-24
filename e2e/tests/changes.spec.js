// Tests for the Angular changes page (ui/src/app/changes), served under /angular/
// by static-server.mjs, the same path Spring Boot serves it on.
//
// The Monaco AMD loader is replaced by a recording stub (helpers.js), so the page's
// own logic is tested without shipping the 10 MB bundle in node_modules.
import { test, expect } from '@playwright/test';
import {
  MONACO_LOADER_URL,
  createState,
  installCdnRoutes,
  installMonacoStub,
  mockApi,
  trackErrors,
} from './helpers.js';

const UI = '/angular/changes';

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

  await page.goto(UI);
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

  await page.goto(UI);

  await expect(page.getByText('src/main/Foo.java')).toBeVisible();
  await expect(page.getByText('modified · 2026-01-02 03:04:05')).toBeVisible();
  await expect(page.getByText('notes.md')).toBeVisible();
  await expect(page.getByText('added by the assistant · 2026-01-02 03:05:00')).toBeVisible();
  expect(errors).toEqual([]);
});

test('the token from localStorage is sent as a bearer header', async ({ page }) => {
  const state = withChanges();
  await mockApi(page, state);

  await page.goto(UI);
  await expect(page.getByText('src/main/Foo.java')).toBeVisible();

  const list = state.requests.find((r) => r.path === '/api/changes');
  expect(list.headers.authorization).toBe('Bearer test-token');
});

test('opening a file creates the diff editor after the container is visible', async ({ page }) => {
  const errors = trackErrors(page);
  const state = withChanges();
  await mockApi(page, state);

  await page.goto(UI);
  await expect(page.getByText('src/main/Foo.java')).toBeVisible();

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
    // The overview ruler marks the changes in the bar beside the scrollbar.
    renderOverviewRuler: true,
  });
  expect(calls.createModel).toEqual([
    { value: 'class Foo { int a = 1; }', language: 'java' },
    { value: 'class Foo { int a = 2; }', language: 'java' },
  ]);
  expect(calls.setModel).toEqual([
    { original: 'class Foo { int a = 1; }', modified: 'class Foo { int a = 2; }' },
  ]);
  // The scroll to the first change happens once the diff of the set models is there.
  expect(calls.revealFirstDiff).toEqual([1]);
  expect(errors).toEqual([]);
});

test('the header shows the file, its status and the language', async ({ page }) => {
  await mockApi(page, withChanges());

  await page.goto(UI);
  await page.getByText('src/main/Foo.java').click();

  await expect(page.locator('h2', { hasText: 'src/main/Foo.java' })).toBeVisible();
  await expect(page.getByText('modified · java')).toBeVisible();
});

test('the editor fills the height the page leaves, at any window size', async ({ page }) => {
  await mockApi(page, withChanges());
  await page.setViewportSize({ width: 1280, height: 900 });
  await page.goto(UI);
  await expect(page.getByText('src/main/Foo.java')).toBeVisible();
  await page.getByText('src/main/Foo.java').click();
  await expect(page.locator('#diff')).toBeVisible();

  // p-4 on the page and p-4 on the diff card: 16px each.
  const boxOf = async (selector) => {
    const b = await page.locator(selector).boundingBox();
    return { bottom: Math.round(b.y + b.height), height: Math.round(b.height) };
  };

  const at900 = await boxOf('#diff');
  expect(at900.bottom).toBe(900 - 32);

  // A taller window gives the editor exactly the extra room.
  await page.setViewportSize({ width: 1280, height: 1200 });
  await expect.poll(async () => (await boxOf('#diff')).height).toBe(at900.height + 300);
  expect((await boxOf('#diff')).bottom).toBe(1200 - 32);

  // Below lg the file list sits above the diff; the editor still reaches the bottom.
  await page.setViewportSize({ width: 800, height: 900 });
  await expect.poll(async () => (await boxOf('#diff')).bottom).toBe(900 - 32);
  const aside = await page.locator('aside').boundingBox();
  expect(Math.round(aside.height)).toBeLessThanOrEqual(Math.round(900 * 0.4));
});

test('switching files reuses the editor and replaces both models', async ({ page }) => {
  await mockApi(page, withChanges());

  await page.goto(UI);
  await expect(page.getByText('notes.md')).toBeVisible();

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
  // Each file scrolls to its own first change.
  expect(calls.revealFirstDiff).toEqual([1, 2]);
});

test('the view toggle updates renderSideBySide on the existing editor', async ({ page }) => {
  await mockApi(page, withChanges());

  await page.goto(UI);
  await expect(page.getByText('src/main/Foo.java')).toBeVisible();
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

  await page.goto(UI);
  await expect(page.getByText('src/main/Foo.java')).toBeVisible();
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

  await page.goto(UI);
  await expect(page.getByText('notes.md')).toBeVisible();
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

  await page.goto(UI);
  await expect(page.getByText('src/main/Foo.java')).toBeVisible();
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

  await page.goto(UI);

  await expect(page.getByText('Could not load the changes: HTTP 500')).toBeVisible();
});

test('a failed diff request is reported and leaves no editor behind', async ({ page }) => {
  await mockApi(page, withChanges());
  await page.route('**/api/changes/diff**', (route) =>
    route.fulfill({ status: 404, contentType: 'application/json', body: '{}' }));

  await page.goto(UI);
  await expect(page.getByText('src/main/Foo.java')).toBeVisible();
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

  await page.goto(UI);

  await expect(page.getByText(/Could not load the Monaco editor/)).toBeVisible();
});

test('the file list width is dragged by its handlebar, clamped and remembered', async ({ page }) => {
  await mockApi(page, withChanges());
  await page.goto(UI);
  await expect(page.getByText('src/main/Foo.java')).toBeVisible();

  const widthOf = (selector) =>
    page.evaluate((s) => Math.round(document.querySelector(s).getBoundingClientRect().width), selector);
  const stored = () => page.evaluate(() => JSON.parse(localStorage.getItem('chatPanelSizes') || '{}'));
  const dragHandle = async (dx) => {
    const hb = await page.locator('.sidebar-handle').boundingBox();
    const x = hb.x + hb.width / 2;
    const y = hb.y + 40;
    await page.mouse.move(x, y);
    await page.mouse.down();
    await page.mouse.move(x + dx, y, { steps: 10 });
    await page.mouse.up();
  };

  // 18rem until the handle is dragged.
  expect(await widthOf('aside')).toBe(288);

  await dragHandle(120);
  await expect.poll(() => widthOf('aside')).toBe(408);
  expect(await stored()).toEqual({ sidebar: { w: 408 } });

  await dragHandle(-1000);
  await expect.poll(() => widthOf('aside')).toBe(160);
  await dragHandle(2000);
  await expect.poll(() => widthOf('aside')).toBe(640);

  // The dragged width comes back after a reload.
  await dragHandle(-440);
  await expect.poll(() => widthOf('aside')).toBe(200);
  await page.reload();
  await expect(page.getByText('src/main/Foo.java')).toBeVisible();
  await expect.poll(() => widthOf('aside')).toBe(200);

  // Below lg the page is a column: the list is full width and the handle is gone.
  await page.setViewportSize({ width: 800, height: 900 });
  await expect(page.locator('.sidebar-handle')).toBeHidden();
  expect(await widthOf('aside')).toBeGreaterThan(700);
});

test('without an API token the page asks for one', async ({ page }) => {
  await page.addInitScript(() => localStorage.removeItem('apiToken'));
  await mockApi(page, withChanges());

  await page.goto(UI);

  // The section is shown whenever no token is stored.
  await expect(page.locator('section', { hasText: 'API token' })).toBeVisible();
});
