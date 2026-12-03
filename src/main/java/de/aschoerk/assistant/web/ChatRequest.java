package de.aschoerk.assistant.web;

/**
 * Body of {@code POST /api/chat}. {@code conversationId} is optional: when it is
 * blank a new conversation is started and its id is returned in the response.
 */
public record ChatRequest(String message, String conversationId) {
}
