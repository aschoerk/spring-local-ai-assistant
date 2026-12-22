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
import {
  AllowlistView,
  FetchForm,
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
      await this.loadAllowlist();
      await this.loadModels(false);
    } catch (e) {
      if (!this.reportAuth(e)) {
        this.setStatus('Could not load settings: ' + message(e), false);
      }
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
    this.llmForm.set({
      provider: s.provider,
      baseUrl: s.baseUrl,
      apiKey: '',
      model: s.model,
      models: (s.models || (s.model ? [s.model] : [])).slice(),
      temperature: s.temperature,
    });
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
    if (f.apiKey && f.apiKey.trim()) {
      body.apiKey = f.apiKey;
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
    const llm = this.llm();
    if (!this.llmForm().apiKey && llm.apiKeyRequired && !llm.apiKeyConfigured) {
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

  async saveLlm(): Promise<void> {
    this.busy.set(true);
    this.setStatus('Saving LLM settings…', true);
    try {
      const data = await this.api.saveLlm(this.llmPayload());
      this.applyLlm(data);
      this.setStatus(`Applied ${data.providerLabel} / ${data.model}`, true);
    } catch (e) {
      if (!this.reportAuth(e)) {
        this.setStatus('Save failed: ' + message(e), false);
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
