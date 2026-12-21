// Shared helpers for the UI tests.
//
// The tests run against the real static files (index.html, llm-log-db.js) served by
// static-server.mjs. The CDN scripts are replaced with the local npm copies so the
// tests work offline, and every /api/* call is answered by an in-memory mock so no
// Java process or real model is needed.
import { readFile } from 'node:fs/promises';
import { fileURLToPath } from 'node:url';
import { resolve } from 'node:path';

const here = fileURLToPath(new URL('.', import.meta.url));
const nodeModules = resolve(here, '..', 'node_modules');

const vendor = {
  'https://cdn.tailwindcss.com': null, // styling only; not needed for behaviour
  'https://cdn.jsdelivr.net/npm/marked@12/marked.min.js':
    resolve(nodeModules, 'marked/lib/marked.umd.js'),
  'https://cdn.jsdelivr.net/npm/dompurify@3/dist/purify.min.js':
    resolve(nodeModules, 'dompurify/dist/purify.min.js'),
  'https://cdn.jsdelivr.net/npm/alpinejs@3.x.x/dist/cdn.min.js':
    resolve(nodeModules, 'alpinejs/dist/cdn.min.js'),
};

/** Replaces the CDN scripts with local copies (or an empty script for Tailwind). */
export async function installCdnRoutes(page) {
  for (const [url, file] of Object.entries(vendor)) {
    await page.route(url, async (route) => {
      if (!file) {
        await route.fulfill({ status: 200, contentType: 'text/javascript', body: '' });
        return;
      }
      const body = await readFile(file);
      await route.fulfill({ status: 200, contentType: 'text/javascript', body });
    });
  }
}

/** The Monaco AMD loader URL that the changes page requests. */
export const MONACO_LOADER_URL =
  'https://cdn.jsdelivr.net/npm/monaco-editor@0.52.2/min/vs/loader.js';

// A stand-in for the Monaco AMD loader. It records what the page asks for and
// returns a fake editor, so the page's own logic can be tested without shipping
// the 10 MB Monaco bundle in node_modules. The real CDN path is asserted
// separately, and a test removes this route to check the failure path.
const monacoStub = `
(function () {
  var calls = {
    config: [], require: [], createDiffEditor: [], createModel: [],
    updateOptions: [], setModel: [], disposed: []
  };
  window.__monaco = calls;
  function req(deps, cb) {
    calls.require.push(deps);
    if (cb) { cb(); }
  }
  req.config = function (cfg) { calls.config.push(cfg); };
  window.require = req;
  window.monaco = {
    editor: {
      createDiffEditor: function (el, options) {
        calls.createDiffEditor.push({
          options: options,
          visible: window.getComputedStyle(el).display !== 'none'
        });
        return {
          updateOptions: function (o) { calls.updateOptions.push(o); },
          setModel: function (m) {
            calls.setModel.push({
              original: m.original ? m.original.value : null,
              modified: m.modified ? m.modified.value : null
            });
          },
          dispose: function () { calls.disposed.push('editor'); }
        };
      },
      createModel: function (value, language) {
        calls.createModel.push({ value: value, language: language });
        return {
          value: value,
          language: language,
          dispose: function () { calls.disposed.push('model'); }
        };
      }
    }
  };
})();
`;

/** Answers the Monaco loader request with the recording stub. */
export async function installMonacoStub(page) {
  await page.route(MONACO_LOADER_URL, (route) =>
    route.fulfill({ status: 200, contentType: 'text/javascript', body: monacoStub }));
}

/** Default SSE frames for a successful answer. */
export function defaultFrames(body) {
  const message = body && body.message ? body.message : 'hello';
  return [
    { event: 'meta', data: { conversationId: 'conv-1', title: message, model: 'mock-model' } },
    { event: 'delta', data: { text: 'Hello ' } },
    { event: 'delta', data: { text: '**world**' } },
    {
      event: 'done',
      data: {
        reply: 'Hello **world**',
        messageId: 101,
        conversationId: 'conv-1',
        title: message,
        model: 'mock-model',
        promptTokens: 12,
        completionTokens: 6,
        cacheReadTokens: 0,
        costUsd: 0.000123,
        costSource: 'estimate',
        media: [],
        toolCalls: [],
        chatPromptTokens: 12,
        chatCompletionTokens: 6,
        chatCostUsd: 0.000123,
      },
    },
  ];
}

/** Serialises frames into an SSE body. */
export function sseBody(frames) {
  return frames
    .map((f) => `event: ${f.event}\ndata: ${JSON.stringify(f.data)}\n\n`)
    .join('');
}

