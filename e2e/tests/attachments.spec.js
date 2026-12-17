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

test('picking a file uploads it and stages it for the next message', async ({ page }) => {
  const state = createState();
  await mockApi(page, state);
  await page.goto('/');
  await waitForApp(page);

  await page.locator('input[type="file"]').setInputFiles({
    name: 'upload.txt',
    mimeType: 'text/plain',
    buffer: Buffer.from('hello'),
  });

  await expect(page.getByText('upload.txt')).toBeVisible();
  await expect(page.getByText('5 B')).toBeVisible();
  const upload = state.requests.find((r) => r.method === 'POST' && r.path === '/api/attachments');
  expect(upload).toBeTruthy();

  // Sending includes the attachment id.
  await page.getByPlaceholder(/Ask something/).fill('see file');
  await page.getByRole('button', { name: 'Send' }).click();
  const chatReq = state.requests.find((r) => r.path === '/api/chat/stream');
  expect(chatReq.body.attachmentIds).toHaveLength(1);
  expect(chatReq.body.attachmentIds[0]).toMatch(/^att-/);
});

test('a staged attachment can be removed before sending', async ({ page }) => {
  const state = createState();
  await mockApi(page, state);
  await page.goto('/');
  await waitForApp(page);

  await page.locator('input[type="file"]').setInputFiles({
    name: 'upload.txt',
    mimeType: 'text/plain',
    buffer: Buffer.from('hello'),
  });
  await expect(page.getByText('upload.txt')).toBeVisible();

  await page.getByTitle('Remove').click();
  await expect(page.getByText('upload.txt')).toBeHidden();
  expect(state.requests.some((r) => r.method === 'DELETE' && r.path.startsWith('/api/attachments/'))).toBe(true);
});

test('attachments of a stored user message are shown as links', async ({ page }) => {
  const state = createState({
    conversations: [{ id: 'conv-att', title: 'With file', messageCount: 2, costUsd: null }],
    messages: {
      'conv-att': [
        {
          id: 41,
          role: 'user',
          content: 'look at this',
          attachments: [
            {
              id: 'a1',
              filename: 'report.pdf',
              mimeType: 'application/pdf',
              sizeBytes: 2048,
              url: '/api/attachments/a1',
            },
          ],
          toolCalls: [],
        },
        { id: 42, role: 'assistant', content: 'ok', attachments: [], toolCalls: [] },
      ],
    },
  });
  await mockApi(page, state);
  await page.addInitScript(() => localStorage.setItem('activeConversationId', 'conv-att'));
  await page.goto('/');
  await waitForApp(page);

  const link = page.locator('#messages a', { hasText: 'report.pdf' });
  await expect(link).toBeVisible();
  await expect(link).toHaveAttribute('href', '/api/attachments/a1');
  await expect(link).toContainText('2.0 KB');
  await expect(link).toContainText('📕');
});

test('generated images are rendered in the assistant bubble', async ({ page }) => {
  const state = createState({
    conversations: [{ id: 'conv-img', title: 'Image', messageCount: 2, costUsd: null }],
    messages: {
      'conv-img': [
        { id: 51, role: 'user', content: 'draw a cat', attachments: [], toolCalls: [] },
        {
          id: 52,
          role: 'assistant',
          content: 'Here it is',
          attachments: [
            {
              id: 'img1',
              filename: 'cat.png',
              mimeType: 'image/png',
              sizeBytes: 100,
              url: '/api/attachments/img1',
            },
          ],
          toolCalls: [],
        },
      ],
    },
  });
  await mockApi(page, state);
  // The image bytes are fetched with the bearer token and turned into a blob URL.
  await page.route('**/api/attachments/img1', (route) =>
    route.fulfill({
      status: 200,
      contentType: 'image/png',
      body: Buffer.from(
        'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==',
        'base64',
      ),
    }),
  );
  await page.addInitScript(() => localStorage.setItem('activeConversationId', 'conv-img'));
  await page.goto('/');
  await waitForApp(page);

  const img = page.locator('#messages img[alt="cat.png"]');
  await expect(img).toBeVisible();
  await expect(img).toHaveAttribute('src', /^blob:/);
});
