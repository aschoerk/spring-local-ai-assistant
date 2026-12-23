import {
  ChangeDetectionStrategy,
  Component,
  ElementRef,
  HostListener,
  OnInit,
  computed,
  inject,
  signal,
  viewChild,
} from '@angular/core';
import { FormsModule } from '@angular/forms';
import { ApiError, SettingsApi } from './settings-api';
import { ProviderKeys } from './provider-keys';
import {
  AllowlistView,
  ConnectionPayload,
  FetchForm,
  LlmConnection,
  LlmForm,
  LlmPayload,
  LlmView,
  ProviderPreset,
  SearchForm,
  ToolsForm,
  ToolsView,
} from './models';

const EMPTY_LLM: LlmView = {
  provider: '',
  providerLabel: '',
  baseUrl: '',
  model: '',
  models: [],
  temperature: 0.7,
  apiKeyConfigured: false,
  apiKeyMasked: '',
  apiKeyRequired: true,
  activeConnection: '',
  connections: [],
};

const EMPTY_TOOLS: ToolsView = {
  allowedBasePath: '',
  allowedBasePathExists: false,
  shellEnabled: true,
  shellTimeoutSeconds: 60,
  shellMaxOutputChars: 20000,
  maxToolRounds: 12,
  shellAllowlist: [],
  shellAlwaysAsk: [],
  searchBaseUrl: '',
  searchEnabled: false,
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
  configDir: '',
  configProtectionDisabled: false,
  protectedFiles: [],
  shellSandbox: true,
};

@Component({
  selector: 'app-settings-page',
  imports: [FormsModule],
  changeDetection: ChangeDetectionStrategy.OnPush,
  templateUrl: './settings-page.html',
})
export class SettingsPage implements OnInit {
  private readonly api = inject(SettingsApi);
  private readonly keys = inject(ProviderKeys);

  // ---- global status
  readonly busy = signal(false);
  readonly status = signal('');
  readonly statusOk = signal(true);

  // ---- API token
  readonly apiToken = signal('');
  readonly showToken = signal(false);

  // ---- LLM
  readonly providers = signal<ProviderPreset[]>([]);
  readonly llm = signal<LlmView>(EMPTY_LLM);
  readonly llmForm = signal<LlmForm>({
    provider: '',
    baseUrl: '',
    apiKey: '',
    model: '',
    models: [],
    temperature: 0.7,
  });
  /** Id of the connection the form edits; '' means the form defines a new one. */
  readonly editingId = signal('');
  readonly editingLabel = signal('');
  /** True while the key field shows the stored key instead of dots. */
  readonly showKey = signal(false);
  readonly connections = computed<LlmConnection[]>(() => this.llm().connections || []);
  readonly modelList = signal<string[]>([]);
  readonly modelFilter = signal('');
  readonly modelOpen = signal(false);
  readonly modelError = signal('');
  readonly modelInfo = signal('');
  readonly loadingModels = signal(false);

  // ---- tools / search / fetch
  readonly tools = signal<ToolsView>(EMPTY_TOOLS);
  readonly toolsForm = signal<ToolsForm>({
    allowedBasePath: '',
    shellEnabled: true,
    shellTimeoutSeconds: 60,
    shellMaxOutputChars: 20000,
    maxToolRounds: 12,
  });
  readonly searchForm = signal<SearchForm>({
    searchBaseUrl: '',
    searchLanguage: 'en',
    searchCategories: 'general',
    searchMaxResults: 5,
    searchTimeoutSeconds: 15,
    searchMaxOutputChars: 6000,
  });
  readonly fetchForm = signal<FetchForm>({
    fetchEnabled: true,
    fetchTimeoutSeconds: 20,
    fetchMaxChars: 30000,
    fetchAllowlist: '',
    fetchDenylist: '',
  });
  readonly searchQuery = signal('');
  readonly searchPreview = signal('');
  readonly searchPreviewOk = signal(true);
  readonly searching = signal(false);
  readonly sessionAllowlist = signal<string[]>([]);
  readonly alwaysAsk = signal<string[]>([]);
  readonly newAllowlistPrefix = signal('');

  /** The model picker closes on a click outside itself. */
  private readonly modelPicker = viewChild<ElementRef<HTMLElement>>('modelPicker');
  private readonly modelFilterInput = viewChild<ElementRef<HTMLInputElement>>('modelFilterInput');

  readonly filteredModels = computed(() => {
    const needle = this.modelFilter().trim().toLowerCase();
    const list = needle
      ? this.modelList().filter((m) => m.toLowerCase().includes(needle))
      : this.modelList();
    return list.slice(0, 500);
  });

