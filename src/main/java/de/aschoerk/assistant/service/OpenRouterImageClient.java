package de.aschoerk.assistant.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.aschoerk.assistant.config.AiSettings;
import de.aschoerk.assistant.history.AttachmentService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.client.ExchangeStrategies;
import org.springframework.web.reactive.function.client.WebClient;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Image generation through OpenRouter's Image API ({@code POST /api/v1/images}).
 *
 * <p>OpenRouter's Responses endpoint does not serve image-generation models: a request
 * for {@code meta/muse-image-2} is answered with HTTP 404 and "…is an image generation
 * model and cannot be used with the chat/completions endpoint. Use the /api/v1/images
 * endpoint instead." So the chat request that would have streamed a Responses round is
 * replaced by one Image-API call.</p>
 *
 * <p>The Image API is not a streaming API: the answer is a single JSON document whose
 * {@code data[]} entries carry the picture as {@code b64_json} (or a signed {@code url}
 * when {@code response_format} asks for one). Reference images are passed as
 * {@code input_references}, which is how an attached picture reaches the model.</p>
 */
final class OpenRouterImageClient {

    private static final Logger LOG = LoggerFactory.getLogger(OpenRouterImageClient.class);

    private final ObjectMapper mapper = new ObjectMapper();
    private final ProviderHttp http;
    private final int timeoutSeconds;
    private final int maxBufferBytes;

    OpenRouterImageClient(ProviderHttp http, int timeoutSeconds, int maxBufferBytes) {
        this.http = http;
        this.timeoutSeconds = timeoutSeconds > 0 ? timeoutSeconds : 300;
        this.maxBufferBytes = maxBufferBytes > 0 ? maxBufferBytes : 32 * 1024 * 1024;
    }

    /** The pictures one Image-API call produced, plus what the provider billed for it. */
    record Result(List<GeneratedMedia> media, BigDecimal cost, Integer promptTokens,
                  Integer completionTokens) {
    }

    /**
     * Generates the picture(s) for one prompt. {@code references} are the images attached
     * to the message, sent as {@code input_references} so the model can edit them.
     */
    Result generate(ProviderEndpoint endpoint, AiSettings active, String prompt,
                    List<AttachmentService.AttachmentImage> references,
                    ChatEventListener listener) {
        String url = endpoint.baseUrl() + endpoint.imagesPath();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", active.model());
        body.put("prompt", prompt);
        List<Map<String, Object>> refs = inputReferences(references);
        if (!refs.isEmpty()) {
            body.put("input_references", refs);
        }

        // The exact request goes to the browser-side communication log, like a stream round.
        Map<String, Object> requestEvent = new LinkedHashMap<>();
        requestEvent.put("round", 1);
        requestEvent.put("method", "POST");
        requestEvent.put("url", url);
        requestEvent.put("headers", headersForLog(active, endpoint.baseUrl()));
        requestEvent.put("body", body);
        listener.onEvent("request", requestEvent);

        WebClient.Builder builder = WebClient.builder()
            .baseUrl(Objects.requireNonNull(endpoint.baseUrl()))
            .exchangeStrategies(ExchangeStrategies.builder()
                .codecs(c -> c.defaultCodecs().maxInMemorySize(maxBufferBytes))
                .build());
        if (active.hasApiKey()) {
            builder.defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + active.apiKey());
        }
        http.attributeApp(builder, endpoint.baseUrl());

        long start = System.nanoTime();
        String raw;
        try {
            raw = builder.build().post()
                .uri(endpoint.imagesPath())
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .bodyValue(body)
                .exchangeToMono(response -> {
                    Map<String, Object> responseEvent = new LinkedHashMap<>();
                    responseEvent.put("round", 1);
                    responseEvent.put("status", response.statusCode().value());
                    responseEvent.put("headers",
                        ProviderHttp.responseHeaders(response.headers().asHttpHeaders()));
                    listener.onEvent("response-meta", responseEvent);
                    if (response.statusCode().isError()) {
                        return response.bodyToMono(String.class)
                            .defaultIfEmpty("")
                            .map(text -> {
                                throw new IllegalStateException(
                                    "Provider answered HTTP " + response.statusCode().value()
                                        + ": " + Texts.abbreviate(text));
                            });
                    }
                    return response.bodyToMono(String.class);
                })
                .block(Duration.ofSeconds(timeoutSeconds));
        } catch (RuntimeException e) {
            throw new IllegalStateException("Image request to " + url + " failed: "
                + Texts.rootMessage(e), e);
        }

