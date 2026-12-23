/** Response shapes of the /api/settings and /api/shell endpoints (see SettingsController). */

export interface LlmView {
  provider: string;
  providerLabel: string;
  baseUrl: string;
  model: string;
  models: string[];
  temperature: number;
  /** True only for the server-side fallback key (app.ai.api-key); browser keys never show here. */
  apiKeyConfigured: boolean;
  apiKeyMasked: string;
  apiKeyRequired: boolean;
  activeConnection: string;
  connections: LlmConnection[];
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
}

/** What POST/PUT /api/settings/connections accept. */
export interface ConnectionPayload {
  id?: string;
  label?: string;
  provider: string;
  baseUrl: string;
  model: string;
  models: string[];
  temperature?: number;
  /** Used to validate and test the connection; never stored. */
  apiKey?: string;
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
  configDir: string;
  configProtectionDisabled: boolean;
  protectedFiles: string[];
  shellSandbox: boolean;
}

export interface AllowlistView {
  session: string[];
  forever: string[];
  alwaysAsk: string[];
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
