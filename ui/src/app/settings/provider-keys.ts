import { Injectable } from '@angular/core';

const KEYS_KEY = 'providerKeys';

/**
 * The LLM API keys, kept in this browser only.
 *
 * The server stores no key. Every request that talks to a provider carries the key of the
 * connection it uses — in the body of the settings/probe calls and in the
 * {@code X-Provider-Key} header of the chat calls — so a key never lands in
 * {@code ai-settings.json} and another browser has to enter its own.
 *
 * Keys are kept per connection id, so several connections can each have their own.
 */
@Injectable({ providedIn: 'root' })
export class ProviderKeys {
  private readAll(): Record<string, string> {
    try {
      const raw = localStorage.getItem(KEYS_KEY);
      if (!raw) return {};
      const parsed = JSON.parse(raw) as unknown;
      if (!parsed || typeof parsed !== 'object') return {};
      const out: Record<string, string> = {};
      for (const [id, value] of Object.entries(parsed as Record<string, unknown>)) {
        if (typeof value === 'string' && value.trim()) {
          out[id] = value.trim();
        }
      }
      return out;
    } catch {
      return {};
    }
  }

  private writeAll(all: Record<string, string>): void {
    try {
      if (Object.keys(all).length === 0) {
        localStorage.removeItem(KEYS_KEY);
      } else {
        localStorage.setItem(KEYS_KEY, JSON.stringify(all));
      }
    } catch {
      // storage may be unavailable; the key then only lives in memory
    }
  }

  /** The key stored for a connection, '' when there is none. */
  get(connectionId: string): string {
    if (!connectionId) return '';
    return this.readAll()[connectionId] || '';
  }

  set(connectionId: string, key: string): void {
    if (!connectionId) return;
    const all = this.readAll();
    const trimmed = (key || '').trim();
    if (trimmed) {
      all[connectionId] = trimmed;
    } else {
      delete all[connectionId];
    }
    this.writeAll(all);
  }

  remove(connectionId: string): void {
    this.set(connectionId, '');
  }

  has(connectionId: string): boolean {
    return this.get(connectionId) !== '';
  }

  /** "sk-or-v1…c0ffee" — enough to identify a key, not enough to use it. */
  static mask(key: string): string {
    const trimmed = (key || '').trim();
    if (!trimmed) return '';
    if (trimmed.length <= 12) return '***';
    return trimmed.slice(0, 6) + '…' + trimmed.slice(-4);
  }
}
