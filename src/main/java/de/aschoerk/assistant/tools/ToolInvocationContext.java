package de.aschoerk.assistant.tools;

import de.aschoerk.assistant.service.ChatEventListener;

/**
 * Carries the {@link ChatEventListener} of the running chat turn to the tool that is
 * being executed.
 *
 * <p>Spring AI invokes tool methods with their declared parameters only, so the listener
 * cannot be passed as an argument. The tool loop in {@code ChatService} sets it for
 * the duration of one tool call on the same thread; tools that need to talk to the UI
 * (the shell approval question) read it from here.</p>
 */
public final class ToolInvocationContext {

    private static final ThreadLocal<ChatEventListener> LISTENER = new ThreadLocal<>();
    private static final ThreadLocal<String> CONVERSATION = new ThreadLocal<>();

    private ToolInvocationContext() {
    }

    /** The listener of the current tool call, or {@code null} outside a chat turn. */
    public static ChatEventListener listener() {
        return LISTENER.get();
    }

    /** The conversation the current tool call belongs to, or {@code null} outside a chat turn. */
    public static String conversationId() {
        return CONVERSATION.get();
    }

    /** Runs {@code action} with {@code listener} visible to the tools it calls. */
    public static <T> T withListener(ChatEventListener listener, java.util.function.Supplier<T> action) {
        ChatEventListener previous = LISTENER.get();
        if (listener == null) {
            LISTENER.remove();
        } else {
            LISTENER.set(listener);
        }
        try {
            return action.get();
        } finally {
            if (previous == null) {
                LISTENER.remove();
            } else {
                LISTENER.set(previous);
            }
        }
    }

    /**
     * Runs {@code action} with {@code conversationId} visible to the tools it calls, so
     * the attachment tools can list and read the files of the current chat.
     */
    public static <T> T withConversation(String conversationId, java.util.function.Supplier<T> action) {
        String previous = CONVERSATION.get();
        if (conversationId == null) {
            CONVERSATION.remove();
        } else {
            CONVERSATION.set(conversationId);
        }
        try {
            return action.get();
        } finally {
            if (previous == null) {
                CONVERSATION.remove();
            } else {
                CONVERSATION.set(previous);
            }
        }
    }
}
