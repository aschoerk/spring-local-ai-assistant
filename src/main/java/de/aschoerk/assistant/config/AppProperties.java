package de.aschoerk.assistant.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@ConfigurationProperties(prefix = "app")
public class AppProperties {
    private String allowedBasePath = "/home/llmuser/shared";

    /** Master switch for the shell tool. Keep this off on machines you do not fully trust. */
    private boolean shellEnabled = true;
    /** Maximum runtime of a single shell command before it is killed. */
    private int shellTimeoutSeconds = 60;
    /** Maximum characters of stdout/stderr returned to the LLM. */
    private int shellMaxOutputChars = 20_000;

    /** File the settings page writes the tool/search settings to. */
    private String toolsSettingsFile = "tool-settings.json";

    private final Ai ai = new Ai();
    private final Search search = new Search();
    private final Fetch fetch = new Fetch();
    private final ChatHistory chatHistory = new ChatHistory();

    public String getAllowedBasePath() { return allowedBasePath; }
    public void setAllowedBasePath(String allowedBasePath) { this.allowedBasePath = allowedBasePath; }
    public boolean isShellEnabled() { return shellEnabled; }
    public void setShellEnabled(boolean shellEnabled) { this.shellEnabled = shellEnabled; }
    public int getShellTimeoutSeconds() { return shellTimeoutSeconds; }
    public void setShellTimeoutSeconds(int shellTimeoutSeconds) { this.shellTimeoutSeconds = shellTimeoutSeconds; }
    public int getShellMaxOutputChars() { return shellMaxOutputChars; }
    public void setShellMaxOutputChars(int shellMaxOutputChars) { this.shellMaxOutputChars = shellMaxOutputChars; }
    public String getToolsSettingsFile() { return toolsSettingsFile; }
    public void setToolsSettingsFile(String toolsSettingsFile) { this.toolsSettingsFile = toolsSettingsFile; }
    public Ai getAi() { return ai; }
    public Search getSearch() { return search; }
    public Fetch getFetch() { return fetch; }
    public ChatHistory getChatHistory() { return chatHistory; }

    /**
     * Chat history is kept in a local H2 database (see {@code spring.datasource}).
     * These knobs only control how much of an old conversation is replayed to the LLM.
     */
    public static class ChatHistory {
        /** Number of past request/answer turns sent to the model when continuing a chat. */
        private int maxHistoryMessages = 40;

        public int getMaxHistoryMessages() { return maxHistoryMessages; }
        public void setMaxHistoryMessages(int maxHistoryMessages) { this.maxHistoryMessages = maxHistoryMessages; }
    }

    /**
     * Local SearXNG instance used by the web search tool. The instance must expose the
     * JSON API: add {@code json} to {@code search.formats} in its settings.yml.
     */
    public static class Search {
        private String baseUrl = "http://localhost:8888";
        /** Number of results handed to the LLM. */
        private int maxResults = 5;
        /** SearXNG language code, e.g. {@code en}, {@code de} or {@code all}. */
        private String language = "en";
        /** Comma separated SearXNG categories, e.g. {@code general} or {@code general,news}. */
        private String categories = "general";
        private int timeoutSeconds = 15;
        /** Maximum characters of the formatted result returned to the LLM. */
        private int maxOutputChars = 6_000;

        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
        public int getMaxResults() { return maxResults; }
        public void setMaxResults(int maxResults) { this.maxResults = maxResults; }
        public String getLanguage() { return language; }
        public void setLanguage(String language) { this.language = language; }
        public String getCategories() { return categories; }
        public void setCategories(String categories) { this.categories = categories; }
        public int getTimeoutSeconds() { return timeoutSeconds; }
        public void setTimeoutSeconds(int timeoutSeconds) { this.timeoutSeconds = timeoutSeconds; }
        public int getMaxOutputChars() { return maxOutputChars; }
        public void setMaxOutputChars(int maxOutputChars) { this.maxOutputChars = maxOutputChars; }
    }