  async ngOnInit(): Promise<void> {
    this.apiToken.set(this.api.readToken());
    try {
      const [llm, presets, toolSettings] = await Promise.all([
        this.api.settings(),
        this.api.providers(),
        this.api.tools(),
      ]);
      this.providers.set(presets);
      this.applyLlm(llm);
      this.applyTools(toolSettings);
      // A settings file written by an older version still holds the key. Take it over
      // into this browser once, so the user does not have to type it again.
      await this.takeoverLegacyKey();
      await this.loadAllowlist();
      await this.loadModels(false);
    } catch (e) {
      if (!this.reportAuth(e)) {
        this.setStatus('Could not load settings: ' + message(e), false);
      }
    }
  }

  /**
   * Moves the key of an old {@code ai-settings.json} into this browser. The server drops
   * it from the file, so this happens exactly once; afterwards the call returns ''.
   */
  private async takeoverLegacyKey(): Promise<void> {
    try {
      const key = await this.api.takeoverKey();
      if (key && this.llm().activeConnection && !this.keys.has(this.llm().activeConnection)) {
        this.keys.set(this.llm().activeConnection, key);
        this.llmForm.update((f) => ({ ...f, apiKey: key }));
        this.setStatus(
          'The API key from the old settings file was moved into this browser. ' +
            'The server no longer stores it.',
          true,
        );
      }
    } catch {
      // Not fatal: the user can enter the key by hand.
    }
  }

  setStatus(text: string, ok: boolean): void {
    this.status.set(text);
    this.statusOk.set(ok);
  }

  // ------------------------------------------------------------ API token

  saveApiToken(): void {
    const token = this.apiToken().trim();
    const previous = this.api.readToken();
    this.apiToken.set(token);
    this.api.writeToken(token);
    // Reload so every section is fetched again with the new token.
    if (token !== previous) {
      location.reload();
    }
  }

  private reportAuth(e: unknown): boolean {
    if (e instanceof ApiError && e.auth) {
      this.setStatus(
        'Unauthorized (401): missing or invalid API token' +
          '\nEnter the API token from the first browser in the API token section.',
        false,
      );
      return true;
    }
    return false;
  }

  // ---------------------------------------------------------------- LLM

  private applyLlm(s: LlmView): void {
    this.llm.set(s);
    const active = (s.connections || []).find((c) => c.id === s.activeConnection);
    if (active) {
      this.fillForm(active, s.temperature);
    } else {
      // A server without a connection list: keep the flat fields.
      this.editingId.set(s.activeConnection || '');
      this.editingLabel.set(s.providerLabel || '');
      this.llmForm.set({
        provider: s.provider,
        baseUrl: s.baseUrl,
        apiKey: this.keys.get(s.activeConnection || ''),
        model: s.model,
        models: (s.models || (s.model ? [s.model] : [])).slice(),
        temperature: s.temperature,
      });
    }
    this.showKey.set(false);
  }

  private fillForm(c: LlmConnection, temperature: number): void {
    this.editingId.set(c.id);
    this.editingLabel.set(c.label || c.providerLabel || c.id);
    this.llmForm.set({
      provider: c.provider,
      baseUrl: c.baseUrl,
      apiKey: this.keys.get(c.id),
      model: c.model,
      models: (c.models || (c.model ? [c.model] : [])).slice(),
      temperature,
    });
  }

  /** Selects a connection for editing; the form is filled from the stored connection. */
  editConnection(id: string): void {
    const conn = this.connections().find((c) => c.id === id);
    if (!conn) return;
    this.fillForm(conn, this.llm().temperature);
    this.showKey.set(false);
    this.modelList.set([]);
    this.modelError.set('');
    this.modelInfo.set('');
  }

  /** Empties the form so it defines a new connection. */
  newConnection(): void {
    const preset = this.providers()[0];
    this.editingId.set('');
    this.editingLabel.set('');
    this.llmForm.set({
      provider: preset?.id || '',
      baseUrl: preset?.baseUrl || '',
      apiKey: '',
      model: preset?.defaultModel || '',
      models: preset?.defaultModel ? [preset.defaultModel] : [],
      temperature: this.llm().temperature,
    });
    this.showKey.set(false);
    this.modelList.set([]);
    this.modelError.set('');
    this.modelInfo.set('');
  }

  /** True when this browser holds a key for the connection being edited. */
  keyStored(): boolean {
    return this.keys.has(this.editingId());
  }

  /** True when this browser holds a key for the given connection. */
  keyStoredFor(id: string): boolean {
    return this.keys.has(id);
  }

