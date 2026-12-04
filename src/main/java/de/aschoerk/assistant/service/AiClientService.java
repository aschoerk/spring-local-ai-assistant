package de.aschoerk.assistant.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.aschoerk.assistant.config.AiProvider;
import de.aschoerk.assistant.config.AiSettings;
import de.aschoerk.assistant.config.AppProperties;
import de.aschoerk.assistant.history.ChatHistoryService;
import de.aschoerk.assistant.tools.FileTools;
import de.aschoerk.assistant.tools.LoggingToolCallback;
import de.aschoerk.assistant.tools.ShellTools;
import de.aschoerk.assistant.tools.SystemTools;
import de.aschoerk.assistant.tools.WebSearchTools;
import de.aschoerk.assistant.web.SettingsRequest;
import io.micrometer.observation.ObservationRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.model.tool.DefaultToolCallingManager;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.lang.NonNull;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.reactive.function.client.ExchangeStrategies;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeoutException;

/**
 * Owns the currently active LLM connection. The provider, base URL, API key and model
 * can be changed at runtime ({@link #updateSettings}) and are verified with
 * {@link #testProvider} / {@link #testModel} before being applied. Changes are
 * persisted so they survive restarts.
 */
@Service
public class AiClientService {

    private static final Logger LOG = LoggerFactory.getLogger(AiClientService.class);

    private static final String SYSTEM_PROMPT =
        "You are a helpful local assistant running on the user's machine as a non-privileged user. " +
        "You can search the web when needed, inspect the system, work with files under the allowed base directory, " +
        "and run shell commands with the shell tool. Prefer the dedicated file/system tools for simple operations " +
        "and use the shell only when it is the right tool (git, process inspection, scripts, text processing). " +
        "Shell commands run non-interactively and are killed after a timeout, so pass flags like -y or --no-pager " +
        "and avoid commands that wait for input. Privileged commands (sudo, su, doas, pkexec) are not allowed; " +
        "if a task needs root, explain what the user should run. " +
        "Be concise and practical. When using tools, summarize the results clearly. " +
        "The chat UI renders GitHub-flavoured Markdown: use fenced code blocks for commands and, " +
        "if you show tabular data, emit a real GFM table with one row per line and a |---|---| separator row.";

    private final ObjectMapper mapper = new ObjectMapper();
    private final @NonNull ToolCallback[] toolCallbacks;
    private final Path settingsFile;
    private final int testTimeoutSeconds;
    private final int streamIdleTimeoutSeconds;

    /** How long the model price list fetched from the provider is reused. */
    private static final Duration PRICING_TTL = Duration.ofMinutes(10);

    /** Safety net: at most this many model rounds (tool calls included) per answer. */
    private static final int MAX_STREAM_STEPS = 12;

    /** Tool output shown in the UI; the model always receives the full result. */
    private static final int TOOL_PREVIEW_CHARS = 4000;

    private volatile AiSettings settings;

    private volatile Map<String, ModelPricing> pricingCache;
    private volatile String pricingCacheKey;
    private volatile long pricingCacheAt;

    public AiClientService(AppProperties props,
                           WebSearchTools webSearchTools,
                           SystemTools systemTools,
                           FileTools fileTools,
                           ShellTools shellTools) {
        ToolCallback[] found = MethodToolCallbackProvider.builder()
            .toolObjects(webSearchTools, systemTools, fileTools, shellTools)
            .build()
            .getToolCallbacks();
        this.toolCallbacks = new ToolCallback[found.length];
        for (int i = 0; i < found.length; i++) {
            this.toolCallbacks[i] = new LoggingToolCallback(found[i]);
        }

        AppProperties.Ai aiProps = props.getAi();
        this.settingsFile = Paths.get(aiProps.getSettingsFile()).toAbsolutePath().normalize();
        this.testTimeoutSeconds = aiProps.getTestTimeoutSeconds();
        this.streamIdleTimeoutSeconds = aiProps.getStreamIdleTimeoutSeconds();

        AiSettings initial = loadPersisted();
        if (initial == null) {
            initial = new AiSettings(
                AiProvider.from(aiProps.getProvider()),
                blankToNull(aiProps.getBaseUrl()) != null
                    ? aiProps.getBaseUrl()
                    : AiProvider.from(aiProps.getProvider()).defaultBaseUrl(),
                aiProps.getApiKey(),
                blankToNull(aiProps.getModel()) != null
                    ? aiProps.getModel()
                    : AiProvider.from(aiProps.getProvider()).defaultModel(),
                aiProps.getTemperature());
        }
        apply(initial);
    }

    // ------------------------------------------------------------------ settings

    public AiSettings current() {
        return settings;
    }

    public Map<String, Object> currentView() {
        return settings.toView();
    }

