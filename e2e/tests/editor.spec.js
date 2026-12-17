import { test, expect } from '@playwright/test';
import {
  createState,
  installCdnRoutes,
  mockApi,
  trackErrors,
  vis,
  waitForApp,
} from './helpers.js';

test.beforeEach(async ({ page }) => {
  await installCdnRoutes(page);
});

const withMessages = () =>
  createState({
    conversations: [{ id: 'conv-e', title: 'Edit me', messageCount: 2, costUsd: null }],
    messages: {
      'conv-e': [
        { id: 31, role: 'user', content: 'original question', attachments: [], toolCalls: [] },
        { id: 32, role: 'assistant', content: 'original **answer**', attachments: [], toolCalls: [] },
      ],
    },
  });

test('double-clicking an answer opens the Markdown editor and saves', async ({ page }) => {
  const errors = trackErrors(page);
  const state = withMessages();
  await mockApi(page, state);
  await page.addInitScript(() => localStorage.setItem('activeConversationId', 'conv-e'));
  await page.goto('/');
  await waitForApp(page);

  await page.locator('#messages .md').last().dblclick();
  await expect(page.getByText('Edit Markdown')).toBeVisible();
  const textarea = page.locator('textarea[x-model="editor.text"]');
  await expect(textarea).toHaveValue('original **answer**');

  await textarea.fill('edited **answer**');
  await page.getByRole('button', { name: 'Save', exact: true }).click();

  await expect(page.getByText('Edit Markdown')).toBeHidden();
  await expect(page.locator('#messages .md').last()).toContainText('edited answer');
  await expect(vis(page.locator('#messages').getByText('edited by you'))).toBeVisible();

  const put = state.requests.find((r) => r.method === 'PUT' && r.path === '/api/messages/32');
  expect(put.body).toEqual({ content: 'edited **answer**' });
  expect(errors).toEqual([]);
});

test('the editor preview renders Markdown and toggles back to Write', async ({ page }) => {
  const state = withMessages();
  await mockApi(page, state);
  await page.addInitScript(() => localStorage.setItem('activeConversationId', 'conv-e'));
  await page.goto('/');
  await waitForApp(page);

  await page.locator('#messages .md').last().dblclick();
  await page.locator('textarea[x-model="editor.text"]').fill('# Heading\n\n**bold**');
  await page.getByRole('button', { name: 'Preview' }).click();

  const preview = page.locator('div.md.p-4');
  await expect(preview.locator('h1')).toHaveText('Heading');
  await expect(preview.locator('strong')).toHaveText('bold');

  await page.getByRole('button', { name: 'Write' }).click();
  await expect(page.locator('textarea[x-model="editor.text"]')).toBeVisible();
});

test('the editor closes with Escape and Cancel without saving', async ({ page }) => {
  const state = withMessages();
  await mockApi(page, state);
  await page.addInitScript(() => localStorage.setItem('activeConversationId', 'conv-e'));
  await page.goto('/');
  await waitForApp(page);

  await page.locator('#messages .md').last().dblclick();
  await page.locator('textarea[x-model="editor.text"]').fill('changed');
  await page.keyboard.press('Escape');
  await expect(page.getByText('Edit Markdown')).toBeHidden();
  await expect(page.locator('#messages .md').last()).toContainText('original answer');
  expect(state.requests.some((r) => r.method === 'PUT')).toBe(false);

  await page.locator('#messages .md').last().dblclick();
  await page.getByRole('button', { name: 'Cancel' }).click();
  await expect(page.getByText('Edit Markdown')).toBeHidden();
});

test('editing a user message re-sends it with editMessageId', async ({ page }) => {
  const state = withMessages();
  await mockApi(page, state);
  await page.addInitScript(() => localStorage.setItem('activeConversationId', 'conv-e'));
  await page.goto('/');
  await waitForApp(page);

  await vis(page.locator('#messages').getByText('original question')).dblclick();
  await expect(page.getByText('Edit message')).toBeVisible();
  const textarea = page.locator('textarea[x-model="editor.text"]');
  await expect(textarea).toHaveValue('original question');
  await textarea.fill('edited question');
  await page.getByRole('button', { name: 'Save & resend' }).click();

  await expect(page.getByText('Edit message')).toBeHidden();
  await expect(vis(page.locator('#messages').getByText('edited question'))).toBeVisible();

  const chatReq = state.requests.find((r) => r.path === '/api/chat/stream');
  expect(chatReq.body).toEqual({
    message: 'edited question',
    editMessageId: 31,
    conversationId: 'conv-e',
  });
});

test('the edit button on a user message opens the editor', async ({ page }) => {
  const state = withMessages();
  await mockApi(page, state);
  await page.addInitScript(() => localStorage.setItem('activeConversationId', 'conv-e'));
  await page.goto('/');
  await waitForApp(page);

  await vis(page.locator('#messages button[title="Edit and re-send this message"]')).click();
  await expect(page.getByText('Edit message')).toBeVisible();
  await expect(page.locator('textarea[x-model="editor.text"]')).toHaveValue('original question');
});

test('saving an empty answer shows an error and keeps the editor open', async ({ page }) => {
  const state = withMessages();
  await mockApi(page, state);
  await page.addInitScript(() => localStorage.setItem('activeConversationId', 'conv-e'));
  await page.goto('/');
  await waitForApp(page);

  await page.locator('#messages .md').last().dblclick();
  await page.locator('textarea[x-model="editor.text"]').fill('   ');
  await page.getByRole('button', { name: 'Save', exact: true }).click();

  await expect(page.getByText('Content must not be empty.')).toBeVisible();
  await expect(page.getByText('Edit Markdown')).toBeVisible();
  expect(state.requests.some((r) => r.method === 'PUT')).toBe(false);
});
