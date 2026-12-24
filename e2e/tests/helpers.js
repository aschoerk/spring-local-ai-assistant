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
  'https://cdn.jsdelivr.net/npm/marked@12/marked.min.js':
    resolve(nodeModules, 'marked/lib/marked.umd.js'),
  'https://cdn.jsdelivr.net/npm/dompurify@3/dist/purify.min.js':
    resolve(nodeModules, 'dompurify/dist/purify.min.js'),
};

/** Replaces the CDN scripts (marked, DOMPurify) with local copies. */
export async function installCdnRoutes(page) {
  for (const [url, file] of Object.entries(vendor)) {
    await page.route(url, async (route) => {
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
    updateOptions: [], setModel: [], revealFirstDiff: [], disposed: []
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
        var diffListeners = [];
        return {
          updateOptions: function (o) { calls.updateOptions.push(o); },
          setModel: function (m) {
            calls.setModel.push({
              original: m.original ? m.original.value : null,
              modified: m.modified ? m.modified.value : null
            });
            // Monaco computes the diff of the new models and then fires
            // onDidUpdateDiff; the page scrolls to the first change on that.
            diffListeners.forEach(function (l) { l(); });
          },
          onDidUpdateDiff: function (listener) {
            diffListeners.push(listener);
            return { dispose: function () {} };
          },
          revealFirstDiff: function () {
            calls.revealFirstDiff.push(calls.setModel.length);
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
      activeConnection: 'default',
      connections: [
        {
          id: 'default',
          label: 'Custom',
          provider: 'custom',
          providerLabel: 'Custom',
          baseUrl: 'http://mock/v1',
          model: 'mock-model',
          models: ['mock-model', 'mock-model-mini'],
          requiresApiKey: false,
        },
      ],
      ...(overrides.settings || {}),
    },
    /** Modalities and price per model id, as POST /api/settings/models reports them. */
    modelDetails: overrides.modelDetails || {},
    /** The key an old ai-settings.json still holds; handed over once by the takeover call. */
    legacyKey: overrides.legacyKey || '',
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
      maxToolRounds: 12,
      mavenTimeoutSeconds: 600,
      playwrightTimeoutSeconds: 300,
      angularTimeoutSeconds: 600,
      host: {
        id: 'testhost',
        file: '/tmp/host-settings.testhost.json',
        available: true,
        exists: false,
        overriddenKeys: [],
      },
      machineKeys: [
        'allowedBasePath',
        'searchBaseUrl',
        'shellEnabled',
        'shellTimeoutSeconds',
        'mavenTimeoutSeconds',
        'playwrightTimeoutSeconds',
        'angularTimeoutSeconds',
        'shellAllowlist',
      ],
      ...(overrides.tools || {}),
    },
    /** Every registered tool, for the per-model switches on the settings page. */
    toolCatalog: overrides.toolCatalog || [
      { name: 'runShellCommand', description: 'Run a shell command', enabledGlobally: true },
      { name: 'webSearch', description: 'Search the web', enabledGlobally: true },
      { name: 'fetchUrl', description: 'Fetch a web page', enabledGlobally: true },
    ],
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
 * The settings view the server returns: the flat fields describe the active connection,
 * and the whole list travels along so the settings page can show every connection.
 */
function settingsView(state) {
  const conns = state.settings.connections || [];
  const active = conns.find((c) => c.id === state.settings.activeConnection) || conns[0];
  if (!active) {
    return state.settings;
  }
  return {
    ...state.settings,
    provider: active.provider,
    providerLabel: active.providerLabel,
    baseUrl: active.baseUrl,
    model: active.model,
    models: active.models,
    apiKeyRequired: active.requiresApiKey,
    connections: conns,
  };
}

/** "Local Ollama" -> "local-ollama"; the server derives a new connection's id this way. */
function slugify(text) {
  return (
    String(text || 'connection')
      .trim()
      .toLowerCase()
      .replace(/[^a-z0-9]+/g, '-')
      .replace(/^-+|-+$/g, '') || 'connection'
  );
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
      return json(route, 200, settingsView(state));
    }
    if (method === 'GET' && path === '/api/settings/connections') {
      return json(route, 200, state.settings.connections || []);
    }
    if (method === 'POST' && path === '/api/settings/keys/takeover') {
      // The key of an old settings file is handed over once and then dropped.
      const key = state.legacyKey || null;
      state.legacyKey = '';
      return json(route, 200, { apiKey: key });
    }
    if (method === 'POST' && path === '/api/settings/connections') {
      const body2 = body || {};
      const label = body2.label || body2.provider || 'Connection';
      const id = slugify(label);
      if ((state.settings.connections || []).some((c) => c.id === id)) {
        return json(route, 400, { error: `A connection with id '${id}' already exists.` });
      }
      const conn = {
        id,
        label,
        provider: body2.provider,
        providerLabel: body2.provider === 'openrouter' ? 'OpenRouter' : 'Custom',
        baseUrl: body2.baseUrl || '',
        model: body2.model || '',
        models: body2.models || (body2.model ? [body2.model] : []),
        requiresApiKey: body2.provider === 'openrouter',
        defaults: body2.defaults || { temperature: body2.temperature ?? null },
        modelSettings: body2.modelSettings || {},
      };
      state.settings = {
        ...state.settings,
        temperature: body2.temperature ?? state.settings.temperature,
        connections: [...(state.settings.connections || []), conn],
      };
      return json(route, 200, settingsView(state));
    }
    if (method === 'PUT' && /^\/api\/settings\/connections\/[^/]+$/.test(path)) {
      const id = decodeURIComponent(path.split('/').pop());
      const conns = state.settings.connections || [];
      const existing = conns.find((c) => c.id === id);
      if (!existing) {
        return json(route, 400, { error: `Unknown connection '${id}'.` });
      }
      const body2 = body || {};
      const updated = {
        ...existing,
        label: body2.label || existing.label,
        provider: body2.provider || existing.provider,
        providerLabel: body2.provider === 'openrouter' ? 'OpenRouter' : existing.providerLabel,
        baseUrl: body2.baseUrl || existing.baseUrl,
        model: body2.model || existing.model,
        models: body2.models || existing.models,
        requiresApiKey:
          (body2.provider || existing.provider) === 'openrouter',
        // The per-model layers travel with the connection and survive a reload.
        defaults: body2.defaults ?? existing.defaults ?? {
          temperature: body2.temperature ?? null,
        },
        modelSettings: body2.modelSettings ?? existing.modelSettings ?? {},
      };
      state.settings = {
        ...state.settings,
        temperature: body2.temperature ?? state.settings.temperature,
        connections: conns.map((c) => (c.id === id ? updated : c)),
      };
      return json(route, 200, settingsView(state));
    }
    if (method === 'DELETE' && /^\/api\/settings\/connections\/[^/]+$/.test(path)) {
      const id = decodeURIComponent(path.split('/').pop());
      const conns = state.settings.connections || [];
      if (conns.length <= 1) {
        return json(route, 400, { error: 'The last connection cannot be deleted.' });
      }
      const remaining = conns.filter((c) => c.id !== id);
      state.settings = {
        ...state.settings,
        connections: remaining,
        activeConnection:
          state.settings.activeConnection === id
            ? remaining[0].id
            : state.settings.activeConnection,
      };
      return json(route, 200, settingsView(state));
    }
    if (method === 'PUT' && /^\/api\/settings\/connections\/[^/]+\/activate$/.test(path)) {
      const id = decodeURIComponent(path.split('/')[4]);
      const conns = state.settings.connections || [];
      if (!conns.some((c) => c.id === id)) {
        return json(route, 400, { error: `Unknown connection '${id}'.` });
      }
      state.settings = { ...state.settings, activeConnection: id };
      return json(route, 200, settingsView(state));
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
    if (method === 'GET' && path === '/api/settings/tools/catalog') {
      return json(route, 200, state.toolCatalog);
    }
    if (method === 'DELETE' && path === '/api/settings/host') {
      // Dropping this machine's file: the shared values apply again.
      state.tools = {
        ...state.tools,
        host: { ...state.tools.host, exists: false, overriddenKeys: [] },
      };
      return json(route, 200, state.tools);
    }
    if (method === 'POST' && path === '/api/settings/models') {
      return json(route, 200, {
        ok: true,
        models: state.settings.models,
        modelCount: state.settings.models.length,
        details: state.modelDetails,
        baseUrl: state.settings.baseUrl,
        latencyMs: 5,
      });
    }
    if (method === 'PUT' && path === '/api/settings') {
      // The flat update changes the active connection; the key is validated, not stored.
      const { apiKey, ...rest } = body || {};
      const conns = (state.settings.connections || []).map((c) =>
        c.id === state.settings.activeConnection ? { ...c, ...rest } : c,
      );
      state.settings = {
        ...state.settings,
        connections: conns,
        apiKeyConfigured: state.settings.apiKeyConfigured || !!apiKey,
      };
      return json(route, 200, settingsView(state));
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
      const connectionId = (body && body.connection) || state.settings.activeConnection;
      const conns = state.settings.connections || [];
      const conn = conns.find((c) => c.id === connectionId);
      if (!conn) {
        return json(route, 400, { error: `Unknown connection '${connectionId}'.` });
      }
      if (!model || !conn.models.includes(model)) {
        return json(route, 400, { error: `Model '${model}' is not in the list of available models.` });
      }
      state.settings = {
        ...state.settings,
        activeConnection: conn.id,
        connections: conns.map((c) => (c.id === conn.id ? { ...c, model } : c)),
      };
      return json(route, 200, settingsView(state));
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
    if (method === 'POST' && /^\/api\/rounds\/[^/]+$/.test(path)) {
      return json(route, 200, { ok: true, decision: (body && body.decision) || 'STOP' });
    }
    if (method === 'POST' && /^\/api\/shell\/approvals\/[^/]+$/.test(path)) {
      return json(route, 200, { ok: true, decision: body && body.decision });
    }

    return json(route, 404, { error: `unmocked ${method} ${path}` });
  });
}

/** Waits until the Angular chat page has rendered its first view. */
export async function waitForApp(page) {
  await page.waitForSelector('app-chat-page #messages');
}

/**
 * Narrows a locator to visible elements. Kept for the specs that narrow a locator to
 * what the user can see; the Angular page renders only the visible branch of a message.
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
