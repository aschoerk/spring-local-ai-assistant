package de.aschoerk.assistant.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@ConfigurationProperties(prefix = "app")
public class AppProperties {
    private String allowedBasePath = "/home/llmuser/shared";
    private String tavilyApiKey = "";

    /** Master switch for the shell tool. Keep this off on machines you do not fully trust. */
    private boolean shellEnabled = true;
    /** Maximum runtime of a single shell command before it is killed. */
    private int shellTimeoutSeconds = 60;
    /** Maximum characters of stdout/stderr returned to the LLM. */
    private int shellMaxOutputChars = 20_000;

    private final Ai ai = new Ai();

    public String getAllowedBasePath() { return allowedBasePath; }
    public void setAllowedBasePath(String allowedBasePath) { this.allowedBasePath = allowedBasePath; }
    public String getTavilyApiKey() { return tavilyApiKey; }
    public void setTavilyApiKey(String tavilyApiKey) { this.tavilyApiKey = tavilyApiKey; }
    public boolean isShellEnabled() { return shellEnabled; }
    public void setShellEnabled(boolean shellEnabled) { this.shellEnabled = shellEnabled; }
    public int getShellTimeoutSeconds() { return shellTimeoutSeconds; }
    public void setShellTimeoutSeconds(int shellTimeoutSeconds) { this.shellTimeoutSeconds = shellTimeoutSeconds; }
    public int getShellMaxOutputChars() { return shellMaxOutputChars; }
    public void setShellMaxOutputChars(int shellMaxOutputChars) { this.shellMaxOutputChars = shellMaxOutputChars; }
    public Ai getAi() { return ai; }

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
    }
}
