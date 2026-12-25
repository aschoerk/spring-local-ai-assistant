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

  // The model selector is filled from /api/settings: every model of every connection,
  // named "Label / model", with the active one selected.
  const modelSelect = page.locator('select').first();
  await expect(modelSelect).toHaveValue('default|mock-model');
  await expect(modelSelect.locator('option')).toHaveText([
    'Custom / mock-model',
    'Custom / mock-model-mini',
  ]);

  // No saved chats yet.
  await expect(page.getByText('No saved chats yet.')).toBeVisible();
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

  await page.locator('select').first().selectOption('default|mock-model-mini');

  await expect(page.getByText('Using mock-model-mini')).toBeVisible();
  const put = state.requests.find((r) => r.method === 'PUT' && r.path === '/api/settings/model');
  // The selector names the connection too, so picking a model of another connection
  // switches the connection as well.
  expect(put.body).toEqual({ model: 'mock-model-mini', connection: 'default' });
  expect(state.settings.connections[0].model).toBe('mock-model-mini');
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
  const tokenInput = page.getByPlaceholder("token from the first browser's settings");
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

  // While streaming the input steers the answer: Send is replaced by Steer and Stop.
  await expect(page.getByRole('button', { name: 'Stop' })).toBeVisible();
  await expect(page.getByRole('button', { name: 'Send' })).toHaveCount(0);

  // The two buttons are stacked: Steer on top, both in the same column.
  const steerBox = await page.getByRole('button', { name: 'Steer' }).boundingBox();
  const stopBox = await page.getByRole('button', { name: 'Stop' }).boundingBox();
  expect(steerBox.y + steerBox.height).toBeLessThanOrEqual(stopBox.y);
  expect(Math.abs(steerBox.x - stopBox.x)).toBeLessThanOrEqual(1);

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
  await expect(page.getByRole('button', { name: 'Send' })).toHaveCount(0);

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
      { event: 'thinking', data: { text: '\nlet me think again' } },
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
  await expect(thinking.locator('pre')).toContainText('let me think');

  // The thinking window shows the reasoning full screen and closes again. Its button is
  // in the details body, so the block has to be expanded first.
  const thinkingWindow = page.locator('#messages div.fixed', { hasText: 'Thinking window' });
  await expect(thinkingWindow).toBeHidden();
  await thinking.locator('summary').click();
  await expect(thinking.locator('pre')).toBeVisible();
  await thinking.getByTitle('Open thinking window').click();
  await expect(thinkingWindow).toBeVisible();

  // The window keeps the order the events arrived in: reasoning, the tool call, then
  // the reasoning that followed it. The request is shown complete, the response folded.
  const steps = thinkingWindow.locator('pre.thinking-segment, .tool-step');
  await expect(steps).toHaveCount(3);
  await expect(steps.nth(0)).toHaveClass(/thinking-segment/);
  await expect(steps.nth(0)).toHaveText('let me think');
  await expect(steps.nth(1)).toHaveClass(/tool-step/);
  await expect(steps.nth(2)).toHaveClass(/thinking-segment/);
  await expect(steps.nth(2)).toHaveText(/let me think again/);
  const step = steps.nth(1);
  await expect(step.locator('code')).toHaveText('listFiles');
  await expect(step.locator('pre.tool-arguments')).toHaveText('{\n  "path": "/tmp"\n}');
  const response = step.locator('details.tool-response');
  await expect(response).not.toHaveAttribute('open', '');
  await expect(response.locator('pre.tool-result')).toBeHidden();
  await response.locator('summary').click();
  await expect(response.locator('pre.tool-result')).toContainText('a.txt');

  await thinkingWindow.getByRole('button').click();
  await expect(thinkingWindow).toBeHidden();

  // Tool call box with name, summary and duration. The name also appears inside the
  // (hidden) thinking window, so the assertions stay inside the tool list button.
  const toolButton = page.locator('#messages').getByRole('button', { name: /listFiles/ });
  await expect(toolButton).toBeVisible();
  await expect(toolButton).toContainText('listFiles');
  await expect(toolButton).toContainText('path="/tmp"');
  await expect(toolButton).toContainText('42 ms');

  // Expanding the tool shows its result.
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