/** Default SSE frames of POST /api/shell-test/run: plan, then a result. */
export function defaultShellTestFrames(body) {
  const command = (body && body.command) || 'ls -la';
  return [
    {
      event: 'plan',
      data: {
        command,
        singleCommand: true,
        suggestedPrefix: command.split(' ')[0],
        prefixCandidates: [command.split(' ')[0]],
        segments: [{ text: command, separator: '' }],
        allowlisted: false,
      },
    },
    { event: 'result', data: { result: 'mock output\n', durationMs: 42 } },
  ];
}

/** Creates the in-memory API state used by the mock. */
export function createState(overrides = {}) {
  return {
    settings: {
      provider: 'custom',
      providerLabel: 'Custom',
      baseUrl: 'http://mock/v1',
      model: 'mock-model',
      models: ['mock-model', 'mock-model-mini'],
      temperature: 0.7,
      apiKeyConfigured: true,
      apiKeyMasked: 'sk-...1234',
      apiKeyRequired: false,
      ...(overrides.settings || {}),
    },
    tools: {
      allowedBasePath: '/tmp/shared',
      allowedBasePathExists: true,
      shellEnabled: true,
      shellTimeoutSeconds: 60,
      shellMaxOutputChars: 20000,
      shellAllowlist: [],
      shellAlwaysAsk: [],
      searchBaseUrl: 'http://localhost:8888',
      searchEnabled: true,
      searchMaxResults: 5,
      searchLanguage: 'en',
      searchCategories: 'general',
      searchTimeoutSeconds: 15,
      searchMaxOutputChars: 6000,
      fetchEnabled: true,
      fetchTimeoutSeconds: 20,
      fetchMaxChars: 30000,
      fetchAllowlist: '',
      fetchDenylist: '',
      ...(overrides.tools || {}),
    },
    allowlist: {
      session: overrides.allowlist?.session || [],
      forever: overrides.allowlist?.forever || [],
      alwaysAsk: overrides.allowlist?.alwaysAsk || [],
    },
    changes: {
      files: overrides.changes?.files || [],
      diffs: overrides.changes?.diffs || {},
    },
    conversations: overrides.conversations || [],
    messages: overrides.messages || {},
    requests: [],
    frames: overrides.frames || defaultFrames,
    streamDelayMs: overrides.streamDelayMs || 0,
    pendingApprovals: overrides.pendingApprovals || [],
    shellTestInfo: {
      shellEnabled: true,
      allowedBasePath: '/tmp/shared',
      allowedBasePathExists: true,
      shellTimeoutSeconds: 60,
      shellMaxOutputChars: 20000,
      approvalTimeoutSeconds: 120,
      shellSandbox: true,
      sandboxAvailable: true,
      configProtectionDisabled: false,
      configDir: '',
      protectedFiles: [],
      persistentAllowlist: [],
      sessionAllowlist: [],
      alwaysAsk: [],
      ...(overrides.shellTestInfo || {}),
    },
    shellTestFrames: overrides.shellTestFrames || defaultShellTestFrames,
    shellTestDelayMs: overrides.shellTestDelayMs || 0,
    pendingRounds: overrides.pendingRounds || [],
    unauthorized: overrides.unauthorized || false,
    nextMessageId: overrides.nextMessageId || 1000,
    nextConversationId: overrides.nextConversationId || 1,
  };
}

function json(route, status, body) {
  return route.fulfill({
    status,
    contentType: 'application/json',
    body: JSON.stringify(body),
  });
}

/**
 * Installs the /api/* mock. Every request is recorded in state.requests as
 * { method, path, body } so tests can assert what the UI sent.
 */
