/** Response shapes of the /api/settings and /api/shell endpoints (see SettingsController). */

export interface LlmView {
  provider: string;
  providerLabel: string;
  baseUrl: string;
  model: string;
  models: string[];
  temperature: number;
  /** The temperature actually sent: model layer, else connection default, else global. */
  effectiveTemperature?: number;
  /** False when the active model must not receive a temperature parameter at all. */
  sendsTemperature?: boolean;
  /** The merged per-model layer of the active model. */
  modelSettings?: ModelSettingsView;
  /** True only for the server-side fallback key (app.ai.api-key); browser keys never show here. */
  apiKeyConfigured: boolean;
  apiKeyMasked: string;
  apiKeyRequired: boolean;
  activeConnection: string;
  connections: LlmConnection[];
}

/**
 * One layer of per-model settings. `null` means "inherit from the layer below"; for the
 * image flags "auto" means "decide from the provider's model list".
 */
export interface ModelSettingsView {
  temperature: number | null;
  sendTemperature: boolean | null;
  maxToolRounds: number | null;
  imageInput: string;
  imageOutput: string;
  maxOutputTokens: number | null;
  /** Largest prompt the model accepts, in tokens. Stored only; nothing reads it yet. */
  maxContextWindow: number | null;
  /** Tool name -> false when the model must not get that tool. */
  tools: Record<string, boolean>;
}

/** One configured endpoint. The API key is not part of it — it lives in the browser. */
export interface LlmConnection {
  id: string;
  label: string;
  provider: string;
  providerLabel: string;
  baseUrl: string;
  model: string;
  models: string[];
  requiresApiKey: boolean;
  /** Applies to every model of this connection. */
  defaults?: ModelSettingsView;
  /** Per model id overrides. */
  modelSettings?: Record<string, ModelSettingsView>;
}

/** What POST/PUT /api/settings/connections accept. */
export interface ConnectionPayload {
  id?: string;
  label?: string;
  provider: string;
  baseUrl: string;
  model: string;
  models: string[];
  /** The connection's default temperature; not the installation-wide value. */
  temperature?: number;
  defaults?: Partial<ModelSettingsView>;
  modelSettings?: Record<string, Partial<ModelSettingsView>>;
  /** Used to validate and test the connection; never stored. */
  apiKey?: string;
}

/** One entry of the tool catalog the settings page offers as per-model switches. */
export interface ToolCatalogEntry {
  name: string;
  description: string;
  enabledGlobally: boolean;
}

/** Where this machine's settings file lives and which keys it overrides. */
export interface HostView {
  id: string;
  file: string;
  available: boolean;
  exists: boolean;
  overriddenKeys: string[];
}

export interface ProviderPreset {
  id: string;
  label: string;
  baseUrl: string;
  requiresApiKey: boolean;
  defaultModel: string;
}

export interface ToolsView {
  allowedBasePath: string;
  allowedBasePathExists: boolean;
  shellEnabled: boolean;
  shellTimeoutSeconds: number;
  shellMaxOutputChars: number;
  maxToolRounds: number;
  shellAllowlist: string[];
  shellAlwaysAsk: string[];
  searchBaseUrl: string;
  searchEnabled: boolean;
  searchMaxResults: number;
  searchLanguage: string;
  searchCategories: string;
  searchTimeoutSeconds: number;
  searchMaxOutputChars: number;
  fetchEnabled: boolean;
  fetchTimeoutSeconds: number;
  fetchMaxChars: number;
  fetchAllowlist: string;
  fetchDenylist: string;
  mavenTimeoutSeconds: number;
  playwrightTimeoutSeconds: number;
  angularTimeoutSeconds: number;
  configDir: string;
  configProtectionDisabled: boolean;
  protectedFiles: string[];
  shellSandbox: boolean;
  /** Where this machine's settings file lives and which keys it overrides. */
  host: HostView;
  /** The keys that belong to this machine and are stored in the host file. */
  machineKeys: string[];
}

export interface AllowlistView {
  session: string[];
  forever: string[];
  alwaysAsk: string[];
}

/**
 * What the provider publishes about one model: the modalities it reads and writes and its
 * price. Shown in the model picker so the user sees what a model does before adding it.
 */
export interface ModelDetail {
  input: string[];
  output: string[];
  /** True when the model accepts images (an attached picture reaches it). */
  imageInput: boolean;
  /** True when the model generates images (the answer contains a picture). */
  imageOutput: boolean;
  /** Price as the provider publishes it, e.g. "$3/M in, $15/M out" or "$0.01 / image". */
  price: string;
}

export interface ProbeResult {
  ok: boolean;
  error?: string;
  latencyMs?: number;
  baseUrl?: string;
  model?: string;
  reply?: string;
  modelCount?: number;
  models?: string[];
  /** Modalities and price per model id, keyed by the id in `models`. */
  details?: Record<string, ModelDetail>;
}

export interface SearchTestResult {
  ok: boolean;
  latencyMs: number;
  baseUrl?: string;
  preview?: string;
  error?: string;
}

/** What PUT /api/settings and the probe endpoints accept. */
export interface LlmPayload {
  provider: string;
  baseUrl: string;
  model: string;
  models: string[];
  temperature: number;
  apiKey?: string;
}

export interface LlmForm extends Omit<LlmPayload, 'apiKey'> {
  apiKey: string;
}

export interface ToolsForm {
  allowedBasePath: string;
  shellEnabled: boolean;
  shellTimeoutSeconds: number;
  shellMaxOutputChars: number;
  maxToolRounds: number;
  mavenTimeoutSeconds: number;
  playwrightTimeoutSeconds: number;
  angularTimeoutSeconds: number;
}

/** What the per-model expander edits for one model id. */
export interface ModelDraft {
  temperature: number | null;
  sendTemperature: boolean;
  maxToolRounds: number | null;
  imageInput: string;
  imageOutput: string;
  maxOutputTokens: number | null;
  /** Largest prompt the model accepts, in tokens; null inherits. */
  maxContextWindow: number | null;
  /** Tools switched off for this model; everything else stays as the machine allows. */
  toolsOff: string[];
}

export interface SearchForm {
  searchBaseUrl: string;
  searchLanguage: string;
  searchCategories: string;
  searchMaxResults: number;
  searchTimeoutSeconds: number;
  searchMaxOutputChars: number;
}

export interface FetchForm {
  fetchEnabled: boolean;
  fetchTimeoutSeconds: number;
  fetchMaxChars: number;
  fetchAllowlist: string;
  fetchDenylist: string;
}
