import { Injectable, inject } from '@angular/core';
import { HttpClient, HttpErrorResponse, HttpHeaders } from '@angular/common/http';
import { firstValueFrom } from 'rxjs';

/** One entry of GET /api/changes. */
export interface ChangedFile {
  path: string;
  status: string;
  existed: boolean;
  capturedAt: string;
}

/** The body of GET /api/changes/diff. */
export interface FileDiff {
  path: string;
  status: string;
  original: string;
  modified: string;
  language: string;
}

const TOKEN_KEY = 'apiToken';

/**
 * Thin wrapper around /api/changes (ChangesController).
 *
 * The bearer token lives in localStorage and is attached to every request, as the
 * Alpine page did; it is never fetched from the server.
 */
@Injectable({ providedIn: 'root' })
export class ChangesApi {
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

  /**
   * Errors carry the server's `error` field when there is one (the controller
   * reports "Not a tracked file: …" that way) and `HTTP <status>` otherwise.
   */
  private async request<T>(method: string, url: string): Promise<T> {
    try {
      return await firstValueFrom(this.http.request<T>(method, url, { headers: this.headers() }));
    } catch (e) {
      if (e instanceof HttpErrorResponse) {
        throw new Error(detailOf(e) || 'HTTP ' + e.status);
      }
      throw e;
    }
  }

  list(): Promise<ChangedFile[]> {
    return this.request<ChangedFile[]>('GET', '/api/changes');
  }

  diff(path: string): Promise<FileDiff> {
    return this.request<FileDiff>('GET', '/api/changes/diff?path=' + encodeURIComponent(path));
  }

  accept(path: string): Promise<unknown> {
    return this.request<unknown>('POST', '/api/changes/accept?path=' + encodeURIComponent(path));
  }

  reset(path: string): Promise<unknown> {
    return this.request<unknown>('POST', '/api/changes/reset?path=' + encodeURIComponent(path));
  }
}

function detailOf(e: HttpErrorResponse): string {
  const body = e.error;
  if (typeof body === 'string') {
    return body.slice(0, 300);
  }
  if (body && typeof body === 'object' && 'error' in body) {
    return String((body as { error: unknown }).error ?? '');
  }
  return '';
}
