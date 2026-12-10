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
import de.aschoerk.assistant.tools.ToolInvocationContext;
import de.aschoerk.assistant.tools.WebFetchTools;
import de.aschoerk.assistant.tools.WebSearchTools;
import de.aschoerk.assistant.web.SettingsRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.ExchangeStrategies;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Flux;

import java.io.IOException;
import java.math.BigDecimal;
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
 *
 * <p>All model traffic goes through the OpenAI-compatible <em>Responses</em> API
 * ({@code POST /v1/responses}); the older chat-completions protocol is not used.</p>
 */
@Service
public class AiClientService {

    private static final Logger LOG = LoggerFactory.getLogger(AiClientService.class);

    private static final String SYSTEM_PROMPT_BASE =
        "You are a helpful local assistant running on the user's machine as a non-privileged user. " +
        "You can inspect the system and work with files under the allowed base directory. " +
        "Be concise and practical. When using tools, summarize the results clearly. " +
        "The chat UI renders GitHub-flavoured Markdown: use fenced code blocks for commands and, " +
        "if you show tabular data, emit a real GFM table with one row per line and a |---|---| separator row.";

    private static final String SYSTEM_PROMPT_SEARCH =
        " You can search the web when needed; cite the URLs you used.";

    private static final String SYSTEM_PROMPT_FETCH =
        " You can fetch a web page and read its full text with the fetchUrl tool. Prefer fetching " +
        "a page over guessing from a search snippet, and only fetch URLs that came from a search " +
        "result or from the user.";

    private static final String SYSTEM_PROMPT_SHELL =
        " You can run shell commands with the shell tool; prefer the dedicated file/system tools for " +
        "simple operations and use the shell only when it is the right tool (git, process inspection, " +
        "scripts, text processing). Shell commands run non-interactively and are killed after a timeout, " +
        "so pass flags like -y or --no-pager and avoid commands that wait for input. Privileged commands " +
        "(sudo, su, doas, pkexec) are not allowed; if a task needs root, explain what the user should run.";

    /** Hard cap for the optional persona file appended to the system prompt. */
    private static final int PERSONA_MAX_CHARS = 2000;

    /**
     * App identity for OpenRouter. The referer URL is what OpenRouter keys the app by —
     * it creates the app entry on the first request and fixes its metadata then — and
     * {@code X-OpenRouter-Title} is the display name. Both are configurable because a
     * bare localhost referer ends up as an app named after the URL.
     */
    private final String attributionTitle;
    private final String attributionReferer;

    private final ObjectMapper mapper = new ObjectMapper();
    private final @NonNull ToolCallback[] toolCallbacks;
    /** Live tool settings; read on every request so a settings change applies immediately. */
    private final AppProperties props;
    private final Path settingsFile;
    private final int testTimeoutSeconds;
    private final int streamIdleTimeoutSeconds;

    /** How long the model price list fetched from the provider is reused. */
    private static final Duration PRICING_TTL = Duration.ofMinutes(10);

    /** Safety net: at most this many model rounds (tool calls included) per answer. */
    private static final int MAX_STREAM_STEPS = 12;

    /**
     * At most this many page fetches per answer. Each fetch can add tens of KB of text to
     * the context, so a per-turn budget is cheaper than any token optimisation.
     */
    private static final int MAX_FETCHES_PER_TURN = 3;

    /** Tool output shown in the UI; the model always receives the full result. */
    private static final int TOOL_PREVIEW_CHARS = 4000;

    /**
     * Tool outputs from earlier rounds are cut down to this many characters (half from
     * the start, half from the end) so they do not crowd out the current round's results.
     */
    private static final int TOOL_OUTPUT_KEEP_CHARS = 8000;

    /** Marks an output that was already elided, so it is not truncated twice. */
    private static final String TRUNCATION_MARKER = "[... truncated, ";

    /** Raw provider stream kept for the browser log; longer answers are truncated. */
    private static final int RAW_RESPONSE_LIMIT = 200_000;

    private volatile AiSettings settings;

    private volatile Map<String, ModelPricing> pricingCache;
    private volatile String pricingCacheKey;
    private volatile long pricingCacheAt;

