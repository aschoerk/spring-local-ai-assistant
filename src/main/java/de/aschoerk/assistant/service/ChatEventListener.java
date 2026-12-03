package de.aschoerk.assistant.service;

import java.util.Map;

/**
 * Receives progress events while a streamed chat answer is produced.
 *
 * <p>Event types currently emitted by {@link AiClientService#streamChat}:</p>
 * <ul>
 *   <li>{@code thinking} – a reasoning/thinking text delta ({@code text})</li>
 *   <li>{@code delta}    – an answer text delta ({@code text})</li>
 *   <li>{@code tool-call}    – the model asked for a tool ({@code id}, {@code name}, {@code arguments})</li>
 *   <li>{@code tool-result}  – the tool finished ({@code id}, {@code name}, {@code ok},
 *       {@code durationMs}, {@code chars}, {@code result} preview, {@code truncated})</li>
 * </ul>
 */
@FunctionalInterface
public interface ChatEventListener {

    /** Does nothing; useful when only the final answer is needed. */
    ChatEventListener NOOP = (type, data) -> {
    };

    void onEvent(String type, Map<String, Object> data);
}
