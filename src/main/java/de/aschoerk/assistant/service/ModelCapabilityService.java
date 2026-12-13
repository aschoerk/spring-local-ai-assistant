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

    public ModelCapabilityService(ProviderProbeService probe) {
        this.probe = probe;
    }

    /** True when the model is known to accept image input. */
    public boolean supportsImages(AiSettings candidate, String modelId) {
        if (modelId == null || modelId.isBlank()) {
            return false;
        }
        return Boolean.TRUE.equals(load(candidate).get(modelId));
    }

    private Map<String, Boolean> load(AiSettings candidate) {
        String key = ProviderEndpoint.resolve(candidate.baseUrl()).baseUrl();
        long now = System.nanoTime();
        Map<String, Boolean> cached = cache;
        if (cached != null && key.equals(cacheKey) && now - cacheAt < TTL.toNanos()) {
            return cached;
        }

        Map<String, Boolean> capabilities = new LinkedHashMap<>();
        try {
            for (JsonNode item : probe.fetchModelEntries(candidate)) {
                String id = item.path("id").asText("");
                if (id.isBlank()) {
                    continue;
                }
                capabilities.put(id, readsImages(item));
            }
            LOG.debug("Loaded image capability for {} models from {}", capabilities.size(), key);
        } catch (Exception e) {
            LOG.debug("Could not load model capabilities from {}: {}", key, e.toString());
        }

        cacheKey = key;
        cacheAt = now;
        cache = capabilities;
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