    public AiClientService(AppProperties props,
                           WebSearchTools webSearchTools,
                           WebFetchTools webFetchTools,
                           SystemTools systemTools,
                           FileTools fileTools,
                           ShellTools shellTools) {
        ToolCallback[] found = MethodToolCallbackProvider.builder()
            .toolObjects(webSearchTools, webFetchTools, systemTools, fileTools, shellTools)
            .build()
            .getToolCallbacks();
        this.toolCallbacks = new ToolCallback[found.length];
        for (int i = 0; i < found.length; i++) {
            this.toolCallbacks[i] = new LoggingToolCallback(found[i]);
        }
        this.props = props;

        AppProperties.Ai aiProps = props.getAi();
        this.settingsFile = Paths.get(aiProps.getSettingsFile()).toAbsolutePath().normalize();
        this.testTimeoutSeconds = aiProps.getTestTimeoutSeconds();
        this.streamIdleTimeoutSeconds = aiProps.getStreamIdleTimeoutSeconds();
        this.attributionTitle = aiProps.getAttributionTitle();
        this.attributionReferer = aiProps.getAttributionReferer();
        LOG.info("OpenRouter attribution: title='{}' referer='{}'", attributionTitle, attributionReferer);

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
        this.settings = initial;
        String problem = validate(initial);
        if (problem != null) {
            // Never fail at startup: the user can fix the connection in the settings page.
            LOG.warn("LLM connection is incomplete: {}", problem);
        }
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
        requireKeyForNewHost(request, candidate);
        String problem = validate(candidate);
        if (problem != null) {
            throw new IllegalArgumentException(problem);
        }
        this.settings = candidate;
        persist(candidate);
        LOG.info("LLM settings changed: provider={} baseUrl={} model={} apiKeyConfigured={}",
            candidate.provider().id(), candidate.baseUrl(), candidate.model(), candidate.hasApiKey());
        return candidate.toView();
    }

    // ------------------------------------------------------------------- testing

