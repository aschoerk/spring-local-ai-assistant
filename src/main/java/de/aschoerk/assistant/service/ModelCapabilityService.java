package de.aschoerk.assistant.service;

import com.fasterxml.jackson.databind.JsonNode;
import de.aschoerk.assistant.config.AiSettings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Which input modalities a model accepts, read from the provider's {@code /models} list.
 *
 * <p>OpenRouter publishes {@code architecture.input_modalities} (e.g.
 * {@code ["text","image"]}); other OpenAI-compatible providers sometimes use
 * {@code input_modalities} or {@code modalities}. When the list is absent the model is
 * assumed to be text-only, so images are not sent to a model that would reject them.</p>
 */
@Service
public class ModelCapabilityService {

    private static final Logger LOG = LoggerFactory.getLogger(ModelCapabilityService.class);

    /** How long the capability list fetched from the provider is reused. */
    private static final Duration TTL = Duration.ofMinutes(10);

    private final ProviderProbeService probe;

    private volatile Map<String, Boolean> cache;
    private volatile String cacheKey;
    private volatile long cacheAt;

    /** Same as {@link #cache}, but for the models' <em>output</em> modalities. */
    private volatile Map<String, Boolean> outputCache;
    private volatile String outputCacheKey;
    private volatile long outputCacheAt;

    public ModelCapabilityService(ProviderProbeService probe) {
        this.probe = probe;
    }

    /** True when the model is known to accept image input. */
    public boolean supportsImages(AiSettings candidate, String modelId) {
        if (modelId == null || modelId.isBlank()) {
            return false;
        }
        String explicit = candidate.active().settingsFor(modelId).imageInput();
        if ("yes".equals(explicit)) {
            return true;
        }
        if ("no".equals(explicit)) {
            return false;
        }
        return Boolean.TRUE.equals(load(candidate).get(modelId));
    }

    /**
     * True when the model is known to produce images (an image-generation model). Such a
     * model gets the hosted {@code image_generation} tool, and the images it produces are
     * attached to the answer.
     */
    public boolean producesImages(AiSettings candidate, String modelId) {
        if (modelId == null || modelId.isBlank()) {
            return false;
        }
        String explicit = candidate.active().settingsFor(modelId).imageOutput();
        if ("yes".equals(explicit)) {
            return true;
        }
        if ("no".equals(explicit)) {
            return false;
        }
        return Boolean.TRUE.equals(loadOutputs(candidate).get(modelId));
    }

    private Map<String, Boolean> load(AiSettings candidate) {
        return load(candidate, false);
    }

    private Map<String, Boolean> loadOutputs(AiSettings candidate) {
        return load(candidate, true);
    }

    private Map<String, Boolean> load(AiSettings candidate, boolean outputs) {
        String key = ProviderEndpoint.resolve(candidate.baseUrl()).baseUrl() + (outputs ? "|out" : "|in");
        long now = System.nanoTime();
        Map<String, Boolean> cached = outputs ? outputCache : cache;
        String cachedKey = outputs ? outputCacheKey : cacheKey;
        long cachedAt = outputs ? outputCacheAt : cacheAt;
        if (cached != null && key.equals(cachedKey) && now - cachedAt < TTL.toNanos()) {
            return cached;
        }

        Map<String, Boolean> capabilities = new LinkedHashMap<>();
        try {
            for (JsonNode item : probe.fetchModelEntries(candidate)) {
                String id = item.path("id").asText("");
                if (id.isBlank()) {
                    continue;
                }
                capabilities.put(id, outputs ? writesImages(item) : readsImages(item));
            }
            LOG.debug("Loaded {} capability for {} models from {}",
                outputs ? "image output" : "image input", capabilities.size(), key);
        } catch (Exception e) {
            LOG.debug("Could not load model capabilities from {}: {}", key, e.toString());
        }

        if (outputs) {
            outputCacheKey = key;
            outputCacheAt = now;
            outputCache = capabilities;
        } else {
            cacheKey = key;
            cacheAt = now;
            cache = capabilities;
        }
        return capabilities;
    }

    /** Reads the modality list from the common provider spellings. */
    static boolean readsImages(JsonNode item) {
        for (String field : new String[] {"input_modalities", "modalities"}) {
            if (containsImage(item.path(field))) {
                return true;
            }
        }
        if (containsImage(item.path("architecture").path("input_modalities"))) {
            return true;
        }
        return containsImage(item.path("architecture").path("modality"));
    }

    /**
     * True when the model can <em>produce</em> images. OpenRouter publishes
     * {@code architecture.output_modalities} (e.g. {@code ["image"]}); the older
     * {@code modality} string looks like {@code "text->image"}.
     */
    static boolean writesImages(JsonNode item) {
        if (containsImage(item.path("output_modalities"))) {
            return true;
        }
        if (containsImage(item.path("architecture").path("output_modalities"))) {
            return true;
        }
        String modality = item.path("architecture").path("modality").asText("");
        int arrow = modality.indexOf("->");
        return arrow >= 0 && isImageWord(modality.substring(arrow + 2));
    }

    private static boolean containsImage(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return false;
        }
        if (node.isArray()) {
            for (JsonNode entry : node) {
                if (isImageWord(entry.asText(""))) {
                    return true;
                }
            }
            return false;
        }
        // Some providers use a single string like "text+image->text".
        return isImageWord(node.asText(""));
    }

    private static boolean isImageWord(String value) {
        return value != null && value.toLowerCase(Locale.ROOT).contains("image");
    }
}