        JsonNode response;
        try {
            response = mapper.readTree(raw == null || raw.isBlank() ? "{}" : raw);
        } catch (Exception e) {
            throw new IllegalStateException("Could not read the image response of " + url
                + ": " + Texts.abbreviate(raw == null ? "" : raw), e);
        }
        JsonNode error = response.path("error");
        if (error.isObject() || error.isTextual()) {
            throw new IllegalStateException("Image model '" + active.model()
                + "' refused the request: " + Json.errorText(error));
        }

        List<GeneratedMedia> media = new ArrayList<>();
        for (JsonNode item : response.path("data")) {
            String mime = imageMime(item);
            String base64 = item.path("b64_json").asText("");
            if (base64.isBlank()) {
                base64 = download(item.path("url").asText(""));
            }
            if (base64 != null && !base64.isBlank()) {
                media.add(new GeneratedMedia("image", mime, base64));
            }
        }
        if (media.isEmpty()) {
            throw new IllegalStateException("Image model '" + active.model()
                + "' answered without a picture: " + Texts.abbreviate(raw == null ? "" : raw));
        }

        JsonNode usage = response.path("usage");
        BigDecimal cost = Json.decimal(usage.path("cost"));
        Integer promptTokens = Json.intOrNull(usage.path("prompt_tokens"));
        Integer completionTokens = Json.intOrNull(usage.path("completion_tokens"));
        LOG.info("Image request to {} for {}: {} picture(s), cost={} ({} ms)", url,
            active.model(), media.size(), cost, Texts.elapsedMillis(start));
        return new Result(media, cost, promptTokens, completionTokens);
    }

    /** The reference images as {@code input_references} entries with data URLs. */
    private static List<Map<String, Object>> inputReferences(
            List<AttachmentService.AttachmentImage> references) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (references == null) {
            return out;
        }
        for (AttachmentService.AttachmentImage image : references) {
            if (image == null || image.base64() == null || image.base64().isBlank()) {
                continue;
            }
            String mime = image.mimeType() == null || image.mimeType().isBlank()
                ? "image/png" : image.mimeType();
            String dataUrl = "data:" + mime + ";base64," + image.base64();
            out.add(Map.of("type", "image_url", "image_url", Map.of("url", dataUrl)));
        }
        return out;
    }

    /** MIME type of one {@code data[]} entry; OpenRouter reports it as {@code media_type}. */
    private static String imageMime(JsonNode item) {
        String reported = Texts.firstNonBlank(item.path("media_type").asText(""),
            item.path("content_type").asText(""), item.path("mime_type").asText(""));
        if (!reported.isBlank()) {
            return reported.toLowerCase(Locale.ROOT);
        }
        return MediaItems.imageMime(item.path("output_format").asText(""));
    }

    /**
     * Fetches a picture the provider returned as a signed URL ({@code response_format:
     * "url"}). Not used for the default {@code b64_json} answer, which needs no download.
     */
    private String download(String url) {
        if (url == null || url.isBlank()) {
            return null;
        }
        byte[] bytes = WebClient.builder()
            .exchangeStrategies(ExchangeStrategies.builder()
                .codecs(c -> c.defaultCodecs().maxInMemorySize(maxBufferBytes))
                .build())
            .build().get().uri(url).retrieve().bodyToMono(byte[].class)
            .block(Duration.ofSeconds(timeoutSeconds));
        if (bytes == null || bytes.length == 0) {
            return null;
        }
        return Base64.getEncoder().encodeToString(bytes);
    }

    /** The headers of the request as sent, with the key masked, for the browser log. */
    private Map<String, String> headersForLog(AiSettings active, String baseUrl) {
        Map<String, String> headers = new LinkedHashMap<>(http.redactedHeaders(active, baseUrl));
        // The Image API answers with one JSON document, not an SSE stream.
        headers.put(HttpHeaders.ACCEPT, MediaType.APPLICATION_JSON_VALUE);
        return headers;
    }
}
