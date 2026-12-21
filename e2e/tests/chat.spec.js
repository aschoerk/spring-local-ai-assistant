import { test, expect } from '@playwright/test';
import {
  createState,
  defaultFrames,
  installCdnRoutes,
  mockApi,
  trackErrors,
  vis,
  waitForApp,
} from './helpers.js';

test.beforeEach(async ({ page }) => {
  await installCdnRoutes(page);
});

test('page loads without errors and shows the main controls', async ({ page }) => {
  const errors = trackErrors(page);
  const state = createState();
  await mockApi(page, state);
  await page.goto('/');
  await waitForApp(page);

  await expect(page).toHaveTitle('Local AI Assistant');
  await expect(page.getByRole('heading', { name: 'Local AI Assistant' })).toBeVisible();
  await expect(page.getByRole('button', { name: '+ New chat' })).toBeVisible();
  await expect(page.getByRole('button', { name: 'Send' })).toBeVisible();
  await expect(page.getByPlaceholder(/Ask something/)).toBeVisible();
  await expect(page.getByRole('link', { name: /Settings/ })).toBeVisible();
  await expect(page.getByRole('link', { name: /LLM log/ })).toBeVisible();
  await expect(page.getByRole('link', { name: /Shell test/ })).toHaveAttribute(
    'href',
    '/angular/shell-test',
  );

  // The model selector is filled from /api/settings.
  const modelSelect = page.locator('select[x-model="form.model"]');
  await expect(modelSelect).toHaveValue('mock-model');
  await expect(modelSelect.locator('option')).toHaveText(['mock-model', 'mock-model-mini']);

  // No saved chats yet.
  await expect(page.getByText('No saved chats yet.')).toBeVisible();
  expect(errors).toEqual([]);
});

test('the inline script parses and exposes the chatApp component', async ({ page }) => {
  const errors = trackErrors(page);
  const state = createState();
  await mockApi(page, state);
  await page.goto('/');
  await waitForApp(page);

  // A mangled edit usually breaks the script or drops a method; both are caught here.
  const methods = await page.evaluate(() => {
    const app = window.chatApp();
    return Object.keys(app).filter((k) => typeof app[k] === 'function').sort();
  });
  for (const name of [
    'send', 'sendMessage', 'stop', 'applyEvent', 'loadSettings', 'loadConversations',
    'openConversation', 'newChat', 'deleteConversation', 'openEditor', 'saveEditor',
    'closeEditor', 'openManage', 'applyManage', 'closeManage', 'showApproval',
    'answerApproval', 'showHelp', 'uploadFiles', 'onDrop', 'onPickFiles',
    'removePendingAttachment', 'renderMarkdown', 'apiFetch', 'apiJson',
    'downloadConversation', 'downloadMarkdown', 'selectModel', 'restoreLastChat',
    'isStreaming', 'runTotals', 'forgetRun', 'pollPendingQuestions',
  ]) {
    expect(methods, `missing method ${name}`).toContain(name);
  }
  expect(errors).toEqual([]);
});

test('sending a message streams the answer and renders Markdown', async ({ page }) => {
  const errors = trackErrors(page);
  const state = createState();
  await mockApi(page, state);
  await page.goto('/');
  await waitForApp(page);

  await page.getByPlaceholder(/Ask something/).fill('hi there');
  await page.getByRole('button', { name: 'Send' }).click();

  // User bubble and streamed assistant answer.
  await expect(vis(page.locator('#messages').getByText('hi there'))).toBeVisible();
  const answer = page.locator('#messages .md').last();
  await expect(answer).toContainText('Hello world');
  await expect(answer.locator('strong')).toHaveText('world');

  // Usage line under the answer.
  await expect(page.locator('#messages').getByText(/12 in \/ 6 out/)).toBeVisible();
  await expect(page.locator('#messages').getByText(/~\$0\.000123/)).toBeVisible();

  // The request carried the message and no conversation id for a new chat.
  const chatReq = state.requests.find((r) => r.path === '/api/chat/stream');
  expect(chatReq.body).toEqual({ message: 'hi there' });

  // The sidebar now lists the conversation and the active id is remembered.
  await expect(page.locator('aside').getByText('hi there')).toBeVisible();
  expect(await page.evaluate(() => localStorage.getItem('activeConversationId'))).toBe('conv-1');
  expect(errors).toEqual([]);
});