test('the dragged sizes of the chat list, thread frame and message box survive a reload', async ({
  page,
}) => {
  const state = createState();
  await mockApi(page, state);
  await page.goto('/');
  await waitForApp(page);

  const stored = () => page.evaluate(() => JSON.parse(localStorage.getItem('chatPanelSizes') || '{}'));
  const widthOf = (selector) =>
    page.evaluate((s) => Math.round(document.querySelector(s).getBoundingClientRect().width), selector);
  const heightOf = (selector) =>
    page.evaluate((s) => Math.round(document.querySelector(s).getBoundingClientRect().height), selector);

  // A plain click in the message box must not lock its size.
  await page.locator('textarea').first().click();
  expect(await stored()).toEqual({});

  // The chat list: drag its handlebar 120px to the right. The handle spans the whole
  // row, so the grab point is taken inside the visible part of it.
  const handle = await page.locator('.sidebar-handle').boundingBox();
  const viewport = page.viewportSize();
  const grabX = handle.x + handle.width / 2;
  const grabY = Math.min(Math.max(handle.y + 40, 20), viewport.height - 20);
  await page.mouse.move(grabX, grabY);
  await page.mouse.down();
  await page.mouse.move(grabX + 120, grabY, { steps: 8 });
  await page.mouse.up();
  await expect.poll(() => widthOf('aside')).toBe(376);

  // The thread frame and the message box: drag the browser's own resize corner.
  const dragCorner = async (selector, dx, dy) => {
    const locator = page.locator(selector).first();
    await locator.scrollIntoViewIfNeeded();
    const b = await locator.boundingBox();
    await page.mouse.move(b.x + b.width - 4, b.y + b.height - 4);
    await page.mouse.down();
    await page.mouse.move(b.x + b.width - 4 + dx, b.y + b.height - 4 + dy, { steps: 8 });
    await page.mouse.up();
  };
  await dragCorner('.resize', -120, -60);
  await expect.poll(() => heightOf('.resize')).toBe(324);
  await dragCorner('textarea', -100, 40);
  await expect.poll(() => heightOf('textarea')).toBe(154);

  const before = await stored();
  expect(before.sidebar.w).toBe(376);
  expect(before.thread.h).toBe(324);
  expect(before.input.h).toBe(154);

  // After a reload the three sizes are back and the stored values are unchanged.
  await page.reload();
  await waitForApp(page);
  await expect.poll(() => widthOf('aside')).toBe(before.sidebar.w);
  await expect.poll(() => widthOf('.resize')).toBe(before.thread.w);
  await expect.poll(() => heightOf('.resize')).toBe(before.thread.h);
  await expect.poll(() => widthOf('textarea')).toBe(before.input.w);
  await expect.poll(() => heightOf('textarea')).toBe(before.input.h);
  expect(await stored()).toEqual(before);
});

test('the send button follows the message box when it is resized and stays on screen', async ({
  page,
}) => {
  const state = createState();
  await mockApi(page, state);
  await page.goto('/');
  await waitForApp(page);

  const textarea = page.locator('textarea').first();
  const send = page.getByRole('button', { name: 'Send' });
  const edges = async (locator) => {
    const b = await locator.boundingBox();
    return { left: Math.round(b.x), right: Math.round(b.x + b.width), width: Math.round(b.width) };
  };
  const dragCorner = async (dx) => {
    await textarea.scrollIntoViewIfNeeded();
    const b = await textarea.boundingBox();
    await page.mouse.move(b.x + b.width - 4, b.y + b.height - 4);
    await page.mouse.down();
    await page.mouse.move(b.x + b.width - 4 + dx, b.y + b.height - 4, { steps: 8 });
    await page.mouse.up();
  };

  // Dragged 200px narrower, the box and the button move together: the button keeps its
  // distance to the box and its own place in the row.
  await textarea.scrollIntoViewIfNeeded();
  const boxBefore = await edges(textarea);
  const sendBefore = await edges(send);
  await dragCorner(-200);
  await expect
    .poll(async () => Math.abs((await edges(textarea)).width - (boxBefore.width - 200)))
    .toBeLessThanOrEqual(2);
  await expect
    .poll(async () => Math.abs((await edges(send)).left - (sendBefore.left - 200)))
    .toBeLessThanOrEqual(2);

  // Dragged far wider than the column, the box stops where the assistant's messages end:
  // the button's right edge lines up with the right edge of the thread frame.
  const frame = page.locator('.resize').first();
  await dragCorner(600);
  await expect(send).toBeVisible();
  const boxWide = await edges(textarea);
  const sendWide = await edges(send);
  const frameWide = await edges(frame);
  expect(sendWide.left).toBeGreaterThanOrEqual(boxWide.right);
  expect(Math.abs(sendWide.right - frameWide.right)).toBeLessThanOrEqual(2);

  // The limit follows the frame: dragged wider, the box may grow with it.
  const frameBox = await frame.boundingBox();
  await page.mouse.move(frameBox.x + frameBox.width - 4, frameBox.y + frameBox.height - 4);
  await page.mouse.down();
  await page.mouse.move(frameBox.x + frameBox.width - 4 + 300, frameBox.y + frameBox.height - 4, {
    steps: 8,
  });
  await page.mouse.up();
  await dragCorner(400);
  const frameWider = await edges(frame);
  const sendWider = await edges(send);
  expect(Math.abs(sendWider.right - frameWider.right)).toBeLessThanOrEqual(2);
});

test('the chat list width is clamped to its bounds and ignored below md', async ({ page }) => {
  const state = createState();
  await mockApi(page, state);
  await page.goto('/');
  await waitForApp(page);

  const widthOf = (selector) =>
    page.evaluate((s) => Math.round(document.querySelector(s).getBoundingClientRect().width), selector);
  const dragHandle = async (dx) => {
    const hb = await page.locator('.sidebar-handle').boundingBox();
    await page.mouse.move(hb.x + hb.width / 2, hb.y + 40);
    await page.mouse.down();
    await page.mouse.move(hb.x + hb.width / 2 + dx, hb.y + 40, { steps: 10 });
    await page.mouse.up();
  };

  await dragHandle(-500);
  await expect.poll(() => widthOf('aside')).toBe(160);
  await dragHandle(2000);
  await expect.poll(() => widthOf('aside')).toBe(640);

  // A stored width above the maximum is clamped when the page comes back.
  await page.evaluate(() =>
    localStorage.setItem('chatPanelSizes', JSON.stringify({ sidebar: { w: 1000 } })),
  );
  await page.reload();
  await waitForApp(page);
  await expect.poll(() => widthOf('aside')).toBe(640);

  // Below md the page is a column: the list is full width and the handle is gone.
  await page.setViewportSize({ width: 500, height: 800 });
  await expect(page.locator('.sidebar-handle')).toBeHidden();
  expect(await widthOf('aside')).toBeGreaterThan(400);
});
