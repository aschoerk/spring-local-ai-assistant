import {
  AfterViewInit,
  ChangeDetectionStrategy,
  Component,
  ElementRef,
  OnDestroy,
  OnInit,
  computed,
  inject,
  signal,
  viewChild,
} from '@angular/core';
import { FormsModule } from '@angular/forms';
import {
  Attachment,
  ChatApi,
  ConversationDetail,
  ConversationSummary,
  StreamFrame,
} from './chat-api';
import {
  LlmLogApi,
  LlmLogEntry,
  LogRaw,
  LogRound,
  loadLlmLog,
  prepareMarkdown,
  renderMarkdownSync,
} from '../llm-log/browser';
import { PanelKey, PanelSize, loadPanelSizes, savePanelSize } from './panel-sizes';
import { ProviderKeys } from '../settings/provider-keys';

/** One tool call of an assistant answer. */
export interface ChatTool {
  key: string;
  id?: string;
  name: string;
  arguments: string;
  summary: string;
  state: 'running' | 'done';
  ok: boolean;
  result: string;
  durationMs: number | null;
  open: boolean;
}

/**
 * One step of the reasoning process in the order it happened: a piece of the reasoning
 * text, or a tool call the model made between two pieces. The thinking window renders
 * these in sequence, so a tool call sits where the model actually called it.
 */
export type ChatSegment =
  | { kind: 'thinking'; text: string }
  | { kind: 'tool'; tool: ChatTool };

/** One message of the thread, stored or still streaming. */
export interface ChatMessage {
  id: number;
  dbId: number | null;
  role: string;
  content: string;
  thinking: string;
  /** Reasoning and tool calls in the order they arrived. */
  timeline: ChatSegment[];
  tools: ChatTool[];
  requests: unknown[];
  responseMeta: { status?: number; headers?: unknown } | null;
  rawResponses: unknown[];
  attachments: Attachment[];
  streaming: boolean;
  done: boolean;
  edited: boolean;
  error?: string;
  model: string | null;
  promptTokens: number | null;
  completionTokens: number | null;
  cacheReadTokens: number | null;
  costUsd: number | null;
  costSource: string | null;
}

interface RunTotals {
  promptTokens: number | null;
  completionTokens: number | null;
  cacheReadTokens: number | null;
  costUsd: number | null;
}

/**
 * One in-flight answer. Keyed by chat, so a run outlives the view: switching chats or
 * starting a new one leaves it streaming, and its answer is shown again when that chat
 * is reopened.
 */
interface Run {
  key: string;
  conversationId: string | null;
  title: string;
  userMsg: ChatMessage;
  msg: ChatMessage;
  abortController: AbortController;
  streaming: boolean;
  totals: RunTotals;
}

interface ApprovalHelp {
  open: boolean;
  loading: boolean;
  text: string;
  via: string;
  name: string;
}

interface Approval {
  open: boolean;
  id: string | null;
  command: string;
  segment: string;
  separator: string;
  prefix: string;
  prefixes: string[];
  selectedPrefix: string;
  remaining: number;
  help: ApprovalHelp;
}

const NO_HELP: ApprovalHelp = { open: false, loading: false, text: '', via: '', name: '' };

const NO_APPROVAL: Approval = {
  open: false,
  id: null,
  command: '',
  segment: '',
  separator: '',
  prefix: '',
  prefixes: [],
  selectedPrefix: '',
  remaining: 0,
  help: NO_HELP,
};

interface RoundLimit {
  open: boolean;
  id: string | null;
  roundsUsed: number;
  limit: number;
  offeredRounds: number;
  remaining: number;
}

const NO_ROUND_LIMIT: RoundLimit = {
  open: false,
  id: null,
  roundsUsed: 0,
  limit: 0,
  offeredRounds: 0,
  remaining: 0,
};

interface Editor {
  open: boolean;
  msgId: number | null;
  dbId: number | null;
  role: string;
  text: string;
  original: string;
  tokens: string;
  model: string;
  preview: boolean;
  saving: boolean;
  error: string;
}

const NO_EDITOR: Editor = {
  open: false,
  msgId: null,
  dbId: null,
  role: 'assistant',
  text: '',
  original: '',
  tokens: '',
  model: '',
  preview: false,
  saving: false,
  error: '',
};

interface ManageRow {
  id: string;
  title: string;
  originalTitle: string;
  messageCount: number;
  del: boolean;
}

interface Manage {
  open: boolean;
  rows: ManageRow[];
  busy: boolean;
  error: string;
}

const NO_MANAGE: Manage = { open: false, rows: [], busy: false, error: '' };

interface ConnectionView {
  id: string;
  label: string;
  provider: string;
  providerLabel: string;
  baseUrl: string;
  model: string;
  models: string[];
  requiresApiKey: boolean;
}

interface SettingsView {
  provider?: string;
  providerLabel?: string;
  baseUrl?: string;
  model?: string;
  models?: string[];
  temperature?: number;
  activeConnection?: string;
  connections?: ConnectionView[];
}

/** One entry of the model selector: a model of a specific connection. */
interface ModelChoice {
  /** "connectionId|model" — the select's value. */
  value: string;
  connection: string;
  model: string;
  label: string;
}

const ACTIVE_CHAT_KEY = 'activeConversationId';
const POLL_INTERVAL_MS = 3000;

/** Bounds of the chat list: narrower and the titles are unreadable, wider and the
 *  chat column has no room left. */
const SIDEBAR_MIN_WIDTH = 160;
const SIDEBAR_MAX_WIDTH = 640;

function clamp(value: number, min: number, max: number): number {
  return Math.min(max, Math.max(min, value));
}

@Component({
  selector: 'app-chat-page',
  imports: [FormsModule],
  changeDetection: ChangeDetectionStrategy.OnPush,
  templateUrl: './chat-page.html',
})
export class ChatPage implements OnInit, AfterViewInit, OnDestroy {
  private readonly api = inject(ChatApi);
  private readonly providerKeys = inject(ProviderKeys);

  readonly messages = signal<ChatMessage[]>([]);
  readonly input = signal('');
  readonly conversations = signal<ConversationSummary[]>([]);
  readonly activeConversationId = signal<string | null>(null);
  readonly activeTitle = signal('New chat');
  readonly chatTotals = signal('');
  readonly apiToken = signal('');
  readonly showToken = signal(false);
  readonly busy = signal(false);
  readonly status = signal('');
  readonly statusOk = signal(true);
  readonly settings = signal<SettingsView>({});
  /** Every model of every configured connection, as "connectionId|model" choices. */
  readonly modelChoices = signal<ModelChoice[]>([]);
  /** The selected "connectionId|model" for new messages. */
  readonly model = signal('');
  /** The "connectionId|model" override for the next message only; '' = active. */
  readonly messageModel = signal('');
  readonly streaming = signal(false);
  readonly approval = signal<Approval>(NO_APPROVAL);
  readonly roundLimit = signal<RoundLimit>(NO_ROUND_LIMIT);
  readonly editor = signal<Editor>(NO_EDITOR);
  readonly manage = signal<Manage>(NO_MANAGE);
  readonly pendingAttachments = signal<Attachment[]>([]);
  readonly uploading = signal(false);
  readonly dragOver = signal(false);
  readonly mediaUrls = signal<Record<string, string>>({});
  /** The message whose full-screen thinking window is open; null means none. */
  readonly thinkingWindowMsgId = signal<number | null>(null);

  /** Width of the chat list in px; null keeps the CSS default of 16rem. */
  readonly sidebarWidth = signal<number | null>(null);
  /** Size of the thread frame in px; null keeps the CSS default of 24rem. */
  readonly threadWidth = signal<number | null>(null);
  readonly threadHeight = signal<number | null>(null);
  /** Size of the message box in px; null keeps the rows attribute. */
  readonly inputWidth = signal<number | null>(null);
  readonly inputHeight = signal<number | null>(null);

  /**
   * Width of the row that holds the message box and its buttons. Until the box has been
   * dragged the row fills the column, which keeps the buttons at the column's right edge;
   * once the box has been dragged the row shrinks onto it, so the buttons sit right beside
   * it.
   */
  readonly inputRowWidth = computed(() => (this.inputWidth() !== null ? 'max-content' : null));

