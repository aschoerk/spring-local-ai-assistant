import { Injectable, inject } from '@angular/core';
import { HttpClient, HttpErrorResponse, HttpHeaders } from '@angular/common/http';
import { firstValueFrom } from 'rxjs';
import {
  AllowlistView,
  ConnectionPayload,
  LlmPayload,
  LlmView,
  ProbeResult,
  ProviderPreset,
  SearchForm,
  SearchTestResult,
  ToolCatalogEntry,
  ToolsView,
} from './models';

/** Thrown for a non-2xx answer; `auth` marks the 401 the page reports separately. */
export class ApiError extends Error {
  constructor(message: string, readonly status: number) {
    super(message);
    this.name = 'ApiError';
  }

  get auth(): boolean {
    return this.status === 401;
  }
}

const TOKEN_KEY = 'apiToken';

/**
 * Thin wrapper around /api/settings and /api/shell.
 *
 * The bearer token lives in localStorage and is attached to every request, exactly as
 * the Alpine settings page did; it is never fetched from the server.
 */
@Injectable({ providedIn: 'root' })
export class SettingsApi {
  private readonly http = inject(HttpClient);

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
      /* storage disabled: the token simply stays in memory */
    }
  }

  private headers(): HttpHeaders {
    const token = this.readToken();
    return token ? new HttpHeaders({ Authorization: 'Bearer ' + token }) : new HttpHeaders();
  }

  private async request<T>(method: string, url: string, body?: unknown): Promise<T> {
    try {
      return await firstValueFrom(
        this.http.request<T>(method, url, {
          headers: this.headers(),
          body: body === undefined ? null : body,
        }),
      );
    } catch (e) {
      if (e instanceof HttpErrorResponse) {
        const error = e.error;
        let detail = '';
        if (typeof error === 'string') {
          detail = error.slice(0, 300);
        } else if (error && typeof error === 'object' && 'error' in error) {
          detail = String((error as { error: unknown }).error);
        }
        throw new ApiError(
          'HTTP ' + e.status + (detail ? ': ' + detail : ''),
          e.status,
        );
      }
      throw e;
    }
  }

  settings(): Promise<LlmView> {
    return this.request('GET', '/api/settings');
  }

  providers(): Promise<ProviderPreset[]> {
    return this.request('GET', '/api/settings/providers');
  }

  tools(): Promise<ToolsView> {
    return this.request('GET', '/api/settings/tools');
  }

  allowlist(): Promise<AllowlistView> {
    return this.request('GET', '/api/shell/allowlist');
  }

  saveLlm(payload: LlmPayload): Promise<LlmView> {
    return this.request('PUT', '/api/settings', payload);
  }

  // ------------------------------------------------------------- connections

  addConnection(payload: ConnectionPayload): Promise<LlmView> {
    return this.request('POST', '/api/settings/connections', payload);
  }

  updateConnection(id: string, payload: ConnectionPayload): Promise<LlmView> {
    return this.request('PUT', '/api/settings/connections/' + encodeURIComponent(id), payload);
  }

  deleteConnection(id: string): Promise<LlmView> {
    return this.request('DELETE', '/api/settings/connections/' + encodeURIComponent(id));
  }

  activateConnection(id: string): Promise<LlmView> {
    return this.request('PUT', '/api/settings/connections/' + encodeURIComponent(id) + '/activate');
  }

  /**
   * Hands over the key an older {@code ai-settings.json} still contains. Returns '' when
   * there is none; the server drops the key from the file either way.
   */
  async takeoverKey(): Promise<string> {
    const data = await this.request<{ apiKey?: string | null }>(
      'POST',
      '/api/settings/keys/takeover',
    );
    return (data?.apiKey || '').trim();
  }

  listModels(payload: LlmPayload): Promise<ProbeResult> {
    return this.request('POST', '/api/settings/models', payload);
  }

  testProvider(payload: LlmPayload): Promise<ProbeResult> {
    return this.request('POST', '/api/settings/test-provider', payload);
  }

  testModel(payload: LlmPayload): Promise<ProbeResult> {
    return this.request('POST', '/api/settings/test-model', payload);
  }

  saveTools(payload: Partial<ToolsView>): Promise<ToolsView> {
    return this.request('PUT', '/api/settings/tools', payload);
  }

  /** Every registered tool, for the per-model switches. */
  toolCatalog(): Promise<ToolCatalogEntry[]> {
    return this.request('GET', '/api/settings/tools/catalog');
  }

  /** Drops this machine's settings file; the shared values apply again. */
  resetHost(): Promise<ToolsView> {
    return this.request('DELETE', '/api/settings/host');
  }

  testSearch(query: string, settings: SearchForm): Promise<SearchTestResult> {
    return this.request('POST', '/api/settings/tools/test-search', { query, settings });
  }

  addAllowlist(prefix: string, scope: 'session' | 'forever' | 'always-ask'): Promise<AllowlistView> {
    return this.request('POST', '/api/shell/allowlist', { prefix, scope });
  }

  removeAllowlist(prefix: string, scope: 'session' | 'forever' | 'always-ask'): Promise<AllowlistView> {
    const q = '?scope=' + encodeURIComponent(scope) + '&prefix=' + encodeURIComponent(prefix);
    return this.request('DELETE', '/api/shell/allowlist' + q);
  }
}
