// Tests for the Angular shell test page (ui/src/app/shell-test), served under
// /angular/ by static-server.mjs, the same path Spring Boot serves it on.
//
// The page is the port of the Alpine shell-test.html. It reads
// /api/shell-test/info, runs commands through the SSE stream of
// /api/shell-test/run and answers approval questions through
// /api/shell/approvals/{id}, the endpoint the chat UI also uses.
import { test, expect } from '@playwright/test';
import {
  createState,
  installCdnRoutes,
  mockApi,
  trackErrors,
} from './helpers.js';

const UI = '/angular/shell-test';

test.beforeEach(async ({ page }) => {
  await installCdnRoutes(page);
});

test('the page shows the effective configuration', async ({ page }) => {
  const errors = trackErrors(page);
  const state = createState({
    shellTestInfo: {
      shellTimeoutSeconds: 90,
      approvalTimeoutSeconds: 45,
      shellMaxOutputChars: 12345,
      shellSandbox: false,
      persistentAllowlist: ['mvn test'],
      sessionAllowlist: ['ls'],
      alwaysAsk: ['rm'],
      protectedFiles: ['/tmp/shared/ai-settings.json'],
      configDir: '/tmp/cfg',
    },
  });
  await mockApi(page, state);
  await page.goto(UI);

  await expect(page.getByRole('heading', { name: 'Shell tool test' })).toBeVisible();
  await expect(page.getByText('90 s')).toBeVisible();
  await expect(page.getByText('45 s')).toBeVisible();
  await expect(page.getByText('12345 chars')).toBeVisible();
  await expect(page.getByText('disabled (SHELL_SANDBOX=false)')).toBeVisible();
  await expect(page.getByText('mvn test')).toBeVisible();
  await expect(page.getByText('/tmp/cfg')).toBeVisible();
  expect(errors).toEqual([]);
});

test('the requests carry the bearer token from localStorage', async ({ page }) => {
  const state = createState();
  await mockApi(page, state);
  await page.goto(UI);
  await page.evaluate(() => localStorage.setItem('apiToken', 'secret-token'));
  await page.getByRole('button', { name: '↻ Reload' }).click();

  await expect(page.getByText('60 s')).toBeVisible();
  const info = state.requests.filter((r) => r.path === '/api/shell-test/info').pop();
  expect(info.headers['authorization']).toBe('Bearer secret-token');
});

test('running a command shows the plan and the result', async ({ page }) => {
  const errors = trackErrors(page);
  const state = createState();
  await mockApi(page, state);
  await page.goto(UI);

  await page.locator('textarea').fill('mvn -o test');
  await page.getByRole('button', { name: 'Run', exact: true }).click();

  await expect(page.getByText('mock output')).toBeVisible();
  await expect(page.getByText('42 ms')).toBeVisible();
  await expect(page.getByText('Single command:')).toBeVisible();
  await expect(page.getByText('yes', { exact: true })).toBeVisible();
  await expect(page.getByText(/no — the approval dialog will appear/)).toBeVisible();

  const run = state.requests.find((r) => r.path === '/api/shell-test/run');
  expect(run.body).toEqual({ command: 'mvn -o test', workingDirectory: '' });
  expect(errors).toEqual([]);
});

test('a shell-approval event opens the dialog and Allow once answers it', async ({ page }) => {
  const state = createState({
    shellTestFrames: () => [
      {
        event: 'plan',
        data: {
          command: 'mvn test && git status',
          singleCommand: false,
          suggestedPrefix: 'mvn test',
          prefixCandidates: ['mvn test', 'mvn'],
          segments: [
            { text: 'mvn test', separator: '&&' },
            { text: 'git status', separator: '' },
          ],
          allowlisted: false,
        },
      },
      {
        event: 'shell-approval',
        data: {
          id: 'ap-1',
          command: 'mvn test && git status',
          segment: 'mvn test',
          separator: '&&',
          prefix: 'mvn test',
          prefixes: ['mvn test', 'mvn'],
          timeoutSeconds: 120,
        },
      },
      { event: 'result', data: { result: 'done', durationMs: 7 } },
    ],
  });
  await mockApi(page, state);
  await page.goto(UI);

  await page.getByRole('button', { name: 'Run', exact: true }).click();

  await expect(page.getByText('Run this command without a timeout?')).toBeVisible();
  await expect(page.getByText('mvn test && git status')).toBeVisible();
  await expect(page.getByText('Approving this part:')).toBeVisible();
  await expect(page.getByText(/Without an answer the command runs/)).toBeVisible();

  const radios = page.locator('input[name="approval-prefix"]');
  await expect(radios).toHaveCount(2);
  await expect(radios.first()).toBeChecked();

  await page.getByRole('button', { name: 'Allow once' }).click();
  await expect(page.getByText('Run this command without a timeout?')).toBeHidden();

  const answer = state.requests.find((r) => r.method === 'POST' && r.path === '/api/shell/approvals/ap-1');
  expect(answer.body).toEqual({ decision: 'ALLOW_ONCE', prefix: 'mvn test' });
});

test('choosing another prefix sends it with the decision', async ({ page }) => {
  const state = createState({
    shellTestFrames: () => [
      {
        event: 'shell-approval',
        data: {
          id: 'ap-2',
          command: 'mvn test && git status',
          segment: 'mvn test',
          separator: '&&',
          prefix: 'mvn test',
          prefixes: ['mvn test', 'mvn'],
          timeoutSeconds: 120,
        },
      },
      { event: 'result', data: { result: 'done', durationMs: 3 } },
    ],
  });
  await mockApi(page, state);
  await page.goto(UI);

  await page.getByRole('button', { name: 'Run', exact: true }).click();
  await page.locator('input[name="approval-prefix"]').nth(1).check();
  await page.getByRole('button', { name: 'Always allow' }).click();

  const answer = state.requests.find((r) => r.method === 'POST' && r.path === '/api/shell/approvals/ap-2');
  expect(answer.body).toEqual({ decision: 'ALLOW_FOREVER', prefix: 'mvn' });
});

test('an error frame is shown in the result section', async ({ page }) => {
  const state = createState({
    shellTestFrames: () => [{ event: 'error', data: { message: 'boom' } }],
  });
  await mockApi(page, state);
  await page.goto(UI);

  await page.getByRole('button', { name: 'Run', exact: true }).click();

  await expect(page.getByText('boom')).toBeVisible();
});

test('a quick example fills the command field', async ({ page }) => {
  const state = createState();
  await mockApi(page, state);
  await page.goto(UI);

  await page.getByRole('button', { name: 'pwd', exact: true }).click();
  await expect(page.locator('textarea')).toHaveValue('pwd');
});