  /**
   * Right edge the message box may be dragged to: the right edge of the thread frame,
   * which carries the assistant's messages. The column is that wide unless the frame was
   * dragged wider, so the cap is the larger of the two and the buttons stay inside it.
   */
  readonly inputRowMaxWidth = computed(() => `max(100%, ${this.threadWidth() ?? 0}px)`);

  private readonly messagesEl = viewChild<ElementRef<HTMLDivElement>>('messagesBox');
  private readonly editorTextEl = viewChild<ElementRef<HTMLTextAreaElement>>('editorText');
  private readonly threadEl = viewChild<ElementRef<HTMLDivElement>>('threadFrame');
  private readonly inputEl = viewChild<ElementRef<HTMLTextAreaElement>>('inputBox');

  private nextId = 1;
  private activeKey = '';
  private readonly runs: Record<string, Run> = {};
  private llmLog: LlmLogApi | null = null;
  private pollTimer: ReturnType<typeof setInterval> | null = null;
  private approvalTimer: ReturnType<typeof setInterval> | null = null;
  private roundTimer: ReturnType<typeof setInterval> | null = null;
  private scrollTimer: ReturnType<typeof setTimeout> | null = null;
  private lastScrollAt = 0;
  private approvalTimeoutSeconds: number | null = null;
  private roundLimitTimeoutSeconds: number | null = null;
  private readonly mediaInFlight = new Set<string>();
  private readonly markdownCache = new Map<string, string>();
  private panelCleanup: Array<() => void> = [];

  ngOnInit(): void {
    this.api.onUnauthorized((body) => {
      this.setStatus(
        'Unauthorized (401): ' +
          (body || 'missing or invalid API token') +
          "\nEnter the API token from the first browser's settings page (or the token file " +
          'on the server) in the API token field above.',
        false,
      );
    });
    // The CDN libraries are loaded once up front so the first delta renders as Markdown.
    // Anything rendered before they arrived was escaped as a fallback; drop those cached
    // results and re-emit the thread so it is rendered again with the real renderer.
    void prepareMarkdown().then(() => {
      this.markdownCache.clear();
      this.touchMessages();
    });
    void loadLlmLog()
      .then((log) => {
        this.llmLog = log;
      })
      .catch(() => {
        // Logging is optional; the chat works without it.
      });
    void this.loadSettings();
  }

  /**
   * Restores the sizes the user dragged out and keeps them current. The thread frame
   * and the message box are the browser's own CSS `resize` corners: a drag writes the
   * new size into the element's inline style, and that write is what is watched here.
   * Pointer events are not used, because the browser handles the corner itself and
   * need not deliver them.
   */
  ngAfterViewInit(): void {
    const stored = loadPanelSizes();
    const sidebarSize = stored['sidebar'];
    if (sidebarSize?.w !== undefined) {
      this.sidebarWidth.set(clamp(sidebarSize.w, SIDEBAR_MIN_WIDTH, SIDEBAR_MAX_WIDTH));
    }
    const threadSize = stored['thread'];
    if (threadSize?.w !== undefined) this.threadWidth.set(threadSize.w);
    if (threadSize?.h !== undefined) this.threadHeight.set(threadSize.h);
    const inputSize = stored['input'];
    if (inputSize?.w !== undefined) this.inputWidth.set(inputSize.w);
    if (inputSize?.h !== undefined) this.inputHeight.set(inputSize.h);
    this.trackResize('thread', this.threadEl()?.nativeElement);
    this.trackResize('input', this.inputEl()?.nativeElement);
  }

  /**
   * Follows a drag of the element's resize corner by watching the inline style the
   * browser writes into it. The signals are updated on every write so a re-render (a
   * streaming answer, say) cannot put the old size back over the one the browser just
   * set; the new size is stored straight away, so a reload right after the drag keeps
   * it. A write that leaves the size unchanged (Angular setting the value it was just
   * given) ends the loop, because the signal does not change a second time.
   */
  private trackResize(key: PanelKey, el: HTMLElement | undefined): void {
    if (!el || typeof MutationObserver === 'undefined') return;
    const observer = new MutationObserver(() => {
      const w = Math.round(parseFloat(el.style.width));
      const h = Math.round(parseFloat(el.style.height));
      const size: PanelSize = {};
      if (Number.isFinite(w) && w > 0) size.w = w;
      if (Number.isFinite(h) && h > 0) size.h = h;
      if (size.w === undefined && size.h === undefined) return;
      if (key === 'thread') {
        if (size.w !== undefined) this.threadWidth.set(size.w);
        if (size.h !== undefined) this.threadHeight.set(size.h);
      } else {
        if (size.w !== undefined) this.inputWidth.set(size.w);
        if (size.h !== undefined) this.inputHeight.set(size.h);
      }
      savePanelSize(key, size);
    });
    observer.observe(el, { attributes: true, attributeFilter: ['style'] });
    this.panelCleanup.push(() => observer.disconnect());
  }

  /**
   * Drags the chat list's right edge. The handlebar is an ordinary element, so the
   * pointer events arrive here; the width is clamped to the two bounds and stored on
   * release.
   */
  startSidebarDrag(ev: PointerEvent, aside: HTMLElement): void {
    if (!aside) return;
    ev.preventDefault();
    const startX = ev.clientX;
    const startWidth = aside.getBoundingClientRect().width;
    const onMove = (e: PointerEvent) => {
      this.sidebarWidth.set(
        clamp(Math.round(startWidth + (e.clientX - startX)), SIDEBAR_MIN_WIDTH, SIDEBAR_MAX_WIDTH),
      );
    };
    const onUp = () => {
      window.removeEventListener('pointermove', onMove);
      window.removeEventListener('pointerup', onUp);
      window.removeEventListener('pointercancel', onUp);
      const w = this.sidebarWidth();
      if (w !== null) savePanelSize('sidebar', { w });
    };
    window.addEventListener('pointermove', onMove);
    window.addEventListener('pointerup', onUp);
    window.addEventListener('pointercancel', onUp);
  }

  ngOnDestroy(): void {
    for (const cleanup of this.panelCleanup) cleanup();
    this.panelCleanup = [];
    if (this.pollTimer) clearInterval(this.pollTimer);
    this.stopApprovalTimer();
    this.stopRoundTimer();
    if (this.scrollTimer) clearTimeout(this.scrollTimer);
    for (const url of Object.values(this.mediaUrls())) {
      URL.revokeObjectURL(url);
    }
  }

  // ------------------------------------------------------------- API token

  /** The token is kept in this browser only; it is never fetched from the server. */
  loadApiToken(): void {
    this.apiToken.set(this.api.readToken());
  }

  saveApiToken(): void {
    const token = (this.apiToken() || '').trim();
    const previous = this.api.readToken();
    this.apiToken.set(token);
    this.api.writeToken(token);
    // Reload so every panel is fetched again with the new token.
    if (token !== previous) {
      location.reload();
    }
  }

  // ------------------------------------------------------------- formatting

  /** "$0.001234" — empty string when the provider published no price. */
  formatCost(value: number | null | undefined): string {
    if (value === null || value === undefined) return '';
    const n = Number(value);
    if (!Number.isFinite(n)) return '';
    if (n === 0) return '$0';
    if (n < 0.000001) return '< $0.000001';
    if (n < 0.01) return '$' + n.toFixed(6).replace(/0+$/, '').replace(/\.$/, '');
    if (n < 1) return '$' + n.toFixed(4);
    return '$' + n.toFixed(2);
  }

  /** 1200 -> "1 200" (thin space grouping, no locale surprises in tests). */
  formatCount(value: number | null | undefined): string {
    return String(value ?? 0).replace(/\B(?=(\d{3})+(?!\d))/g, ' ');
  }

  /** "12 in (8 cached) / 6 out" */
  tokenSummary(data: {
    promptTokens?: number | null;
    completionTokens?: number | null;
    cacheReadTokens?: number | null;
  }): string {
    const cached = data.cacheReadTokens;
    const label = cached ? ` (${this.formatCount(cached)} cached)` : '';
    return `${this.formatCount(data.promptTokens || 0)} in${label} / ${this.formatCount(
      data.completionTokens || 0,
    )} out`;
  }

