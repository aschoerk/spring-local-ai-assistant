package de.aschoerk.assistant.service;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for the cache-aware price calculation. Cache hits are the part of
 * {@code prompt_tokens} the provider served from its prompt cache and are billed far
 * cheaper than fresh input; cache writes are billed on top of the prompt.
 */
class ModelPricingTest {

    private static final ModelPricing PRICED =
        new ModelPricing(new BigDecimal("0.000003"), new BigDecimal("0.000015"),
            new BigDecimal("0.0000003"), new BigDecimal("0.00000375"));

    @Test
    void withoutCacheDetailsTheWholePromptIsBilledNormally() {
        // 1000 * 0.000003 + 100 * 0.000015
        assertThat(PRICED.estimate(1000, 100)).isEqualByComparingTo("0.00450000");
    }

    @Test
    void cacheHitsAreBilledAtTheCachePrice() {
        // 200 * 0.000003 + 800 * 0.0000003 + 100 * 0.000015
        assertThat(PRICED.estimate(1000, 100, 800, null)).isEqualByComparingTo("0.00234000");
    }

    @Test
    void cacheReadCountNeverExceedsThePrompt() {
        // a provider that reports more hits than prompt tokens must not produce a credit
        assertThat(PRICED.estimate(100, 0, 500, null)).isEqualByComparingTo("0.00003000");
    }

    @Test
    void cacheWritesAreBilledOnTopOfThePrompt() {
        // 1000 * 0.000003 + 500 * 0.00000375 + 100 * 0.000015
        assertThat(PRICED.estimate(1000, 100, null, 500)).isEqualByComparingTo("0.00637500");
    }

    @Test
    void missingCachePricesFallBackToTheNormalPromptPrice() {
        ModelPricing plain = new ModelPricing(new BigDecimal("0.000003"), new BigDecimal("0.000015"));
        assertThat(plain.hasCachePricing()).isFalse();
        // Without a published discount, hits and writes cost the normal input price,
        // so the result equals (1000 + 500) * 0.000003 + 100 * 0.000015.
        assertThat(plain.estimate(1000, 100, 500, 500)).isEqualByComparingTo("0.00600000");
    }

    @Test
    void nullUsageIsZero() {
        assertThat(PRICED.estimate(null, null, null, null)).isEqualByComparingTo("0");
        assertThat(PRICED.estimate(10, null, null, null)).isEqualByComparingTo("0.00003000");
    }
}
