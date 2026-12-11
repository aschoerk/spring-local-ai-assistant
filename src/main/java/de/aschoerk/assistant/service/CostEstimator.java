package de.aschoerk.assistant.service;

import de.aschoerk.assistant.config.AiSettings;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * Prices a whole answer: the provider-reported charge when every round reported one,
 * otherwise an estimate from the published price list (cache hits at the cache price).
 */
final class CostEstimator {

    private final ModelPricingService pricing;

    CostEstimator(ModelPricingService pricing) {
        this.pricing = pricing;
    }

    CostEstimate estimate(AiSettings active, UsageTotals totals) {
        if (totals.providerCostComplete()) {
            return new CostEstimate(totals.providerCost.setScale(8, RoundingMode.HALF_UP),
                ChatAnswer.COST_PROVIDER);
        }
        if (!totals.known()) {
            return new CostEstimate(null, null);
        }
        BigDecimal estimated = pricing.pricingFor(active, active.model())
            .map(p -> p.estimate(totals.prompt, totals.completion, totals.cacheRead, totals.cacheWrite))
            .orElse(null);
        return new CostEstimate(estimated, estimated == null ? null : ChatAnswer.COST_ESTIMATED);
    }

    record CostEstimate(BigDecimal amount, String source) {
    }
}
