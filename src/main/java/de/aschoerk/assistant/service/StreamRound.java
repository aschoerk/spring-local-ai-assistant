package de.aschoerk.assistant.service;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Accumulates everything one streamed model round produced. */
final class StreamRound {

    final StringBuilder text = new StringBuilder();
    final Map<Integer, ToolCallDraft> toolCalls = new LinkedHashMap<>();
    /** Images, audio and video the model produced in this round. */
    final List<GeneratedMedia> media = new ArrayList<>();
    /** Identity keys of {@link #media}, so a repeated item is not collected twice. */
    final Set<String> mediaKeys = new HashSet<>();
    /** Streamed audio deltas of this round, flushed into one media item at the end. */
    final StringBuilder audio = new StringBuilder();
    /** Format of the streamed audio ({@code wav}, {@code mp3}, ...), when reported. */
    String audioFormat = "";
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

    /**
     * Adds a generated artifact unless the same bytes were already collected. The
     * provider repeats finished items in the final {@code response} object, so without
     * this an image would be stored twice.
     */
    void addMedia(String kind, String mimeType, String base64) {
        if (base64 == null || base64.isBlank()) {
            return;
        }
        String key = kind + '|' + mimeType + '|' + base64.length() + '|'
            + base64.substring(0, Math.min(64, base64.length()));
        if (mediaKeys.add(key)) {
            media.add(new GeneratedMedia(kind, mimeType, base64));
        }
    }

    /** Turns the audio deltas streamed in this round into one media item. */
    void flushAudio() {
        if (audio.isEmpty()) {
            return;
        }
        addMedia("audio", MediaItems.audioMime(audioFormat), audio.toString());
        audio.setLength(0);
    }
}
