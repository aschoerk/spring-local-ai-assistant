package de.aschoerk.assistant.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.aschoerk.assistant.config.AiSettings;
import de.aschoerk.assistant.config.AppProperties;
import de.aschoerk.assistant.web.SettingsRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.ExchangeStrategies;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Talks to the provider's {@code /models} and {@code /responses} endpoints for the
 * settings page: list models, test the endpoint, test the model.
 */
@Service
public class ProviderProbeService {

    private static final Logger LOG = LoggerFactory.getLogger(ProviderProbeService.class);

    private final ObjectMapper mapper = new ObjectMapper();
    private final LlmSettingsService settings;
    private final ProviderHttp http;
    private final int testTimeoutSeconds;
    /** How long a test picture of an image model may take. */
    private final int imageTimeoutSeconds;

    public ProviderProbeService(LlmSettingsService settings, ProviderHttp http, AppProperties props) {
        this.settings = settings;
        this.http = http;
        this.testTimeoutSeconds = props.getAi().getTestTimeoutSeconds();
        this.imageTimeoutSeconds = props.getAi().getImageTimeoutSeconds();
    }

    /** Lists every model id the provider offers, for the model picker. */
    public Map<String, Object> listModels(SettingsRequest request) {
        AiSettings candidate;
        try {
            candidate = request == null ? settings.current() : settings.merge(settings.current(), request);
        } catch (Exception e) {
            return failure(e.getMessage(), 0, null);
        }
        String validation = settings.validateEndpoint(candidate);
        if (validation != null) {
            return failure(validation, 0, candidate);
        }

        long start = System.nanoTime();
        try {
            List<JsonNode> entries = fetchModelEntries(candidate);
            List<String> models = new ArrayList<>();
            Set<String> seen = new LinkedHashSet<>();
            Map<String, Object> details = new LinkedHashMap<>();
            for (JsonNode item : entries) {
                String id = item.path("id").asText("");
                if (id.isBlank() || !seen.add(id)) {
                    continue;
                }
                models.add(id);
                details.put(id, modelDetail(item));
            }
            models.sort(String.CASE_INSENSITIVE_ORDER);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("ok", true);
            result.put("provider", candidate.provider().id());
            result.put("baseUrl", candidate.baseUrl());
            result.put("latencyMs", Texts.elapsedMillis(start));
            result.put("modelCount", models.size());
            result.put("models", models);
            // Modalities and price per model id, so the picker can show what a model reads,
            // writes and costs while the user selects it.
            result.put("details", details);
            return result;
        } catch (WebClientResponseException e) {
            return failure(modelFetchHint(e), Texts.elapsedMillis(start), candidate);
        } catch (Exception e) {
            return failure("Could not list models at " + candidate.baseUrl() + ": " + Texts.rootMessage(e),
                Texts.elapsedMillis(start), candidate);
        }
    }

    /**
     * What the picker shows about one model: its input and output modalities, whether it
     * generates images, and its price as the provider publishes it.
     */
    private static Map<String, Object> modelDetail(JsonNode item) {
        List<String> input = modalities(item, false);
        List<String> output = modalities(item, true);
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("input", input);
        detail.put("output", output);
        detail.put("imageInput", input.contains("image"));
        detail.put("imageOutput", output.contains("image"));
        detail.put("price", priceText(item.path("pricing")));
        return detail;
    }

    /**
     * The modality names of a model, from the common provider spellings. Entries may be
     * plain strings ({@code "image"}) or typed objects ({@code {"type":"image"}}).
     */
    private static List<String> modalities(JsonNode item, boolean output) {
        String field = output ? "output_modalities" : "input_modalities";
        Set<String> names = new LinkedHashSet<>();
        for (JsonNode node : new JsonNode[] {item.path(field),
                item.path("architecture").path(field)}) {
            if (node.isArray()) {
                for (JsonNode entry : node) {
                    String name = entry.isObject() ? entry.path("type").asText("") : entry.asText("");
                    if (!name.isBlank()) {
                        names.add(name.toLowerCase(Locale.ROOT));
                    }
                }
            } else if (node.isTextual() && !node.asText().isBlank()) {
                for (String part : node.asText().split("[+,]")) {
                    if (!part.isBlank()) {
                        names.add(part.trim().toLowerCase(Locale.ROOT));
                    }
                }
            }
        }
        if (names.isEmpty()) {
            // Older OpenRouter entries carry one string like "text+image->text".
            String modality = item.path("architecture").path("modality").asText("");
            int arrow = modality.indexOf("->");
            if (arrow >= 0) {
                String side = output ? modality.substring(arrow + 2) : modality.substring(0, arrow);
                for (String part : side.split("\\+")) {
                    if (!part.isBlank()) {
                        names.add(part.trim().toLowerCase(Locale.ROOT));
                    }
                }
            }
        }
        return new ArrayList<>(names);
    }