test('Enter sends and Shift+Enter inserts a newline', async ({ page }) => {
  const state = createState();
  await mockApi(page, state);
  await page.goto('/');
  await waitForApp(page);

  const input = page.getByPlaceholder(/Ask something/);
  await input.click();
  await input.type('line one');
  await input.press('Shift+Enter');
  await input.type('line two');
  await expect(input).toHaveValue('line one\nline two');
  expect(state.requests.filter((r) => r.path === '/api/chat/stream')).toHaveLength(0);

  await input.press('Enter');
  await expect(vis(page.locator('#messages').getByText(/line one/))).toBeVisible();
  const chatReq = state.requests.find((r) => r.path === '/api/chat/stream');
  expect(chatReq.body.message).toBe('line one\nline two');
});

test('switching the model calls PUT /api/settings/model and shows a status', async ({ page }) => {
  const state = createState();
  await mockApi(page, state);
  await page.goto('/');
  await waitForApp(page);

  await page.locator('select[x-model="form.model"]').selectOption('mock-model-mini');

  await expect(page.getByText('Using mock-model-mini')).toBeVisible();
  const put = state.requests.find((r) => r.method === 'PUT' && r.path === '/api/settings/model');
  expect(put.body).toEqual({ model: 'mock-model-mini' });
  expect(state.settings.model).toBe('mock-model-mini');
});

test('the API token is stored in localStorage and sent as a Bearer header', async ({ page }) => {
  const state = createState();
  await mockApi(page, state);
  await page.addInitScript(() => localStorage.setItem('apiToken', 'secret-token'));
  await page.goto('/');
  await waitForApp(page);

  const settingsReq = state.requests.find((r) => r.path === '/api/settings');
  expect(settingsReq.headers.authorization).toBe('Bearer secret-token');

  // The token field is masked and can be revealed.
  const tokenInput = page.locator('input[x-model="apiToken"]');
  await expect(tokenInput).toHaveValue('secret-token');
  await expect(tokenInput).toHaveAttribute('type', 'password');
  await page.locator('button', { hasText: /^Show$/ }).click();
  await expect(tokenInput).toHaveAttribute('type', 'text');
  await page.locator('button', { hasText: /^Hide$/ }).click();
  await expect(tokenInput).toHaveAttribute('type', 'password');
});

test('a 401 response shows an unauthorized status message', async ({ page }) => {
  const state = createState({ unauthorized: true });
  await mockApi(page, state);
  await page.goto('/');
  await waitForApp(page);

  await expect(page.getByText(/Unauthorized \(401\)/)).toBeVisible();
  await expect(page.getByText(/No token stored/)).toBeVisible();
});

test('a stream error event is shown in the assistant bubble', async ({ page }) => {
  const state = createState({
    frames: () => [
      { event: 'meta', data: { conversationId: 'conv-err', title: 'boom', model: 'mock-model' } },
      { event: 'error', data: { message: 'provider exploded' } },
    ],
  });
  await mockApi(page, state);
  await page.goto('/');
  await waitForApp(page);

  await page.getByPlaceholder(/Ask something/).fill('boom');
  await page.getByRole('button', { name: 'Send' }).click();

  await expect(page.locator('#messages .md').last()).toContainText('Error: provider exploded');
});

test('Stop aborts a pending stream and keeps the bubble', async ({ page }) => {
  const state = createState({ streamDelayMs: 3000 });
  await mockApi(page, state);
  await page.goto('/');
  await waitForApp(page);

  await page.getByPlaceholder(/Ask something/).fill('slow');
  await page.getByRole('button', { name: 'Send' }).click();

  // While streaming the Stop button is visible and Send is disabled.
  await expect(page.getByRole('button', { name: 'Stop' })).toBeVisible();
  await expect(page.getByRole('button', { name: 'Send' })).toBeDisabled();

  await page.getByRole('button', { name: 'Stop' }).click();
  await expect(page.locator('#messages .md').last()).toContainText('(stopped)');
  await expect(page.getByRole('button', { name: 'Stop' })).toBeHidden();
  await expect(page.getByRole('button', { name: 'Send' })).toBeEnabled();
});

