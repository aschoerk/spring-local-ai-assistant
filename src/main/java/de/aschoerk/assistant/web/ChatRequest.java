package de.aschoerk.assistant.web;

import java.util.List;

/**
 * Body of {@code POST /api/chat}. {@code conversationId} is optional: when it is
 * blank a new conversation is started and its id is returned in the response.
 *
 * <p>{@code attachmentIds} references files uploaded via {@code POST /api/attachments};
 * they are linked to the stored user message and their extracted text is added to the
 * model input.</p>
 *
 * <p>{@code model} is an optional <em>per-message</em> model override: the chat page's
 * composer can pick another model for a single message (e.g. an image-generation model)
 * without changing the active model of the connection. It must be one of the models
 * offered by the settings page; blank means "use the active model".</p>
 *
 * <p>{@code editMessageId} turns the request into an edit of an earlier user message:
 * that message and everything after it are removed from the conversation, and the new
 * {@code message} is appended and answered as the current turn.</p>
 */
public record ChatRequest(String message, String conversationId, List<String> attachmentIds,
                          String model, Long editMessageId) {

    public ChatRequest(String message, String conversationId) {
        this(message, conversationId, List.of(), null, null);
    }

    public ChatRequest(String message, String conversationId, List<String> attachmentIds) {
        this(message, conversationId, attachmentIds, null, null);
    }

    public ChatRequest(String message, String conversationId, List<String> attachmentIds,
                       String model) {
        this(message, conversationId, attachmentIds, model, null);
    }

    @Override
    public List<String> attachmentIds() {
        return attachmentIds == null ? List.of() : attachmentIds;
    }

    /** The requested model, or {@code null} when the active model should be used. */
    public String modelOverride() {
        return model == null || model.isBlank() ? null : model.trim();
    }
}