  /** "sk-or-…c0ffee" — enough to identify a key, not enough to use it. */
  maskKey(key: string): string {
    return ProviderKeys.mask(key);
  }

  /** The key the form currently holds for the connection being edited. */
  private keyForForm(): string {
    return (this.llmForm().apiKey || '').trim() || this.keys.get(this.editingId());
  }

  private llmPayload(): LlmPayload {
    const f = this.llmForm();
    const body: LlmPayload = {
      provider: f.provider,
      baseUrl: f.baseUrl,
      model: f.model,
      models: f.models,
      temperature: f.temperature,
    };
    const key = this.keyForForm();
    if (key) {
      body.apiKey = key;
    }
    return body;
  }

  private connectionPayload(): ConnectionPayload {
    const f = this.llmForm();
    const body: ConnectionPayload = {
      label: this.editingLabel().trim() || undefined,
      provider: f.provider,
      baseUrl: f.baseUrl,
      model: f.model,
      models: f.models,
      temperature: f.temperature,
    };
    const key = this.keyForForm();
    if (key) {
      body.apiKey = key;
    }
    return body;
  }

  async onProviderChange(): Promise<void> {
    const preset = this.providers().find((p) => p.id === this.llmForm().provider);
    if (!preset) return;
    this.llmForm.update((f) => ({
      ...f,
      baseUrl: preset.baseUrl,
      model: preset.defaultModel || '',
      models: preset.defaultModel ? [preset.defaultModel] : [],
    }));
    this.modelList.set([]);
    this.modelError.set('');
    await this.loadModels(false);
  }

  toggleModelList(): void {
    this.modelOpen.update((open) => !open);
    if (this.modelOpen()) {
      // The filter field takes focus once the list is on screen.
      setTimeout(() => this.modelFilterInput()?.nativeElement.focus());
    }
  }

  @HostListener('document:click', ['$event'])
  onDocumentClick(event: MouseEvent): void {
    if (!this.modelOpen()) return;
    const host = this.modelPicker()?.nativeElement;
    if (host && event.target instanceof Node && host.contains(event.target)) return;
    this.modelOpen.set(false);
  }

  /** Adds a model to the available list (and makes it active when it is the first). */
  addModel(id: string): void {
    const model = (id || '').trim();
    this.modelOpen.set(false);
    this.modelFilter.set('');
    if (!model) return;
    this.llmForm.update((f) => {
      const models = f.models.includes(model) ? f.models : [...f.models, model];
      return { ...f, models, model: f.model || model };
    });
  }

  removeModel(id: string): void {
    this.llmForm.update((f) => {
      const models = f.models.filter((m) => m !== id);
      return { ...f, models, model: f.model === id ? (models[0] || '') : f.model };
    });
  }

  pickFirstMatch(): void {
    const typed = this.modelFilter().trim();
    const matches = this.filteredModels();
    if (matches.length > 0) {
      this.addModel(matches[0]);
    } else if (typed) {
      this.addModel(typed);
    }
  }

  async loadModels(announce: boolean): Promise<void> {
    const preset = this.providers().find((p) => p.id === this.llmForm().provider);
    if (!this.keyForForm() && preset?.requiresApiKey) {
      this.modelList.set(this.llmForm().models.slice());
      this.modelError.set('');
      return;
    }
    this.loadingModels.set(true);
    this.modelError.set('');
    try {
      const data = await this.api.listModels(this.llmPayload());
      if (!data.ok) {
        this.modelError.set(data.error || 'Could not load models.');
        return;
      }
      const list = (data.models || []).slice();
      for (const m of this.llmForm().models) {
        if (!list.includes(m)) {
          list.unshift(m);
        }
      }
      this.modelList.set(list);
      this.modelInfo.set(`${data.modelCount} models`);
      if (announce) {
        this.setStatus(
          `Loaded ${data.modelCount} models from ${data.baseUrl} (${data.latencyMs} ms)`,
          true,
        );
      }
    } catch (e) {
      if (!this.reportAuth(e)) {
        this.modelError.set(message(e));
      }
    } finally {
      this.loadingModels.set(false);
    }
  }

  async testProvider(): Promise<void> {
    this.busy.set(true);
    this.setStatus('Testing provider…', true);
    try {
      const data = await this.api.testProvider(this.llmPayload());
      if (data.ok) {
        this.setStatus(
          `Provider OK (${data.latencyMs} ms) at ${data.baseUrl} — ` +
            `${data.modelCount} models available`,
          true,
        );
        await this.loadModels(false);
      } else {
        this.setStatus('Provider test failed: ' + data.error, false);
      }
    } catch (e) {
      if (!this.reportAuth(e)) {
        this.setStatus('Provider test failed: ' + message(e), false);
      }
    } finally {
      this.busy.set(false);
    }
  }