test('a running answer keeps going when another chat is opened', async ({ page }) => {
  // The stream is answered in a chat that already exists, so the sidebar lists it
  // throughout and switching back does not depend on the stream finishing.
  const state = createState({
    streamDelayMs: 3000,
    conversations: [
      { id: 'conv-1', title: 'first chat', messageCount: 2, costUsd: null },
      { id: 'conv-b', title: 'Second chat', messageCount: 2, costUsd: null },
    ],
    messages: {
      'conv-1': [
        { id: 11, role: 'user', content: 'question a', attachments: [], toolCalls: [] },
        { id: 12, role: 'assistant', content: 'answer a', attachments: [], toolCalls: [] },
      ],
      'conv-b': [
        { id: 21, role: 'user', content: 'question b', attachments: [], toolCalls: [] },
        { id: 22, role: 'assistant', content: 'answer b', attachments: [], toolCalls: [] },
      ],
    },
  });
  await mockApi(page, state);
  await page.goto('/');
  await waitForApp(page);

  await page.locator('aside').getByText('first chat').click();
  await expect(vis(page.locator('#messages').getByText('question a'))).toBeVisible();

  await page.getByPlaceholder(/Ask something/).fill('slow one');
  await page.getByRole('button', { name: 'Send' }).click();
  await expect(page.getByRole('button', { name: 'Stop' })).toBeVisible();

  // Switching chats must not abort the answer of the chat it belongs to: the other
  // chat is usable while the first one is still streaming.
  await page.locator('aside').getByText('Second chat').click();
  await expect(vis(page.locator('#messages').getByText('question b'))).toBeVisible();
  await expect(page.getByRole('button', { name: 'Send' })).toBeEnabled();
  await expect(page.getByRole('button', { name: 'Stop' })).toBeHidden();

  // Going back resumes the view of the running answer.
  await page.locator('aside').getByText('first chat').click();
  await expect(vis(page.locator('#messages').getByText('slow one'))).toBeVisible();
  await expect(page.getByRole('button', { name: 'Stop' })).toBeVisible();
  await expect(page.getByRole('button', { name: 'Send' })).toBeDisabled();

  // Stop now aborts the stream of the chat that is on screen.
  await page.getByRole('button', { name: 'Stop' }).click();
  await expect(page.locator('#messages .md').last()).toContainText('(stopped)');
  await expect(page.getByRole('button', { name: 'Send' })).toBeEnabled();

  // The answer was requested once; switching chats did not start another one.
  expect(state.requests.filter((r) => r.path === '/api/chat/stream')).toHaveLength(1);
});

test('thinking and tool calls are rendered and can be expanded', async ({ page }) => {
  const state = createState({
    frames: () => [
      { event: 'meta', data: { conversationId: 'conv-tools', title: 'tools', model: 'mock-model' } },
      { event: 'thinking', data: { text: 'let me think' } },
      {
        event: 'tool-call',
        data: { id: 'call-1', name: 'listFiles', arguments: '{"path":"/tmp"}' },
      },
      {
        event: 'tool-result',
        data: { id: 'call-1', ok: true, result: 'a.txt\nb.txt', durationMs: 42 },
      },
      { event: 'delta', data: { text: 'Done.' } },
      {
        event: 'done',
        data: {
          reply: 'Done.',
          messageId: 201,
          conversationId: 'conv-tools',
          title: 'tools',
          model: 'mock-model',
          promptTokens: 5,
          completionTokens: 2,
          costUsd: null,
          media: [],
          toolCalls: [],
        },
      },
    ],
  });
  await mockApi(page, state);
  await page.goto('/');
  await waitForApp(page);

  await page.getByPlaceholder(/Ask something/).fill('list files');
  await page.getByRole('button', { name: 'Send' }).click();

  // Thinking block.
  const thinking = vis(page.locator('#messages details'));
  await expect(thinking).toBeVisible();
  await expect(thinking.locator('summary')).toHaveText('Thinking…');
  await expect(thinking.locator('pre')).toHaveText('let me think');

  // Tool call box with name, summary and duration.
  const toolBox = page.locator('#messages').getByText('listFiles');
  await expect(toolBox).toBeVisible();
  await expect(page.locator('#messages').getByText('path="/tmp"')).toBeVisible();
  await expect(page.locator('#messages').getByText('42 ms')).toBeVisible();

  // Expanding the tool shows its result.
  const toolButton = page.locator('#messages').getByRole('button', { name: /listFiles/ });
  await toolButton.click();
  await expect(toolButton.locator('xpath=following-sibling::pre')).toContainText('a.txt');
});