    public List<Map<String, Object>> providerPresets() {
        List<Map<String, Object>> presets = new ArrayList<>();
        for (AiProvider p : AiProvider.all()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", p.id());
            m.put("label", p.label());
            m.put("baseUrl", p.defaultBaseUrl());
            m.put("requiresApiKey", p.requiresApiKey());
            m.put("defaultModel", p.defaultModel());
            presets.add(m);
        }
        return presets;
    }

    /** Defines provider, base URL, API key and model and applies them immediately. */
    public synchronized Map<String, Object> updateSettings(SettingsRequest request) {
        AiSettings candidate = merge(settings, request);
        AiSettings applied = apply(candidate);
        persist(applied);
        LOG.info("LLM settings changed: provider={} baseUrl={} model={} apiKeyConfigured={}",
            applied.provider().id(), applied.baseUrl(), applied.model(), applied.hasApiKey());
        return applied.toView();
    }

    // ------------------------------------------------------------------- testing

    /** Lists every model id the provider offers, for the model picker. */
    public Map<String, Object> listModels(SettingsRequest request) {
        AiSettings candidate;
        try {
            candidate = request == null ? settings : merge(settings, request);
        } catch (Exception e) {
            return failure(e.getMessage(), 0, null);
        }
        String validation = validateEndpoint(candidate);
        if (validation != null) {
            return failure(validation, 0, candidate);
        }

        long start = System.nanoTime();
        try {
            List<String> models = fetchModelIds(candidate);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("ok", true);
            result.put("provider", candidate.provider().id());
            result.put("baseUrl", candidate.baseUrl());
            result.put("latencyMs", elapsedMillis(start));
            result.put("modelCount", models.size());
            result.put("models", models);
            return result;
        } catch (WebClientResponseException e) {
            return failure(modelFetchHint(e), elapsedMillis(start), candidate);
        } catch (Exception e) {
            return failure("Could not list models at " + candidate.baseUrl() + ": " + rootMessage(e),
                elapsedMillis(start), candidate);
        }
    }

    /** Checks that the provider endpoint answers and that the API key is accepted. */
    public Map<String, Object> testProvider(SettingsRequest request) {
        AiSettings candidate;
        try {
            candidate = request == null ? settings : merge(settings, request);
        } catch (Exception e) {
            return failure(e.getMessage(), 0, null);
        }
        String validation = validate(candidate);
        if (validation != null) {
            return failure(validation, 0, candidate);
        }

        long start = System.nanoTime();
        try {
            List<String> all = fetchModelIds(candidate);
            List<String> models = all.size() > 25 ? new ArrayList<>(all.subList(0, 25)) : all;

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("ok", true);
            result.put("provider", candidate.provider().id());
            result.put("baseUrl", candidate.baseUrl());
            result.put("latencyMs", elapsedMillis(start));
            result.put("modelCount", all.size());
            result.put("models", models);
            return result;
        } catch (WebClientResponseException e) {
            return failure(modelFetchHint(e), elapsedMillis(start), candidate);
        } catch (Exception e) {
            return failure("Could not reach provider at " + candidate.baseUrl() + ": " + rootMessage(e),
                elapsedMillis(start), candidate);
        }
    }

    /** Fetches and sorts the model ids exposed by the OpenAI-compatible {@code /models} endpoint. */
    private List<String> fetchModelIds(AiSettings candidate) throws Exception {
        List<String> models = new ArrayList<>();
        for (JsonNode item : fetchModelEntries(candidate)) {
            String id = item.path("id").asText("");
            if (!id.isBlank()) {
                models.add(id);
            }
        }
        models.sort(String.CASE_INSENSITIVE_ORDER);
        return models;
    }

    /** Raw {@code data[]} entries of the provider's {@code /models} endpoint. */
    private List<JsonNode> fetchModelEntries(AiSettings candidate) throws Exception {
        Endpoint endpoint = resolveEndpoint(candidate.baseUrl());
        WebClient.Builder builder = WebClient.builder().baseUrl(Objects.requireNonNull(endpoint.baseUrl()))
            // /models lists can be large (OpenRouter ~1 MB)
            .exchangeStrategies(ExchangeStrategies.builder()
                .codecs(c -> c.defaultCodecs().maxInMemorySize(16 * 1024 * 1024))
                .build());
        if (candidate.hasApiKey()) {
            builder.defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + candidate.apiKey());
        }
        String body = builder.build().get().uri("/models")
            .retrieve()
            .bodyToMono(String.class)
            .block(Duration.ofSeconds(testTimeoutSeconds));

