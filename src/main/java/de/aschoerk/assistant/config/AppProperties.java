package de.aschoerk.assistant.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@ConfigurationProperties(prefix = "app")
public class AppProperties {
    private String allowedBasePath = "/home/llmuser/shared";
    private String tavilyApiKey = "";

    public String getAllowedBasePath() { return allowedBasePath; }
    public void setAllowedBasePath(String allowedBasePath) { this.allowedBasePath = allowedBasePath; }
    public String getTavilyApiKey() { return tavilyApiKey; }
    public void setTavilyApiKey(String tavilyApiKey) { this.tavilyApiKey = tavilyApiKey; }
}