  /**
   * "1 234 in (1 024 cached) / 256 out · ~$0.0012" under an assistant bubble.
   * Cache hits are billed far cheaper than normal input, so they are shown explicitly;
   * a provider-reported charge has no "~" prefix.
   */
  usageLine(msg: ChatMessage): string {
    const parts: string[] = [];
    if (msg.promptTokens != null || msg.completionTokens != null) {
      parts.push(this.tokenSummary(msg));
    }
    const cost = this.formatCost(msg.costUsd);
    if (cost) parts.push(msg.costSource === 'provider' ? cost : '~' + cost);
    return parts.join(' · ');
  }

  /** Sidebar second line: message count plus the chat's estimated cost. */
  sidebarSubtitle(c: ConversationSummary): string {
    const parts = [c.messageCount + (c.messageCount === 1 ? ' message' : ' messages')];
    const cost = this.formatCost(c.costUsd);
    if (cost) parts.push('~' + cost);
    return parts.join(' · ');
  }

  /** Sum of the estimated cost of all stored chats, '' when no prices are known. */
  totalCostLabel(): string {
    let sum = 0;
    let priced = false;
    for (const c of this.conversations()) {
      if (c.costUsd !== null && c.costUsd !== undefined) {
        sum += Number(c.costUsd) || 0;
        priced = true;
      }
    }
    if (!priced) return '';
    const cost = this.formatCost(sum);
    return cost ? '~' + cost : '';
  }

  /** Totals shown above the message list for the open chat. */
  describeTotals(data: {
    promptTokens?: number | null;
    completionTokens?: number | null;
    cacheReadTokens?: number | null;
    costUsd?: number | null;
  }): string {
    const parts: string[] = [];
    if (data.promptTokens || data.completionTokens) {
      parts.push(this.tokenSummary(data));
    }
    const cost = this.formatCost(data.costUsd);
    if (cost) parts.push('~' + cost + ' so far');
    return parts.length ? ' · ' + parts.join(' · ') : '';
  }

  /** 1536 -> "1.5 KB". */
  formatBytes(bytes: number | null | undefined): string {
    const n = Number(bytes) || 0;
    if (n < 1024) return n + ' B';
    if (n < 1024 * 1024) return (n / 1024).toFixed(1) + ' KB';
    return (n / (1024 * 1024)).toFixed(1) + ' MB';
  }

  /** Icon for an attachment based on its MIME type. */
  attachmentIcon(mimeType: string | undefined): string {
    const m = (mimeType || '').toLowerCase();
    if (m.startsWith('image/')) return '🖼️';
    if (m.startsWith('audio/')) return '🎵';
    if (m.startsWith('video/')) return '🎬';
    if (m.includes('pdf')) return '📕';
    if (m.includes('json') || m.includes('xml') || m.includes('yaml')) return '🧾';
    if (m.startsWith('text/') || m.includes('javascript') || m.includes('sql')) return '📄';
    if (m.includes('zip') || m.includes('tar') || m.includes('gzip')) return '🗜️';
    return '📎';
  }

  /** "path=/tmp, depth=2" — a compact one-line preview of the tool arguments. */
  summarizeArgs(args: string | undefined): string {
    if (!args) return '';
    let text = String(args);
    try {
      const parsed = JSON.parse(text) as unknown;
      if (parsed && typeof parsed === 'object') {
        const obj = parsed as Record<string, unknown>;
        text = Object.keys(obj)
          .map((k) => k + '=' + JSON.stringify(obj[k]))
          .join(', ');
      }
    } catch {
      // not JSON — show the raw arguments
    }
    return text.length > 90 ? text.slice(0, 87) + '…' : text;
  }

  /**
   * The complete tool arguments, pretty-printed when they are JSON.
   *
   * The thinking window shows the request the model sent, so nothing is cut off here.
   * The result is cached by the raw argument text: the window re-renders on every
   * streamed delta and the arguments of a finished call never change.
   */
  prettyArgs(args: string | undefined): string {
    if (!args) return '(no arguments)';
    const cached = this.argsCache.get(args);
    if (cached !== undefined) return cached;
    let text = String(args);
    try {
      text = JSON.stringify(JSON.parse(text), null, 2);
    } catch {
      // not JSON — show the raw arguments as they arrived
    }
    if (this.argsCache.size > 200) this.argsCache.clear();
    this.argsCache.set(args, text);
    return text;
  }

  private readonly argsCache = new Map<string, string>();

  // ------------------------------------------------------------- Markdown

  /**
   * Rendered HTML of a message body, cached by the source text.
   *
   * The template calls this on every change detection pass, and a streamed answer
   * changes many times per second; without the cache the whole thread would be parsed
   * and sanitised on every delta.
   */
  markdownFor(text: string): string {
    if (!text) return '';
    const cached = this.markdownCache.get(text);
    if (cached !== undefined) return cached;
    const html = renderMarkdownSync(text);
    if (this.markdownCache.size > 400) {
      this.markdownCache.clear();
    }
    this.markdownCache.set(text, html);
    return html;
  }

  // ------------------------------------------------------------- settings

  async loadSettings(): Promise<void> {
    this.loadApiToken();
    try {
      const s = await this.api.json<SettingsView>('/api/settings');
      this.applySettings(s);
      // A key from an older settings file is handed over once; keep it in this browser.
      await this.takeoverLegacyKey();
    } catch (e) {
      // A 401 was already reported; do not overwrite it.
      if (!isAuth(e)) this.setStatus('Could not load settings: ' + message(e), false);
    }
    await this.loadConversations();
    await this.restoreLastChat();
    // Questions of a run that went on while this page was not open.
    void this.pollPendingQuestions();
    if (!this.pollTimer) {
      this.pollTimer = setInterval(() => void this.pollPendingQuestions(), POLL_INTERVAL_MS);
    }
  }

  /** Builds the selector entries and selects the active connection's active model. */
  private applySettings(s: SettingsView): void {
    this.settings.set(s);
    const choices: ModelChoice[] = [];
    for (const c of s.connections || []) {
      const models = c.models && c.models.length ? c.models : c.model ? [c.model] : [];
      for (const m of models) {
        choices.push({
          value: c.id + '|' + m,
          connection: c.id,
          model: m,
          label: (c.label || c.providerLabel || c.id) + ' / ' + m,
        });
      }
    }
    // A server without a connection list: fall back to the flat fields.
    if (choices.length === 0) {
      const conn = s.activeConnection || '';
      const models = s.models && s.models.length ? s.models : s.model ? [s.model] : [];
      for (const m of models) {
        choices.push({
          value: conn + '|' + m,
          connection: conn,
          model: m,
          label: (s.providerLabel || 'active') + ' / ' + m,
        });
      }
    }
    this.modelChoices.set(choices);
    const active = choices.find(
      (c) => c.connection === (s.activeConnection || '') && c.model === (s.model || ''),
    );
    this.model.set(active?.value || choices[0]?.value || '');
  }

  /** The key this browser holds for a connection, '' when there is none. */
  private keyFor(connectionId: string | undefined): string {
    return connectionId ? this.providerKeys.get(connectionId) : '';
  }

  /**
   * Moves the key of an old {@code ai-settings.json} into this browser. The server drops
   * it from the file, so this happens exactly once.
   */
  private async takeoverLegacyKey(): Promise<void> {
    try {
      const res = await this.api.fetch('/api/settings/keys/takeover', { method: 'POST' });
      if (!res.ok) return;
      const data = (await res.json().catch(() => ({}))) as { apiKey?: string | null };
      const key = (data?.apiKey || '').trim();
      const active = this.settings().activeConnection;
      if (key && active && !this.providerKeys.has(active)) {
        this.providerKeys.set(active, key);
        this.setStatus(
          'The API key from the old settings file was moved into this browser. ' +
            'The server no longer stores it.',
          true,
        );
      }
    } catch {
      // Not fatal: the key can be entered on the settings page.
    }
  }

