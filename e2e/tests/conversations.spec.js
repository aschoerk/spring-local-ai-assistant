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

const twoChats = () =>
  createState({
    conversations: [
      { id: 'conv-a', title: 'First chat', messageCount: 2, costUsd: 0.001 },
      { id: 'conv-b', title: 'Second chat', messageCount: 4, costUsd: 0.002 },
    ],
    messages: {
      'conv-a': [
        { id: 11, role: 'user', content: 'question a', attachments: [], toolCalls: [] },
        { id: 12, role: 'assistant', content: 'answer a', attachments: [], toolCalls: [] },
      ],
      'conv-b': [
        { id: 21, role: 'user', content: 'question b', attachments: [], toolCalls: [] },
        { id: 22, role: 'assistant', content: 'answer b', attachments: [], toolCalls: [] },
      ],
    },
  });

test('clicking a chat in the sidebar opens it', async ({ page }) => {
  const errors = trackErrors(page);
  const state = twoChats();
  await mockApi(page, state);
  await page.goto('/');
  await waitForApp(page);

  await page.locator('aside').getByText('Second chat').click();
  await expect(vis(page.locator('#messages').getByText('question b'))).toBeVisible();
  await expect(page.locator('#messages .md').last()).toContainText('answer b');
  await expect(page.locator('aside button', { hasText: 'Second chat' })).toHaveClass(/bg-blue-100/);
  expect(await page.evaluate(() => localStorage.getItem('activeConversationId'))).toBe('conv-b');
  expect(errors).toEqual([]);
});

test('New chat clears the thread and the active conversation', async ({ page }) => {
  const state = twoChats();
  await mockApi(page, state);
  await page.addInitScript(() => localStorage.setItem('activeConversationId', 'conv-a'));
  await page.goto('/');
  await waitForApp(page);

  await expect(vis(page.locator('#messages').getByText('question a'))).toBeVisible();
  await page.getByRole('button', { name: '+ New chat' }).click();

  await expect(page.locator('#messages').getByText('question a')).toHaveCount(0);
  await expect(page.locator('#messages .md')).toHaveCount(0);
  expect(await page.evaluate(() => localStorage.getItem('activeConversationId'))).toBeNull();
});

test('deleting a chat asks for confirmation and removes it', async ({ page }) => {
  const state = twoChats();
  await mockApi(page, state);
  await page.goto('/');
  await waitForApp(page);

  page.once('dialog', (dialog) => {
    expect(dialog.message()).toContain('Delete this chat');
    dialog.accept();
  });
  await page.locator('aside li', { hasText: 'First chat' }).getByTitle('Delete chat').click();

  await expect(page.locator('aside').getByText('First chat')).toBeHidden();
  await expect(page.locator('aside').getByText('Second chat')).toBeVisible();
  expect(state.requests.some((r) => r.method === 'DELETE' && r.path === '/api/conversations/conv-a')).toBe(true);
});

test('cancelling the delete confirmation keeps the chat', async ({ page }) => {
  const state = twoChats();
  await mockApi(page, state);
  await page.goto('/');
  await waitForApp(page);

  page.once('dialog', (dialog) => dialog.dismiss());
  await page.locator('aside li', { hasText: 'First chat' }).getByTitle('Delete chat').click();

  await expect(page.locator('aside').getByText('First chat')).toBeVisible();
  expect(state.requests.some((r) => r.method === 'DELETE')).toBe(false);
});

test('the sidebar shows message counts and the total cost', async ({ page }) => {
  const state = twoChats();
  await mockApi(page, state);
  await page.goto('/');
  await waitForApp(page);

  await expect(page.locator('aside').getByText(/2 messages/)).toBeVisible();
  await expect(page.locator('aside').getByText(/4 messages/)).toBeVisible();
  await expect(page.locator('aside').getByText('All chats')).toBeVisible();
  await expect(page.locator('aside').getByText('~$0.003')).toBeVisible();
});

test('the manage dialog renames and deletes chats on Apply', async ({ page }) => {
  const errors = trackErrors(page);
  const state = twoChats();
  await mockApi(page, state);
  await page.goto('/');
  await waitForApp(page);

  await page.getByTitle('Manage all chats (rename, delete, download)').click();
  const dialog = page.locator('div', { hasText: 'Manage chats' }).filter({ has: page.locator('table') }).last();
  await expect(dialog).toBeVisible();
  await expect(dialog.getByText('No changes yet')).toBeVisible();
  await expect(dialog.getByRole('button', { name: 'Apply' })).toBeDisabled();

  // Rename the first chat.
  const firstRow = dialog.locator('tbody tr').first();
  await firstRow.locator('input[type="text"]').fill('Renamed chat');
  await expect(dialog.getByText('1 rename')).toBeVisible();
  await expect(dialog.getByRole('button', { name: 'Apply' })).toBeEnabled();

  // Mark the second chat for deletion.
  const secondRow = dialog.locator('tbody tr').nth(1);
  await secondRow.locator('input[type="checkbox"]').check();
  await expect(dialog.getByText('1 rename · 1 deletion')).toBeVisible();
  await expect(secondRow.locator('input[type="text"]')).toBeDisabled();

  page.once('dialog', (d) => d.accept());
  await dialog.getByRole('button', { name: 'Apply' }).click();

  await expect(dialog).toBeHidden();
  await expect(page.locator('aside').getByText('Renamed chat')).toBeVisible();
  await expect(page.locator('aside').getByText('Second chat')).toBeHidden();
  expect(state.requests.some((r) => r.method === 'PUT' && r.path === '/api/conversations/conv-a')).toBe(true);
  expect(state.requests.some((r) => r.method === 'DELETE' && r.path === '/api/conversations/conv-b')).toBe(true);
  expect(errors).toEqual([]);
});

test('the manage dialog can be closed with Escape', async ({ page }) => {
  const state = twoChats();
  await mockApi(page, state);
  await page.goto('/');
  await waitForApp(page);

  await page.getByTitle('Manage all chats (rename, delete, download)').click();
  await expect(page.getByText('Manage chats')).toBeVisible();
  await page.keyboard.press('Escape');
  await expect(page.getByText('Manage chats')).toBeHidden();
});

test('downloading a chat as Markdown triggers a download', async ({ page }) => {
  const state = twoChats();
  await mockApi(page, state);
  await page.addInitScript(() => localStorage.setItem('activeConversationId', 'conv-a'));
  await page.goto('/');
  await waitForApp(page);

  const downloadPromise = page.waitForEvent('download');
  await page.getByRole('button', { name: /Download \.md/ }).click();
  const download = await downloadPromise;
  expect(download.suggestedFilename()).toBe('First chat.md');
});
