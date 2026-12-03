package de.aschoerk.assistant.history;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Lob;
import jakarta.persistence.Table;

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

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    protected ChatMessageEntity() {
        // for JPA
    }

    public ChatMessageEntity(String conversationId, int sequenceNo, String role,
                             String content, String model, Instant createdAt) {
        this.conversationId = conversationId;
        this.sequenceNo = sequenceNo;
        this.role = role;
        this.content = content;
        this.model = model;
        this.createdAt = createdAt;
    }

    public Long getId() { return id; }
    public String getConversationId() { return conversationId; }
    public int getSequenceNo() { return sequenceNo; }
    public String getRole() { return role; }
    public String getContent() { return content; }
    public String getModel() { return model; }
    public Instant getCreatedAt() { return createdAt; }
}
