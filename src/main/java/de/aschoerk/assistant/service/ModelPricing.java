package de.aschoerk.assistant.service;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * Price of a model per token, as published by the provider's {@code /models}
 * endpoint (OpenRouter and similar aggregators include a {@code pricing} object
 * with USD prices per single token).
 */
public record ModelPricing(BigDecimal promptPerToken, BigDecimal completionPerToken) {

    /** Estimated cost of one request/answer pair; {@code null} tokens count as zero. */
    public BigDecimal estimate(Integer promptTokens, Integer completionTokens) {
        BigDecimal cost = BigDecimal.ZERO;
        if (promptTokens != null) {
            cost = cost.add(promptPerToken.multiply(BigDecimal.valueOf(promptTokens)));
        }
        if (completionTokens != null) {
            cost = cost.add(completionPerToken.multiply(BigDecimal.valueOf(completionTokens)));
        }
        return cost.setScale(8, RoundingMode.HALF_UP);
    }
}
