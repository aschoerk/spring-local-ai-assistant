import { Injectable, inject } from '@angular/core';
import { HttpClient, HttpErrorResponse, HttpHeaders } from '@angular/common/http';
import { firstValueFrom } from 'rxjs';

/** The body of GET /api/shell-test/info. */
export interface ShellTestInfo {
  shellEnabled: boolean;
  allowedBasePath: string;
  allowedBasePathExists: boolean;
  shellTimeoutSeconds: number;
  shellMaxOutputChars: number;
  approvalTimeoutSeconds: number;
  shellSandbox: boolean;
  sandboxAvailable: boolean;
  configProtectionDisabled: boolean;
  configDir: string;
  protectedFiles: string[];
  persistentAllowlist: string[];
  sessionAllowlist: string[];
  alwaysAsk: string[];
}

/** The `plan` event: what the tool will do with the command. */
export interface RunPlan {
  command: string;
  singleCommand: boolean;
  suggestedPrefix: string;
  prefixCandidates: string[];
  segments: { text: string; separator: string }[];
  allowlisted: boolean;
}

/** The `shell-approval` event: the command wants to run without a timeout. */
export interface ShellApprovalPayload {
  id: string;
  command: string;
  segment?: string;
  separator?: string;
  prefix?: string;
  prefixes?: string[];
  timeoutSeconds?: number;
}

/** One frame of POST /api/shell-test/run, after decoding. */
export type RunEvent =
  | { type: 'plan'; plan: RunPlan }
  | { type: 'shell-approval'; approval: ShellApprovalPayload }
  | { type: 'result'; result: string; durationMs: number | null }
  | { type: 'error'; message: string };

const TOKEN_KEY = 'apiToken';

/**
 * Thin wrapper around /api/shell-test and the approval endpoint it shares with the
 * chat UI.
 *
 * The Alpine page this replaces sent its requests without the bearer token, so it
 * answered 401 whenever a token was configured; every request here carries it.
 */
@Injectable({ providedIn: 'root' })
export class ShellTestApi {
  private readonly http = inject(HttpClient);

  readToken(): string {
    try {
      return (localStorage.getItem(TOKEN_KEY) || '').trim();
    } catch {
      return '';
    }
  }

  private headers(): HttpHeaders {
    const token = this.readToken();
    return token ? new HttpHeaders({ Authorization: 'Bearer ' + token }) : new HttpHeaders();
  }

  async info(): Promise<ShellTestInfo> {
    try {
      return await firstValueFrom(
        this.http.get<ShellTestInfo>('/api/shell-test/info', { headers: this.headers() }),
      );
    } catch (e) {
      if (e instanceof HttpErrorResponse) {
        const body = e.error;
        const detail =
          body && typeof body === 'object' && 'error' in body
            ? String((body as { error: unknown }).error ?? '')
            : '';
        throw new Error('HTTP ' + e.status + (detail ? ': ' + detail : ''));
      }
      throw e;
    }
  }

  /**
   * Runs a command and yields the decoded SSE frames.
   *
   * This one goes through fetch rather than HttpClient: the run is a POST whose
   * answer streams, and the page needs to read it incrementally and abort it.
   */
  async *run(
    command: string,
    workingDirectory: string,
    signal: AbortSignal,
  ): AsyncGenerator<RunEvent> {
    const headers: Record<string, string> = {
      'Content-Type': 'application/json',
      Accept: 'text/event-stream',
    };
    const token = this.readToken();
    if (token) {
      headers['Authorization'] = 'Bearer ' + token;
    }
    const res = await fetch('/api/shell-test/run', {
      method: 'POST',
      headers,
      body: JSON.stringify({ command, workingDirectory }),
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
      const event = toRunEvent(frame.name, frame.data);
      if (event) {
        yield event;
      }
    }
  }

  async answerApproval(
    id: string,
    decision: string,
    prefix: string | null,
  ): Promise<void> {
    try {
      await firstValueFrom(
        this.http.post(
          '/api/shell/approvals/' + encodeURIComponent(id),
          { decision, prefix },
          { headers: this.headers() },
        ),
      );
    } catch (e) {
      if (e instanceof HttpErrorResponse) {
        throw new Error('HTTP ' + e.status);
      }
      throw e;
    }
  }
}

interface SseFrame {
  name: string;
  data: unknown;
}

/** Splits the response stream into `event:`/`data:` frames. */
async function* sseFrames(
  reader: ReadableStreamDefaultReader<Uint8Array>,
): AsyncGenerator<SseFrame> {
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

function parseFrame(frame: string): SseFrame | null {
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
    return { name, data: JSON.parse(dataLines.join('\n')) };
  } catch {
    return null;
  }
}

function toRunEvent(name: string, data: unknown): RunEvent | null {
  const payload = (data ?? {}) as Record<string, unknown>;
  switch (name) {
    case 'plan':
      return { type: 'plan', plan: payload as unknown as RunPlan };
    case 'shell-approval':
      return { type: 'shell-approval', approval: payload as unknown as ShellApprovalPayload };
    case 'result':
      return {
        type: 'result',
        result: String(payload['result'] ?? ''),
        durationMs: typeof payload['durationMs'] === 'number' ? payload['durationMs'] : null,
      };
    case 'error':
      return { type: 'error', message: String(payload['message'] ?? 'unknown error') };
    default:
      return null;
  }
}