  /**
   * Switches the active connection/model on the server. The selector lists the models of
   * every configured connection as "Label / model", so picking one switches the
   * connection too; the chat page never edits a connection's URL or key.
   */
  async selectModel(): Promise<void> {
    const value = this.model();
    if (!value) return;
    const choice = this.modelChoices().find((c) => c.value === value);
    const model = choice?.model || value;
    const connection = choice?.connection || '';
    this.busy.set(true);
    try {
      const res = await this.api.fetch('/api/settings/model', {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(connection ? { model, connection } : { model }),
      });
      const data = (await res.json().catch(() => ({}))) as SettingsView & { error?: string };
      if (!res.ok) {
        this.setStatus('Could not switch the model: ' + (data.error || res.status), false);
        return;
      }
      this.applySettings(data);
      this.setStatus(`Using ${data.model}`, true);
      if (data.activeConnection && !this.keyFor(data.activeConnection) &&
          (data.connections || []).some((c) => c.id === data.activeConnection && c.requiresApiKey)) {
        this.setStatus(
          `Using ${data.model} — but this browser holds no API key for that connection. ` +
            'Enter it on the settings page.',
          false,
        );
      }
    } catch (e) {
      this.setStatus('Could not switch the model: ' + message(e), false);
    } finally {
      this.busy.set(false);
    }
  }

  // ------------------------------------------------- persisted chat history

  /** True while the chat currently shown has an answer streaming. */
  isStreaming(): boolean {
    const run = this.runs[this.activeKey];
    return !!(run && run.streaming);
  }

  /**
   * Drops the run of a chat that was deleted. A stream that is still open is aborted,
   * because the server would store its answer under a chat that is gone.
   */
  forgetRun(id: string): void {
    const run = this.runs[id];
    if (!run) return;
    run.abortController.abort();
    run.streaming = false;
    delete this.runs[id];
    if (this.activeKey === id) {
      this.streaming.set(false);
    }
  }

  /** The totals line of the open chat, including a run that is still going. */
  runTotals(run: Run): string {
    return this.describeTotals(run.totals);
  }

  /** Reopens the chat that was open before the page was reloaded. */
  async restoreLastChat(): Promise<void> {
    let last: string | null = null;
    try {
      last = localStorage.getItem(ACTIVE_CHAT_KEY);
    } catch {
      last = null;
    }
    if (last && this.conversations().some((c) => c.id === last)) {
      await this.openConversation(last);
    }
  }

  /**
   * Shows questions that are waiting for an answer but whose stream event was missed —
   * the page was reloaded, or the run went on in another chat. The server keeps them
   * until they are answered or time out.
   */
  async pollPendingQuestions(): Promise<void> {
    if (this.approval().open || this.roundLimit().open) return;
    try {
      const approvals = await this.api.json<
        { id: string; command: string; prefix?: string; prefixes?: string[] }[]
      >('/api/shell/approvals');
      if (Array.isArray(approvals) && approvals.length) {
        const p = approvals[0];
        // The list endpoint has no timeout field; the dialog counts down the configured
        // approval timeout, and the server drops the question itself.
        this.showApproval({
          id: p.id,
          command: p.command,
          segment: p.command,
          prefix: p.prefix,
          prefixes: p.prefixes,
          timeoutSeconds: await this.approvalTimeout(),
        });
        return;
      }
      const rounds = await this.api.json<
        { id: string; roundsUsed: number; limit: number; offeredRounds: number }[]
      >('/api/rounds');
      if (Array.isArray(rounds) && rounds.length) {
        const q = rounds[0];
        this.showRoundLimit({
          id: q.id,
          roundsUsed: q.roundsUsed,
          limit: q.limit,
          offeredRounds: q.offeredRounds,
          timeoutSeconds: await this.roundLimitTimeout(),
        });
      }
    } catch {
      // A missing endpoint or a 401 is already reported elsewhere; polling is best effort.
    }
  }

  /** The configured approval wait, read once from /api/shell-test/info. */
  private async approvalTimeout(): Promise<number> {
    if (this.approvalTimeoutSeconds !== null) return this.approvalTimeoutSeconds;
    try {
      const info = await this.api.json<{ approvalTimeoutSeconds?: number }>('/api/shell-test/info');
      this.approvalTimeoutSeconds = Number(info.approvalTimeoutSeconds) || 0;
    } catch {
      this.approvalTimeoutSeconds = 0;
    }
    return this.approvalTimeoutSeconds;
  }

  /** The configured round-limit wait, read once from /api/settings/tools. */
  private async roundLimitTimeout(): Promise<number> {
    if (this.roundLimitTimeoutSeconds !== null) return this.roundLimitTimeoutSeconds;
    try {
      const tools = await this.api.json<{ roundLimitTimeoutSeconds?: number }>('/api/settings/tools');
      this.roundLimitTimeoutSeconds = Number(tools.roundLimitTimeoutSeconds) || 0;
    } catch {
      this.roundLimitTimeoutSeconds = 0;
    }
    return this.roundLimitTimeoutSeconds;
  }

  async loadConversations(): Promise<void> {
    try {
      const list = await this.api.json<ConversationSummary[]>('/api/conversations');
      this.conversations.set(Array.isArray(list) ? list : []);
    } catch (e) {
      if (!isAuth(e)) this.setStatus('Could not load chats: ' + message(e), false);
    }
  }

  newChat(): void {
    // A running answer keeps streaming: it belongs to its chat, not to the view.
    this.activeConversationId.set(null);
    this.activeTitle.set('New chat');
    this.chatTotals.set('');
    this.activeKey = '';
    this.messages.set([]);
    this.input.set('');
    this.pendingAttachments.set([]);
    this.streaming.set(this.isStreaming());
    try {
      localStorage.removeItem(ACTIVE_CHAT_KEY);
    } catch {
      // storage unavailable
    }
  }

  async openConversation(id: string): Promise<void> {
    try {
      const data = await this.api.json<ConversationDetail>(
        '/api/conversations/' + encodeURIComponent(id),
      );
      if (!data || !data.id) {
        this.setStatus('Chat not found.', false);
        return;
      }
      this.activeConversationId.set(data.id);
      this.activeTitle.set(data.title);
      this.chatTotals.set(this.describeTotals(data));
      try {
        localStorage.setItem(ACTIVE_CHAT_KEY, data.id);
      } catch {
        // storage unavailable
      }
      this.activeKey = data.id;
      this.streaming.set(this.isStreaming());
      const stored: ChatMessage[] = (data.messages || []).map((m) => {
        const tools: ChatTool[] = (m.toolCalls || []).map((t, i) => ({
          key: (t.id || t.name || 'tool') + '-' + i,
          id: t.id,
          name: t.name || 'tool',
          arguments: t.arguments || '',
          summary: this.summarizeArgs(t.arguments),
          state: 'done' as const,
          ok: t.ok !== false,
          result: (t.ok === false ? '⚠️ ' : '') + (t.result || ''),
          durationMs: t.durationMs ?? null,
          open: false,
        }));
        return {
          id: this.nextId++,
          dbId: m.id,
          role: m.role,
          content: m.content,
          thinking: '',
          // The reasoning text of a stored answer is not kept; its timeline holds the
          // tool calls in the order the server recorded them.
          timeline: tools.map((tool) => ({ kind: 'tool' as const, tool })),
          tools,
          requests: [],
          responseMeta: null,
          rawResponses: [],
          streaming: false,
          done: true,
          edited: false,
          model: m.model ?? null,
          promptTokens: m.promptTokens ?? null,
          completionTokens: m.completionTokens ?? null,
          cacheReadTokens: m.cacheReadTokens ?? null,
          costUsd: m.costUsd ?? null,
          costSource: null,
          attachments: m.attachments || [],
        };
      });
      // A run that is still going for this chat is shown on top of the stored messages,
      // so switching back to it resumes the view of the answer.
      const run = this.runs[data.id];
      if (run && run.streaming) {
        stored.push(run.userMsg, run.msg);
        this.chatTotals.set(this.runTotals(run));
      }
      this.messages.set(stored);
      this.loadMedia();
      this.scrollToBottom();
    } catch (e) {
      this.setStatus('Could not open chat: ' + message(e), false);
    }
  }

  async deleteConversation(id: string): Promise<void> {
    if (!confirm('Delete this chat and all of its messages?')) return;
    try {
      const res = await this.api.fetch('/api/conversations/' + encodeURIComponent(id), {
        method: 'DELETE',
      });
      if (!res.ok && res.status !== 204) {
        this.setStatus('Delete failed: HTTP ' + res.status, false);
        return;
      }
      this.forgetRun(id);
      if (this.activeConversationId() === id) {
        this.newChat();
      }
      await this.loadConversations();
    } catch (e) {
      this.setStatus('Delete failed: ' + message(e), false);
    }
  }

