import { ChangeDetectionStrategy, Component, OnInit, computed, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import {
  LlmLogApi,
  LlmLogEntry,
  LogInputItem,
  LogRound,
  LogUsage,
  loadLlmLog,
  renderMarkdown,
} from './browser';

/** An entry as the page shows it: the stored record plus the panel state. */
interface Row extends LlmLogEntry {
  open: boolean;
  rounds: UiRound[];
  raws: UiRaw[];
  tools: UiTool[];
}

interface UiRound extends LogRound {
  open: boolean;
  items: UiInputItem[];
}

interface UiRaw {
  round?: number;
  text: string;
  truncated?: boolean;
  open: boolean;
}

interface UiTool {
  id?: string;
  name?: string;
  arguments?: string;
  ok?: boolean;
  result?: string;
  durationMs?: number | null;
  open: boolean;
}

interface UiInputItem {
  kind: string;
  label: string;
  chars: number;
  preview: string;
}

const EMPTY_USAGE: LogUsage = { bytes: 0, count: 0, maxBytes: 50 * 1024 * 1024 };

@Component({
  selector: 'app-llm-log-page',
  imports: [FormsModule],
  changeDetection: ChangeDetectionStrategy.OnPush,
  templateUrl: './llm-log-page.html',
})
export class LlmLogPage implements OnInit {
  readonly entries = signal<Row[]>([]);
  readonly filter = signal('');
  readonly error = signal('');
  readonly usage = signal<LogUsage>(EMPTY_USAGE);
  readonly hasMore = signal(false);
  readonly loading = signal(false);

  /** Rendered Markdown per entry id, filled in after a reload. */
  private readonly rendered = new Map<number, string>();

  private log: LlmLogApi | null = null;
  private readonly pageSize = 100;

  readonly filtered = computed(() => {
    const needle = this.filter().trim().toLowerCase();
    const rows = this.entries();
    if (!needle) {
      return rows;
    }
    return rows.filter((e) => {
      const haystack = [
        e.model,
        e.conversationId,
        e.request?.message,
        e.response?.content,
        e.response?.thinking,
      ]
        .filter(Boolean)
        .join('\n')
        .toLowerCase();
      return haystack.includes(needle);
    });
  });

  readonly usagePercent = computed(() => {
    const u = this.usage();
    if (!u.maxBytes) {
      return 0;
    }
    return Math.min(100, Math.round((u.bytes / u.maxBytes) * 100));
  });

  async ngOnInit(): Promise<void> {
    try {
      this.log = await loadLlmLog();
    } catch (e) {
      this.error.set('Could not read the log: ' + message(e));
      return;
    }
    await this.reload();
  }

  async reload(): Promise<void> {
    if (!this.log) {
      return;
    }
    this.error.set('');
    this.loading.set(true);
    try {
      const list = await this.log.list({ limit: this.pageSize });
      this.rendered.clear();
      const rows = list.map((e) => toRow(e));
      this.entries.set(rows);
      this.hasMore.set(rows.length >= this.pageSize);
      this.usage.set(await this.log.usage());
      await this.renderAll(rows);
    } catch (e) {
      this.error.set('Could not read the log: ' + message(e));
    } finally {
      this.loading.set(false);
    }
  }

  async loadMore(): Promise<void> {
    if (!this.log || this.entries().length === 0) {
      return;
    }
    const oldest = this.entries()[this.entries().length - 1].ts;
    this.loading.set(true);
    try {
      const more = await this.log.list({ limit: this.pageSize, beforeTs: oldest });
      const rows = more.map((e) => toRow(e));
      this.entries.update((list) => list.concat(rows));
      this.hasMore.set(rows.length >= this.pageSize);
      await this.renderAll(rows);
    } catch (e) {
      this.error.set('Could not load more: ' + message(e));
    } finally {
      this.loading.set(false);
    }
  }

  async clearAll(): Promise<void> {
    if (!this.log) {
      return;
    }
    if (!confirm('Delete all stored LLM communication from this browser?')) {
      return;
    }
    try {
      await this.log.clear();
      await this.reload();
    } catch (e) {
      this.error.set('Could not clear the log: ' + message(e));
    }
  }

  async removeEntry(entry: Row): Promise<void> {
    if (!this.log || entry.id == null) {
      return;
    }
    try {
      await this.log.remove(entry.id);
      this.entries.update((list) => list.filter((e) => e.id !== entry.id));
      this.usage.set(await this.log.usage());
    } catch (e) {
      this.error.set('Could not delete the entry: ' + message(e));
    }
  }

  toggle(entry: Row): void {
    this.entries.update((list) =>
      list.map((e) => (e.id === entry.id ? { ...e, open: !e.open } : e)),
    );
  }

  toggleRound(entry: Row, round: UiRound): void {
    this.entries.update((list) =>
      list.map((e) =>
        e.id === entry.id
          ? { ...e, rounds: e.rounds.map((r) => (r === round ? { ...r, open: !r.open } : r)) }
          : e,
      ),
    );
  }

  toggleRaw(entry: Row, raw: UiRaw): void {
    this.entries.update((list) =>
      list.map((e) =>
        e.id === entry.id
          ? { ...e, raws: e.raws.map((r) => (r === raw ? { ...r, open: !r.open } : r)) }
          : e,
      ),
    );
  }

  toggleTool(entry: Row, tool: UiTool): void {
    this.entries.update((list) =>
      list.map((e) =>
        e.id === entry.id
          ? { ...e, tools: e.tools.map((t) => (t === tool ? { ...t, open: !t.open } : t)) }
          : e,
      ),
    );
  }

  // --------------------------------------------------------------- rendering

  markdownFor(entry: Row): string {
    return entry.id == null ? '' : (this.rendered.get(entry.id) ?? '');
  }

  private async renderAll(rows: Row[]): Promise<void> {
    for (const row of rows) {
      const text = row.response?.content;
      if (row.id != null && text) {
        this.rendered.set(row.id, await renderMarkdown(text));
      }
    }
    // Re-read the entries so the OnPush view sees the rendered HTML.
    this.entries.update((list) => list.slice());
  }

  // ------------------------------------------------------------- formatting

  usageLabel(): string {
    const u = this.usage();
    return `${this.formatBytes(u.bytes)} of ${this.formatBytes(u.maxBytes)} used · ${u.count} entries`;
  }

  formatBytes(bytes: number): string {
    const n = Number(bytes) || 0;
    if (n < 1024) {
      return n + ' B';
    }
    if (n < 1024 * 1024) {
      return (n / 1024).toFixed(1) + ' KB';
    }
    return (n / (1024 * 1024)).toFixed(2) + ' MB';
  }

  formatTime(ts?: number): string {
    if (!ts) {
      return '';
    }
    const d = new Date(ts);
    return d.toLocaleDateString() + ' ' + d.toLocaleTimeString();
  }

  pretty(value: unknown): string {
    if (value === null || value === undefined) {
      return '';
    }
    try {
      return JSON.stringify(value, null, 2);
    } catch {
      return String(value);
    }
  }

  /** The request without the (large) provider payloads, which have their own panel. */
  requestSummary(request: unknown): string {
    if (!request || typeof request !== 'object') {
      return this.pretty(request);
    }
    const copy: Record<string, unknown> = { ...(request as Record<string, unknown>) };
    delete copy['rounds'];
    return this.pretty(copy);
  }

  /**
   * The full result of one tool call: the complete output the model received is stored
   * as a function_call_output item in the next provider request. The tool-result event
   * only carries a preview, so prefer the function_call_output and fall back to it.
   */
  fullToolResult(entry: Row, tool: UiTool): string {
    for (const round of entry.request?.rounds || []) {
      const input = round?.body?.input;
      if (!Array.isArray(input)) {
        continue;
      }
      for (const item of input) {
        if (item?.type === 'function_call_output' && tool.id && item.call_id === tool.id) {
          return item.output || '';
        }
      }
    }
    return tool.result || '';
  }
}

function toRow(entry: LlmLogEntry): Row {
  const rounds: UiRound[] = (entry.request?.rounds || []).map((round) => ({
    ...round,
    open: false,
    items: inputItemsOf(round),
  }));
  const raws: UiRaw[] = (entry.response?.raw || []).map((raw) => ({
    round: raw.round,
    text: raw.text || '',
    truncated: raw.truncated,
    open: false,
  }));
  const tools: UiTool[] = (entry.response?.tools || []).map((tool) => ({
    id: tool.id,
    name: tool.name,
    arguments: tool.arguments,
    ok: tool.ok,
    result: tool.result,
    durationMs: tool.durationMs,
    open: tool.ok === false,
  }));
  return { ...entry, open: false, rounds, raws, tools };
}

function inputItemsOf(round: LogRound): UiInputItem[] {
  const input = round?.body?.input;
  if (!Array.isArray(input)) {
    return [];
  }
  return input.map((item: LogInputItem) => {
    const kind = item.type || 'message';
    let label: string;
    let text: string;
    if (kind === 'function_call') {
      label = 'function_call · ' + (item.name || '?');
      text = item.arguments || '';
    } else if (kind === 'function_call_output') {
      label = 'function_call_output · ' + (item.call_id || '?');
      text = item.output || '';
    } else {
      label = item.role || 'message';
      text = typeof item.content === 'string' ? item.content : JSON.stringify(item.content);
    }
    const chars = (text || '').length;
    const preview = chars > 1500 ? text.slice(0, 1500) + '\n… (' + chars + ' chars)' : text;
    return { kind, label, chars, preview };
  });
}

function message(e: unknown): string {
  return e instanceof Error ? e.message : String(e);
}
