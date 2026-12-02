package de.aschoerk.assistant.config;

import java.util.List;
import java.util.Locale;

/**
 * Known OpenAI-compatible providers. Anything else can be reached with {@link #CUSTOM}
 * by supplying an explicit base URL.
 */
public enum AiProvider {

    OPENROUTER("openrouter", "OpenRouter", "https://openrouter.ai/api/v1", true,
        "anthropic/claude-3.5-sonnet"),
    OPENAI("openai", "OpenAI", "https://api.openai.com/v1", true,
        "gpt-4o-mini"),
    OLLAMA("ollama", "Ollama (local)", "http://localhost:11434/v1", false,
        "llama3.2"),
    LMSTUDIO("lmstudio", "LM Studio (local)", "http://localhost:1234/v1", false,
        "local-model"),
    VLLM("vllm", "vLLM (local)", "http://localhost:8000/v1", false,
        "default"),
    CUSTOM("custom", "Custom (OpenAI-compatible)", "", false,
        "");

    private final String id;
    private final String label;
    private final String defaultBaseUrl;
    private final boolean requiresApiKey;
    private final String defaultModel;

    AiProvider(String id, String label, String defaultBaseUrl, boolean requiresApiKey, String defaultModel) {
        this.id = id;
        this.label = label;
        this.defaultBaseUrl = defaultBaseUrl;
        this.requiresApiKey = requiresApiKey;
        this.defaultModel = defaultModel;
    }

    public String id() { return id; }
    public String label() { return label; }
    public String defaultBaseUrl() { return defaultBaseUrl; }
    public boolean requiresApiKey() { return requiresApiKey; }
    public String defaultModel() { return defaultModel; }

    /** Lenient lookup: accepts the id, the enum name, or the label. */
    public static AiProvider from(String value) {
        if (value == null || value.isBlank()) {
            return OPENROUTER;
        }
        String needle = value.trim().toLowerCase(Locale.ROOT);
        for (AiProvider p : values()) {
            if (p.id.equals(needle) || p.name().toLowerCase(Locale.ROOT).equals(needle)
                || p.label.toLowerCase(Locale.ROOT).equals(needle)) {
                return p;
            }
        }
        throw new IllegalArgumentException("Unknown provider '" + value + "'. Known providers: " + ids());
    }

    public static String ids() {
        StringBuilder sb = new StringBuilder();
        for (AiProvider p : values()) {
            if (sb.length() > 0) {
                sb.append(", ");
            }
            sb.append(p.id);
        }
        return sb.toString();
    }

    public static List<AiProvider> all() {
        return List.of(values());
    }
}