    /**
     * The published price of one model in the form the picker shows it: token prices per
     * million tokens, image models per generated picture. Values that are absent, zero or
     * negative (variable pricing) are left out.
     */
    static String priceText(JsonNode pricing) {
        if (pricing == null || !pricing.isObject()) {
            return "";
        }
        List<String> parts = new ArrayList<>();
        BigDecimal prompt = Json.decimal(pricing.path("prompt"));
        BigDecimal completion = Json.decimal(pricing.path("completion"));
        BigDecimal perImage = Json.firstDecimal(pricing, "image_output", "image", "per_image");
        BigDecimal perRequest = Json.decimal(pricing.path("request"));
        if (prompt != null && prompt.signum() > 0) {
            parts.add(perMillion(prompt) + " in");
        }
        if (completion != null && completion.signum() > 0) {
            parts.add(perMillion(completion) + " out");
        }
        if (perImage != null && perImage.signum() > 0) {
            parts.add("$" + plain(perImage) + " / image");
        }
        if (perRequest != null && perRequest.signum() > 0) {
            parts.add("$" + plain(perRequest) + " / request");
        }
        return String.join(", ", parts);
    }

    private static String perMillion(BigDecimal perToken) {
        return "$" + plain(perToken.multiply(BigDecimal.valueOf(1_000_000L))) + "/M";
    }

    /** A price without exponent notation and without trailing zeros ("0.01", "3", "0.075"). */
    private static String plain(BigDecimal value) {
        BigDecimal stripped = value.stripTrailingZeros();
        if (stripped.scale() < 0) {
            stripped = stripped.setScale(0);
        } else if (stripped.scale() > 4) {
            stripped = stripped.setScale(4, RoundingMode.HALF_UP).stripTrailingZeros();
            if (stripped.scale() < 0) {
                stripped = stripped.setScale(0);
            }
        }
        return stripped.toPlainString();
    }

