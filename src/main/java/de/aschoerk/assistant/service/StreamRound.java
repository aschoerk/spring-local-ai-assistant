package de.aschoerk.assistant.service;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;

/** Accumulates everything one streamed model round produced. */
final class StreamRound {

    final StringBuilder text = new StringBuilder();
    final Map<Integer, ToolCallDraft> toolCalls = new LinkedHashMap<>();
    Integer promptTokens;
    Integer completionTokens;
    Integer cacheReadTokens;
    Integer cacheWriteTokens;
    /** Exact charge reported by the provider for this round, if it reports one. */
    BigDecimal providerCost;
    boolean receivedAny;
    /** Number of SSE payloads received; used to tell "silent" from "empty". */
    int chunks;
    /** {@code completed}, {@code incomplete}, {@code failed}, ... of the final response. */
    String finishReason = "";
    /** Whether the HTTP status/headers of this round were already reported. */
    boolean responseReported;
}
