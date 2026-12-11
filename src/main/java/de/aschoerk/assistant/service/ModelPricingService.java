package de.aschoerk.assistant.service;

import com.fasterxml.jackson.databind.JsonNode;
import de.aschoerk.assistant.config.AiSettings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Price list from the provider's {@code /models} endpoint, cached for a few minutes.
 */
@Service
public class ModelPricingService {

    private static final Logger LOG = LoggerFactory.getLogger(ModelPricingService.class);

    /** How long the model price list fetched from the provider is reused. */
    private static final Duration PRICING_TTL = Duration.ofMinutes(10);

    private final ProviderProbeService probe;

    private volatile Map<String, ModelPricing> pricingCache;
    private volatile String pricingCacheKey;
    private volatile long pricingCacheAt;

    public ModelPricingService(ProviderProbeService probe) {
        this.probe = probe;
    }

    /** Cache-aware price per token from the provider's {@code /models} list, if published. */
    public Optional<ModelPricing> pricingFor(AiSettings candidate, String modelId) {
        if (modelId == null || modelId.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(loadPricing(candidate).get(modelId));
    }

    private Map<String, ModelPricing> loadPricing(AiSettings candidate) {
        String key = ProviderEndpoint.resolve(candidate.baseUrl()).baseUrl();
        long now = System.nanoTime();
        Map<String, ModelPricing> cached = pricingCache;
        if (cached != null && key.equals(pricingCacheKey)
            && now - pricingCacheAt < PRICING_TTL.toNanos()) {
            return cached;
        }

        Map<String, ModelPricing> prices = new LinkedHashMap<>();
        try {
            for (JsonNode item : probe.fetchModelEntries(candidate)) {
                String id = item.path("id").asText("");
                JsonNode pricing = item.path("pricing");
                if (id.isBlank() || !pricing.isObject()) {
                    continue;
                }
                BigDecimal prompt = Json.decimal(pricing.path("prompt"));
                BigDecimal completion = Json.decimal(pricing.path("completion"));
                if (prompt != null && completion != null) {
                    // OpenRouter publishes cache prices per token; names differ slightly
                    // between providers, so accept the common spellings.
                    prices.put(id, new ModelPricing(prompt, completion,
                        Json.firstDecimal(pricing, "input_cache_read", "cache_read", "prompt_cache_read"),
                        Json.firstDecimal(pricing, "input_cache_write", "cache_write", "prompt_cache_write")));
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
}
