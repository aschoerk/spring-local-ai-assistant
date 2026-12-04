package de.aschoerk.assistant.service;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * Price of a model per token, as published by the provider's {@code /models}
 * endpoint (OpenRouter and similar aggregators include a {@code pricing} object
 * with USD prices per single token).
 *
 * <p>Prompt caching changes the price of the input: tokens that hit the cache are
 * billed at {@link #cacheReadPerToken} (typically ~10 % of the normal price) and,
 * where the provider charges for writing the cache, those tokens are billed at
 * {@link #cacheWritePerToken} (Anthropic via OpenRouter: 1.25×). Both are
 * {@code null} when the provider publishes no cache pricing.</p>
 */
public record ModelPricing(BigDecimal promptPerToken,
                           BigDecimal completionPerToken,
                           BigDecimal cacheReadPerToken,
                           BigDecimal cacheWritePerToken) {

    /** Pricing without any cache discount known. */
    public ModelPricing(BigDecimal promptPerToken, BigDecimal completionPerToken) {
        this(promptPerToken, completionPerToken, null, null);
    }

    /** Estimated cost of one request/answer pair; {@code null} tokens count as zero. */
    public BigDecimal estimate(Integer promptTokens, Integer completionTokens) {
        return estimate(promptTokens, completionTokens, null, null);
    }

    /**
     * Cache-aware estimate of one request/answer pair.
     *
     * @param promptTokens     all input tokens as reported by the provider (cached ones included)
     * @param completionTokens output tokens
     * @param cacheReadTokens  the subset of {@code promptTokens} that was served from the cache
     * @param cacheWriteTokens tokens written to the cache; billed on top of {@code promptTokens}
     */
    public BigDecimal estimate(Integer promptTokens, Integer completionTokens,
                               Integer cacheReadTokens, Integer cacheWriteTokens) {
        int prompt = nonNegative(promptTokens);
        int completion = nonNegative(completionTokens);
        // Providers count cache hits inside prompt_tokens; never let it exceed the total.
        int cacheRead = Math.min(nonNegative(cacheReadTokens), prompt);
        int cacheWrite = nonNegative(cacheWriteTokens);
        int uncachedPrompt = prompt - cacheRead;

        BigDecimal cost = promptPerToken.multiply(BigDecimal.valueOf(uncachedPrompt))
            .add(completionPerToken.multiply(BigDecimal.valueOf(completion)));
        if (cacheRead > 0) {
            cost = cost.add(cacheReadPrice().multiply(BigDecimal.valueOf(cacheRead)));
        }
        if (cacheWrite > 0) {
            cost = cost.add(cacheWritePrice().multiply(BigDecimal.valueOf(cacheWrite)));
        }
        return cost.setScale(8, RoundingMode.HALF_UP);
    }

    /** Cache hits cost the normal prompt price when the provider publishes no discount. */
    public BigDecimal cacheReadPrice() {
        return cacheReadPerToken == null ? promptPerToken : cacheReadPerToken;
    }

    /** Cache writes cost the normal prompt price when the provider publishes no separate price. */
    public BigDecimal cacheWritePrice() {
        return cacheWritePerToken == null ? promptPerToken : cacheWritePerToken;
    }

    /** True when the provider published a discounted cache-read price. */
    public boolean hasCachePricing() {
        return cacheReadPerToken != null;
    }

    private static int nonNegative(Integer value) {
        return value == null || value < 0 ? 0 : value;
    }
}
