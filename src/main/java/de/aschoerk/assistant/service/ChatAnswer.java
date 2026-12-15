package de.aschoerk.assistant.service;

import java.math.BigDecimal;
import java.util.List;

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
 *
 * <p>The token sums above are per-answer totals. {@code rounds} describes the
 * individual requests that made up the answer: how many there were and how large
 * their prompts were. {@code lastPromptTokens} is the prompt size of the final
 * round — the actual context the model saw.</p>
 *
 * <p>{@code media} holds the images, audio clips and videos the model produced while
 * answering (image generation, speech output). They are stored as attachments of the
 * answer so the user can view or play them.</p>
 */
public record ChatAnswer(String content,
                         String model,
                         Integer promptTokens,
                         Integer completionTokens,
                         BigDecimal costUsd,
                         Integer cacheReadTokens,
                         Integer cacheWriteTokens,
                         String costSource,
                         RoundStats rounds,
                         List<GeneratedMedia> media,
                         List<ToolCallRecord> toolCalls) {

    /**
     * One tool call the answer made and the result it got back. Persisted with the
     * answer so later turns can replay the call/result pair to the model instead of
     * making it call the tool again.
     */
    public record ToolCallRecord(String callId, String name, String arguments,
                                 String result, boolean ok, Long durationMs) {
    }

    /** Answer without generated media or tool calls. */
    public ChatAnswer(String content, String model, Integer promptTokens,
                      Integer completionTokens, BigDecimal costUsd,
                      Integer cacheReadTokens, Integer cacheWriteTokens,
                      String costSource, RoundStats rounds) {
        this(content, model, promptTokens, completionTokens, costUsd, cacheReadTokens,
            cacheWriteTokens, costSource, rounds, List.of(), List.of());
    }

    /** Answer without tool calls. */
    public ChatAnswer(String content, String model, Integer promptTokens,
                      Integer completionTokens, BigDecimal costUsd,
                      Integer cacheReadTokens, Integer cacheWriteTokens,
                      String costSource, RoundStats rounds, List<GeneratedMedia> media) {
        this(content, model, promptTokens, completionTokens, costUsd, cacheReadTokens,
            cacheWriteTokens, costSource, rounds, media, List.of());
    }

    /**
     * Prompt-size statistics over the model rounds of one answer.
     *
     * <p>{@code count} is the number of rounds. The other four values describe the
     * prompt tokens each round reported and are {@code null} when no round reported
     * usage. {@code lastPromptTokens} is the final round's prompt size.</p>
     */
    public record RoundStats(int count, Integer lastPromptTokens,
                             Integer avgPromptTokens, Integer medianPromptTokens,
                             Integer maxPromptTokens) {
    }

    /** {@code costUsd} is the exact amount the provider charged. */
    public static final String COST_PROVIDER = "provider";

    /** {@code costUsd} was computed from the published per-token prices. */
    public static final String COST_ESTIMATED = "estimated";

    /** Answer without cache details, e.g. for error replies. */
    public ChatAnswer(String content, String model, Integer promptTokens,
                      Integer completionTokens, BigDecimal costUsd) {
        this(content, model, promptTokens, completionTokens, costUsd, null, null, null, null,
            List.of(), List.of());
    }
}