  async testModel(): Promise<void> {
    this.busy.set(true);
    this.setStatus('Testing model…', true);
    try {
      const data = await this.api.testModel(this.llmPayload());
      if (data.ok) {
        this.setStatus(
          `Model OK (${data.latencyMs} ms): ${data.model} replied "${data.reply}"`,
          true,
        );
      } else {
        this.setStatus('Model test failed: ' + data.error, false);
      }
    } catch (e) {
      if (!this.reportAuth(e)) {
        this.setStatus('Model test failed: ' + message(e), false);
      }
    } finally {
      this.busy.set(false);
    }
  }

  /**
   * Saves the connection the form edits. The API key goes along to validate the
   * connection and is then kept in this browser — the server stores none.
   */
  async saveConnection(): Promise<void> {
    this.busy.set(true);
    this.setStatus('Saving LLM connection…', true);
    try {
      const id = this.editingId();
      const payload = this.connectionPayload();
      const data = id
        ? await this.api.updateConnection(id, payload)
        : await this.api.addConnection(payload);
      // The server assigns the id of a new connection; the key is stored under it.
      const savedId = id || this.newestConnectionId(data, payload);
      if (savedId) {
        this.keys.set(savedId, this.keyForForm());
      }
      this.applyLlm(data);
      const conn = (data.connections || []).find((c) => c.id === savedId);
      if (conn) {
        this.fillForm(conn, data.temperature);
      }
      this.setStatus(
        `Saved ${conn ? conn.label + ' / ' + conn.model : data.model}` +
          (this.keys.has(savedId) ? ' — API key kept in this browser' : ''),
        true,
      );
    } catch (e) {
      if (!this.reportAuth(e)) {
        this.setStatus('Save failed: ' + message(e), false);
      }
    } finally {
      this.busy.set(false);
    }
  }

  /** The id the server gave the connection that was just added. */
  private newestConnectionId(data: LlmView, payload: ConnectionPayload): string {
    const known = new Set(this.connections().map((c) => c.id));
    const added = (data.connections || []).find((c) => !known.has(c.id));
    if (added) return added.id;
    // Fall back to a match on the fields that identify the connection.
    const match = (data.connections || []).find(
      (c) => c.provider === payload.provider && c.baseUrl === payload.baseUrl,
    );
    return match?.id || data.activeConnection || '';
  }

  async activateConnection(id: string): Promise<void> {
    this.busy.set(true);
    try {
      const data = await this.api.activateConnection(id);
      this.applyLlm(data);
      this.setStatus(`New messages go to ${data.providerLabel} / ${data.model}`, true);
    } catch (e) {
      if (!this.reportAuth(e)) {
        this.setStatus('Could not activate the connection: ' + message(e), false);
      }
    } finally {
      this.busy.set(false);
    }
  }

  async deleteConnection(id: string): Promise<void> {
    this.busy.set(true);
    try {
      const data = await this.api.deleteConnection(id);
      // The key of a deleted connection is useless; drop it from this browser too.
      this.keys.remove(id);
      this.applyLlm(data);
      this.setStatus('Connection deleted', true);
    } catch (e) {
      if (!this.reportAuth(e)) {
        this.setStatus('Could not delete the connection: ' + message(e), false);
      }
    } finally {
      this.busy.set(false);
    }
  }

  // -------------------------------------------------------------- tools

  private applyTools(s: ToolsView): void {
    this.tools.set(s);
    this.toolsForm.set({
      allowedBasePath: s.allowedBasePath,
      shellEnabled: s.shellEnabled,
      shellTimeoutSeconds: s.shellTimeoutSeconds,
      shellMaxOutputChars: s.shellMaxOutputChars,
      maxToolRounds: s.maxToolRounds,
    });
    this.searchForm.set({
      searchBaseUrl: s.searchBaseUrl || '',
      searchLanguage: s.searchLanguage || 'en',
      searchCategories: s.searchCategories || 'general',
      searchMaxResults: s.searchMaxResults,
      searchTimeoutSeconds: s.searchTimeoutSeconds,
      searchMaxOutputChars: s.searchMaxOutputChars,
    });
    this.fetchForm.set({
      fetchEnabled: s.fetchEnabled,
      fetchTimeoutSeconds: s.fetchTimeoutSeconds,
      fetchMaxChars: s.fetchMaxChars,
      fetchAllowlist: s.fetchAllowlist || '',
      fetchDenylist: s.fetchDenylist || '',
    });
  }