  scrollToBottom(): void {
    const jump = () => {
      const el = this.messagesEl()?.nativeElement;
      if (el) el.scrollTop = el.scrollHeight;
    };
    const now = Date.now();
    // Streamed deltas arrive many times per second; scrolling every time janks.
    if (now - this.lastScrollAt > 80) {
      this.lastScrollAt = now;
      setTimeout(jump, 0);
    } else if (!this.scrollTimer) {
      this.scrollTimer = setTimeout(() => {
        this.scrollTimer = null;
        this.lastScrollAt = Date.now();
        jump();
      }, 90);
    }
  }

  setStatus(text: string, ok: boolean): void {
    this.status.set(text);
    this.statusOk.set(ok);
  }

  // ------------------------------------------------------------- sending

  /**
   * Enter sends, Shift+Enter inserts a newline. While an answer is running, Enter steers
   * it instead: the same key does what the button next to the box does.
   */
  onEnter(event: Event): void {
    const key = event as KeyboardEvent;
    if (key.isComposing) return;
    if (!key.shiftKey) {
      event.preventDefault();
      if (this.isStreaming()) {
        void this.steer();
      } else {
        void this.send();
      }
    }
  }

  /** Sends the input and consumes /api/chat/stream (Server-Sent Events). */
  async send(): Promise<void> {
    await this.sendMessage(this.input().trim(), this.pendingAttachments().slice(), null);
  }

  /**
   * Sends the input into the answer that is currently running, instead of waiting for it
   * to end. The server takes the steer before its next tool call, so the model changes
   * course without the user having to stop and ask again.
   */
  async steer(): Promise<void> {
    const text = this.input().trim();
    const run = this.runs[this.activeKey];
    const conversationId = run?.conversationId || this.activeConversationId();
    if (!text || !conversationId || !this.isStreaming()) return;
    try {
      await this.api.steer(conversationId, text);
      this.input.set('');
      // The steer is shown as a user message of its own, so the thread reads in the
      // order the user typed rather than hiding the correction inside the answer.
      const steerMsg: ChatMessage = {
        id: this.nextId++,
        dbId: null,
        role: 'user',
        content: text,
        thinking: '',
        timeline: [],
        tools: [],
        requests: [],
        responseMeta: null,
        rawResponses: [],
        attachments: [],
        streaming: false,
        done: true,
        edited: false,
        model: null,
        promptTokens: null,
        completionTokens: null,
        cacheReadTokens: null,
        costUsd: null,
        costSource: null,
      };
      this.messages.update((list) => [...list, steerMsg]);
      this.setStatus('Steer sent — the model reads it before its next tool call.', true);
      this.scrollToBottom();
    } catch (e) {
      this.setStatus('Could not send the steer: ' + message(e), false);
    }
  }

  /**
   * Sends one user message. With {@code editMessageId} the server first removes that
   * stored message and everything after it, then appends this text as the current turn.
   */
  async sendMessage(
    text: string,
    attachments: Attachment[],
    editMessageId: number | null,
  ): Promise<void> {
    if ((!text && !attachments.length) || this.isStreaming() || this.uploading()) return;

    const key = this.activeKey;
    const userMsg: ChatMessage = {
      id: this.nextId++,
      dbId: null,
      role: 'user',
      content: text,
      thinking: '',
      timeline: [],
      tools: [],
      requests: [],
      responseMeta: null,
      rawResponses: [],
      attachments: attachments.slice(),
      streaming: false,
      done: true,
      edited: false,
      model: null,
      promptTokens: null,
      completionTokens: null,
      cacheReadTokens: null,
      costUsd: null,
      costSource: null,
    };
    const msg: ChatMessage = {
      id: this.nextId++,
      dbId: null,
      role: 'assistant',
      content: '',
      thinking: '',
      timeline: [],
      tools: [],
      requests: [],
      responseMeta: null,
      rawResponses: [],
      attachments: [],
      streaming: true,
      done: false,
      edited: false,
      model: null,
      promptTokens: null,
      completionTokens: null,
      cacheReadTokens: null,
      costUsd: null,
      costSource: null,
    };
    this.messages.update((list) => [...list, userMsg, msg]);
    if (!editMessageId) {
      this.input.set('');
      this.pendingAttachments.set([]);
    }

    // The run is keyed by chat, so it survives switching to another chat and back.
    const run: Run = {
      key,
      conversationId: this.activeConversationId(),
      title: this.activeTitle(),
      userMsg,
      msg,
      abortController: new AbortController(),
      streaming: true,
      totals: { promptTokens: null, completionTokens: null, cacheReadTokens: null, costUsd: null },
    };
    this.runs[key] = run;
    this.streaming.set(true);
    this.scrollToBottom();

    // The per-message override picks a connection and a model; without one the active
    // connection and its active model are used.
    const override = this.modelChoices().find((c) => c.value === this.messageModel());
    const usedConnection = override?.connection || this.settings().activeConnection || '';
    const usedModel = override?.model || this.settings().model || undefined;
    const providerKey = this.keyFor(usedConnection);

    // Everything sent to and received from the model is logged in IndexedDB so it can be
    // inspected on /llm-log. Logging must never break the chat.
    const logEntry: LlmLogEntry = {
      ts: Date.now(),
      status: 'running',
      durationMs: null,
      conversationId: this.activeConversationId() ?? undefined,
      model: usedModel,
      provider: this.settings().provider,
      baseUrl: this.settings().baseUrl,
      temperature: this.settings().temperature,
      request: { message: text, conversationId: this.activeConversationId() ?? undefined },
      response: { content: '', thinking: '', tools: [], usage: null },
    };
    const logStart = Date.now();

    try {
      const body: Record<string, unknown> = { message: text };
      if (editMessageId) {
        body['editMessageId'] = editMessageId;
      }
      if (this.activeConversationId()) {
        body['conversationId'] = this.activeConversationId();
      }
      if (attachments.length) {
        body['attachmentIds'] = attachments.map((a) => a.id);
      }
      // Per-message model override; the active model on the server is not changed.
      if (override) {
        body['model'] = override.model;
        if (override.connection) {
          body['connection'] = override.connection;
        }
      }
      // The key belongs to the connection this message uses; the server stores none.
      const headers: Record<string, string> = {
        'Content-Type': 'application/json',
        Accept: 'text/event-stream',
      };
      if (providerKey) {
        headers['X-Provider-Key'] = providerKey;
      }
      logEntry.request = {
        ...body,
        method: 'POST',
        url: '/api/chat/stream',
        headers: { ...headers, ...(providerKey ? { 'X-Provider-Key': '***' } : {}) },
      };

      for await (const frame of this.api.streamChat(body, run.abortController.signal, headers)) {
        this.applyEvent(frame, run);
      }
      if (!msg.done) {
        // The body ended although the server never said it was finished: the connection
        // was cut (proxy, sleep, browser) mid-answer.
        msg.content +=
          (msg.content ? '\n\n' : '') +
          '**Error:** the connection ended before the answer was complete. ' +
          'The full answer (if the model finished) is stored in this chat — reopen it to see it.';
        logEntry.status = 'error';
        logEntry.response = { ...(logEntry.response || {}), error: 'stream ended before completion' };
      }
    } catch (e) {
      if (e instanceof DOMException && e.name === 'AbortError') {
        if (!msg.content) msg.content = '_(stopped)_';
        logEntry.status = 'aborted';
      } else {
        msg.content +=
          (msg.content ? '\n\n' : '') +
          '**Error:** connection lost (' +
          message(e) +
          '). ' +
          'The answer received so far is kept and is stored in this chat.';
        logEntry.status = 'error';
        logEntry.response = { ...(logEntry.response || {}), error: message(e) };
      }
    } finally {
      msg.streaming = false;
      run.streaming = false;
      // Only the chat that is on screen owns the Send button and the Stop button.
      if (this.activeKey === run.key) {
        this.streaming.set(false);
      }
      this.touchMessages();
      this.scrollToBottom();
      this.saveLogEntry(logEntry, msg, logStart);
      await this.loadConversations();
    }
  }

