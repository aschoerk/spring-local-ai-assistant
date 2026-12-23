import { Injectable } from '@angular/core';

/** Response shapes of the chat endpoints (see ChatController, AttachmentController). */

export interface Attachment {
  id: string;
  filename: string;
  mimeType: string;
  sizeBytes: number;
  url: string;
  messageId?: number;
  createdAt?: string;
  hasText?: boolean;
}

export interface ToolCallView {
  id?: string;
  name?: string;
  arguments?: string;
  ok?: boolean;
  result?: string;
  durationMs?: number | null;
}

export interface ConversationSummary {
  id: string;
  title: string;
  messageCount: number;
  costUsd: number | null;
  createdAt?: string;
  updatedAt?: string;
}

export interface StoredMessage {
  id: number;
  role: string;
  content: string;
  model?: string | null;
  promptTokens?: number | null;
  completionTokens?: number | null;
  cacheReadTokens?: number | null;
  costUsd?: number | null;
  attachments?: Attachment[];
  toolCalls?: ToolCallView[];
}

export interface ConversationDetail extends ConversationSummary {
  messages: StoredMessage[];
  promptTokens?: number;
  completionTokens?: number;
  cacheReadTokens?: number;
}

/** One decoded Server-Sent-Event frame of POST /api/chat/stream. */
export interface StreamFrame {
  name: string;
  data: Record<string, unknown>;
}

const TOKEN_KEY = 'apiToken';

/**
 * The HTTP surface of the chat page.
 *
 * Everything goes through fetch() rather than HttpClient: the chat answer streams and
 * has to be read incrementally and aborted, and the Markdown download and the media
 * attachments are read as blobs. Every request carries the bearer token from
 * localStorage, and a 401 is reported to the page so it can show a visible message.
 */
@Injectable({ providedIn: 'root' })
export class ChatApi {
  private unauthorizedHandler: ((body: string) => void) | null = null;

  /** Called once per 401 with the response body, so the page can show a status. */
  onUnauthorized(handler: (body: string) => void): void {
    this.unauthorizedHandler = handler;
  }

  readToken(): string {
    try {
      return (localStorage.getItem(TOKEN_KEY) || '').trim();
    } catch {
      return '';
    }
  }

  writeToken(token: string): void {
    try {
      if (token) {
        localStorage.setItem(TOKEN_KEY, token);
      } else {
        localStorage.removeItem(TOKEN_KEY);
      }
    } catch {
      // storage may be unavailable; the token then only lives in memory
    }
  }

  /** fetch() with the bearer token attached; a 401 is reported to the page. */
  async fetch(url: string, init: RequestInit = {}): Promise<Response> {
    const headers = new Headers(init.headers || {});
    const token = this.readToken();
    if (token) {
      headers.set('Authorization', 'Bearer ' + token);
    }
    const res = await fetch(url, { ...init, headers });
    if (res.status === 401) {
      const body = await res.text().catch(() => '');
      this.unauthorizedHandler?.(body);
    }
    return res;
  }

  /** fetch() + JSON parsing; throws on non-2xx so callers keep their catch blocks. */
  async json<T>(url: string, init: RequestInit = {}): Promise<T> {
    const res = await this.fetch(url, init);
    if (!res.ok) {
      const body = await res.text().catch(() => '');
      const err = new Error('HTTP ' + res.status + (body ? ': ' + body.slice(0, 300) : ''));
      (err as { auth?: boolean }).auth = res.status === 401;
      throw err;
    }
    return (await res.json()) as T;
  }

  /**
   * Queues a message for an answer that is still running. The server's tool loop picks
   * it up before its next tool call, so the user does not have to wait for the answer
   * to end before correcting the model's direction.
   */
  async steer(conversationId: string, message: string): Promise<number> {
    const res = await this.json<{ waiting?: number }>(
      '/api/steer/' + encodeURIComponent(conversationId),
      {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ message }),
      },
    );
    return res.waiting ?? 0;
  }

  /**
   * POST /api/chat/stream and yields the decoded SSE frames.
   *
   * {@code extraHeaders} carries the provider key the browser holds for the connection
   * this message uses ({@code X-Provider-Key}); the server stores no key of its own.
   */
  async *streamChat(
    body: unknown,
    signal: AbortSignal,
    extraHeaders: Record<string, string> = {},
  ): AsyncGenerator<StreamFrame> {
    const res = await this.fetch('/api/chat/stream', {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Accept: 'text/event-stream',
        ...extraHeaders,
      },
      body: JSON.stringify(body),
      signal,
    });
    if (!res.ok) {
      const detail = await res.text().catch(() => '');
      throw new Error('HTTP ' + res.status + (detail ? ': ' + detail.slice(0, 300) : ''));
    }
    if (!res.body) {
      throw new Error('this browser cannot read the response stream');
    }
    for await (const frame of sseFrames(res.body.getReader())) {
      yield frame;
    }
  }
}

/** Splits the response stream into `event:`/`data:` frames. */
async function* sseFrames(
  reader: ReadableStreamDefaultReader<Uint8Array>,
): AsyncGenerator<StreamFrame> {
  const decoder = new TextDecoder();
  let buffer = '';
  for (;;) {
    const { value, done } = await reader.read();
    if (done) break;
    buffer += decoder.decode(value, { stream: true });
    let cut: number;
    while ((cut = buffer.indexOf('\n\n')) >= 0) {
      const frame = parseFrame(buffer.slice(0, cut));
      buffer = buffer.slice(cut + 2);
      if (frame) {
        yield frame;
      }
    }
  }
  buffer += decoder.decode();
  const rest = buffer.trim() ? parseFrame(buffer) : null;
  if (rest) {
    yield rest;
  }
}

function parseFrame(frame: string): StreamFrame | null {
  let name = 'message';
  const dataLines: string[] = [];
  for (const line of frame.split('\n')) {
    if (line.startsWith('event:')) {
      name = line.slice(6).trim();
    } else if (line.startsWith('data:')) {
      dataLines.push(line.slice(5).replace(/^ /, ''));
    }
  }
  if (dataLines.length === 0) {
    return null;
  }
  try {
    return { name, data: JSON.parse(dataLines.join('\n')) as Record<string, unknown> };
  } catch {
    return null;
  }
}