  private async putTools(payload: Partial<ToolsView>, successMessage: string): Promise<void> {
    this.busy.set(true);
    this.setStatus('Saving…', true);
    try {
      const data = await this.api.saveTools(payload);
      this.applyTools(data);
      this.setStatus(successMessage, true);
    } catch (e) {
      if (!this.reportAuth(e)) {
        this.setStatus('Save failed: ' + message(e), false);
      }
    } finally {
      this.busy.set(false);
    }
  }

  saveSearch(): void {
    const f = this.searchForm();
    void this.putTools(
      {
        searchBaseUrl: f.searchBaseUrl,
        searchLanguage: f.searchLanguage,
        searchCategories: f.searchCategories,
        searchMaxResults: f.searchMaxResults,
        searchTimeoutSeconds: f.searchTimeoutSeconds,
        searchMaxOutputChars: f.searchMaxOutputChars,
      },
      f.searchBaseUrl
        ? `Saved SearXNG settings for ${f.searchBaseUrl}`
        : 'Saved — web search is now disabled',
    );
  }

  saveTools(): void {
    const f = this.toolsForm();
    void this.putTools(
      {
        allowedBasePath: f.allowedBasePath,
        shellEnabled: f.shellEnabled,
        shellTimeoutSeconds: f.shellTimeoutSeconds,
        shellMaxOutputChars: f.shellMaxOutputChars,
        maxToolRounds: f.maxToolRounds,
      },
      'Saved tool settings',
    );
  }

  saveFetch(): void {
    const f = this.fetchForm();
    void this.putTools(
      {
        fetchEnabled: f.fetchEnabled,
        fetchTimeoutSeconds: f.fetchTimeoutSeconds,
        fetchMaxChars: f.fetchMaxChars,
        fetchAllowlist: f.fetchAllowlist,
        fetchDenylist: f.fetchDenylist,
      },
      f.fetchEnabled ? 'Saved fetch settings' : 'Saved — the fetch tool is now disabled',
    );
  }

  // ------------------------------------------------------- shell allowlist

  private applyAllowlist(data: AllowlistView): void {
    this.sessionAllowlist.set(data.session || []);
    this.tools.update((t) => ({ ...t, shellAllowlist: data.forever || [] }));
    this.alwaysAsk.set(data.alwaysAsk || []);
  }

  async loadAllowlist(): Promise<void> {
    try {
      this.applyAllowlist(await this.api.allowlist());
    } catch (e) {
      if (!this.reportAuth(e)) {
        this.setStatus('Could not load the shell allowlist: ' + message(e), false);
      }
    }
  }

  async addAllowlist(scope: 'session' | 'forever' | 'always-ask'): Promise<void> {
    const prefix = this.newAllowlistPrefix().trim();
    if (!prefix) return;
    this.busy.set(true);
    try {
      this.applyAllowlist(await this.api.addAllowlist(prefix, scope));
      this.newAllowlistPrefix.set('');
      const label =
        scope === 'forever'
          ? 'forever'
          : scope === 'always-ask'
            ? 'as always-ask'
            : 'for this session';
      this.setStatus(`Allowed '${prefix}' ${label}`, true);
    } catch (e) {
      if (!this.reportAuth(e)) {
        this.setStatus('Could not add the prefix: ' + message(e), false);
      }
    } finally {
      this.busy.set(false);
    }
  }

  async removeAllowlist(prefix: string, scope: 'session' | 'forever' | 'always-ask'): Promise<void> {
    this.busy.set(true);
    try {
      this.applyAllowlist(await this.api.removeAllowlist(prefix, scope));
      this.setStatus(`Removed '${prefix}'`, true);
    } catch (e) {
      if (!this.reportAuth(e)) {
        this.setStatus('Could not remove the prefix: ' + message(e), false);
      }
    } finally {
      this.busy.set(false);
    }
  }

  // --------------------------------------------------------- test search

  async testSearch(): Promise<void> {
    this.searching.set(true);
    this.searchPreview.set('');
    try {
      const data = await this.api.testSearch(this.searchQuery(), this.searchForm());
      this.searchPreviewOk.set(!!data.ok);
      this.searchPreview.set(
        data.ok ? `${data.preview}\n\n(${data.latencyMs} ms)` : (data.error || ''),
      );
    } catch (e) {
      if (!this.reportAuth(e)) {
        this.searchPreviewOk.set(false);
        this.searchPreview.set('Search test failed: ' + message(e));
      }
    } finally {
      this.searching.set(false);
    }
  }
}

function message(e: unknown): string {
  return e instanceof Error ? e.message : String(e);
}