  /** Persists one request/response pair in the browser's IndexedDB log. */
  saveLogEntry(entry: LlmLogEntry, msg: ChatMessage, startedAt: number): void {
    const log = this.llmLog;
    if (!log) return;
    entry.durationMs = Date.now() - startedAt;
    if (msg.error) {
      entry.status = 'error';
      entry.response = { ...(entry.response || {}), error: msg.error };
    } else if (entry.status === 'running') {
      entry.status = 'ok';
    }
    entry.conversationId = entry.conversationId || this.activeConversationId() || undefined;
    entry.response = {
      ...(entry.response || {}),
      content: msg.content || '',
      thinking: msg.thinking || '',
      tools: (msg.tools || []).map((t) => ({
        id: t.id,
        name: t.name,
        arguments: t.arguments,
        ok: t.ok,
        result: t.result,
        durationMs: t.durationMs,
      })),
      usage: {
        model: msg.model,
        promptTokens: msg.promptTokens,
        completionTokens: msg.completionTokens,
        cacheReadTokens: msg.cacheReadTokens,
        costUsd: msg.costUsd,
        costSource: msg.costSource,
      },
      // The provider payloads the server reported (one per model round).
      raw: msg.rawResponses as LogRaw[],
      status: msg.responseMeta ? (msg.responseMeta.status ?? null) : null,
      headers: msg.responseMeta ? msg.responseMeta.headers : null,
    };
    entry.request = { ...(entry.request || {}), rounds: msg.requests as LogRound[] };
    log.record(entry).catch((e: unknown) => console.warn('LLM log write failed:', e));
  }

  /**
   * Aborts the stream of the chat that is on screen; the answer received so far is kept.
   * A run in another chat keeps going — reopen that chat to see it.
   */
  stop(): void {
    const run = this.runs[this.activeKey];
    run?.abortController.abort();
  }

  /** Applies one Server-Sent-Event frame of /api/chat/stream to its run. */
  applyEvent(frame: StreamFrame, run: Run): void {
    const msg = run.msg;
    const payload = frame.data;
    switch (frame.name) {
      case 'meta':
        this.adoptConversation(payload, run);
        break;
      case 'request':
        // The exact payload sent to the provider, kept for the browser-side log.
        msg.requests.push(payload);
        break;
      case 'response-meta':
        // HTTP status and headers of the provider's answer.
        msg.responseMeta = payload as { status?: number; headers?: unknown };
        break;
      case 'response-raw':
        // The provider's raw SSE stream of this round.
        msg.rawResponses.push(payload);
        break;
      case 'thinking': {
        const text = str(payload['text']);
        msg.thinking += text;
        // Consecutive reasoning deltas form one segment; a tool call in between starts a
        // new one, so the timeline keeps the order the model produced.
        const last = msg.timeline[msg.timeline.length - 1];
        if (last && last.kind === 'thinking') {
          last.text += text;
        } else {
          msg.timeline.push({ kind: 'thinking', text });
        }
        break;
      }
      case 'delta':
        msg.content += str(payload['text']);
        break;
      case 'tool-call': {
        const tool: ChatTool = {
          key: (str(payload['id']) || str(payload['name'])) + '-' + msg.tools.length,
          id: str(payload['id']) || undefined,
          name: str(payload['name']) || 'tool',
          arguments: str(payload['arguments']),
          summary: this.summarizeArgs(str(payload['arguments'])),
          state: 'running',
          ok: true,
          result: '',
          durationMs: null,
          open: false,
        };
        msg.tools.push(tool);
        msg.timeline.push({ kind: 'tool', tool });
        break;
      }
      case 'shell-approval':
        this.showApproval(payload as unknown as ApprovalPayload);
        break;
      case 'round-limit':
        this.showRoundLimit(payload as unknown as RoundLimitPayload);
        break;
      case 'steer': {
        // The server took a queued steer into the running answer. The skipped count is
        // how many tool calls of that round were answered as not executed.
        const skipped = num(payload['skipped']) || 0;
        if (skipped > 0) {
          this.setStatus(
            'Steer applied — ' + skipped + ' planned tool call(s) were skipped.',
            true,
          );
        }
        break;
      }
      case 'tool-result': {
        const id = str(payload['id']);
        const tool =
          msg.tools.find((t) => t.id && t.id === id) ||
          msg.tools.find((t) => t.state === 'running') ||
          msg.tools[msg.tools.length - 1];
        if (tool) {
          tool.state = 'done';
          tool.ok = payload['ok'] !== false;
          tool.durationMs = num(payload['durationMs']);
          tool.result = (payload['ok'] === false ? '⚠️ ' : '') + str(payload['result']);
          if (payload['truncated']) {
            tool.result += '\n… (' + str(payload['chars']) + ' characters in total)';
          }
          // Failures are the interesting case, so open them right away.
          tool.open = !tool.ok;
        }
        break;
      }
      case 'done': {
        msg.done = true;
        const reply = str(payload['reply']);
        if (reply && !msg.content) msg.content = reply;
        msg.dbId = num(payload['messageId']);
        // Images, audio and video the model produced are stored as attachments.
        const media = payload['media'];
        if (Array.isArray(media) && media.length) {
          msg.attachments = media as Attachment[];
        }
        msg.promptTokens = num(payload['promptTokens']);
        msg.completionTokens = num(payload['completionTokens']);
        msg.cacheReadTokens = num(payload['cacheReadTokens']);
        msg.costUsd = num(payload['costUsd']);
        msg.costSource = str(payload['costSource']) || null;
        msg.model = str(payload['model']) || null;
        this.adoptConversation(payload, run);
        run.totals = {
          promptTokens: num(payload['chatPromptTokens']),
          completionTokens: num(payload['chatCompletionTokens']),
          cacheReadTokens: num(payload['chatCacheReadTokens']),
          costUsd: num(payload['chatCostUsd']),
        };
        if (this.activeKey === run.key) {
          this.chatTotals.set(this.runTotals(run));
        }
        this.loadMedia();
        break;
      }
      case 'error': {
        msg.done = true;
        msg.error = str(payload['message']) || 'unknown error';
        msg.content += (msg.content ? '\n\n' : '') + '**Error:** ' + msg.error;
        break;
      }
    }
    this.touchMessages();
    this.scrollToBottom();
  }

  /**
   * Records the conversation the server created for a run. A stream that finishes after
   * the user switched to another chat must not pull the view back, so the active
   * conversation only changes when this run is the one on screen.
   */
  adoptConversation(payload: Record<string, unknown>, run: Run): void {
    const id = str(payload['conversationId']) || null;
    // Decided before re-keying the run: a run that is on screen follows the chat the
    // server just named, a run in another chat must leave the view alone.
    const onScreen = this.activeKey === run.key;
    if (id && run.conversationId !== id) {
      run.conversationId = id;
      if (this.runs[run.key] === run) {
        delete this.runs[run.key];
      }
      run.key = id;
      this.runs[id] = run;
    }
    const title = str(payload['title']);
    if (title) {
      run.title = title;
    }
    if (onScreen) {
      if (id) {
        this.activeConversationId.set(id);
        this.activeKey = id;
        try {
          localStorage.setItem(ACTIVE_CHAT_KEY, id);
        } catch {
          // storage unavailable
        }
      }
      if (title) this.activeTitle.set(title);
    }
  }

  // ------------------------------------------------------- shell approval

  /** The model reached the configured round limit and asks for more rounds. */
  showRoundLimit(payload: RoundLimitPayload): void {
    this.stopRoundTimer();
    const remaining = payload.timeoutSeconds || 0;
    this.roundLimit.set({
      open: true,
      id: payload.id,
      roundsUsed: payload.roundsUsed || 0,
      limit: payload.limit || 0,
      offeredRounds: payload.offeredRounds || 0,
      remaining,
    });
    if (remaining > 0) {
      this.roundTimer = setInterval(() => {
        const current = this.roundLimit();
        const left = Math.max(0, current.remaining - 1);
        this.roundLimit.set({ ...current, remaining: left, open: left > 0 });
        if (left === 0) this.stopRoundTimer();
      }, 1000);
    }
  }

