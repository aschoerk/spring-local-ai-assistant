package de.aschoerk.assistant.service;

import java.math.BigDecimal;

/**
 * One model answer together with its token usage and the price of the call.
 *
 * <p>{@code promptTokens}/{@code completionTokens} are summed over all model rounds the
 * answer needed (a tool call is another round). {@code cacheReadTokens} is the part of
 * {@code promptTokens} that the provider served from its prompt cache, which is billed
 * at a fraction of the normal input price — without it the cost would be overestimated
 * badly for long conversations.</p>
 *
 * <p>{@code costUsd} is the provider-reported charge when the provider returns one
 * ({@link #COST_PROVIDER}), otherwise an estimate from the published price list
 * ({@link #COST_ESTIMATED}). It is {@code null} when neither is available (e.g. a
 * local Ollama server publishes no pricing).</p>
 */
public record ChatAnswer(String content,
                         String model,
                         Integer promptTokens,
                         Integer completionTokens,
                         BigDecimal costUsd,
                         Integer cacheReadTokens,
                         Integer cacheWriteTokens,
                         String costSource) {

    /** {@code costUsd} is the exact amount the provider charged. */
    public static final String COST_PROVIDER = "provider";

    /** {@code costUsd} was computed from the published per-token prices. */
    public static final String COST_ESTIMATED = "estimated";

    /** Answer without cache details, e.g. for error replies. */
    public ChatAnswer(String content, String model, Integer promptTokens,
                      Integer completionTokens, BigDecimal costUsd) {
        this(content, model, promptTokens, completionTokens, costUsd, null, null, null);
    }
}