    /**
     * The {@code fetchUrl} tool: downloads a page and returns its readable text so the
     * model can verify search snippets instead of guessing from them.
     *
     * <p>Because the model chooses the URL, this is an SSRF surface: private, loopback
     * and link-local addresses are always refused, and the allow/deny lists narrow the
     * reachable hosts further.</p>
     */
    public static class Fetch {
        private boolean enabled = true;
        private int timeoutSeconds = 20;
        /** Characters of extracted text handed to the model. */
        private int maxChars = 30_000;
        /** Raw response bytes read before giving up (protects memory and tokens). */
        private int maxBytes = 2_000_000;
        /**
         * Comma separated host suffixes that may be fetched, e.g. {@code wikipedia.org,github.com}.
         * Empty means "any public host". A leading dot is optional.
         */
        private String allowlist = "";
        /** Comma separated host suffixes that are always refused. */
        private String denylist = "";

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public int getTimeoutSeconds() { return timeoutSeconds; }
        public void setTimeoutSeconds(int timeoutSeconds) { this.timeoutSeconds = timeoutSeconds; }
        public int getMaxChars() { return maxChars; }
        public void setMaxChars(int maxChars) { this.maxChars = maxChars; }
        public int getMaxBytes() { return maxBytes; }
        public void setMaxBytes(int maxBytes) { this.maxBytes = maxBytes; }
        public String getAllowlist() { return allowlist; }
        public void setAllowlist(String allowlist) { this.allowlist = allowlist; }
        public String getDenylist() { return denylist; }
        public void setDenylist(String denylist) { this.denylist = denylist; }
    }

    /**
     * Initial LLM settings. These are only the defaults: values changed through the
     * settings API are persisted to {@code ai.settings-file} and win on restart.
     */
    public static class Ai {
        private String provider = "openrouter";
        private String baseUrl = "";
        private String apiKey = "";
        private String model = "";
        private double temperature = 0.7;
        private String settingsFile = "ai-settings.json";
        /** Seconds to wait for provider/model test calls. */
        private int testTimeoutSeconds = 60;
        /**
         * Seconds the chat stream may stay silent before it is aborted. Reasoning models
         * can think for a long time before the first answer token, so this is generous.
         */
        private int streamIdleTimeoutSeconds = 180;
        /**
         * Name of this app in OpenRouter's activity list and rankings
         * ({@code X-OpenRouter-Title}).
         */
        private String attributionTitle = "localassi";
        /**
         * App identity for OpenRouter ({@code HTTP-Referer}). OpenRouter keys the app by
         * this URL and fixes its metadata when the first request creates it, so a URL
         * that was already used without a title stays an app named after the URL. Thus
         * the default follows the server port: a new port is a new, clean app identity.
         */
        private String attributionReferer = "http://localhost:4300";

        public String getProvider() { return provider; }
        public void setProvider(String provider) { this.provider = provider; }
        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
        public String getApiKey() { return apiKey; }
        public void setApiKey(String apiKey) { this.apiKey = apiKey; }
        public String getModel() { return model; }
        public void setModel(String model) { this.model = model; }
        public double getTemperature() { return temperature; }
        public void setTemperature(double temperature) { this.temperature = temperature; }
        public String getSettingsFile() { return settingsFile; }
        public void setSettingsFile(String settingsFile) { this.settingsFile = settingsFile; }
        public int getTestTimeoutSeconds() { return testTimeoutSeconds; }
        public void setTestTimeoutSeconds(int testTimeoutSeconds) { this.testTimeoutSeconds = testTimeoutSeconds; }
        public int getStreamIdleTimeoutSeconds() { return streamIdleTimeoutSeconds; }
        public void setStreamIdleTimeoutSeconds(int streamIdleTimeoutSeconds) {
            this.streamIdleTimeoutSeconds = streamIdleTimeoutSeconds;
        }
        public String getAttributionTitle() { return attributionTitle; }
        public void setAttributionTitle(String attributionTitle) { this.attributionTitle = attributionTitle; }
        public String getAttributionReferer() { return attributionReferer; }
        public void setAttributionReferer(String attributionReferer) { this.attributionReferer = attributionReferer; }
    }
}