    /** Lists every model id the provider offers, for the model picker. */
    public Map<String, Object> listModels(SettingsRequest request) {
        String guard = foreignBaseUrlProblem(request);
        if (guard != null) {
            return failure(guard, 0, null);
        }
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
        String guard = foreignBaseUrlProblem(request);
        if (guard != null) {
            return failure(guard, 0, null);
        }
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
        attributeApp(builder, endpoint.baseUrl());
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

    /**
     * Identifies this client to OpenRouter: {@code HTTP-Referer} creates/selects the app
     * entry and {@code X-OpenRouter-Title} sets the name shown next to it (apps on
     * localhost are only tracked when that exact header is sent). {@code X-Title} is
     * still accepted by OpenRouter under its old name. Other providers reject unknown
     * headers, so they are only sent to OpenRouter.
     */
    private void attributeApp(WebClient.Builder builder, String baseUrl) {
        if (!isOpenRouter(baseUrl)) {
            return;
        }
        builder.defaultHeader("HTTP-Referer", attributionReferer);
        builder.defaultHeader("X-OpenRouter-Title", attributionTitle);
        builder.defaultHeader("X-Title", attributionTitle);
    }

    /**
     * The request headers as they are sent, for the browser-side communication log.
     * Credentials are masked: the log is stored in the browser and must never contain
     * the API key in clear text.
     */
    private Map<String, String> redactedHeaders(AiSettings active, String baseUrl) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE);
        headers.put(HttpHeaders.ACCEPT, MediaType.TEXT_EVENT_STREAM_VALUE);
        if (active.hasApiKey()) {
            headers.put(HttpHeaders.AUTHORIZATION, "Bearer " + maskSecret(active.apiKey()));
        }
        if (isOpenRouter(baseUrl)) {
            headers.put("HTTP-Referer", attributionReferer);
            headers.put("X-OpenRouter-Title", attributionTitle);
            headers.put("X-Title", attributionTitle);
        }
        return headers;
    }

    /** Response headers worth keeping; hop-by-hop and cookie headers are dropped. */
    private static Map<String, String> responseHeaders(HttpHeaders headers) {
        Map<String, String> out = new LinkedHashMap<>();
        for (String name : new String[] {"content-type", "x-request-id", "x-ratelimit-limit",
            "x-ratelimit-remaining", "x-ratelimit-reset", "retry-after", "cache-control",
            "openrouter-processing-time", "openrouter-version", "server", "date"}) {
            String value = headers.getFirst(name);
            if (value != null && !value.isBlank()) {
                out.put(name, value);
            }
        }
        return out;
    }

    /** "sk-or-v1-…c0ffee" — enough to identify a key, not enough to use it. */
    private static String maskSecret(String secret) {
        if (secret == null || secret.isBlank()) {
            return "";
        }
        String trimmed = secret.strip();
        if (trimmed.length() <= 12) {
            return "***";
        }
        return trimmed.substring(0, 6) + "…" + trimmed.substring(trimmed.length() - 4);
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
        String guard = foreignBaseUrlProblem(request);
        if (guard != null) {
            return failure(guard, 0, null);
        }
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
            String reply = requestOneShot(candidate);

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

    /**
     * One non-streaming {@code POST /responses} with a throwaway prompt, used by the
     * "test model" button of the settings page.
     */
    @SuppressWarnings("null")
    private String requestOneShot(AiSettings candidate) throws Exception {
        Endpoint endpoint = resolveEndpoint(candidate.baseUrl());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", candidate.model());
        body.put("input", "Reply with exactly one word: OK");
        body.put("store", false);

        WebClient.Builder builder = WebClient.builder().baseUrl(Objects.requireNonNull(endpoint.baseUrl()));
        if (candidate.hasApiKey()) {
            builder.defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + candidate.apiKey());
        }
        attributeApp(builder, endpoint.baseUrl());
        String raw = builder.build().post()
            .uri(endpoint.responsesPath())
            .contentType(MediaType.APPLICATION_JSON)
            .accept(MediaType.APPLICATION_JSON)
            .bodyValue(body)
            .retrieve()
            .onStatus(HttpStatusCode::isError, response -> response.bodyToMono(String.class)
                .defaultIfEmpty("")
                .map(text -> new IllegalStateException(
                    "Provider answered HTTP " + response.statusCode().value() + ": " + abbreviate(text))))
            .bodyToMono(String.class)
            .block(Duration.ofSeconds(testTimeoutSeconds));

        JsonNode response = mapper.readTree(raw == null || raw.isBlank() ? "{}" : raw);
        JsonNode error = response.path("error");
        if (error.isObject() || error.isTextual()) {
            throw new IllegalStateException("Model error: " + errorText(error));
        }
        return outputText(response);
    }

    /** Answer text of a Responses object: the {@code output[].content[].text} parts joined. */
    private static String outputText(JsonNode response) {
        // Convenience field that some OpenAI-compatible servers (and the official SDKs) add.
        String direct = response.path("output_text").asText("");
        if (!direct.isBlank()) {
            return direct;
        }
        StringBuilder text = new StringBuilder();
        for (JsonNode item : response.path("output")) {
            if (!"message".equals(item.path("type").asText(""))) {
                continue;
            }
            for (JsonNode part : item.path("content")) {
                String value = part.path("text").asText("");
                if (!value.isEmpty()) {
                    text.append(value);
                }
            }
        }
        return text.toString();
    }

    /** Human-readable message of an {@code error} object or string. */
    private static String errorText(JsonNode error) {
        if (error.isTextual()) {
            return error.asText();
        }
        if (error.isObject()) {
            return firstNonBlank(error.path("message").asText(""), error.toString());
        }
        return String.valueOf(error);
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
     * <p>Tool execution is driven here rather than by a framework client: the Responses
     * stream reports function calls as its own items, and each one has to be answered
     * with a matching {@code function_call_output} before the next round.</p>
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

        // Read the persona once per answer: systemPrompt() runs on every stream round, so
        // a mid-answer edit of the file must not change the instructions between rounds.
        String persona = loadPersona();

        // The system prompt travels in "instructions"; "input" holds the conversation.
        List<Map<String, Object>> input = new ArrayList<>();
        if (history != null) {
            for (ChatHistoryService.ChatTurn turn : history) {
                if (turn.content() == null || turn.content().isBlank()) {
                    continue;
                }
                input.add(Map.of("role", turn.isUser() ? "user" : "assistant",
                    "content", turn.content()));
            }
        }
        input.add(Map.of("role", "user", "content", message));

        List<Map<String, Object>> tools = toolSchemas();
        StringBuilder answer = new StringBuilder();
        UsageTotals totals = new UsageTotals();
        boolean toolLimitReached = true;
        int[] fetchCalls = {0};

        for (int step = 0; step < MAX_STREAM_STEPS; step++) {
            // Everything in "input" at this point comes from earlier rounds; the current
            // round's tool results are only appended after the request. Shrink the old
            // outputs so the model can still act on what it just fetched.
            int elided = elidePreviousToolOutputs(input);
            if (elided > 0) {
                LOG.info("Round {}: elided {} char(s) from earlier tool outputs", step + 1, elided);
            }
            StreamRound round = new StreamRound();
            long roundStart = System.nanoTime();
            postStreamingRound(endpoint, active, input, tools, round, events, step, persona);
            LOG.info("Stream round {}: {} chunk(s), status={}, {} answer char(s), "
                    + "{} tool call(s) ({} ms)",
                step + 1, round.chunks, round.finishReason, round.text.length(),
                round.toolCalls.size(), elapsedMillis(roundStart));

            totals.add(round);
            answer.append(round.text);

            if (round.toolCalls.isEmpty()) {
                toolLimitReached = false;
                break;
            }
            if (!round.text.isEmpty()) {
                // Keep the intermediate text in the conversation replayed to the model.
                input.add(assistantTextItem(round.text.toString()));
            }
            for (ToolCallDraft call : round.toolCalls.values()) {
                // A function call and its output belong together, in that order.
                input.add(functionCallItem(call));
                executeToolCall(call, input, events, fetchCalls);
            }
        }

        if (toolLimitReached) {
            // The model kept asking for tools until the round limit. Withhold the tools
            // and ask once more so it has to summarize what it found instead of failing.
            LOG.info("Tool round limit ({}) reached, asking for a final answer without tools",
                MAX_STREAM_STEPS);
            input.add(Map.of("role", "user", "content",
                "Stop using tools. Summarize what you found and answer the question now."));
            StreamRound finalRound = new StreamRound();
            postStreamingRound(endpoint, active, input, List.of(), finalRound, events, MAX_STREAM_STEPS,
                persona);
            totals.add(finalRound);
            answer.append(finalRound.text);
        }

        if (answer.isEmpty()) {
            // Reasoning models can spend the whole output budget on their chain of thought.
            // An empty bubble would look like a hang, so say what happened instead.
            throw new IllegalStateException(toolLimitReached
                ? "The model kept calling tools for " + MAX_STREAM_STEPS + " rounds and never "
                    + "produced an answer, even after being asked to summarize. Try a more "
                    + "specific request or a different model."
                : "The model finished without any answer text (reasoning only). It probably "
                    + "hit its output token limit — try a shorter request or a different model.");
        }

        CostEstimate cost = estimateCost(active, totals);
        return new ChatAnswer(answer.toString(), active.model(), totals.prompt, totals.completion,
            cost.amount(), totals.cacheRead, totals.cacheWrite, cost.source(), totals.roundStats());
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

    /** Sends one {@code stream: true} Responses request and forwards its events to the listener. */
    @SuppressWarnings("null")
    private void postStreamingRound(Endpoint endpoint, AiSettings active,
                                    List<Map<String, Object>> input,
                                    List<Map<String, Object>> tools,
                                    StreamRound round, ChatEventListener listener, int step,
                                    String persona) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", active.model());
        body.put("instructions", systemPrompt(persona));
        body.put("input", input);
        body.put("stream", true);
        // Nothing is kept provider-side: every round carries the whole conversation, so no
        // previous_response_id is needed and no conversation data lingers at the provider.
        body.put("store", false);
        body.put("temperature", active.temperature());
        // OpenRouter additionally reports the actual charge (including cache discounts).
        // The flag is OpenRouter-specific, so only send it there.
        if (isOpenRouter(endpoint.baseUrl())) {
            body.put("usage", Map.of("include", true));
        }
        if (!tools.isEmpty()) {
            body.put("tools", tools);
            body.put("tool_choice", "auto");
        }

        // The exact request is reported to the UI so the browser-side communication log
        // can show what was really sent (URL, headers, system prompt, history, tools).
        Map<String, Object> requestEvent = new LinkedHashMap<>();
        requestEvent.put("round", step + 1);
        requestEvent.put("method", "POST");
        requestEvent.put("url", endpoint.baseUrl() + endpoint.responsesPath());
        requestEvent.put("headers", redactedHeaders(active, endpoint.baseUrl()));
        requestEvent.put("body", body);
        listener.onEvent("request", requestEvent);

        WebClient.Builder builder = WebClient.builder().baseUrl(Objects.requireNonNull(endpoint.baseUrl()));
        if (active.hasApiKey()) {
            builder.defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + active.apiKey());
        }
        attributeApp(builder, endpoint.baseUrl());

        // The raw SSE payload of this round, reported to the log so the provider's actual
        // answer can be inspected (not just the text this client assembled from it).
        StringBuilder raw = new StringBuilder();

        try {
            // exchangeToFlux keeps the response status and headers, which are reported to
            // the log as well; bodyToFlux would drop them.
            builder.build().post()
                .uri(endpoint.responsesPath())
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.TEXT_EVENT_STREAM)
                .bodyValue(body)
                .exchangeToFlux(response -> {
                    if (response.statusCode().isError()) {
                        return response.bodyToMono(String.class)
                            .defaultIfEmpty("")
                            .flatMapMany(text -> Flux.error(new IllegalStateException(
                                "Provider answered HTTP " + response.statusCode().value()
                                    + ": " + abbreviate(text))));
                    }
                    if (!round.responseReported) {
                        round.responseReported = true;
                        Map<String, Object> responseEvent = new LinkedHashMap<>();
                        responseEvent.put("round", step + 1);
                        responseEvent.put("status", response.statusCode().value());
                        responseEvent.put("headers", responseHeaders(response.headers().asHttpHeaders()));
                        listener.onEvent("response-meta", responseEvent);
                    }
                    return response.bodyToFlux(String.class);
                })
                // Idle timeout, not a total one: it restarts with every chunk. Without it a
                // provider that stops sending makes the chat spin forever with no feedback.
                .timeout(Duration.ofSeconds(streamIdleTimeoutSeconds))
                .toIterable()
                .forEach(chunk -> {
                    if (raw.length() < RAW_RESPONSE_LIMIT) {
                        raw.append(chunk).append('\n');
                    }
                    consumeStreamChunk(chunk, round, listener);
                });
        } catch (RuntimeException e) {
            reportRawResponse(step, raw, listener);
            if (hasCause(e, TimeoutException.class)) {
                throw new IllegalStateException("The provider at " + active.baseUrl()
                    + " sent no data for " + streamIdleTimeoutSeconds + " s, so the request was "
                    + "aborted. Reasoning models may stay silent for a long time before the "
                    + "first token — increase AI_STREAM_IDLE_TIMEOUT_SECONDS if that is expected.", e);
            }
            throw new IllegalStateException(
                "Streaming request to " + active.baseUrl() + " failed: " + rootMessage(e), e);
        }

        reportRawResponse(step, raw, listener);

        if (!round.receivedAny) {
            throw new IllegalStateException("Provider at " + active.baseUrl()
                + " sent no streaming data — does it support the Responses API with \"stream\": true?");
        }
    }

    /** Reports the raw SSE text of one round to the log (truncated for very long answers). */
    private static void reportRawResponse(int step, StringBuilder raw, ChatEventListener listener) {
        if (raw.isEmpty()) {
            return;
        }
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("round", step + 1);
        event.put("text", raw.toString());
        event.put("truncated", raw.length() >= RAW_RESPONSE_LIMIT);
        listener.onEvent("response-raw", event);
    }

    /**
     * Parses one Server-Sent-Event payload of the provider's Responses stream. The event
     * name is not needed: every Responses event repeats it in its {@code type} field.
     */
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

        String type = node.path("type").asText("");
        switch (type) {
            case "error" -> throw new IllegalStateException(
                "Model error: " + errorText(node.path("error")));
            case "response.failed" -> throw new IllegalStateException(
                "Model error: " + errorText(node.path("response").path("error")));
            // Reasoning models stream their chain of thought separately from the answer.
            case "response.reasoning_summary_text.delta", "response.reasoning_text.delta" -> {
                String reasoning = node.path("delta").asText("");
                if (!reasoning.isEmpty()) {
                    listener.onEvent("thinking", Map.of("text", reasoning));
                }
            }
            case "response.output_text.delta" -> {
                String text = node.path("delta").asText("");
                if (!text.isEmpty()) {
                    round.text.append(text);
                    listener.onEvent("delta", Map.of("text", text));
                }
            }
            case "response.output_item.added" -> trackFunctionCall(
                node.path("output_index").asInt(round.toolCalls.size()), node.path("item"), false, round);
            case "response.function_call_arguments.delta" -> draftFor(
                    node.path("output_index").asInt(round.toolCalls.size()), round)
                .arguments.append(node.path("delta").asText(""));
            case "response.function_call_arguments.done" -> draftFor(
                    node.path("output_index").asInt(round.toolCalls.size()), round)
                .setArguments(node.path("arguments").asText(""));
            case "response.output_item.done" -> trackFunctionCall(
                node.path("output_index").asInt(round.toolCalls.size()), node.path("item"), true, round);
            case "response.completed", "response.incomplete" ->
                consumeFinalResponse(node.path("response"), round, listener);
            default -> {
                // response.created, response.in_progress, response.content_part.added and
                // unknown events carry nothing this client needs.
            }
        }

        JsonNode usage = node.path("usage");
        if (!usage.isObject()) {
            usage = node.path("response").path("usage");
        }
        consumeUsage(usage, round);
    }

    /**
     * Consumes token usage of one round. The Responses API reports
     * {@code input_tokens}/{@code output_tokens} with an
     * {@code input_tokens_details.cached_tokens} breakdown; the older
     * chat-completions spellings are still accepted for compatible servers.
     */
    private void consumeUsage(JsonNode usage, StreamRound round) {
        if (!usage.isObject()) {
            return;
        }
        Integer prompt = intOrNull(usage.path("input_tokens"));
        if (prompt == null) {
            prompt = intOrNull(usage.path("prompt_tokens"));
        }
        if (prompt != null) {
            round.promptTokens = prompt;
        }
        Integer completion = intOrNull(usage.path("output_tokens"));
        if (completion == null) {
            completion = intOrNull(usage.path("completion_tokens"));
        }
        if (completion != null) {
            round.completionTokens = completion;
        }
        Integer cacheRead = intOrNull(usage.path("input_tokens_details").path("cached_tokens"));
        if (cacheRead == null) {
            cacheRead = cacheReadTokens(usage);
        }
        if (cacheRead != null) {
            round.cacheReadTokens = cacheRead;
        }
        Integer cacheWrite = intOrNull(usage.path("input_tokens_details").path("cache_write_tokens"));
        if (cacheWrite == null) {
            cacheWrite = cacheWriteTokens(usage);
        }
        if (cacheWrite != null) {
            round.cacheWriteTokens = cacheWrite;
        }
        // OpenRouter: the exact charge for this call, cache discounts included.
        BigDecimal reported = decimal(usage.path("cost"));
        if (reported != null) {
            round.providerCost = reported;
        }
    }

    /**
     * Fallback for providers that only send the final {@code response} object instead of
     * per-token events: pulls text and function calls out of its {@code output[]} array.
     */
    private void consumeFinalResponse(JsonNode response, StreamRound round, ChatEventListener listener) {
        if (!response.isObject()) {
            return;
        }
        String status = response.path("status").asText("");
        if (!status.isEmpty()) {
            round.finishReason = status;
        }
        if (!response.path("output").isArray()) {
            return;
        }
        StringBuilder fallbackText = new StringBuilder();
        int index = 0;
        for (JsonNode item : response.path("output")) {
            String itemType = item.path("type").asText("");
            if ("function_call".equals(itemType)) {
                trackFunctionCall(index, item, true, round);
            } else if ("message".equals(itemType)) {
                for (JsonNode part : item.path("content")) {
                    String piece = part.path("text").asText("");
                    if (!piece.isEmpty()) {
                        fallbackText.append(piece);
                    }
                }
            }
            index++;
        }
        // Only when the deltas never arrived, otherwise the text would be doubled.
        if (round.text.isEmpty() && fallbackText.length() > 0) {
            String text = fallbackText.toString();
            round.text.append(text);
            listener.onEvent("delta", Map.of("text", text));
        }
    }

    /** Records a {@code function_call} output item the provider announced (or finished). */
    private static void trackFunctionCall(int index, JsonNode item, boolean complete, StreamRound round) {
        if (!"function_call".equals(item.path("type").asText(""))) {
            return;
        }
        // "call_id" is what a function_call_output has to reference; "id" is the fallback.
        String callId = firstNonBlank(item.path("call_id").asText(""), item.path("id").asText(""));
        // A final response repeats the calls that already streamed as events, so look
        // them up by id instead of creating a second draft for the same call.
        ToolCallDraft draft = callId.isEmpty() ? null : findByCallId(callId, round);
        if (draft == null) {
            draft = draftFor(index, round);
        }
        if (!callId.isEmpty()) {
            draft.id = callId;
        }
        String name = item.path("name").asText("");
        if (!name.isEmpty()) {
            draft.name = name;
        }
        if (complete) {
            draft.setArguments(item.path("arguments").asText(""));
        }
    }

    private static ToolCallDraft findByCallId(String callId, StreamRound round) {
        for (ToolCallDraft draft : round.toolCalls.values()) {
            if (callId.equals(draft.id)) {
                return draft;
            }
        }
        return null;
    }

    private static ToolCallDraft draftFor(int index, StreamRound round) {
        return round.toolCalls.computeIfAbsent(index, key -> new ToolCallDraft());
    }

    /** An assistant message item, used to keep intermediate text in the conversation. */
    private static Map<String, Object> assistantTextItem(String text) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("type", "message");
        message.put("role", "assistant");
        message.put("content", List.of(Map.of("type", "output_text", "text", text)));
        return message;
    }

    /** Echoes one tool call back to the model as a {@code function_call} input item. */
    private static Map<String, Object> functionCallItem(ToolCallDraft draft) {
        Map<String, Object> call = new LinkedHashMap<>();
        call.put("type", "function_call");
        call.put("call_id", draft.resolvedId());
        call.put("name", draft.name);
        call.put("arguments", draft.arguments.isEmpty() ? "{}" : draft.arguments.toString());
        return call;
    }

    /**
     * Truncates {@code function_call_output} items to {@link #TOOL_OUTPUT_KEEP_CHARS},
     * keeping the first and last half and noting how much was dropped in between.
     * Already truncated outputs are left alone.
     *
     * @return the number of characters removed
     */
    private static int elidePreviousToolOutputs(List<Map<String, Object>> input) {
        int elided = 0;
        for (int i = 0; i < input.size(); i++) {
            Map<String, Object> item = input.get(i);
            if (!"function_call_output".equals(item.get("type"))) {
                continue;
            }
            if (!(item.get("output") instanceof String content)
                    || content.length() <= TOOL_OUTPUT_KEEP_CHARS
                    || content.contains(TRUNCATION_MARKER)) {
                continue;
            }
            int head = TOOL_OUTPUT_KEEP_CHARS / 2;
            int tail = TOOL_OUTPUT_KEEP_CHARS - head;
            int omitted = content.length() - head - tail;
            String truncated = content.substring(0, head)
                + "\n" + TRUNCATION_MARKER + omitted
                + " chars omitted — re-read with offset if needed]"
                + content.substring(content.length() - tail);
            Map<String, Object> copy = new LinkedHashMap<>(item);
            copy.put("output", truncated);
            input.set(i, copy);
            elided += omitted;
        }
        return elided;
    }

    /** Runs one tool, reports it to the UI and appends its result to the conversation. */
    private void executeToolCall(ToolCallDraft draft, List<Map<String, Object>> input,
                                 ChatEventListener listener, int[] fetchCalls) {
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
        if ("fetchUrl".equals(draft.name) && fetchCalls[0] >= MAX_FETCHES_PER_TURN) {
            ok = false;
            result = "Fetch budget for this answer is used up (" + MAX_FETCHES_PER_TURN
                + " pages). Answer with what you already have, or ask the user for a specific URL.";
        } else {
            if ("fetchUrl".equals(draft.name)) {
                fetchCalls[0]++;
            }
            try {
                // Tools that need to talk to the UI (the shell approval question) read the
                // listener from here; Spring AI cannot pass it as a tool argument.
                result = ToolInvocationContext.withListener(listener,
                    () -> executeTool(draft.name, arguments));
            } catch (RuntimeException | Error e) {
                ok = false;
                result = "Tool '" + draft.name + "' failed: " + rootMessage(e);
            }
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

        // The Responses API answers a function call with a function_call_output item.
        Map<String, Object> output = new LinkedHashMap<>();
        output.put("type", "function_call_output");
        output.put("call_id", id);
        output.put("output", content);
        input.add(output);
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

    /** Tool definitions in the Responses API's flat {@code tools[]} format. */
    private List<Map<String, Object>> toolSchemas() {
        List<Map<String, Object>> tools = new ArrayList<>();
        for (ToolCallback callback : toolCallbacks) {
            var definition = callback.getToolDefinition();
            if (!isToolEnabled(definition.name())) {
                continue;
            }
            Map<String, Object> tool = new LinkedHashMap<>();
            tool.put("type", "function");
            tool.put("name", definition.name());
            tool.put("description", definition.description() == null ? "" : definition.description());
            tool.put("parameters", schemaNode(definition.inputSchema()));
            tools.add(tool);
        }
        return tools;
    }

    /**
     * Whether a tool is offered to the model at all. A disabled tool is not just refused
     * when called — it is left out of {@code tools[]}, so the model does not see it and
     * cannot waste a round trying to use it.
     */
    private boolean isToolEnabled(String name) {
        return switch (name) {
            case "runShellCommand" -> props.isShellEnabled();
            case "webSearch" -> {
                String baseUrl = props.getSearch().getBaseUrl();
                yield baseUrl != null && !baseUrl.isBlank();
            }
            case "fetchUrl" -> props.getFetch().isEnabled();
            default -> true;
        };
    }

    /**
     * The system prompt only mentions the capabilities that are actually available, so a
     * disabled shell or web search is not advertised to the model. The optional persona
     * text is appended last, after the static capability blocks, so the static prefix
     * stays byte-stable for prompt caching.
     */
    private String systemPrompt(String persona) {
        StringBuilder prompt = new StringBuilder(SYSTEM_PROMPT_BASE);
        if (isToolEnabled("webSearch")) {
            prompt.append(SYSTEM_PROMPT_SEARCH);
        }
        if (isToolEnabled("fetchUrl")) {
            prompt.append(SYSTEM_PROMPT_FETCH);
        }
        if (isToolEnabled("runShellCommand")) {
            prompt.append(SYSTEM_PROMPT_SHELL);
        }
        if (persona != null && !persona.isBlank()) {
            prompt.append("\n\n").append(persona);
        }
        return prompt.toString();
    }

    /**
     * Reads the optional persona file once per answer. A missing or unreadable file is
     * not an error: the assistant simply runs without extra instructions. The text is
     * hard-capped so a runaway file cannot blow up the prompt.
     */
    private String loadPersona() {
        String configured = props.getPersonaFile();
        if (configured == null || configured.isBlank()) {
            return null;
        }
        Path dir = props.configDirectory();
        Path file = dir != null ? dir.resolve(configured) : Paths.get(configured);
        try {
            if (!Files.isRegularFile(file)) {
                LOG.debug("Persona file {} not found, continuing without it", file);
                return null;
            }
            String text = Files.readString(file);
            if (text.length() > PERSONA_MAX_CHARS) {
                LOG.warn("Persona file {} is {} chars, truncating to {}",
                    file, text.length(), PERSONA_MAX_CHARS);
                text = text.substring(0, PERSONA_MAX_CHARS);
            }
            return text.isBlank() ? null : text;
        } catch (IOException e) {
            LOG.debug("Could not read persona file {}, continuing without it: {}", file, e.toString());
            return null;
        }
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
        final java.util.List<Integer> roundPrompts = new java.util.ArrayList<>();

        void add(StreamRound round) {
            rounds++;
            if (round.promptTokens != null) {
                roundPrompts.add(round.promptTokens);
            }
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

        ChatAnswer.RoundStats roundStats() {
            if (roundPrompts.isEmpty()) {
                return new ChatAnswer.RoundStats(rounds, null, null, null, null);
            }
            java.util.List<Integer> sorted = new java.util.ArrayList<>(roundPrompts);
            java.util.Collections.sort(sorted);
            int n = sorted.size();
            int median = (n % 2 == 1)
                ? sorted.get(n / 2)
                : (int) Math.round((sorted.get(n / 2 - 1) + sorted.get(n / 2)) / 2.0);
            int sum = 0;
            for (int v : sorted) {
                sum += v;
            }
            int avg = (int) Math.round((double) sum / n);
            int last = roundPrompts.get(roundPrompts.size() - 1);
            int max = sorted.get(n - 1);
            return new ChatAnswer.RoundStats(rounds, last, avg, median, max);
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
        /** {@code completed}, {@code incomplete}, {@code failed}, ... of the final response. */
        String finishReason = "";
        /** Whether the HTTP status/headers of this round were already reported. */
        boolean responseReported;
    }

    /** A tool call whose name/arguments may arrive split over several chunks. */
    private static final class ToolCallDraft {
        String id = "";
        String name = "";
        final StringBuilder arguments = new StringBuilder();

        /** Replaces the accumulated fragments with the complete argument string. */
        void setArguments(String complete) {
            arguments.setLength(0);
            arguments.append(complete);
        }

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
     * Split the user-supplied base URL into the endpoint root and the Responses path.
     * Accepts "https://host/v1", "https://host/v1/responses" and "https://host"; a legacy
     * "/chat/completions" ending is accepted and mapped to "/responses".
     */
    private static Endpoint resolveEndpoint(String rawBaseUrl) {
        String url = rawBaseUrl == null ? "" : rawBaseUrl.trim();
        while (url.endsWith("/")) {
            url = url.substring(0, url.length() - 1);
        }
        String lower = url.toLowerCase(Locale.ROOT);
        for (String suffix : new String[] {"/chat/completions", "/responses"}) {
            if (lower.endsWith(suffix)) {
                return new Endpoint(url.substring(0, url.length() - suffix.length()), "/responses");
            }
        }
        if (lower.matches(".*/v\\d+")) {
            // already versioned, e.g. https://openrouter.ai/api/v1
            return new Endpoint(url, "/responses");
        }
        return new Endpoint(url, "/v1/responses");
    }

    private record Endpoint(String baseUrl, String responsesPath) {
    }
    /**
     * Test endpoints must not be usable to send the stored API key to an arbitrary host:
     * a base URL that differs from the stored one is only accepted together with its own key.
     */
    private String foreignBaseUrlProblem(SettingsRequest req) {
        if (req == null || hasText(req.apiKey()) || !hasText(settings.apiKey())) {
            return null;
        }
        String effectiveBaseUrl;
        try {
            effectiveBaseUrl = merge(settings, req).baseUrl();
        } catch (Exception e) {
            return null; // merge/validation errors are reported by the caller
        }
        if (effectiveBaseUrl.equals(settings.baseUrl())) {
            return null;
        }
        return "Changing the base URL requires entering the API key again.";
    }

    /** Never carry a stored API key over to a different host without the user re-entering it. */
    private void requireKeyForNewHost(SettingsRequest req, AiSettings candidate) {
        if (req == null || hasText(req.apiKey()) || !hasText(settings.apiKey())) {
            return;
        }
        if (!candidate.baseUrl().equals(settings.baseUrl())) {
            throw new IllegalArgumentException(
                "Base URL changed — re-enter the API key for the new host.");
        }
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
