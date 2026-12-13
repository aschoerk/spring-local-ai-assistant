package de.aschoerk.assistant.web;

import java.util.List;

/**
 * Body of {@code POST /api/chat}. {@code conversationId} is optional: when it is
 * blank a new conversation is started and its id is returned in the response.
 *
 * <p>{@code attachmentIds} references files uploaded via {@code POST /api/attachments};
 * they are linked to the stored user message and their extracted text is added to the
 * model input.</p>
 */
public record ChatRequest(String message, String conversationId, List<String> attachmentIds) {

    public ChatRequest(String message, String conversationId) {
        this(message, conversationId, List.of());
    }

    @Override
    public List<String> attachmentIds() {
        return attachmentIds == null ? List.of() : attachmentIds;
    }
}