export async function mockApi(page, state) {
  await page.route('**/api/**', async (route) => {
    const request = route.request();
    const url = new URL(request.url());
    const path = url.pathname;
    const method = request.method();
    let body = null;
    try {
      body = request.postDataJSON();
    } catch {
      body = request.postData();
    }
    state.requests.push({ method, path, body, headers: request.headers() });

    if (state.unauthorized) {
      return json(route, 401, { error: 'Missing or invalid API token.' });
    }

    // ---- settings
    if (method === 'GET' && path === '/api/settings') {
      return json(route, 200, state.settings);
    }
    if (method === 'GET' && path === '/api/settings/providers') {
      return json(route, 200, [
        { id: 'custom', label: 'Custom', baseUrl: '', requiresApiKey: false, defaultModel: '' },
        { id: 'openrouter', label: 'OpenRouter', baseUrl: 'https://openrouter.ai/api/v1',
          requiresApiKey: true, defaultModel: 'anthropic/claude-3.5-sonnet' },
      ]);
    }
    if (method === 'GET' && path === '/api/settings/tools') {
      return json(route, 200, state.tools);
    }
    if (method === 'POST' && path === '/api/settings/models') {
      return json(route, 200, {
        ok: true,
        models: state.settings.models,
        modelCount: state.settings.models.length,
        baseUrl: state.settings.baseUrl,
        latencyMs: 5,
      });
    }
    if (method === 'PUT' && path === '/api/settings') {
      const { apiKey, ...rest } = body || {};
      state.settings = {
        ...state.settings,
        ...rest,
        apiKeyConfigured: state.settings.apiKeyConfigured || !!apiKey,
      };
      return json(route, 200, state.settings);
    }
    if (method === 'PUT' && path === '/api/settings/tools') {
      state.tools = { ...state.tools, ...(body || {}) };
      return json(route, 200, state.tools);
    }
    if (method === 'POST' && path === '/api/settings/test-provider') {
      return json(route, 200, {
        ok: true,
        provider: state.settings.provider,
        baseUrl: (body && body.baseUrl) || state.settings.baseUrl,
        latencyMs: 7,
        modelCount: state.settings.models.length,
        models: state.settings.models,
      });
    }
    if (method === 'POST' && path === '/api/settings/test-model') {
      return json(route, 200, {
        ok: true,
        provider: state.settings.provider,
        baseUrl: state.settings.baseUrl,
        model: (body && body.model) || state.settings.model,
        latencyMs: 9,
        reply: 'OK',
      });
    }
    if (method === 'POST' && path === '/api/settings/tools/test-search') {
      return json(route, 200, {
        ok: true,
        latencyMs: 11,
        baseUrl: state.tools.searchBaseUrl,
        preview: '1. Spring Boot — https://example.org/spring',
      });
    }
    if (method === 'GET' && path === '/api/shell/allowlist') {
      return json(route, 200, state.allowlist);
    }
    if (method === 'POST' && path === '/api/shell/allowlist') {
      const prefix = body && body.prefix;
      const scope = (body && body.scope) || 'session';
      if (!prefix || /[|&;<>`$()]/.test(prefix)) {
        return json(route, 400, { error: 'A prefix must be one command part.' });
      }
      if (scope === 'always-ask') {
        state.allowlist.alwaysAsk = [...new Set([...state.allowlist.alwaysAsk, prefix])];
      } else if (scope === 'forever') {
        state.allowlist.forever = [...new Set([...state.allowlist.forever, prefix])];
      } else {
        state.allowlist.session = [...new Set([...state.allowlist.session, prefix])];
      }
      return json(route, 200, state.allowlist);
    }
    if (method === 'DELETE' && path === '/api/shell/allowlist') {
      const prefix = url.searchParams.get('prefix');
      const scope = url.searchParams.get('scope') || 'session';
      const key = scope === 'always-ask' ? 'alwaysAsk' : scope === 'forever' ? 'forever' : 'session';
      state.allowlist[key] = state.allowlist[key].filter((p) => p !== prefix);
      return json(route, 200, state.allowlist);
    }
    if (method === 'PUT' && path === '/api/settings/model') {
      const model = body && body.model;
      if (!model || !state.settings.models.includes(model)) {
        return json(route, 400, { error: `Model '${model}' is not in the list of available models.` });
      }
      state.settings = { ...state.settings, model };
      return json(route, 200, state.settings);
    }

    // ---- conversations
    if (method === 'GET' && path === '/api/conversations') {
      return json(route, 200, state.conversations);
    }
    if (method === 'GET' && /^\/api\/conversations\/[^/]+$/.test(path)) {
      const id = decodeURIComponent(path.split('/').pop());
      const conv = state.conversations.find((c) => c.id === id);
      if (!conv) {
        return json(route, 404, { error: 'not found' });
      }
      return json(route, 200, {
        ...conv,
        messages: state.messages[id] || [],
      });
    }
    if (method === 'PUT' && /^\/api\/conversations\/[^/]+$/.test(path)) {
      const id = decodeURIComponent(path.split('/').pop());
      const conv = state.conversations.find((c) => c.id === id);
      if (!conv) {
        return json(route, 404, { error: 'not found' });
      }
      conv.title = body && body.title;
      return json(route, 200, conv);
    }
    if (method === 'DELETE' && /^\/api\/conversations\/[^/]+$/.test(path)) {
      const id = decodeURIComponent(path.split('/').pop());
      state.conversations = state.conversations.filter((c) => c.id !== id);
      delete state.messages[id];
      return route.fulfill({ status: 204, body: '' });
    }
    if (method === 'GET' && /^\/api\/conversations\/[^/]+\/markdown$/.test(path)) {
      const id = decodeURIComponent(path.split('/')[3]);
      const conv = state.conversations.find((c) => c.id === id);
      if (!conv) {
        return json(route, 404, { error: 'not found' });
      }
      return route.fulfill({
        status: 200,
        contentType: 'text/markdown; charset=utf-8',
        headers: {
          'Content-Disposition': `attachment; filename="${conv.title || 'chat'}.md"`,
        },
        body: `# ${conv.title}\n\nhello\n`,
      });
    }

    // ---- messages
    if (method === 'PUT' && /^\/api\/messages\/[^/]+$/.test(path)) {
      const id = Number(path.split('/').pop());
      const content = body && body.content;
      if (!content || !content.trim()) {
        return json(route, 400, { error: 'Unknown message id or empty content.' });
      }
      for (const list of Object.values(state.messages)) {
        const msg = list.find((m) => m.id === id);
        if (msg) {
          msg.content = content;
          return json(route, 200, { id, content });
        }
      }
      return json(route, 400, { error: 'Unknown message id or empty content.' });
    }

    // ---- chat stream
    if (method === 'POST' && path === '/api/chat/stream') {
      if (state.streamDelayMs) {
        await new Promise((r) => setTimeout(r, state.streamDelayMs));
      }
      const frames = state.frames(body || {});
      // Record the conversation the stream created so the sidebar can list it.
      const meta = frames.find((f) => f.event === 'meta');
      const done = frames.find((f) => f.event === 'done');
      const convId = (done && done.data.conversationId) || (meta && meta.data.conversationId);
      const title = (done && done.data.title) || (meta && meta.data.title) || (body && body.message) || 'chat';
      if (convId && !state.conversations.some((c) => c.id === convId)) {
        state.conversations.unshift({
          id: convId,
          title,
          messageCount: 2,
          costUsd: done && done.data.chatCostUsd != null ? done.data.chatCostUsd : null,
        });
      }
      return route.fulfill({
        status: 200,
        contentType: 'text/event-stream',
        body: sseBody(frames),
      });
    }

    // ---- file changes
    if (method === 'GET' && path === '/api/changes') {
      return json(route, 200, state.changes.files);
    }
    if (method === 'GET' && path === '/api/changes/diff') {
      const file = url.searchParams.get('path');
      const diff = state.changes.diffs[file];
      if (!diff) {
        return json(route, 404, { error: 'Not a tracked file: ' + file });
      }
      return json(route, 200, diff);
    }
    if (method === 'POST' && /^\/api\/changes\/(accept|reset)$/.test(path)) {
      const action = path.split('/').pop();
      const file = url.searchParams.get('path');
      if (!state.changes.files.some((f) => f.path === file)) {
        return json(route, 404, { error: 'Not a tracked file: ' + file });
      }
      state.changes.files = state.changes.files.filter((f) => f.path !== file);
      delete state.changes.diffs[file];
      return json(route, 200, { ok: true, path: file, action });
    }

    // ---- attachments
    if (method === 'POST' && path === '/api/attachments') {
      const id = 'att-' + state.requests.length;
      return json(route, 200, {
        id,
        filename: 'upload.txt',
        mimeType: 'text/plain',
        sizeBytes: 5,
        url: `/api/attachments/${id}`,
      });
    }
    if (method === 'DELETE' && /^\/api\/attachments\/[^/]+$/.test(path)) {
      return route.fulfill({ status: 204, body: '' });
    }

    // ---- shell test page
    if (method === 'GET' && path === '/api/shell-test/info') {
      return json(route, 200, state.shellTestInfo);
    }
    if (method === 'POST' && path === '/api/shell-test/run') {
      if (state.shellTestDelayMs) {
        await new Promise((r) => setTimeout(r, state.shellTestDelayMs));
      }
      return route.fulfill({
        status: 200,
        contentType: 'text/event-stream',
        body: sseBody(state.shellTestFrames(body || {})),
      });
    }

    // ---- shell approval
    if (method === 'GET' && path === '/api/shell/help') {
      return json(route, 200, { text: 'git help text', via: 'man' });
    }
    if (method === 'GET' && path === '/api/shell/approvals') {
      return json(route, 200, state.pendingApprovals || []);
    }
    if (method === 'GET' && path === '/api/rounds') {
      return json(route, 200, state.pendingRounds || []);
    }
    if (method === 'POST' && /^\/api\/shell\/approvals\/[^/]+$/.test(path)) {
      return json(route, 200, { ok: true, decision: body && body.decision });
    }

    return json(route, 404, { error: `unmocked ${method} ${path}` });
  });
}

/** Waits until Alpine has initialised the page (the root component has its data stack). */
export async function waitForApp(page) {
  await page.waitForFunction(() => {
    const root = document.querySelector('[x-data]');
    return !!(root && root._x_dataStack && root._x_dataStack.length);
  });
}

/**
 * Narrows a locator to visible elements. Each message renders both a user and an
 * assistant section (one hidden via x-show), so text can match twice in the DOM.
 */
export function vis(locator) {
  return locator.filter({ visible: true });
}

/** Collects page errors and console errors for assertions. */
export function trackErrors(page) {
  const errors = [];
  page.on('pageerror', (e) => errors.push('pageerror: ' + e.message));
  page.on('console', (msg) => {
    if (msg.type() === 'error') {
      errors.push('console: ' + msg.text());
    }
  });
  return errors;
}
