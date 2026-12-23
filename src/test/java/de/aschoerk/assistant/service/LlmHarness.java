package de.aschoerk.assistant.service;

import de.aschoerk.assistant.config.AiSettings;
import de.aschoerk.assistant.config.AppProperties;
import de.aschoerk.assistant.history.AttachmentService;
import de.aschoerk.assistant.history.ChatHistoryService;
import de.aschoerk.assistant.tools.AngularTools;
import de.aschoerk.assistant.tools.AttachmentConverter;
import de.aschoerk.assistant.tools.AttachmentTools;
import de.aschoerk.assistant.tools.FileTools;
import de.aschoerk.assistant.tools.GitTools;
import de.aschoerk.assistant.tools.MavenTools;
import de.aschoerk.assistant.tools.PlaywrightTools;
import de.aschoerk.assistant.tools.SearchTools;
import de.aschoerk.assistant.tools.ShellTools;
import de.aschoerk.assistant.tools.SystemTools;
import de.aschoerk.assistant.tools.WebFetchTools;
import de.aschoerk.assistant.tools.WebSearchTools;
import de.aschoerk.assistant.web.SettingsRequest;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Test-only wiring of the LLM services, replacing the former {@code AiClientService}
 * facade so the WireMock tests can drive the real beans without a Spring context.
 */
final class LlmHarness {

    private final LlmSettingsService settings;
    private final ProviderProbeService probe;
    private final ModelPricingService pricing;
    private final RoundLimitService roundLimit;
    private final SteerService steers;
    private final ChatService chat;

    LlmHarness(AppProperties props,
               WebSearchTools webSearchTools,
               WebFetchTools webFetchTools,
               SystemTools systemTools,
               FileTools fileTools,
               SearchTools searchTools,
               GitTools gitTools,
               MavenTools mavenTools,
               PlaywrightTools playwrightTools,
               AngularTools angularTools,
               ShellTools shellTools,
               AttachmentTools attachmentTools) {
        this.settings = new LlmSettingsService(props);
        ProviderHttp http = new ProviderHttp(props);
        this.probe = new ProviderProbeService(settings, http, props);
        this.pricing = new ModelPricingService(probe);
        ToolRegistry tools = new ToolRegistry(props, webSearchTools, webFetchTools,
            systemTools, fileTools, searchTools, gitTools, mavenTools, playwrightTools,
            angularTools, shellTools, attachmentTools);
        SystemPromptBuilder prompts = new SystemPromptBuilder(props, tools);
        this.roundLimit = new RoundLimitService(props);
        this.steers = new SteerService();
        this.chat = new ChatService(settings, pricing, tools, prompts, http, props,
            new ModelCapabilityService(probe), roundLimit, steers);
    }

    /** The round-limit question service, so a test can answer a pending question. */
    RoundLimitService roundLimit() {
        return roundLimit;
    }

    /** The steer queue, so a test can send a message into a running answer. */
    SteerService steers() {
        return steers;
    }

    AiSettings current() {
        return settings.current();
    }

    /** The settings service, so a test can add connections and per-model layers. */
    LlmSettingsService settings() {
        return settings;
    }

    Map<String, Object> updateSettings(SettingsRequest request) {
        return settings.updateSettings(request);
    }

    Map<String, Object> listModels(SettingsRequest request) {
        return probe.listModels(request);
    }

    Map<String, Object> testProvider(SettingsRequest request) {
        return probe.testProvider(request);
    }

    Map<String, Object> testModel(SettingsRequest request) {
        return probe.testModel(request);
    }

    Optional<ModelPricing> pricingFor(AiSettings candidate, String modelId) {
        return pricing.pricingFor(candidate, modelId);
    }

    ChatAnswer chat(String message) {
        return chat.chat(message);
    }

    ChatAnswer chat(List<ChatHistoryService.ChatTurn> history, String message) {
        return chat.chat(history, message);
    }

    ChatAnswer streamChat(List<ChatHistoryService.ChatTurn> history, String message,
                          ChatEventListener listener) {
        return chat.streamChat(history, message, listener);
    }

    ChatAnswer streamChat(List<ChatHistoryService.ChatTurn> history, String message,
                          ChatEventListener listener, String conversationId) {
        return chat.streamChat(history, message, listener, conversationId);
    }

    ChatAnswer streamChat(List<ChatHistoryService.ChatTurn> history, String message,
                          ChatEventListener listener, String conversationId,
                          List<de.aschoerk.assistant.history.AttachmentService.AttachmentImage> images) {
        return chat.streamChat(history, message, listener, conversationId, images);
    }

    ChatAnswer streamChat(List<ChatHistoryService.ChatTurn> history, String message,
                          ChatEventListener listener, String conversationId,
                          List<de.aschoerk.assistant.history.AttachmentService.AttachmentImage> images,
                          String modelOverride) {
        return chat.streamChat(history, message, listener, conversationId, images, modelOverride);
    }
}