        JsonNode data = mapper.readTree(body == null ? "{}" : body).path("data");
        List<JsonNode> entries = new ArrayList<>();
        if (data.isArray()) {
            for (JsonNode item : data) {
                entries.add(item);
            }
        }
        return entries;
    }

    // ------------------------------------------------------------------- pricing

    /** Cache-aware price per token from the provider's {@code /models} list, if published. */
    public Optional<ModelPricing> pricingFor(AiSettings candidate, String modelId) {
        if (modelId == null || modelId.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(loadPricing(candidate).get(modelId));
    }

    private Map<String, ModelPricing> loadPricing(AiSettings candidate) {
        String key = resolveEndpoint(candidate.baseUrl()).baseUrl();
        long now = System.nanoTime();
        Map<String, ModelPricing> cached = pricingCache;
        if (cached != null && key.equals(pricingCacheKey)
            && now - pricingCacheAt < PRICING_TTL.toNanos()) {
            return cached;
        }

        Map<String, ModelPricing> prices = new LinkedHashMap<>();
        try {
            for (JsonNode item : fetchModelEntries(candidate)) {
                String id = item.path("id").asText("");
                JsonNode pricing = item.path("pricing");
                if (id.isBlank() || !pricing.isObject()) {
                    continue;
                }
                BigDecimal prompt = decimal(pricing.path("prompt"));
                BigDecimal completion = decimal(pricing.path("completion"));
                if (prompt != null && completion != null) {
                    // OpenRouter publishes cache prices per token; names differ slightly
                    // between providers, so accept the common spellings.
                    prices.put(id, new ModelPricing(prompt, completion,
                        firstDecimal(pricing, "input_cache_read", "cache_read", "prompt_cache_read"),
                        firstDecimal(pricing, "input_cache_write", "cache_write", "prompt_cache_write")));
                }
            }
            LOG.debug("Loaded pricing for {} models from {}", prices.size(), key);
        } catch (Exception e) {
            LOG.debug("Could not load model pricing from {}: {}", key, e.toString());
        }

        pricingCacheKey = key;
        pricingCacheAt = now;
        pricingCache = prices;
        return prices;
    }

    private static BigDecimal decimal(JsonNode node) {
        String text = node.asText("");
        if (text.isBlank()) {
            return null;
        }
        try {
            return new BigDecimal(text.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** First field of {@code node} that holds a number, e.g. one of several cache-price spellings. */
    private static BigDecimal firstDecimal(JsonNode node, String... fields) {
        for (String field : fields) {
            if (node.has(field)) {
                BigDecimal value = decimal(node.path(field));
                if (value != null) {
                    return value;
                }
            }
        }
        return null;
    }

    /** Integer value of a JSON number, {@code null} when the field is absent or not numeric. */
    private static Integer intOrNull(JsonNode node) {
        return node.isNumber() ? node.asInt() : null;
    }

    /**
     * Input tokens served from the prompt cache. DeepSeek reports them as
     * {@code prompt_cache_hit_tokens}, OpenAI and OpenRouter as
     * {@code prompt_tokens_details.cached_tokens}.
     */
    private static Integer cacheReadTokens(JsonNode usage) {
        Integer deepSeek = intOrNull(usage.path("prompt_cache_hit_tokens"));
        if (deepSeek != null) {
            return deepSeek;
        }
        return intOrNull(usage.path("prompt_tokens_details").path("cached_tokens"));
    }

    /** Input tokens written to the prompt cache; only some providers bill (and report) these. */
    private static Integer cacheWriteTokens(JsonNode usage) {
        Integer explicit = intOrNull(usage.path("prompt_cache_write_tokens"));
        if (explicit != null) {
            return explicit;
        }
        return intOrNull(usage.path("prompt_tokens_details").path("cache_write_tokens"));
    }

    /** OpenRouter accepts extra request fields (such as the actual usage cost) that other APIs reject. */
    private static boolean isOpenRouter(String baseUrl) {
        return baseUrl != null && baseUrl.toLowerCase(Locale.ROOT).contains("openrouter.ai");
    }

    private String modelFetchHint(WebClientResponseException e) {
        String hint = e.getStatusCode().value() == 401 || e.getStatusCode().value() == 403
            ? "API key rejected — check the key for this provider."
            : "Provider answered with an error.";
        return hint + " HTTP " + e.getStatusCode().value() + ": "
            + abbreviate(e.getResponseBodyAsString());
    }

    /** Sends a minimal prompt to the configured model and reports the answer plus latency. */
    public Map<String, Object> testModel(SettingsRequest request) {
        AiSettings candidate;
        try {
            candidate = request == null ? settings : merge(settings, request);
        } catch (Exception e) {
            return failure(e.getMessage(), 0, null);
        }
        String validation = validate(candidate);
        if (validation != null) {
            return failure(validation, 0, candidate);
        }

        long start = System.nanoTime();
        try {
            ChatClient client = buildChatClient(candidate, false);
            ChatResponse response = client.prompt()
                .user("Reply with exactly one word: OK")
                .call()
                .chatResponse();

            String reply = response == null || response.getResult() == null
                || response.getResult().getOutput() == null
                ? ""
                : String.valueOf(response.getResult().getOutput().getText());

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("ok", true);
            result.put("provider", candidate.provider().id());
            result.put("baseUrl", candidate.baseUrl());
            result.put("model", candidate.model());
            result.put("latencyMs", elapsedMillis(start));
            result.put("reply", reply);
            return result;
        } catch (Exception e) {
            return failure("Model '" + candidate.model() + "' did not answer: " + rootMessage(e),
                elapsedMillis(start), candidate);
        }
    }

    // ---------------------------------------------------------------------- chat

    @SuppressWarnings("null")
    public ChatAnswer chat(String message) {
        return chat(List.of(), message);
    }

    /**
     * Blocking variant of {@link #streamChat} for API clients that do not consume events.
     * It uses the same single implementation so that token usage, prompt-cache discounts
     * and tool rounds are accounted identically on both endpoints.
     */
    @SuppressWarnings("null")
    public ChatAnswer chat(List<ChatHistoryService.ChatTurn> history, String message) {
        return streamChat(history, message, ChatEventListener.NOOP);
    }

    /**
     * Streams an answer while executing the tools the model asks for. The method blocks
     * until the answer is complete and reports progress through {@code listener}:
     * reasoning text ({@code thinking}), answer text ({@code delta}) and tool activity
     * ({@code tool-call} / {@code tool-result}).
     *
     * <p>Spring AI's {@code OpenAiChatModel} does not execute tools in streaming mode, so
     * this method drives the tool loop itself with a plain OpenAI-compatible
     * {@code stream: true} request.</p>
     */
    @SuppressWarnings("null")
    public ChatAnswer streamChat(List<ChatHistoryService.ChatTurn> history, String message,
                                 ChatEventListener listener) {
        AiSettings active = settings;
        Endpoint endpoint = resolveEndpoint(active.baseUrl());
        String validation = validate(active);
        if (validation != null) {
            throw new IllegalStateException(validation);
        }
        ChatEventListener events = listener == null ? ChatEventListener.NOOP : listener;

        List<Map<String, Object>> messages = new ArrayList<>();
        messages.add(Map.of("role", "system", "content", SYSTEM_PROMPT));
        if (history != null) {
            for (ChatHistoryService.ChatTurn turn : history) {
                if (turn.content() == null || turn.content().isBlank()) {
                    continue;
                }
                messages.add(Map.of("role", turn.isUser() ? "user" : "assistant",
                    "content", turn.content()));
            }
        }
        messages.add(Map.of("role", "user", "content", message));

        List<Map<String, Object>> tools = toolSchemas();
        StringBuilder answer = new StringBuilder();
        UsageTotals totals = new UsageTotals();

        for (int step = 0; step < MAX_STREAM_STEPS; step++) {
            StreamRound round = new StreamRound();
            long roundStart = System.nanoTime();
            postStreamingRound(endpoint, active, messages, tools, round, events);
            LOG.info("Stream round {}: {} chunk(s), finish_reason={}, {} answer char(s), "
                    + "{} tool call(s) ({} ms)",
                step + 1, round.chunks, round.finishReason, round.text.length(),
                round.toolCalls.size(), elapsedMillis(roundStart));

            totals.add(round);
            answer.append(round.text);

            if (round.toolCalls.isEmpty()) {
                break;
            }
            messages.add(assistantToolCallMessage(round));
            for (ToolCallDraft call : round.toolCalls.values()) {
                executeToolCall(call, messages, events);
            }
        }

        if (answer.isEmpty()) {
            // Reasoning models can spend the whole output budget on their chain of thought.
            // An empty bubble would look like a hang, so say what happened instead.
            throw new IllegalStateException("The model finished without any answer text "
                + "(reasoning only). It probably hit its output token limit — "
                + "try a shorter request or a different model.");
        }

        CostEstimate cost = estimateCost(active, totals);
        return new ChatAnswer(answer.toString(), active.model(), totals.prompt, totals.completion,
            cost.amount(), totals.cacheRead, totals.cacheWrite, cost.source());
    }

    /**
     * Price of the whole answer. OpenRouter returns the real charge when asked to
     * ({@code usage.include}); otherwise the price list is applied, with cache hits
     * billed at the discounted cache price.
     */
    private CostEstimate estimateCost(AiSettings active, UsageTotals totals) {
        if (totals.providerCostComplete()) {
            return new CostEstimate(totals.providerCost.setScale(8, java.math.RoundingMode.HALF_UP),
                ChatAnswer.COST_PROVIDER);
        }
        if (!totals.known()) {
            return new CostEstimate(null, null);
        }
        BigDecimal estimated = pricingFor(active, active.model())
            .map(p -> p.estimate(totals.prompt, totals.completion, totals.cacheRead, totals.cacheWrite))
            .orElse(null);
        return new CostEstimate(estimated, estimated == null ? null : ChatAnswer.COST_ESTIMATED);
    }

    private record CostEstimate(BigDecimal amount, String source) {
    }

    /** Sends one {@code stream: true} request and forwards its events to the listener. */
    @SuppressWarnings("null")
    private void postStreamingRound(Endpoint endpoint, AiSettings active,
                                    List<Map<String, Object>> messages,
                                    List<Map<String, Object>> tools,
                                    StreamRound round, ChatEventListener listener) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", active.model());
        body.put("temperature", active.temperature());
        body.put("stream", true);
        // Ask OpenAI-compatible servers to report token usage in the last chunk.
        body.put("stream_options", Map.of("include_usage", true));
        // OpenRouter additionally reports the actual charge (including cache discounts).
        // The flag is OpenRouter-specific, so only send it there.
        if (isOpenRouter(endpoint.baseUrl())) {
            body.put("usage", Map.of("include", true));
        }
        body.put("messages", messages);
        if (!tools.isEmpty()) {
            body.put("tools", tools);
            body.put("tool_choice", "auto");
        }

        WebClient.Builder builder = WebClient.builder().baseUrl(Objects.requireNonNull(endpoint.baseUrl()));
        if (active.hasApiKey()) {
            builder.defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + active.apiKey());
        }

        try {
            builder.build().post()
                .uri(endpoint.chatPath())
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.TEXT_EVENT_STREAM)
                .bodyValue(body)
                .retrieve()
                .onStatus(HttpStatusCode::isError, response -> response.bodyToMono(String.class)
                    .defaultIfEmpty("")
                    .map(text -> new IllegalStateException(
                        "Provider answered HTTP " + response.statusCode().value() + ": " + abbreviate(text))))
                .bodyToFlux(String.class)
                // Idle timeout, not a total one: it restarts with every chunk. Without it a
                // provider that stops sending makes the chat spin forever with no feedback.
                .timeout(Duration.ofSeconds(streamIdleTimeoutSeconds))
                .toIterable()
                .forEach(chunk -> consumeStreamChunk(chunk, round, listener));
        } catch (RuntimeException e) {
            if (hasCause(e, TimeoutException.class)) {
                throw new IllegalStateException("The provider at " + active.baseUrl()
                    + " sent no data for " + streamIdleTimeoutSeconds + " s, so the request was "
                    + "aborted. Reasoning models may stay silent for a long time before the "
                    + "first token — increase AI_STREAM_IDLE_TIMEOUT_SECONDS if that is expected.", e);
            }
            throw new IllegalStateException(
                "Streaming request to " + active.baseUrl() + " failed: " + rootMessage(e), e);
        }

        if (!round.receivedAny) {
            throw new IllegalStateException("Provider at " + active.baseUrl()
                + " sent no streaming data — does it support \"stream\": true?");
        }
    }

    /** Parses one Server-Sent-Event payload of the provider's chat completion stream. */
    private void consumeStreamChunk(String payload, StreamRound round, ChatEventListener listener) {
        if (payload == null) {
            return;
        }
        round.chunks++;
        String data = payload.strip();
        if (data.isEmpty() || "[DONE]".equals(data)) {
            return;
        }

        JsonNode node;
        try {
            node = mapper.readTree(data);
        } catch (Exception e) {
            LOG.debug("Ignoring non-JSON stream chunk: {}", abbreviate(data));
            return;
        }
        round.receivedAny = true;

        JsonNode error = node.path("error");
        if (error.isObject() || error.isTextual()) {
            String text = error.isObject()
                ? error.path("message").asText(error.toString())
                : error.asText();
            throw new IllegalStateException("Model error: " + text);
        }

        JsonNode usage = node.path("usage");
        if (usage.isObject()) {
            Integer promptTokens = intOrNull(usage.path("prompt_tokens"));
            if (promptTokens != null) {
                round.promptTokens = promptTokens;
            }
            Integer completionTokens = intOrNull(usage.path("completion_tokens"));
            if (completionTokens != null) {
                round.completionTokens = completionTokens;
            }
            Integer cacheRead = cacheReadTokens(usage);
            if (cacheRead != null) {
                round.cacheReadTokens = cacheRead;
            }
            Integer cacheWrite = cacheWriteTokens(usage);
            if (cacheWrite != null) {
                round.cacheWriteTokens = cacheWrite;
            }
            // OpenRouter: the exact charge for this call, cache discounts included.
            BigDecimal reported = decimal(usage.path("cost"));
            if (reported != null) {
                round.providerCost = reported;
            }
        }

        JsonNode delta = node.path("choices").path(0).path("delta");
        String finishReason = node.path("choices").path(0).path("finish_reason").asText("");
        if (!finishReason.isBlank()) {
            round.finishReason = finishReason;
        }
        if (!delta.isObject()) {
            return;
        }

        // Reasoning models stream their chain of thought separately from the answer.
        String reasoning = firstNonBlank(
            delta.path("reasoning_content").asText(""),
            delta.path("reasoning").asText(""));
        if (!reasoning.isEmpty()) {
            listener.onEvent("thinking", Map.of("text", reasoning));
        }

        String text = delta.path("content").asText("");
        if (!text.isEmpty()) {
            round.text.append(text);
            listener.onEvent("delta", Map.of("text", text));
        }

        // Tool calls arrive either complete or as fragments keyed by their index.
        for (JsonNode call : delta.path("tool_calls")) {
            int index = call.path("index").asInt(round.toolCalls.size());
            ToolCallDraft draft = round.toolCalls.computeIfAbsent(index, key -> new ToolCallDraft());
            String id = call.path("id").asText("");
            if (!id.isBlank()) {
                draft.id = id;
            }
            JsonNode function = call.path("function");
            String name = function.path("name").asText("");
            if (!name.isBlank()) {
                draft.name = name;
            }
            draft.arguments.append(function.path("arguments").asText(""));
        }
    }

    /** The assistant message that carries the tool calls of one round. */
    private static Map<String, Object> assistantToolCallMessage(StreamRound round) {
        List<Map<String, Object>> calls = new ArrayList<>();
        for (ToolCallDraft draft : round.toolCalls.values()) {
            Map<String, Object> function = new LinkedHashMap<>();
            function.put("name", draft.name);
            function.put("arguments", draft.arguments.isEmpty() ? "{}" : draft.arguments.toString());
            Map<String, Object> call = new LinkedHashMap<>();
            call.put("id", draft.resolvedId());
            call.put("type", "function");
            call.put("function", function);
            calls.add(call);
        }
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "assistant");
        message.put("content", round.text.isEmpty() ? null : round.text.toString());
        message.put("tool_calls", calls);
        return message;
    }

    /** Runs one tool, reports it to the UI and appends its result to the conversation. */
    private void executeToolCall(ToolCallDraft draft, List<Map<String, Object>> messages,
                                 ChatEventListener listener) {
        String id = draft.resolvedId();
        String arguments = draft.arguments.isEmpty() ? "{}" : draft.arguments.toString();

        Map<String, Object> callEvent = new LinkedHashMap<>();
        callEvent.put("id", id);
        callEvent.put("name", draft.name);
        callEvent.put("arguments", abbreviate(arguments, 2000));
        listener.onEvent("tool-call", callEvent);

        long startNanos = System.nanoTime();
        boolean ok = true;
        String result;
        try {
            result = executeTool(draft.name, arguments);
        } catch (RuntimeException | Error e) {
            ok = false;
            result = "Tool '" + draft.name + "' failed: " + rootMessage(e);
        }
        String content = result == null ? "" : result;

        Map<String, Object> resultEvent = new LinkedHashMap<>();
        resultEvent.put("id", id);
        resultEvent.put("name", draft.name);
        resultEvent.put("ok", ok);
        resultEvent.put("durationMs", elapsedMillis(startNanos));
        resultEvent.put("chars", content.length());
        resultEvent.put("result", abbreviate(content, TOOL_PREVIEW_CHARS));
        resultEvent.put("truncated", content.length() > TOOL_PREVIEW_CHARS);
        listener.onEvent("tool-result", resultEvent);

        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "tool");
        message.put("tool_call_id", id);
        message.put("content", content);
        messages.add(message);
    }

    @SuppressWarnings("null")
    private String executeTool(String name, String arguments) {
        for (ToolCallback callback : toolCallbacks) {
            if (callback.getToolDefinition().name().equals(name)) {
                return callback.call(arguments);
            }
        }
        List<String> known = new ArrayList<>();
        for (ToolCallback callback : toolCallbacks) {
            known.add(callback.getToolDefinition().name());
        }
        return "Unknown tool '" + name + "'. Available tools: " + String.join(", ", known);
    }

    /** Tool definitions in the OpenAI {@code tools[]} format. */
    private List<Map<String, Object>> toolSchemas() {
        List<Map<String, Object>> tools = new ArrayList<>();
        for (ToolCallback callback : toolCallbacks) {
            var definition = callback.getToolDefinition();
            Map<String, Object> function = new LinkedHashMap<>();
            function.put("name", definition.name());
            function.put("description", definition.description() == null ? "" : definition.description());
            function.put("parameters", schemaNode(definition.inputSchema()));
            Map<String, Object> tool = new LinkedHashMap<>();
            tool.put("type", "function");
            tool.put("function", function);
            tools.add(tool);
        }
        return tools;
    }

    private Object schemaNode(String schema) {
        if (schema == null || schema.isBlank()) {
            return Map.of("type", "object", "properties", Map.of());
        }
        try {
            return mapper.readTree(schema);
        } catch (Exception e) {
            LOG.debug("Tool schema is not valid JSON, falling back to an empty object: {}", abbreviate(schema));
            return Map.of("type", "object", "properties", Map.of());
        }
    }

    /** Token usage summed over all model rounds of one answer. */
    private static final class UsageTotals {
        Integer prompt;
        Integer completion;
        Integer cacheRead;
        Integer cacheWrite;
        BigDecimal providerCost;
        int rounds;
        int roundsWithProviderCost;

        void add(StreamRound round) {
            rounds++;
            prompt = plus(prompt, round.promptTokens);
            completion = plus(completion, round.completionTokens);
            cacheRead = plus(cacheRead, round.cacheReadTokens);
            cacheWrite = plus(cacheWrite, round.cacheWriteTokens);
            if (round.providerCost != null) {
                providerCost = providerCost == null ? round.providerCost : providerCost.add(round.providerCost);
                roundsWithProviderCost++;
            }
        }

        /** Only trustworthy when every round reported its charge. */
        boolean providerCostComplete() {
            return rounds > 0 && roundsWithProviderCost == rounds;
        }

        boolean known() {
            return prompt != null || completion != null;
        }

        private static Integer plus(Integer total, Integer value) {
            if (value == null) {
                return total;
            }
            return total == null ? value : total + value;
        }
    }

    /** Accumulates everything one streamed model round produced. */
    private static final class StreamRound {
        final StringBuilder text = new StringBuilder();
        final Map<Integer, ToolCallDraft> toolCalls = new LinkedHashMap<>();
        Integer promptTokens;
        Integer completionTokens;
        Integer cacheReadTokens;
        Integer cacheWriteTokens;
        /** Exact charge reported by the provider for this round, if it reports one. */
        BigDecimal providerCost;
        boolean receivedAny;
        /** Number of SSE payloads received; used to tell "silent" from "empty". */
        int chunks;
        /** {@code stop}, {@code length}, {@code tool_calls}, ... of the last chunk. */
        String finishReason = "";
    }

    /** A tool call whose name/arguments may arrive split over several chunks. */
    private static final class ToolCallDraft {
        String id = "";
        String name = "";
        final StringBuilder arguments = new StringBuilder();

        String resolvedId() {
            if (id.isBlank()) {
                id = "call_" + UUID.randomUUID();
            }
            return id;
        }
    }

    public String describeCurrent() {
        AiSettings s = settings;
        return s.provider().id() + " / " + s.model() + " @ " + s.baseUrl();
    }

    /** Model id of the active connection, stored alongside assistant answers. */
    public String currentModel() {
        return settings.model();
    }

    // -------------------------------------------------------------------- internals

    private AiSettings apply(AiSettings candidate) {
        // Build a client once so a broken base URL/api key fails on the settings call
        // rather than on the first chat; chat requests are built per call.
        buildChatClient(candidate, true);
        this.settings = candidate;
        return candidate;
    }

    @SuppressWarnings("null")
    private ChatClient buildChatClient(AiSettings s, boolean withTools) {
        Endpoint endpoint = resolveEndpoint(s.baseUrl());
        // Local OpenAI-compatible servers (Ollama, LM Studio, vLLM, WireMock) speak plain
        // HTTP/1.1. The JDK client otherwise attempts an h2c upgrade, which some servers
        // answer with RST_STREAM, so pin the blocking client to HTTP/1.1.
        HttpClient httpClient = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        OpenAiApi api = OpenAiApi.builder()
            .baseUrl(Objects.requireNonNull(endpoint.baseUrl()))
            .completionsPath(endpoint.chatPath())
            .apiKey(s.effectiveApiKey())
            .restClientBuilder(RestClient.builder().requestFactory(new JdkClientHttpRequestFactory(httpClient)))
            .build();

        OpenAiChatOptions options = OpenAiChatOptions.builder()
            .model(s.model())
            .temperature(s.temperature())
            .build();

        OpenAiChatModel model = OpenAiChatModel.builder()
            .openAiApi(api)
            .defaultOptions(options)
            .toolCallingManager(DefaultToolCallingManager.builder().build())
            .retryTemplate(RetryTemplate.builder().build())
            .observationRegistry(ObservationRegistry.NOOP)
            .build();

        ChatClient.Builder builder = ChatClient.builder(Objects.requireNonNull(model)).defaultSystem(SYSTEM_PROMPT);
        if (withTools) {
            builder.defaultToolCallbacks(toolCallbacks);
        }
        return builder.build();
    }

    private String validate(AiSettings s) {
        String endpointProblem = validateEndpoint(s);
        if (endpointProblem != null) {
            return endpointProblem;
        }
        if (s.model() == null || s.model().isBlank()) {
            return "No model configured.";
        }
        return null;
    }

    /** Only checks what is needed to talk to the provider (base URL + credentials). */
    private String validateEndpoint(AiSettings s) {
        if (s.baseUrl() == null || s.baseUrl().isBlank()) {
            return "No base URL configured for provider '" + s.provider().id() + "'.";
        }
        if (s.provider().requiresApiKey() && !s.hasApiKey()) {
            return "Provider '" + s.provider().id() + "' requires an API key.";
        }
        return null;
    }

    /**
     * Split the user-supplied base URL into the endpoint root and the chat completions path.
     * Accepts "https://host/v1", "https://host/v1/chat/completions" and "https://host".
     */
    private static Endpoint resolveEndpoint(String rawBaseUrl) {
        String url = rawBaseUrl == null ? "" : rawBaseUrl.trim();
        while (url.endsWith("/")) {
            url = url.substring(0, url.length() - 1);
        }
        String lower = url.toLowerCase(Locale.ROOT);
        if (lower.endsWith("/chat/completions")) {
            return new Endpoint(url.substring(0, url.length() - "/chat/completions".length()), "/chat/completions");
        }
        if (lower.matches(".*/v\\d+")) {
            // already versioned, e.g. https://openrouter.ai/api/v1
            return new Endpoint(url, "/chat/completions");
        }
        return new Endpoint(url, "/v1/chat/completions");
    }

    private record Endpoint(String baseUrl, String chatPath) {
    }
    /**
     * Merges a (possibly partial) request onto the current settings. Blank values mean
     * "keep what is there", so the UI can send back the masked key untouched.
     */
    private AiSettings merge(AiSettings base, SettingsRequest req) {
        AiProvider provider = AiProvider.from(firstNonBlank(req.provider(), base.provider().id()));

        boolean providerChanged = provider != base.provider();
        String baseUrl;
        if (hasText(req.baseUrl())) {
            baseUrl = req.baseUrl().trim();
        } else if (providerChanged) {
            baseUrl = provider.defaultBaseUrl();
        } else {
            baseUrl = base.baseUrl();
        }

        String apiKey = hasText(req.apiKey()) ? req.apiKey().trim() : base.apiKey();

        String model;
        if (hasText(req.model())) {
            model = req.model().trim();
        } else if (providerChanged) {
            model = provider.defaultModel();
        } else {
            model = base.model();
        }

        double temperature = req.temperature() != null ? req.temperature() : base.temperature();
        return new AiSettings(provider, baseUrl, apiKey, model, temperature);
    }

    private AiSettings loadPersisted() {
        if (!Files.isRegularFile(settingsFile)) {
            return null;
        }
        try {
            JsonNode root = mapper.readTree(Files.readString(settingsFile));
            AiProvider provider = AiProvider.from(root.path("provider").asText(""));
            double temperature = root.path("temperature").asDouble(0.7);
            AiSettings loaded = new AiSettings(
                provider,
                firstNonBlank(root.path("baseUrl").asText(""), provider.defaultBaseUrl()),
                root.path("apiKey").asText(""),
                firstNonBlank(root.path("model").asText(""), provider.defaultModel()),
                temperature);
            LOG.info("Loaded persisted LLM settings from {}: {}", settingsFile, describe(loaded));
            return loaded;
        } catch (Exception e) {
            LOG.warn("Could not read persisted LLM settings from {}: {}", settingsFile, e.toString());
            return null;
        }
    }

    private void persist(AiSettings s) {
        try {
            Path parent = settingsFile.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("provider", s.provider().id());
            data.put("baseUrl", s.baseUrl());
            data.put("apiKey", s.apiKey());
            data.put("model", s.model());
            data.put("temperature", s.temperature());
            Files.writeString(settingsFile, mapper.writerWithDefaultPrettyPrinter().writeValueAsString(data));
            try {
                Files.setPosixFilePermissions(settingsFile, PosixFilePermissions.fromString("rw-------"));
            } catch (UnsupportedOperationException ignored) {
                // non-POSIX file system
            }
        } catch (IOException e) {
            LOG.warn("Could not persist LLM settings to {}: {}", settingsFile, e.toString());
        }
    }

    private Map<String, Object> failure(String message, long latencyMs, AiSettings candidate) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", false);
        result.put("error", message);
        result.put("latencyMs", latencyMs);
        if (candidate != null) {
            result.put("provider", candidate.provider().id());
            result.put("baseUrl", candidate.baseUrl());
            result.put("model", candidate.model());
        }
        return result;
    }

    private static String describe(AiSettings s) {
        return s.provider().id() + " / " + s.model() + " @ " + s.baseUrl();
    }

    private static long elapsedMillis(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }

    private static boolean hasCause(Throwable t, Class<? extends Throwable> type) {
        for (Throwable current = t; current != null; current = current.getCause()) {
            if (type.isInstance(current)) {
                return true;
            }
            if (current.getCause() == current) {
                break;
            }
        }
        return false;
    }

    private static String rootMessage(Throwable t) {
        StringBuilder sb = new StringBuilder(t.getClass().getSimpleName());
        if (t.getMessage() != null) {
            sb.append(": ").append(abbreviate(t.getMessage()));
        }
        Throwable root = t;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        if (root != t) {
            sb.append(" (cause: ").append(root.getClass().getSimpleName());
            if (root.getMessage() != null) {
                sb.append(": ").append(abbreviate(root.getMessage()));
            }
            sb.append(")");
        }
        return sb.toString();
    }

    private static String abbreviate(String text) {
        return abbreviate(text, 500);
    }

    private static String abbreviate(String text, int maxChars) {
        if (text == null) {
            return "";
        }
        String single = text.replace("\r", "").replace("\n", " ");
        return single.length() <= maxChars ? single : single.substring(0, maxChars) + "...";
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private static String blankToNull(String value) {
        return hasText(value) ? value : null;
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (hasText(value)) {
                return value;
            }
        }
        return "";
    }
}
