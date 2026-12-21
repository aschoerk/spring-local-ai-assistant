/**
 * Helpers for the browser-side parts of the LLM log page: the IndexedDB log script
 * (`/llm-log-db.js`, the same file the Alpine chat page loads) and the Markdown
 * renderer (marked + DOMPurify from the CDN, as the chat page uses them).
 *
 * Both are loaded on demand, so the settings page does not pull them in.
 */

const scripts = new Map<string, Promise<void>>();

/** Loads a script once and resolves when it has run; rejects when it fails to load. */
export function loadScript(src: string): Promise<void> {
  const pending = scripts.get(src);
  if (pending) {
    return pending;
  }
  const promise = new Promise<void>((resolve, reject) => {
    const existing = document.querySelector<HTMLScriptElement>(`script[data-src="${src}"]`);
    if (existing) {
      existing.addEventListener('load', () => resolve());
      existing.addEventListener('error', () => reject(new Error('Could not load ' + src)));
      return;
    }
    const el = document.createElement('script');
    el.src = src;
    el.async = true;
    el.dataset['src'] = src;
    el.addEventListener('load', () => resolve());
    el.addEventListener('error', () => reject(new Error('Could not load ' + src)));
    document.head.appendChild(el);
  });
  scripts.set(src, promise);
  return promise;
}

export const MARKED_URL = 'https://cdn.jsdelivr.net/npm/marked@12/marked.min.js';
export const PURIFY_URL = 'https://cdn.jsdelivr.net/npm/dompurify@3/dist/purify.min.js';

/**
 * Renders Markdown to sanitised HTML. Without the CDN libraries the text is escaped and
 * line breaks become <br>, so the result is always safe to bind with innerHTML.
 */
export async function renderMarkdown(text: string): Promise<string> {
  if (!text) {
    return '';
  }
  await Promise.allSettled([loadScript(MARKED_URL), loadScript(PURIFY_URL)]);
  const marked = (window as unknown as { marked?: { parse(src: string, opts: object): string } }).marked;
  const purify = (window as unknown as { DOMPurify?: { sanitize(html: string, opts: object): string } })
    .DOMPurify;
  if (marked && purify) {
    const html = marked.parse(text, { gfm: true, breaks: true });
    return purify.sanitize(html, { USE_PROFILES: { html: true } });
  }
  if (marked) {
    // No sanitiser available: escaping is the only safe fallback.
    return escapeHtml(text).replace(/\n/g, '<br>');
  }
  return escapeHtml(text).replace(/\n/g, '<br>');
}

function escapeHtml(text: string): string {
  return String(text).replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
}

/**
 * Renders Markdown synchronously, for templates that re-render on every streamed delta.
 *
 * The CDN libraries are loaded once up front with {@link prepareMarkdown}; until they
 * have arrived the text is escaped and line breaks become <br>, so the result is always
 * safe to bind with innerHTML. Callers that render the same text repeatedly should cache
 * the result themselves.
 */
export function renderMarkdownSync(text: string): string {
  if (!text) {
    return '';
  }
  const marked = (window as unknown as { marked?: { parse(src: string, opts: object): string } })
    .marked;
  const purify = (window as unknown as { DOMPurify?: { sanitize(html: string, opts: object): string } })
    .DOMPurify;
  if (marked) {
    const html = marked.parse(text, { gfm: true, breaks: true });
    return purify ? purify.sanitize(html, { USE_PROFILES: { html: true } }) : escapeHtml(text).replace(/\n/g, '<br>');
  }
  return escapeHtml(text).replace(/\n/g, '<br>');
}

/** Loads marked and DOMPurify so {@link renderMarkdownSync} can render. Never rejects. */
export async function prepareMarkdown(): Promise<void> {
  await Promise.allSettled([loadScript(MARKED_URL), loadScript(PURIFY_URL)]);
}

/** The IndexedDB API that `static/llm-log-db.js` puts on `window.LlmLog`. */
export interface LlmLogApi {
  MAX_BYTES: number;
  record(entry: LlmLogEntry): Promise<number>;
  list(options?: { limit?: number; beforeTs?: number }): Promise<LlmLogEntry[]>;
  remove(id: number): Promise<void>;
  clear(): Promise<void>;
  usage(): Promise<LogUsage>;
}

export interface LogUsage {
  bytes: number;
  count: number;
  maxBytes: number;
}

export interface LlmLogEntry {
  id?: number;
  ts?: number;
  status?: string;
  durationMs?: number | null;
  model?: string;
  provider?: string;
  baseUrl?: string;
  temperature?: number;
  conversationId?: string;
  request?: LogRequest;
  response?: LogResponse;
  size?: number;
}

export interface LogRequest {
  message?: string;
  method?: string;
  url?: string;
  headers?: unknown;
  rounds?: LogRound[];
  [key: string]: unknown;
}

export interface LogRound {
  round?: number;
  method?: string;
  url?: string;
  headers?: unknown;
  body?: { input?: LogInputItem[]; [key: string]: unknown };
  [key: string]: unknown;
}

export interface LogInputItem {
  type?: string;
  role?: string;
  name?: string;
  call_id?: string;
  arguments?: string;
  output?: string;
  content?: unknown;
}

export interface LogTool {
  id?: string;
  name?: string;
  arguments?: string;
  ok?: boolean;
  result?: string;
  durationMs?: number | null;
}

export interface LogRaw {
  round?: number;
  text?: string;
  truncated?: boolean;
}

export interface LogResponse {
  content?: string;
  thinking?: string;
  error?: string;
  status?: number | null;
  headers?: unknown;
  usage?: unknown;
  tools?: LogTool[];
  raw?: LogRaw[];
}

/** Loads `/llm-log-db.js` and returns the `window.LlmLog` API it defines. */
export async function loadLlmLog(): Promise<LlmLogApi> {
  const existing = (window as unknown as { LlmLog?: LlmLogApi }).LlmLog;
  if (existing) {
    return existing;
  }
  await loadScript('/llm-log-db.js');
  const api = (window as unknown as { LlmLog?: LlmLogApi }).LlmLog;
  if (!api) {
    throw new Error('llm-log-db.js did not define window.LlmLog.');
  }
  return api;
}