test('a failed tool call is opened automatically', async ({ page }) => {
  const state = createState({
    frames: () => [
      { event: 'meta', data: { conversationId: 'conv-fail', title: 'fail', model: 'mock-model' } },
      { event: 'tool-call', data: { id: 'call-2', name: 'readFile', arguments: '{"path":"/nope"}' } },
      {
        event: 'tool-result',
        data: { id: 'call-2', ok: false, result: 'No such file', durationMs: 3 },
      },
      { event: 'delta', data: { text: 'Could not read it.' } },
      {
        event: 'done',
        data: {
          reply: 'Could not read it.',
          messageId: 202,
          conversationId: 'conv-fail',
          title: 'fail',
          model: 'mock-model',
          media: [],
          toolCalls: [],
        },
      },
    ],
  });
  await mockApi(page, state);
  await page.goto('/');
  await waitForApp(page);

  await page.getByPlaceholder(/Ask something/).fill('read');
  await page.getByRole('button', { name: 'Send' }).click();

  const toolButton = page.locator('#messages').getByRole('button', { name: /readFile/ });
  await expect(toolButton.locator('span').first()).toHaveText('⚠️');
  await expect(toolButton.locator('xpath=following-sibling::pre')).toContainText('No such file');
});

test('Markdown is sanitized: script tags are removed', async ({ page }) => {
  const state = createState({
    frames: () => [
      { event: 'meta', data: { conversationId: 'conv-xss', title: 'xss', model: 'mock-model' } },
      { event: 'delta', data: { text: 'safe <img src=x onerror="window.__xss=1"> text' } },
      {
        event: 'done',
        data: {
          reply: 'safe <img src=x onerror="window.__xss=1"> text',
          messageId: 203,
          conversationId: 'conv-xss',
          title: 'xss',
          model: 'mock-model',
          media: [],
          toolCalls: [],
        },
      },
    ],
  });
  await mockApi(page, state);
  await page.goto('/');
  await waitForApp(page);

  await page.getByPlaceholder(/Ask something/).fill('xss');
  await page.getByRole('button', { name: 'Send' }).click();

  await expect(page.locator('#messages .md').last()).toContainText('safe');
  expect(await page.evaluate(() => window.__xss)).toBeUndefined();
  expect(await page.locator('#messages .md script').count()).toBe(0);
});

test('the last open chat is restored after a reload', async ({ page }) => {
  const state = createState({
    conversations: [
      { id: 'conv-old', title: 'Earlier chat', messageCount: 2, costUsd: 0.0005 },
    ],
    messages: {
      'conv-old': [
        { id: 1, role: 'user', content: 'old question', attachments: [], toolCalls: [] },
        { id: 2, role: 'assistant', content: 'old **answer**', attachments: [], toolCalls: [] },
      ],
    },
  });
  await mockApi(page, state);
  await page.addInitScript(() => localStorage.setItem('activeConversationId', 'conv-old'));
  await page.goto('/');
  await waitForApp(page);

  await expect(vis(page.locator('#messages').getByText('old question'))).toBeVisible();
  await expect(page.locator('#messages .md').last()).toContainText('old answer');
  await expect(page.locator('#messages .md').last().locator('strong')).toHaveText('answer');
  await expect(page.locator('aside').getByText('Earlier chat')).toBeVisible();
  await expect(page.locator('aside').getByText(/2 messages/)).toBeVisible();
});
