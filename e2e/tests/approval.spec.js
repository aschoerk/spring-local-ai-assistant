import { test, expect } from '@playwright/test';
import {
  createState,
  installCdnRoutes,
  mockApi,
  waitForApp,
} from './helpers.js';

test.beforeEach(async ({ page }) => {
  await installCdnRoutes(page);
});

const approvalFrames = () => [
  { event: 'meta', data: { conversationId: 'conv-ap', title: 'approve', model: 'mock-model' } },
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
  { event: 'delta', data: { text: 'Running.' } },
  {
    event: 'done',
    data: {
      reply: 'Running.',
      messageId: 301,
      conversationId: 'conv-ap',
      title: 'approve',
      model: 'mock-model',
      media: [],
      toolCalls: [],
    },
  },
];

test('a shell-approval event opens the dialog and Allow once answers it', async ({ page }) => {
  const state = createState({ frames: approvalFrames });
  await mockApi(page, state);
  await page.goto('/');
  await waitForApp(page);

  await page.getByPlaceholder(/Ask something/).fill('run tests');
  await page.getByRole('button', { name: 'Send' }).click();

  await expect(page.getByText('Run this command without a timeout?')).toBeVisible();
  await expect(page.getByText('mvn test && git status')).toBeVisible();
  await expect(page.getByText('Approving this part:')).toBeVisible();
  await expect(page.getByText('mvn test', { exact: true }).first()).toBeVisible();
  await expect(page.getByText(/Without an answer the command runs/)).toBeVisible();

  // Prefix radio buttons.
  const radios = page.locator('input[name="approval-prefix"]');
  await expect(radios).toHaveCount(2);
  await expect(radios.first()).toBeChecked();

  await page.getByRole('button', { name: 'Allow once' }).click();
  await expect(page.getByText('Run this command without a timeout?')).toBeHidden();

  const answer = state.requests.find((r) => r.method === 'POST' && r.path === '/api/shell/approvals/ap-1');
  expect(answer.body).toEqual({ decision: 'ALLOW_ONCE', prefix: 'mvn test' });
});

test('choosing another prefix sends it with the decision', async ({ page }) => {
  const state = createState({ frames: approvalFrames });
  await mockApi(page, state);
  await page.goto('/');
  await waitForApp(page);

  await page.getByPlaceholder(/Ask something/).fill('run tests');
  await page.getByRole('button', { name: 'Send' }).click();

  await page.locator('input[name="approval-prefix"]').nth(1).check();
  await page.getByRole('button', { name: 'Always allow' }).click();

  const answer = state.requests.find((r) => r.method === 'POST' && r.path === '/api/shell/approvals/ap-1');
  expect(answer.body).toEqual({ decision: 'ALLOW_FOREVER', prefix: 'mvn' });
});

test('Show help fetches and displays the help text', async ({ page }) => {
  const state = createState({ frames: approvalFrames });
  await mockApi(page, state);
  await page.goto('/');
  await waitForApp(page);

  await page.getByPlaceholder(/Ask something/).fill('run tests');
  await page.getByRole('button', { name: 'Send' }).click();

  await page.getByRole('button', { name: 'Show help' }).click();
  await expect(page.getByText('git help text')).toBeVisible();
  await expect(page.getByText(/Help for/)).toBeVisible();

  const helpReq = state.requests.find((r) => r.path === '/api/shell/help');
  expect(helpReq).toBeTruthy();
});

test('a question whose stream event was missed is shown after a reload', async ({ page }) => {
  // The run went on in another chat or the page was reloaded: the SSE event is gone,
  // but the server still holds the question until it is answered or times out.
  const state = createState({
    pendingApprovals: [
      {
        id: 'ap-late',
        command: 'mvn verify',
        prefix: 'mvn verify',
        prefixes: ['mvn verify', 'mvn'],
        requestedAt: Date.now(),
      },
    ],
  });
  await mockApi(page, state);
  await page.goto('/');
  await waitForApp(page);

  await expect(page.getByText('Run this command without a timeout?')).toBeVisible();
  // The command appears three times in the dialog (full line, segment, prefix list).
  await expect(page.getByText('mvn verify').first()).toBeVisible();

  await page.getByRole('button', { name: 'Allow once' }).click();
  const answer = state.requests.find((r) => r.method === 'POST' && r.path === '/api/shell/approvals/ap-late');
  expect(answer.body.decision).toBe('ALLOW_ONCE');
});

test('Deny answers with DENY', async ({ page }) => {
  const state = createState({ frames: approvalFrames });
  await mockApi(page, state);
  await page.goto('/');
  await waitForApp(page);

  await page.getByPlaceholder(/Ask something/).fill('run tests');
  await page.getByRole('button', { name: 'Send' }).click();
  await page.getByRole('button', { name: 'Deny' }).click();

  const answer = state.requests.find((r) => r.method === 'POST' && r.path === '/api/shell/approvals/ap-1');
  expect(answer.body.decision).toBe('DENY');
});