    /** Checks that the provider endpoint answers and that the API key is accepted. */
    public Map<String, Object> testProvider(SettingsRequest request) {
        AiSettings candidate;
        try {
            candidate = request == null ? settings.current() : settings.merge(settings.current(), request);
        } catch (Exception e) {
            return failure(e.getMessage(), 0, null);
        }
        String validation = settings.validate(candidate);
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
            result.put("latencyMs", Texts.elapsedMillis(start));
            result.put("modelCount", all.size());
            result.put("models", models);
            return result;
        } catch (WebClientResponseException e) {
            return failure(modelFetchHint(e), Texts.elapsedMillis(start), candidate);
        } catch (Exception e) {
            return failure("Could not reach provider at " + candidate.baseUrl() + ": " + Texts.rootMessage(e),
                Texts.elapsedMillis(start), candidate);
        }
    }

    /** Sends a minimal prompt to the configured model and reports the answer plus latency. */
    public Map<String, Object> testModel(SettingsRequest request) {
        AiSettings candidate;
        try {
            candidate = request == null ? settings.current() : settings.merge(settings.current(), request);
        } catch (Exception e) {
            return failure(e.getMessage(), 0, null);
        }
        String validation = settings.validate(candidate);
        if (validation != null) {
            return failure(validation, 0, candidate);
        }

        long start = System.nanoTime();
        try {
            String reply = testReply(candidate);

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("ok", true);
            result.put("provider", candidate.provider().id());
            result.put("baseUrl", candidate.baseUrl());
            result.put("model", candidate.model());
            result.put("latencyMs", Texts.elapsedMillis(start));
            result.put("reply", reply);
            return result;
        } catch (Exception e) {
            return failure("Model '" + candidate.model() + "' did not answer: " + Texts.rootMessage(e),
                Texts.elapsedMillis(start), candidate);
        }
    }

    /**
     * The test prompt of the "test model" button. An image-generation model cannot be
     * tested through the Responses API at all (OpenRouter answers HTTP 404 and points at
     * {@code /api/v1/images}), so it is asked for one picture there instead.
     */
    private String testReply(AiSettings candidate) throws Exception {
        ProviderEndpoint endpoint = ProviderEndpoint.resolve(candidate.baseUrl());
        if (http.isOpenRouter(endpoint.baseUrl()) && generatesImages(candidate)) {
            OpenRouterImageClient client = new OpenRouterImageClient(http, imageTimeoutSeconds,
                32 * 1024 * 1024);
            OpenRouterImageClient.Result result = client.generate(endpoint, candidate,
                "A red bicycle against a white wall", List.of(), ChatEventListener.NOOP);
            return result.media().size() + " image(s) generated";
        }
        return requestOneShot(candidate);
    }

    /** True when the configured model is an image-generation model. */
    private boolean generatesImages(AiSettings candidate) throws Exception {
        String model = candidate.model();
        if (model == null || model.isBlank()) {
            return false;
        }
        String explicit = candidate.active().settingsFor(model).imageOutput();
        if ("yes".equals(explicit)) {
            return true;
        }
        if ("no".equals(explicit)) {
            return false;
        }
        for (JsonNode item : fetchModelEntries(candidate)) {
            if (model.equals(item.path("id").asText(""))) {
                return ModelCapabilityService.writesImages(item);
            }
        }
        return false;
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

    /**
     * Raw {@code data[]} entries of the provider's model catalog.
     *
     * <p>On OpenRouter two lists are read: {@code /models?output_modalities=all} (without
     * that parameter the list holds text-output models only, so an image-generation model
     * such as {@code meta/muse-image-2} would never appear) and the dedicated image-model
     * catalog {@code /images/models}. The second is optional: a provider that does not
     * have it, or answers with an error, leaves the first list as it is.</p>
     */
    public List<JsonNode> fetchModelEntries(AiSettings candidate) throws Exception {
        ProviderEndpoint endpoint = ProviderEndpoint.resolve(candidate.baseUrl());
        boolean openRouter = http.isOpenRouter(endpoint.baseUrl());
        List<JsonNode> entries = new ArrayList<>(fetchEntries(candidate, endpoint,
            openRouter ? "/models?output_modalities=all" : "/models"));
        if (!openRouter) {
            return entries;
        }
        // The image catalog is a second source: it lists image models with the parameters
        // they accept (resolution, reference-image counts). Its failure must not hide the
        // model list.
        Set<String> known = new LinkedHashSet<>();
        for (JsonNode item : entries) {
            known.add(item.path("id").asText(""));
        }
        try {
            for (JsonNode item : fetchEntries(candidate, endpoint, endpoint.imageModelsPath())) {
                if (!item.path("id").asText("").isBlank() && known.add(item.path("id").asText(""))) {
                    entries.add(item);
                }
            }
        } catch (Exception e) {
            LOG.debug("Could not read the image model catalog of {}: {}", endpoint.baseUrl(), e.toString());
        }
        return entries;
    }

    /** One GET against the provider's model list, returning its {@code data[]} entries. */
    private List<JsonNode> fetchEntries(AiSettings candidate, ProviderEndpoint endpoint,
                                        String path) throws Exception {
        WebClient.Builder builder = WebClient.builder().baseUrl(Objects.requireNonNull(endpoint.baseUrl()))
            // /models lists can be large (OpenRouter ~1 MB)
            .exchangeStrategies(ExchangeStrategies.builder()
                .codecs(c -> c.defaultCodecs().maxInMemorySize(16 * 1024 * 1024))
                .build());
        if (candidate.hasApiKey()) {
            builder.defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + candidate.apiKey());
        }
        http.attributeApp(builder, endpoint.baseUrl());
        String body = builder.build().get().uri(path)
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

    /**
     * One non-streaming {@code POST /responses} with a throwaway prompt, used by the
     * "test model" button of the settings page.
     */
    private String requestOneShot(AiSettings candidate) throws Exception {
        ProviderEndpoint endpoint = ProviderEndpoint.resolve(candidate.baseUrl());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", candidate.model());
        body.put("input", "Reply with exactly one word: OK");
        body.put("store", false);

        WebClient.Builder builder = WebClient.builder().baseUrl(Objects.requireNonNull(endpoint.baseUrl()));
        if (candidate.hasApiKey()) {
            builder.defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + candidate.apiKey());
        }
        http.attributeApp(builder, endpoint.baseUrl());
        String raw = builder.build().post()
            .uri(endpoint.responsesPath())
            .contentType(MediaType.APPLICATION_JSON)
            .accept(MediaType.APPLICATION_JSON)
            .bodyValue(body)
            .retrieve()
            .onStatus(HttpStatusCode::isError, response -> response.bodyToMono(String.class)
                .defaultIfEmpty("")
                .map(text -> new IllegalStateException(
                    "Provider answered HTTP " + response.statusCode().value() + ": " + Texts.abbreviate(text))))
            .bodyToMono(String.class)
            .block(Duration.ofSeconds(testTimeoutSeconds));

        JsonNode response = mapper.readTree(raw == null || raw.isBlank() ? "{}" : raw);
        JsonNode error = response.path("error");
        if (error.isObject() || error.isTextual()) {
            throw new IllegalStateException("Model error: " + Json.errorText(error));
        }
        return Json.outputText(response);
    }

    private String modelFetchHint(WebClientResponseException e) {
        String hint = e.getStatusCode().value() == 401 || e.getStatusCode().value() == 403
            ? "API key rejected — check the key for this provider."
            : "Provider answered with an error.";
        return hint + " HTTP " + e.getStatusCode().value() + ": "
            + Texts.abbreviate(e.getResponseBodyAsString());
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
}
