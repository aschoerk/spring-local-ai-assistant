package de.aschoerk.assistant.history;

import de.aschoerk.assistant.config.AppProperties;
import de.aschoerk.assistant.service.ChatAnswer;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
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
    public record ChatTurn(String role, String content,
                           List<AttachmentService.AttachmentText> attachments,
                           List<AttachmentService.AttachmentImage> images) {
        public ChatTurn(String role, String content) {
            this(role, content, List.of(), List.of());
        }

        public ChatTurn(String role, String content, List<AttachmentService.AttachmentText> attachments) {
            this(role, content, attachments, List.of());
        }

        public boolean isUser() {
            return ROLE_USER.equals(role);
        }
    }

    private final ConversationRepository conversations;
    private final ChatMessageRepository messages;
    private final AttachmentService attachments;
    private final int maxHistoryMessages;
    private final int maxHistoryChars;

    public ChatHistoryService(ConversationRepository conversations,
                              ChatMessageRepository messages,
                              AttachmentService attachments,
                              AppProperties props) {
        this.conversations = conversations;
        this.messages = messages;
        this.attachments = attachments;
        this.maxHistoryMessages = Math.max(2, props.getChatHistory().getMaxHistoryMessages());
        this.maxHistoryChars = Math.max(1, props.getChatHistory().getMaxHistoryChars());
    }

    // ------------------------------------------------------------------ queries

    @Transactional(readOnly = true)
    public List<Map<String, Object>> listConversations() {
        Map<String, ChatMessageRepository.ConversationTotals> totals = new LinkedHashMap<>();
        for (ChatMessageRepository.ConversationTotals t : messages.totalsByConversation()) {
            totals.put(t.getConversationId(), t);
        }
        List<Map<String, Object>> result = new ArrayList<>();
        for (Conversation c : conversations.findAllByOrderByUpdatedAtDesc()) {
            ChatMessageRepository.ConversationTotals t = totals.get(c.getId());
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("id", c.getId());
            view.put("title", c.getTitle());
            view.put("createdAt", c.getCreatedAt());
            view.put("updatedAt", c.getUpdatedAt());
            view.put("messageCount", t == null ? 0L : t.getMessageCount());
            putUsage(view, t);
            result.add(view);
        }
        return result;
    }

    /** Adds the token and cost totals of a conversation to a view map. */
    private static void putUsage(Map<String, Object> view, ChatMessageRepository.ConversationTotals t) {
        view.put("promptTokens", t == null || t.getPromptTokens() == null ? 0L : t.getPromptTokens());
        view.put("completionTokens", t == null || t.getCompletionTokens() == null ? 0L : t.getCompletionTokens());
        // Null (not zero) means "pricing unknown" so the UI can hide the amount.
        view.put("costUsd", t == null ? null : t.getCostUsd());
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
        long promptTokens = 0;
        long completionTokens = 0;
        long cacheReadTokens = 0;
        long requestCount = 0;
        long weightedPromptSum = 0;
        long weightedRequestSum = 0;
        BigDecimal cost = null;
        for (ChatMessageEntity m : messages.findByConversationIdOrderBySequenceNoAsc(id)) {
            Map<String, Object> turn = new LinkedHashMap<>();
            turn.put("id", m.getId());
            turn.put("role", m.getRole());
            turn.put("content", m.getContent());
            turn.put("model", m.getModel());
            turn.put("promptTokens", m.getPromptTokens());
            turn.put("completionTokens", m.getCompletionTokens());
            turn.put("cacheReadTokens", m.getCacheReadTokens());
            turn.put("costUsd", m.getCostUsd());
            turn.put("requestCount", m.getRequestCount());
            turn.put("avgPromptTokens", m.getAvgPromptTokens());
            turn.put("medianPromptTokens", m.getMedianPromptTokens());
            turn.put("createdAt", m.getCreatedAt());
            turn.put("attachments", attachments.forMessage(m.getId()));
            turns.add(turn);

            if (m.getPromptTokens() != null) {
                promptTokens += m.getPromptTokens();
            }
            if (m.getCompletionTokens() != null) {
                completionTokens += m.getCompletionTokens();
            }
            if (m.getCacheReadTokens() != null) {
                cacheReadTokens += m.getCacheReadTokens();
            }
            if (m.getRequestCount() != null) {
                requestCount += m.getRequestCount();
                if (m.getAvgPromptTokens() != null) {
                    // A conversation-level mean is computable by weighting each message's
                    // mean by its round count; a conversation-level median is not.
                    weightedPromptSum += (long) m.getAvgPromptTokens() * m.getRequestCount();
                    weightedRequestSum += m.getRequestCount();
                }
            }
            if (m.getCostUsd() != null) {
                cost = cost == null ? m.getCostUsd() : cost.add(m.getCostUsd());
            }
        }
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", c.getId());
        view.put("title", c.getTitle());
        view.put("createdAt", c.getCreatedAt());
        view.put("updatedAt", c.getUpdatedAt());
        view.put("promptTokens", promptTokens);
        view.put("completionTokens", completionTokens);
        view.put("cacheReadTokens", cacheReadTokens);
        view.put("costUsd", cost);
        view.put("requestCount", requestCount);
        view.put("avgPromptTokens", weightedRequestSum == 0
            ? null : (int) Math.round((double) weightedPromptSum / weightedRequestSum));
        view.put("messages", turns);
        return view;
    }

    /**
     * Newest turns that fit both the message count and the character budget, oldest first —
     * the LLM context window. The newest message is always included, even if it alone
     * exceeds {@code maxHistoryChars}.
     */
    @Transactional(readOnly = true)
    public List<ChatTurn> turnsForLlm(String conversationId) {
        List<ChatMessageEntity> all = messages.findByConversationIdOrderBySequenceNoAsc(conversationId);
        int from = Math.max(0, all.size() - maxHistoryMessages);
        List<ChatTurn> turns = new ArrayList<>(all.size() - from);
        int chars = 0;
        for (int i = all.size() - 1; i >= from; i--) {
            ChatMessageEntity m = all.get(i);
            if (m.getContent() == null || m.getContent().isBlank()) {
                continue;
            }
            int length = m.getContent().length();
            if (!turns.isEmpty() && chars + length > maxHistoryChars) {
                break;
            }
            chars += length;
            turns.add(new ChatTurn(m.getRole(), m.getContent(),
                attachments.textsForMessage(m.getId()),
                attachments.imagesForMessage(m.getId())));
        }
        Collections.reverse(turns);
        return turns;
    }

    /** Attachments of one stored message reduced to what the model needs. */
    @Transactional(readOnly = true)
    public List<AttachmentService.AttachmentText> attachmentTexts(Long messageId) {
        return messageId == null ? List.of() : attachments.textsForMessage(messageId);
    }

    /** Image attachments of one stored message, base64-encoded for a multimodal model. */
    @Transactional(readOnly = true)
    public List<AttachmentService.AttachmentImage> attachmentImages(Long messageId) {
        return messageId == null ? List.of() : attachments.imagesForMessage(messageId);
    }

    /** All attachments of one stored message, as the UI sees them. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> attachmentsForMessage(Long messageId) {
        return messageId == null ? List.of() : attachments.forMessage(messageId);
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
    public Long append(String conversationId, String role, String content, String model) {
        return append(conversationId, role, content, model, null, null, null);
    }

    /** Appends a turn including the token usage and estimated cost of an answer. */
    @Transactional
    public Long append(String conversationId, String role, String content, String model,
                       Integer promptTokens, Integer completionTokens, BigDecimal costUsd) {
        return append(conversationId, role, content, model, promptTokens, completionTokens,
            null, null, costUsd);
    }

    /**
     * Appends a turn including usage, prompt-cache details and the price of an answer.
     *
     * @return id of the stored message, or {@code null} when the conversation is unknown
     */
    @Transactional
    public Long append(String conversationId, String role, String content, String model,
                       Integer promptTokens, Integer completionTokens,
                       Integer cacheReadTokens, Integer cacheWriteTokens, BigDecimal costUsd) {
        return append(conversationId, role, content, model, promptTokens, completionTokens,
            cacheReadTokens, cacheWriteTokens, costUsd, null);
    }

    /**
     * Appends a turn including usage, prompt-cache details, the price of an answer and
     * the per-round prompt statistics of the answer.
     *
     * @return id of the stored message, or {@code null} when the conversation is unknown
     */
    @Transactional
    public Long append(String conversationId, String role, String content, String model,
                       Integer promptTokens, Integer completionTokens,
                       Integer cacheReadTokens, Integer cacheWriteTokens, BigDecimal costUsd,
                       ChatAnswer.RoundStats rounds) {
        return append(conversationId, role, content, model, promptTokens, completionTokens,
            cacheReadTokens, cacheWriteTokens, costUsd, rounds, null);
    }

    /**
     * Appends a turn and links the given uploaded attachments to the stored message.
     *
     * @return id of the stored message, or {@code null} when the conversation is unknown
     */
    @Transactional
    public Long append(String conversationId, String role, String content, String model,
                       Integer promptTokens, Integer completionTokens,
                       Integer cacheReadTokens, Integer cacheWriteTokens, BigDecimal costUsd,
                       ChatAnswer.RoundStats rounds, List<String> attachmentIds) {
        Optional<Conversation> found = conversations.findById(conversationId);
        if (found.isEmpty()) {
            return null;
        }
        Instant now = Instant.now();
        int next = messages.findTopByConversationIdOrderBySequenceNoDesc(conversationId)
            .map(m -> m.getSequenceNo() + 1)
            .orElse(0);
        ChatMessageEntity saved = messages.save(new ChatMessageEntity(conversationId, next, role, content, model,
            promptTokens, completionTokens, cacheReadTokens, cacheWriteTokens, costUsd,
            rounds == null ? null : rounds.count(),
            rounds == null ? null : rounds.avgPromptTokens(),
            rounds == null ? null : rounds.medianPromptTokens(), now));

        if (attachmentIds != null && !attachmentIds.isEmpty()) {
            attachments.linkToMessage(attachmentIds, conversationId, saved.getId());
        }

        Conversation c = found.get();
        c.touch(now);
        conversations.save(c);
        return saved.getId();
    }

    @Transactional
    public boolean deleteConversation(String id) {
        if (!conversations.existsById(id)) {
            return false;
        }
        attachments.deleteForConversation(id);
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

    /**
     * Replaces the content of a stored message, e.g. after the user corrected an answer
     * in the editor. Nothing else about the message changes: the model, token usage and
     * price still describe the call that produced the original text.
     *
     * @return the updated message, or {@code null} when the id is unknown or the content blank
     */
    @Transactional
    public Map<String, Object> updateMessageContent(Long messageId, String content) {
        if (messageId == null || content == null || content.isBlank()) {
            return null;
        }
        Optional<ChatMessageEntity> found = messages.findById(messageId);
        if (found.isEmpty()) {
            return null;
        }
        ChatMessageEntity message = found.get();
        message.setContent(content);

        Instant now = Instant.now();
        Optional<Conversation> conversation = conversations.findById(message.getConversationId());
        conversation.ifPresent(c -> {
            c.touch(now);
            conversations.save(c);
        });
        return messageView(message);
    }

    /** One stored message as the UI sees it. */
    private Map<String, Object> messageView(ChatMessageEntity m) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", m.getId());
        view.put("role", m.getRole());
        view.put("content", m.getContent());
        view.put("model", m.getModel());
        view.put("promptTokens", m.getPromptTokens());
        view.put("completionTokens", m.getCompletionTokens());
        view.put("cacheReadTokens", m.getCacheReadTokens());
        view.put("costUsd", m.getCostUsd());
        view.put("requestCount", m.getRequestCount());
        view.put("avgPromptTokens", m.getAvgPromptTokens());
        view.put("medianPromptTokens", m.getMedianPromptTokens());
        view.put("createdAt", m.getCreatedAt());
        view.put("attachments", attachments.forMessage(m.getId()));
        return view;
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
