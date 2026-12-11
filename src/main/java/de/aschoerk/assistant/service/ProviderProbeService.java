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

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Talks to the provider's {@code /models} and {@code /responses} endpoints for the
 * settings page: list models, test the endpoint, test the model.
 */
@Service
public class ProviderProbeService {

    private final ObjectMapper mapper = new ObjectMapper();
    private final LlmSettingsService settings;
    private final ProviderHttp http;
    private final int testTimeoutSeconds;

    public ProviderProbeService(LlmSettingsService settings, ProviderHttp http, AppProperties props) {
        this.settings = settings;
        this.http = http;
        this.testTimeoutSeconds = props.getAi().getTestTimeoutSeconds();
    }

    /** Lists every model id the provider offers, for the model picker. */
    public Map<String, Object> listModels(SettingsRequest request) {
        String guard = settings.foreignBaseUrlProblem(request);
        if (guard != null) {
            return failure(guard, 0, null);
        }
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
            List<String> models = fetchModelIds(candidate);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("ok", true);
            result.put("provider", candidate.provider().id());
            result.put("baseUrl", candidate.baseUrl());
            result.put("latencyMs", Texts.elapsedMillis(start));
            result.put("modelCount", models.size());
            result.put("models", models);
            return result;
        } catch (WebClientResponseException e) {
            return failure(modelFetchHint(e), Texts.elapsedMillis(start), candidate);
        } catch (Exception e) {
            return failure("Could not list models at " + candidate.baseUrl() + ": " + Texts.rootMessage(e),
                Texts.elapsedMillis(start), candidate);
        }
    }

    /** Checks that the provider endpoint answers and that the API key is accepted. */
    public Map<String, Object> testProvider(SettingsRequest request) {
        String guard = settings.foreignBaseUrlProblem(request);
        if (guard != null) {
            return failure(guard, 0, null);
        }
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
        String guard = settings.foreignBaseUrlProblem(request);
        if (guard != null) {
            return failure(guard, 0, null);
        }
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
            String reply = requestOneShot(candidate);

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
    public List<JsonNode> fetchModelEntries(AiSettings candidate) throws Exception {
        ProviderEndpoint endpoint = ProviderEndpoint.resolve(candidate.baseUrl());
        WebClient.Builder builder = WebClient.builder().baseUrl(Objects.requireNonNull(endpoint.baseUrl()))
            // /models lists can be large (OpenRouter ~1 MB)
            .exchangeStrategies(ExchangeStrategies.builder()
                .codecs(c -> c.defaultCodecs().maxInMemorySize(16 * 1024 * 1024))
                .build());
        if (candidate.hasApiKey()) {
            builder.defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + candidate.apiKey());
        }
        http.attributeApp(builder, endpoint.baseUrl());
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

    /**
     * One non-streaming {@code POST /responses} with a throwaway prompt, used by the
     * "test model" button of the settings page.
     */
    @SuppressWarnings("null")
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
