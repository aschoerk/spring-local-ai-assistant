package de.aschoerk.assistant.service;

import de.aschoerk.assistant.config.AiSettings;
import de.aschoerk.assistant.config.AppProperties;
import de.aschoerk.assistant.history.ChatHistoryService;
import de.aschoerk.assistant.tools.FileTools;
import de.aschoerk.assistant.tools.ShellTools;
import de.aschoerk.assistant.tools.SystemTools;
import de.aschoerk.assistant.tools.WebFetchTools;
import de.aschoerk.assistant.tools.WebSearchTools;
import de.aschoerk.assistant.web.SettingsRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Facade over the LLM services. Kept so the controllers and tests have a single entry
 * point; the actual work lives in {@link LlmSettingsService}, {@link ProviderProbeService},
 * {@link ModelPricingService} and {@link ChatService}.
 *
 * <p>All model traffic goes through the OpenAI-compatible <em>Responses</em> API
 * ({@code POST /v1/responses}); the older chat-completions protocol is not used.</p>
 */
@Service
public class AiClientService {

    private static final Logger LOG = LoggerFactory.getLogger(AiClientService.class);

    private final LlmSettingsService settings;
    private final ProviderProbeService probe;
    private final ModelPricingService pricing;
    private final ChatService chat;

    public AiClientService(AppProperties props,
                           WebSearchTools webSearchTools,
                           WebFetchTools webFetchTools,
                           SystemTools systemTools,
                           FileTools fileTools,
                           ShellTools shellTools) {
        this.settings = new LlmSettingsService(props);

        AppProperties.Ai aiProps = props.getAi();
        ProviderHttp http = new ProviderHttp(aiProps.getAttributionTitle(), aiProps.getAttributionReferer());
        LOG.info("OpenRouter attribution: title='{}' referer='{}'",
            aiProps.getAttributionTitle(), aiProps.getAttributionReferer());

        this.probe = new ProviderProbeService(settings, http, aiProps.getTestTimeoutSeconds());
        this.pricing = new ModelPricingService(probe);

        ToolRegistry tools = new ToolRegistry(props, webSearchTools, webFetchTools,
            systemTools, fileTools, shellTools);
        SystemPromptBuilder prompts = new SystemPromptBuilder(props, tools);
        this.chat = new ChatService(settings, pricing, tools, prompts, http,
            aiProps.getStreamIdleTimeoutSeconds());
    }

    // ------------------------------------------------------------------ settings

    public AiSettings current() {
        return settings.current();
    }

    public Map<String, Object> currentView() {
        return settings.currentView();
    }

    public List<Map<String, Object>> providerPresets() {
        return settings.providerPresets();
    }

    /** Defines provider, base URL, API key and model and applies them immediately. */
    public Map<String, Object> updateSettings(SettingsRequest request) {
        return settings.updateSettings(request);
    }

    public String describeCurrent() {
        return settings.describeCurrent();
    }

    /** Model id of the active connection, stored alongside assistant answers. */
    public String currentModel() {
        return settings.currentModel();
    }

    // ------------------------------------------------------------ provider probing

    /** Lists every model id the provider offers, for the model picker. */
    public Map<String, Object> listModels(SettingsRequest request) {
        return probe.listModels(request);
    }

    /** Checks that the provider endpoint answers and that the API key is accepted. */
    public Map<String, Object> testProvider(SettingsRequest request) {
        return probe.testProvider(request);
    }

    /** Sends a minimal prompt to the configured model and reports the answer plus latency. */
    public Map<String, Object> testModel(SettingsRequest request) {
        return probe.testModel(request);
    }

    // ------------------------------------------------------------------- pricing

    /** Cache-aware price per token from the provider's {@code /models} list, if published. */
    public Optional<ModelPricing> pricingFor(AiSettings candidate, String modelId) {
        return pricing.pricingFor(candidate, modelId);
    }

    // ---------------------------------------------------------------------- chat

    public ChatAnswer chat(String message) {
        return chat.chat(message);
    }

    public ChatAnswer chat(List<ChatHistoryService.ChatTurn> history, String message) {
        return chat.chat(history, message);
    }

    public ChatAnswer streamChat(List<ChatHistoryService.ChatTurn> history, String message,
                                 ChatEventListener listener) {
        return chat.streamChat(history, message, listener);
    }
}
