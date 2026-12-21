// Tests for the Angular LLM log page (ui/src/app/llm-log), served under /angular/
// by static-server.mjs, the same path Spring Boot serves it on.
//
// The log lives in the browser's IndexedDB (static/llm-log-db.js), so the tests seed
// entries through window.LlmLog and check what the page renders from them.
import { test, expect } from '@playwright/test';
import { installCdnRoutes, trackErrors } from './helpers.js';

const UI = '/angular/llm-log';

/** One stored entry, shaped like the ones the chat page writes. */
function entry(overrides = {}) {
  return {
    ts: Date.now(),
    status: 'ok',
    durationMs: 1234,
    model: 'mock-model',
    conversationId: 'conv-1',
    request: {
      message: 'hello there',
      method: 'POST',
      url: '/api/chat/stream',
      headers: { 'Content-Type': 'application/json' },
      rounds: [
        {
          round: 1,
          method: 'POST',
          url: 'http://mock/v1/chat/completions',
          headers: { Authorization: 'Bearer sk-...' },
          body: {
            model: 'mock-model',
            input: [
              { type: 'message', role: 'user', content: 'hello there' },
              { type: 'function_call', name: 'grepFiles', arguments: '{"pattern":"x"}' },
              { type: 'function_call_output', call_id: 'call-1', output: 'full tool output' },
            ],
          },
        },
      ],
    },
    response: {
      content: 'Hello **world**',
      thinking: 'let me think',
      status: 200,
      headers: { 'content-type': 'text/event-stream' },
      usage: { model: 'mock-model', promptTokens: 12, completionTokens: 6 },
      tools: [{ id: 'call-1', name: 'grepFiles', arguments: '{"pattern":"x"}', ok: true, result: 'truncated preview…', durationMs: 42 }],
      raw: [{ round: 1, text: 'data: {...}', truncated: false }],
    },
    ...overrides,
  };
}

/**
 * Seeds the IndexedDB log, then reloads the page so it reads what was written.
 * The Angular page pulls /llm-log-db.js in on demand, so the seed runs after the
 * first load and goes through the same script.
 */
async function seed(page, entries) {
  await page.goto(UI);
  await page.evaluate(async (rows) => {
    if (!window.LlmLog) {
      await new Promise((resolve, reject) => {
        const el = document.createElement('script');
        el.src = '/llm-log-db.js';
        el.onload = resolve;
        el.onerror = reject;
        document.head.appendChild(el);
      });
    }
    await window.LlmLog.clear();
    for (const row of rows) {
      await window.LlmLog.add(row);
    }
  }, entries);
  await page.reload();
}

test.beforeEach(async ({ page }) => {
  await installCdnRoutes(page);
});

test('the Angular log page shows the stored entries and their usage', async ({ page }) => {
  const errors = trackErrors(page);
  await seed(page, [entry()]);

  await expect(page.getByRole('heading', { name: 'LLM communication log' })).toBeVisible();
  await expect(page.getByText('hello there').first()).toBeVisible();
  await expect(page.getByText('1 entries')).toBeVisible();
  // The answer is visible while the entry is collapsed.
  await expect(page.getByText('Hello **world**')).toBeVisible();
  expect(errors).toEqual([]);
});

test('an entry expands to show the request, the provider round and the response', async ({ page }) => {
  const errors = trackErrors(page);
  await seed(page, [entry()]);

  await page.getByText('hello there').first().click();

  await expect(page.getByText('Provider requests')).toBeVisible();
  // Open the provider round: its input items and body become visible. The raw-SSE
  // panel also has a "round 1" button, so the request method narrows the match.
  await page.getByRole('button', { name: /round 1 POST/ }).click();
  await expect(page.getByText('function_call · grepFiles')).toBeVisible();
  await expect(page.getByText('function_call_output · call-1')).toBeVisible();
  // The output appears both as the input-item preview and inside the pretty-printed
  // round body; the preview comes first in the DOM.
  await expect(page.locator('pre', { hasText: 'full tool output' }).first()).toBeVisible();

  // The tool call shows the full output from the next request, not the truncated preview.
  await page.getByRole('button', { name: /grepFiles/ }).click();
  // The Tool calls panel sits after the Provider requests panel, so the tool result is
  // the last pre carrying the output.
  await expect(page.locator('pre', { hasText: 'full tool output' }).last()).toBeVisible();
  await expect(page.getByText('truncated preview…')).toHaveCount(0);

  await expect(page.getByText('Thinking')).toBeVisible();
  await expect(page.getByText('let me think')).toBeVisible();
  // Markdown is rendered, not shown as source.
  await expect(page.locator('strong', { hasText: 'world' })).toBeVisible();
  expect(errors).toEqual([]);
});

test('the filter narrows the list by text', async ({ page }) => {
  const errors = trackErrors(page);
  await seed(page, [
    entry({ request: { message: 'first question', rounds: [] }, response: { content: 'first answer' } }),
    entry({ request: { message: 'second question', rounds: [] }, response: { content: 'second answer' } }),
  ]);

  await expect(page.getByText('second question')).toBeVisible();
  await page.locator('input[placeholder^="Filter"]').fill('first');

  await expect(page.getByText('first question')).toBeVisible();
  await expect(page.getByText('second question')).toHaveCount(0);
  expect(errors).toEqual([]);
});

test('an entry can be deleted and the usage updates', async ({ page }) => {
  const errors = trackErrors(page);
  await seed(page, [entry()]);
  await expect(page.getByText('1 entries')).toBeVisible();

  await page.getByText('hello there').first().click();
  await page.getByRole('button', { name: 'Delete entry' }).click();

  await expect(page.getByText('No log entries yet.')).toBeVisible();
  await expect(page.getByText('0 entries')).toBeVisible();
  expect(errors).toEqual([]);
});

test('the empty log shows the hint', async ({ page }) => {
  const errors = trackErrors(page);
  await page.goto(UI);

  await expect(page.getByText('No log entries yet.')).toBeVisible();
  await expect(page.getByText('0 entries')).toBeVisible();
  expect(errors).toEqual([]);
});