  async answerRoundLimit(decision: string): Promise<void> {
    const current = this.roundLimit();
    const id = current.id;
    const rounds = current.offeredRounds;
    this.stopRoundTimer();
    this.roundLimit.set(NO_ROUND_LIMIT);
    if (!id) return;
    try {
      await this.api.fetch('/api/rounds/' + encodeURIComponent(id), {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ decision, rounds }),
      });
    } catch (e) {
      this.setStatus('Could not send the round-limit answer: ' + message(e), false);
    }
  }

  private stopRoundTimer(): void {
    if (this.roundTimer !== null) {
      clearInterval(this.roundTimer);
      this.roundTimer = null;
    }
  }

  /** The shell tool asks whether a command may run without the timeout. */
  showApproval(payload: ApprovalPayload): void {
    this.stopApprovalTimer();
    const prefixes =
      payload.prefixes && payload.prefixes.length
        ? payload.prefixes
        : payload.prefix
          ? [payload.prefix]
          : [];
    const remaining = payload.timeoutSeconds || 0;
    this.approval.set({
      open: true,
      id: payload.id,
      command: payload.command || '',
      segment: payload.segment || payload.command || '',
      separator: payload.separator || '',
      prefix: payload.prefix || '',
      prefixes,
      selectedPrefix: payload.prefix || prefixes[0] || '',
      remaining,
      help: NO_HELP,
    });
    if (remaining > 0) {
      this.approvalTimer = setInterval(() => {
        const current = this.approval();
        const left = Math.max(0, current.remaining - 1);
        this.approval.set({ ...current, remaining: left, open: left > 0 });
        if (left === 0) this.stopApprovalTimer();
      }, 1000);
    }
  }

  selectPrefix(prefix: string): void {
    this.approval.update((a) => ({ ...a, selectedPrefix: prefix }));
  }

  closeHelp(): void {
    this.approval.update((a) => ({ ...a, help: NO_HELP }));
  }

  /**
   * Shows the manual page or --help output for the command being approved. Only the
   * first two tokens of the segment are looked up, and the server never runs the pending
   * command line for this. The second token is used only when the command treats `help`
   * as a subcommand (git, docker, npm, …).
   */
  async showHelp(): Promise<void> {
    const tokens = (this.approval().segment || '').trim().split(/\s+/).filter(Boolean);
    const name = tokens[0];
    if (!name) return;
    const sub = tokens.length > 1 ? tokens[1] : '';
    const label = sub ? name + ' ' + sub : name;
    this.approval.update((a) => ({
      ...a,
      help: { open: true, loading: true, text: '', via: '', name: label },
    }));
    try {
      let url = '/api/shell/help?name=' + encodeURIComponent(name);
      if (sub) url += '&sub=' + encodeURIComponent(sub);
      const r = await this.api.fetch(url);
      const j = (await r.json()) as { text?: string; error?: string; via?: string };
      this.approval.update((a) => ({
        ...a,
        help: {
          open: true,
          loading: false,
          name: label,
          text: j.text || j.error || '',
          via: j.via || '',
        },
      }));
    } catch (e) {
      this.approval.update((a) => ({
        ...a,
        help: { open: true, loading: false, name: label, text: message(e), via: '' },
      }));
    }
  }

  async answerApproval(decision: string): Promise<void> {
    const current = this.approval();
    const id = current.id;
    const prefix = current.selectedPrefix || current.prefix || null;
    this.stopApprovalTimer();
    this.approval.set(NO_APPROVAL);
    if (!id) return;
    try {
      await this.api.fetch('/api/shell/approvals/' + encodeURIComponent(id), {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ decision, prefix }),
      });
    } catch (e) {
      this.setStatus('Could not send the approval: ' + message(e), false);
    }
  }

  private stopApprovalTimer(): void {
    if (this.approvalTimer !== null) {
      clearInterval(this.approvalTimer);
      this.approvalTimer = null;
    }
  }

  // ------------------------------------------------------------- attachments

  /** Attachments of an assistant message that are images, audio or video. */
  mediaOf(msg: ChatMessage): Attachment[] {
    if (!msg || !msg.attachments) return [];
    return msg.attachments.filter((a) => {
      const m = (a.mimeType || '').toLowerCase();
      return m.startsWith('image/') || m.startsWith('audio/') || m.startsWith('video/');
    });
  }

  /**
   * A URL the browser can render for an attachment. The download endpoint needs the
   * bearer token, which <img>/<audio>/<video> cannot send, so the bytes are fetched once
   * with the token and exposed as a blob URL.
   */
  mediaSrc(a: Attachment): string {
    return this.mediaUrls()[a.id] || '';
  }

  /** Starts the blob fetch for every media attachment that has none yet. */
  private loadMedia(): void {
    for (const msg of this.messages()) {
      for (const a of this.mediaOf(msg)) {
        if (this.mediaUrls()[a.id] || this.mediaInFlight.has(a.id)) continue;
        this.mediaInFlight.add(a.id);
        void this.api
          .fetch(a.url)
          .then((res) => {
            if (!res.ok) throw new Error('HTTP ' + res.status);
            return res.blob();
          })
          .then((blob) => {
            this.mediaUrls.update((m) => ({ ...m, [a.id]: URL.createObjectURL(blob) }));
          })
          .catch((e: unknown) => {
            this.setStatus('Could not load ' + a.filename + ': ' + message(e), false);
          })
          .finally(() => {
            this.mediaInFlight.delete(a.id);
          });
      }
    }
  }

  /** Uploads the given File objects and stages them for the next message. */
  async uploadFiles(files: File[]): Promise<void> {
    if (!files || !files.length) return;
    this.uploading.set(true);
    try {
      for (const file of files) {
        const form = new FormData();
        form.append('file', file);
        const res = await this.api.fetch('/api/attachments', { method: 'POST', body: form });
        const data = (await res.json().catch(() => ({}))) as Attachment & { error?: string };
        if (!res.ok) {
          this.setStatus(
            'Upload failed for ' + file.name + ': ' + (data.error || 'HTTP ' + res.status),
            false,
          );
          continue;
        }
        this.pendingAttachments.update((list) => [...list, data]);
      }
    } catch (e) {
      this.setStatus('Upload failed: ' + message(e), false);
    } finally {
      this.uploading.set(false);
    }
  }

  onPickFiles(event: Event): void {
    const input = event.target as HTMLInputElement;
    const files = Array.from(input.files || []);
    input.value = '';
    void this.uploadFiles(files);
  }

  onDragOver(event: Event): void {
    event.preventDefault();
    this.dragOver.set(true);
  }

  onDragLeave(event: Event): void {
    event.preventDefault();
    this.dragOver.set(false);
  }

  onDrop(event: Event): void {
    event.preventDefault();
    this.dragOver.set(false);
    const dt = (event as DragEvent).dataTransfer;
    const files = Array.from(dt?.files || []);
    void this.uploadFiles(files);
  }

  /** Removes a staged attachment (also deletes the uploaded file server-side). */
  async removePendingAttachment(id: string): Promise<void> {
    this.pendingAttachments.update((list) => list.filter((a) => a.id !== id));
    try {
      await this.api.fetch('/api/attachments/' + encodeURIComponent(id), { method: 'DELETE' });
    } catch {
      // best effort — the file is orphaned but harmless
    }
  }

  // ------------------------------------------------------------- thinking

  /**
   * Opens or closes the full-screen thinking window of one message. The window belongs
   * to the message, so only the one whose button was clicked is shown.
   */
  toggleThinkingWindow(msg: ChatMessage): void {
    this.thinkingWindowMsgId.update((open) => (open === msg.id ? null : msg.id));
  }

  /** True while the thinking window of the given message is open. */
  thinkingWindowOpen(msg: ChatMessage): boolean {
    return this.thinkingWindowMsgId() === msg.id;
  }

  // ------------------------------------------------------------- editor

  /** Double-click on a message: edit its Markdown source (answers) or text (user messages). */
  openEditor(msg: ChatMessage): void {
    if (!msg || msg.streaming) return;
    this.editor.set({
      open: true,
      msgId: msg.id,
      dbId: msg.dbId || null,
      role: msg.role || 'assistant',
      text: msg.content || '',
      original: msg.content || '',
      tokens:
        msg.promptTokens == null && msg.completionTokens == null ? '' : this.tokenSummary(msg),
      model: msg.model || '',
      preview: false,
      saving: false,
      error: '',
    });
    setTimeout(() => {
      const el = this.editorTextEl()?.nativeElement;
      if (el) {
        el.focus();
        el.setSelectionRange(0, 0);
        el.scrollTop = 0;
      }
    }, 0);
  }

  setEditorText(text: string): void {
    this.editor.update((e) => ({ ...e, text }));
  }

  toggleEditorPreview(): void {
    this.editor.update((e) => ({ ...e, preview: !e.preview }));
  }

  closeEditor(): void {
    this.editor.update((e) => ({ ...e, open: false, saving: false, error: '' }));
  }

  /** Persists the edited Markdown via PUT /api/messages/{id}. */
  async saveEditor(): Promise<void> {
    const ed = this.editor();
    const msg = this.messages().find((m) => m.id === ed.msgId);
    if (!msg || !ed.dbId) return;
    const text = ed.text;
    if (!text.trim()) {
      this.editor.update((e) => ({ ...e, error: 'Content must not be empty.' }));
      return;
    }
    if (ed.role === 'user') {
      // Editing a user message re-sends it as the current turn: the server removes this
      // message and everything after it, then answers the edited text.
      if (this.isStreaming()) {
        this.editor.update((e) => ({ ...e, error: 'Wait for the current answer to finish.' }));
        return;
      }
      const index = this.messages().findIndex((m) => m.id === msg.id);
      if (index < 0) return;
      const editId = ed.dbId;
      this.closeEditor();
      this.messages.update((list) => list.slice(0, index));
      await this.sendMessage(text.trim(), [], editId);
      return;
    }
    if (text === ed.original) {
      const ok = confirm(
        'The text is unchanged.\n\n' +
          'Editing has to be done in the upper textarea (the Markdown source), ' +
          'not in the preview or the chat input box.\n\n' +
          'Save anyway?',
      );
      if (!ok) {
        this.editor.update((e) => ({ ...e, preview: false }));
        setTimeout(() => this.editorTextEl()?.nativeElement?.focus(), 0);
        return;
      }
    }
    this.editor.update((e) => ({ ...e, saving: true, error: '' }));
    try {
      const res = await this.api.fetch('/api/messages/' + encodeURIComponent(ed.dbId), {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ content: text }),
      });
      const data = (await res.json().catch(() => ({}))) as { content?: string; error?: string };
      if (!res.ok) {
        this.editor.update((e) => ({
          ...e,
          error: data.error || 'Save failed: HTTP ' + res.status,
        }));
        return;
      }
      msg.content = data.content != null ? data.content : text;
      msg.edited = true;
      this.touchMessages();
      this.closeEditor();
    } catch (e) {
      this.editor.update((e) => ({ ...e, error: 'Save failed: ' + message(e) }));
    } finally {
      this.editor.update((e) => ({ ...e, saving: false }));
    }
  }

  // ------------------------------------------------------------- download

  /** Downloads the open conversation as a Markdown file. */
  async downloadMarkdown(): Promise<void> {
    const id = this.activeConversationId();
    if (!id) return;
    await this.downloadConversation(id, this.activeTitle());
  }

  /** Downloads one conversation as a Markdown file. */
  async downloadConversation(id: string, title: string): Promise<void> {
    if (!id) return;
    try {
      const res = await this.api.fetch('/api/conversations/' + encodeURIComponent(id) + '/markdown');
      if (!res.ok) {
        this.setStatus('Download failed: HTTP ' + res.status, false);
        return;
      }
      const blob = await res.blob();
      const disposition = res.headers.get('Content-Disposition') || '';
      const match = /filename\*?=(?:UTF-8'')?"?([^";]+)"?/i.exec(disposition);
      let filename = match ? decodeURIComponent(match[1]) : '';
      if (!filename) {
        const slug =
          String(title || 'chat')
            .replace(/[^a-zA-Z0-9._-]+/g, '-')
            .replace(/^-+|-+$/g, '') || 'chat';
        filename = slug + '.md';
      }
      const url = URL.createObjectURL(blob);
      const a = document.createElement('a');
      a.href = url;
      a.download = filename;
      document.body.appendChild(a);
      a.click();
      a.remove();
      setTimeout(() => URL.revokeObjectURL(url), 1000);
    } catch (e) {
      this.setStatus('Download failed: ' + message(e), false);
    }
  }

  // ------------------------------------------------------------- manage chats

  /** Opens the dialog listing every known chat for rename / delete / download. */
  async openManage(): Promise<void> {
    await this.loadConversations();
    this.manage.set({
      open: true,
      busy: false,
      error: '',
      rows: this.conversations().map((c) => ({
        id: c.id,
        title: c.title || '',
        originalTitle: c.title || '',
        messageCount: c.messageCount || 0,
        del: false,
      })),
    });
  }

  closeManage(): void {
    this.manage.set(NO_MANAGE);
  }

  setRowTitle(index: number, title: string): void {
    this.manage.update((m) => ({
      ...m,
      rows: m.rows.map((r, i) => (i === index ? { ...r, title } : r)),
    }));
  }

  setRowDelete(index: number, del: boolean): void {
    this.manage.update((m) => ({
      ...m,
      rows: m.rows.map((r, i) => (i === index ? { ...r, del } : r)),
    }));
  }

  /** True when at least one row is marked for deletion or has a changed title. */
  manageDirty(): boolean {
    return this.manage().rows.some((r) => r.del || r.title.trim() !== r.originalTitle);
  }

  manageSummary(): string {
    const rows = this.manage().rows;
    const deletes = rows.filter((r) => r.del).length;
    const renames = rows.filter((r) => !r.del && r.title.trim() !== r.originalTitle).length;
    const parts: string[] = [];
    if (renames) parts.push(renames + (renames === 1 ? ' rename' : ' renames'));
    if (deletes) parts.push(deletes + (deletes === 1 ? ' deletion' : ' deletions'));
    return parts.length ? parts.join(' · ') : 'No changes yet';
  }

  /** Applies the marked deletions and title edits, then reloads the chat list. */
  async applyManage(): Promise<void> {
    if (this.manage().busy) return;
    const rows = this.manage().rows.slice();
    const deletes = rows.filter((r) => r.del);
    const renames = rows.filter((r) => !r.del && r.title.trim() !== r.originalTitle);
    if (
      deletes.length &&
      !confirm(
        'Delete ' +
          deletes.length +
          (deletes.length === 1 ? ' chat' : ' chats') +
          ' and all of their messages?',
      )
    ) {
      return;
    }
    this.manage.update((m) => ({ ...m, busy: true, error: '' }));
    try {
      for (const row of deletes) {
        const res = await this.api.fetch('/api/conversations/' + encodeURIComponent(row.id), {
          method: 'DELETE',
        });
        if (!res.ok && res.status !== 204) {
          throw new Error('Delete failed for "' + row.originalTitle + '": HTTP ' + res.status);
        }
        this.forgetRun(row.id);
        if (this.activeConversationId() === row.id) {
          this.newChat();
        }
      }
      for (const row of renames) {
        const title = row.title.trim();
        if (!title) {
          throw new Error('Title must not be empty.');
        }
        const res = await this.api.fetch('/api/conversations/' + encodeURIComponent(row.id), {
          method: 'PUT',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ title }),
        });
        if (!res.ok) {
          throw new Error('Rename failed for "' + row.originalTitle + '": HTTP ' + res.status);
        }
        if (this.activeConversationId() === row.id) {
          this.activeTitle.set(title);
        }
        if (this.runs[row.id]) {
          this.runs[row.id].title = title;
        }
      }
      await this.loadConversations();
      this.closeManage();
    } catch (e) {
      this.manage.update((m) => ({ ...m, error: message(e) }));
      await this.loadConversations();
    } finally {
      this.manage.update((m) => ({ ...m, busy: false }));
    }
  }

  // ------------------------------------------------------------- internals

  /** Re-emits the message list so the template re-reads the mutated message objects. */
  private touchMessages(): void {
    this.messages.update((list) => list.slice());
  }
}

interface ApprovalPayload {
  id: string;
  command?: string;
  segment?: string;
  separator?: string;
  prefix?: string;
  prefixes?: string[];
  timeoutSeconds?: number;
}

interface RoundLimitPayload {
  id: string;
  roundsUsed?: number;
  limit?: number;
  offeredRounds?: number;
  timeoutSeconds?: number;
}

function message(e: unknown): string {
  return e instanceof Error ? e.message : String(e);
}

function isAuth(e: unknown): boolean {
  return !!(e && typeof e === 'object' && (e as { auth?: boolean }).auth);
}

function str(v: unknown): string {
  return v === null || v === undefined ? '' : String(v);
}

function num(v: unknown): number | null {
  if (v === null || v === undefined || v === '') return null;
  const n = Number(v);
  return Number.isFinite(n) ? n : null;
}
