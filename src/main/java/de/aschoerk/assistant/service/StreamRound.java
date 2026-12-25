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
    /**
     * Watches this round's reasoning for degenerate repetition. One per round, so a loop
     * in an earlier round does not make a later one look degenerate.
     */
    final LoopDetector loop = new LoopDetector();
    /**
     * The tool calls of this round, in stream order. The key only orders them; which draft
     * an event belongs to is decided by the provider's item id, because llama-server sends
     * no {@code output_index} at all (see {@link #draftForItemId(String, Integer)}).
     */
    final Map<Integer, ToolCallDraft> toolCalls = new LinkedHashMap<>();
    /** Drafts by the provider's item id, so a delta reaches the call it belongs to. */
    private final Map<String, ToolCallDraft> toolCallsByItemId = new LinkedHashMap<>();
    /** Drafts by the provider's {@code output_index}, for providers that report one. */
    private final Map<Integer, ToolCallDraft> toolCallsByIndex = new LinkedHashMap<>();
    private int nextToolCallKey;

    /**
     * The draft of a streamed item id, created on first sight. An {@code index} the event
     * also carries is remembered, so a later event that names only the index reaches the
     * same draft.
     */
    ToolCallDraft draftForItemId(String itemId, Integer index) {
        ToolCallDraft draft = toolCallsByItemId.get(itemId);
        if (draft == null) {
            draft = index == null ? null : toolCallsByIndex.get(index);
            if (draft == null) {
                draft = newToolCallDraft();
            }
            toolCallsByItemId.put(itemId, draft);
        }
        if (index != null) {
            toolCallsByIndex.put(index, draft);
        }
        return draft;
    }

    /** The draft at a stream position, for providers that report {@code output_index}. */
    ToolCallDraft draftAtIndex(int index) {
        ToolCallDraft draft = toolCallsByIndex.get(index);
        if (draft == null) {
            draft = newToolCallDraft();
            toolCallsByIndex.put(index, draft);
        }
        return draft;
    }

    /**
     * The draft of the call streamed last, or a new one when nothing streamed yet. Used
     * when an event carries neither an item id nor an index, so all of them are taken to
     * belong to the one call that is being streamed.
     */
    ToolCallDraft lastOrNewDraft() {
        ToolCallDraft last = null;
        for (ToolCallDraft draft : toolCalls.values()) {
            last = draft;
        }
        return last != null ? last : newToolCallDraft();
    }

    /** A fresh draft for a call the provider just announced. */
    ToolCallDraft newToolCallDraft() {
        ToolCallDraft draft = new ToolCallDraft();
        toolCalls.put(nextToolCallKey++, draft);
        return draft;
    }

    /**
     * The reasoning items of this round, in stream order, keyed by item id so a repeated
     * item (the final {@code response} repeats what already streamed) replaces the
     * earlier, incomplete version instead of being collected twice.
     *
     * <p>These are kept because the model's chain of thought is otherwise lost between
     * rounds: the next request replays them as input items, so the model still knows why
     * it was doing what it was doing. With {@code store: false} the replayable form is
     * the item as received, {@code encrypted_content} included.</p>
     */
    final Map<String, Map<String, Object>> reasoningItems = new LinkedHashMap<>();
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
