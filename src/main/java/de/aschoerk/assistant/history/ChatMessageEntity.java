package de.aschoerk.assistant.history;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Lob;
import jakarta.persistence.Table;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * One request ({@code user}) or answer ({@code assistant}) inside a conversation.
 * {@code sequenceNo} keeps the original order even if timestamps collide.
 */
@Entity
@Table(name = "chat_message",
       indexes = @Index(name = "idx_chat_message_conversation", columnList = "conversation_id, sequence_no"))
public class ChatMessageEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "conversation_id", nullable = false, length = 36)
    private String conversationId;

    @Column(name = "sequence_no", nullable = false)
    private int sequenceNo;

    /** {@code user} or {@code assistant}. */
    @Column(name = "role", nullable = false, length = 16)
    private String role;

    @Lob
    @Column(name = "content", nullable = false)
    private String content;

    /** Provider/model that produced an assistant answer, for reference. */
    @Column(name = "model", length = 200)
    private String model;

    /** Tokens the request consumed, as reported by the provider. */
    @Column(name = "prompt_tokens")
    private Integer promptTokens;

    /** Tokens the answer consumed, as reported by the provider. */
    @Column(name = "completion_tokens")
    private Integer completionTokens;

    /** Prompt tokens served from the provider's prompt cache (billed at a lower price). */
    @Column(name = "cache_read_tokens")
    private Integer cacheReadTokens;

    /** Prompt tokens written to the provider's prompt cache, when the provider charges for that. */
    @Column(name = "cache_write_tokens")
    private Integer cacheWriteTokens;

    /** Price in USD — provider-reported when available, otherwise an estimate. */
    @Column(name = "cost_usd", precision = 18, scale = 8)
    private BigDecimal costUsd;

    /** Number of model requests (rounds) the answer needed. */
    @Column(name = "request_count")
    private Integer requestCount;

    /** Mean prompt size over the rounds of the answer. */
    @Column(name = "avg_prompt_tokens")
    private Integer avgPromptTokens;

    /** Median prompt size over the rounds of the answer. */
    @Column(name = "median_prompt_tokens")
    private Integer medianPromptTokens;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    protected ChatMessageEntity() {
        // for JPA
    }

    public ChatMessageEntity(String conversationId, int sequenceNo, String role,
                             String content, String model, Instant createdAt) {
        this(conversationId, sequenceNo, role, content, model, null, null, null, null, null, createdAt);
    }

    public ChatMessageEntity(String conversationId, int sequenceNo, String role, String content,
                             String model, Integer promptTokens, Integer completionTokens,
                             BigDecimal costUsd, Instant createdAt) {
        this(conversationId, sequenceNo, role, content, model, promptTokens, completionTokens,
            null, null, costUsd, createdAt);
    }

    public ChatMessageEntity(String conversationId, int sequenceNo, String role, String content,
                             String model, Integer promptTokens, Integer completionTokens,
                             Integer cacheReadTokens, Integer cacheWriteTokens,
                             BigDecimal costUsd, Instant createdAt) {
        this(conversationId, sequenceNo, role, content, model, promptTokens, completionTokens,
            cacheReadTokens, cacheWriteTokens, costUsd, null, null, null, createdAt);
    }

    public ChatMessageEntity(String conversationId, int sequenceNo, String role, String content,
                             String model, Integer promptTokens, Integer completionTokens,
                             Integer cacheReadTokens, Integer cacheWriteTokens,
                             BigDecimal costUsd, Integer requestCount, Integer avgPromptTokens,
                             Integer medianPromptTokens, Instant createdAt) {
        this.conversationId = conversationId;
        this.sequenceNo = sequenceNo;
        this.role = role;
        this.content = content;
        this.model = model;
        this.promptTokens = promptTokens;
        this.completionTokens = completionTokens;
        this.cacheReadTokens = cacheReadTokens;
        this.cacheWriteTokens = cacheWriteTokens;
        this.costUsd = costUsd;
        this.requestCount = requestCount;
        this.avgPromptTokens = avgPromptTokens;
        this.medianPromptTokens = medianPromptTokens;
        this.createdAt = createdAt;
    }

    public Long getId() { return id; }
    public String getConversationId() { return conversationId; }
    public int getSequenceNo() { return sequenceNo; }
    public String getRole() { return role; }
    public String getContent() { return content; }

    /** Used when the user edits a stored answer in the chat UI. */
    public void setContent(String content) { this.content = content; }
    public String getModel() { return model; }
    public Integer getPromptTokens() { return promptTokens; }
    public Integer getCompletionTokens() { return completionTokens; }
    public Integer getCacheReadTokens() { return cacheReadTokens; }
    public Integer getCacheWriteTokens() { return cacheWriteTokens; }
    public BigDecimal getCostUsd() { return costUsd; }
    public Integer getRequestCount() { return requestCount; }
    public Integer getAvgPromptTokens() { return avgPromptTokens; }
    public Integer getMedianPromptTokens() { return medianPromptTokens; }
    public Instant getCreatedAt() { return createdAt; }
}
