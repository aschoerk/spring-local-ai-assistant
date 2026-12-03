package de.aschoerk.assistant.history;

import de.aschoerk.assistant.config.AppProperties;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Persists chat requests and answers in the local database so the UI can list old
 * conversations and continue them after a restart.
 *
 * <p>The null suppressions are for Spring Data's package-level {@code @NonNullApi}: entity
 * ids are never null here, but the ids cross an unannotated JSON/path boundary.</p>
 */
@Service
@SuppressWarnings("null")
public class ChatHistoryService {

    public static final String ROLE_USER = "user";
    public static final String ROLE_ASSISTANT = "assistant";

    /** A stored message reduced to what the LLM client needs. */
    public record ChatTurn(String role, String content) {
        public boolean isUser() {
            return ROLE_USER.equals(role);
        }
    }

    private final ConversationRepository conversations;
    private final ChatMessageRepository messages;
    private final int maxHistoryMessages;

    public ChatHistoryService(ConversationRepository conversations,
                              ChatMessageRepository messages,
                              AppProperties props) {
        this.conversations = conversations;
        this.messages = messages;
        this.maxHistoryMessages = Math.max(2, props.getChatHistory().getMaxHistoryMessages());
    }

    // ------------------------------------------------------------------ queries

    @Transactional(readOnly = true)
    public List<Map<String, Object>> listConversations() {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Conversation c : conversations.findAllByOrderByUpdatedAtDesc()) {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("id", c.getId());
            view.put("title", c.getTitle());
            view.put("createdAt", c.getCreatedAt());
            view.put("updatedAt", c.getUpdatedAt());
            view.put("messageCount", messages.countByConversationId(c.getId()));
            result.add(view);
        }
        return result;
    }

    /** Sidebar title, or {@code null} if the conversation does not exist. */
    @Transactional(readOnly = true)
    public String titleOf(String id) {
        Optional<Conversation> found = conversations.findById(id);
        return found.isPresent() ? found.get().getTitle() : null;
    }

    /** Full conversation with its messages, or {@code null} if the id is unknown. */
    @Transactional(readOnly = true)
    public Map<String, Object> conversation(String id) {
        Optional<Conversation> found = conversations.findById(id);
        if (found.isEmpty()) {
            return null;
        }
        Conversation c = found.get();
        List<Map<String, Object>> turns = new ArrayList<>();
        for (ChatMessageEntity m : messages.findByConversationIdOrderBySequenceNoAsc(id)) {
            Map<String, Object> turn = new LinkedHashMap<>();
            turn.put("role", m.getRole());
            turn.put("content", m.getContent());
            turn.put("model", m.getModel());
            turn.put("createdAt", m.getCreatedAt());
            turns.add(turn);
        }
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", c.getId());
        view.put("title", c.getTitle());
        view.put("createdAt", c.getCreatedAt());
        view.put("updatedAt", c.getUpdatedAt());
        view.put("messages", turns);
        return view;
    }

    /** Newest {@code maxHistoryMessages} turns, oldest first — the LLM context window. */
    @Transactional(readOnly = true)
    public List<ChatTurn> turnsForLlm(String conversationId) {
        List<ChatMessageEntity> all = messages.findByConversationIdOrderBySequenceNoAsc(conversationId);
        int from = Math.max(0, all.size() - maxHistoryMessages);
        List<ChatTurn> turns = new ArrayList<>(all.size() - from);
        for (ChatMessageEntity m : all.subList(from, all.size())) {
            if (m.getContent() != null && !m.getContent().isBlank()) {
                turns.add(new ChatTurn(m.getRole(), m.getContent()));
            }
        }
        return turns;
    }

    // ------------------------------------------------------------------ mutations

    @Transactional
    public String createConversation(String firstMessage) {
        String id = UUID.randomUUID().toString();
        Instant now = Instant.now();
        conversations.save(new Conversation(id, shortTitle(firstMessage), now));
        return id;
    }

    @Transactional
    public void append(String conversationId, String role, String content, String model) {
        Optional<Conversation> found = conversations.findById(conversationId);
        if (found.isEmpty()) {
            return;
        }
        Instant now = Instant.now();
        int next = messages.findTopByConversationIdOrderBySequenceNoDesc(conversationId)
            .map(m -> m.getSequenceNo() + 1)
            .orElse(0);
        messages.save(new ChatMessageEntity(conversationId, next, role, content, model, now));

        Conversation c = found.get();
        c.touch(now);
        conversations.save(c);
    }

    @Transactional
    public boolean deleteConversation(String id) {
        if (!conversations.existsById(id)) {
            return false;
        }
        messages.deleteByConversationId(id);
        conversations.deleteById(id);
        return true;
    }

    @Transactional
    public Map<String, Object> renameConversation(String id, String title) {
        Optional<Conversation> found = conversations.findById(id);
        if (found.isEmpty() || title == null || title.isBlank()) {
            return null;
        }
        Conversation c = found.get();
        c.setTitle(shortTitle(title));
        c.touch(Instant.now());
        conversations.save(c);
        return conversation(id);
    }

    // -------------------------------------------------------------------- helpers

    /** First non-blank line of the message, trimmed to a reasonable sidebar width. */
    static String shortTitle(String text) {
        String single = Objects.toString(text, "").strip();
        int newline = single.indexOf('\n');
        if (newline >= 0) {
            single = single.substring(0, newline).strip();
        }
        if (single.isEmpty()) {
            return "New chat";
        }
        return single.length() <= 80 ? single : single.substring(0, 77).stripTrailing() + "…";
    }

    static String role(String raw) {
        String value = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        return ROLE_ASSISTANT.equals(value) ? ROLE_ASSISTANT : ROLE_USER;
    }
}
