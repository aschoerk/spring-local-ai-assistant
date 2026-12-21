/** Response shapes of the /api/settings and /api/shell endpoints (see SettingsController). */

export interface LlmView {
  provider: string;
  providerLabel: string;
  baseUrl: string;
  model: string;
  models: string[];
  temperature: number;
  apiKeyConfigured: boolean;
  apiKeyMasked: string;
  apiKeyRequired: boolean;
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
