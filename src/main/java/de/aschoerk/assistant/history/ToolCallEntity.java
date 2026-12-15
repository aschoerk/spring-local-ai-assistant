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
 * One tool call an assistant answer made, together with its result. Stored so the
 * conversation can be replayed to the model on later turns (the Responses API
 * {@code function_call}/{@code function_call_output} pair, analogous to Anthropic's
 * {@code tool_use}/{@code tool_result} blocks) and shown in the UI after a reload.
 */
@Entity
@Table(name = "chat_tool_call",
       indexes = {
           @Index(name = "idx_chat_tool_call_message", columnList = "message_id, sequence_no"),
           @Index(name = "idx_chat_tool_call_conversation", columnList = "conversation_id")
       })
public class ToolCallEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "conversation_id", nullable = false, length = 36)
    private String conversationId;

    /** Assistant message the call belongs to. */
    @Column(name = "message_id", nullable = false)
    private Long messageId;

    /** Order of the call inside the answer. */
    @Column(name = "sequence_no", nullable = false)
    private int sequenceNo;

    /** Provider call id, referenced by the matching {@code function_call_output}. */
    @Column(name = "call_id", length = 200)
    private String callId;

    @Column(name = "name", nullable = false, length = 200)
    private String name;

    @Lob
    @Column(name = "arguments")
    private String arguments;

    @Lob
    @Column(name = "result")
    private String result;

    @Column(name = "ok", nullable = false)
    private boolean ok;

    @Column(name = "duration_ms")
    private Long durationMs;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    protected ToolCallEntity() {
        // for JPA
    }

    public ToolCallEntity(String conversationId, Long messageId, int sequenceNo, String callId,
                          String name, String arguments, String result, boolean ok,
                          Long durationMs, Instant createdAt) {
        this.conversationId = conversationId;
        this.messageId = messageId;
        this.sequenceNo = sequenceNo;
        this.callId = callId;
        this.name = name;
        this.arguments = arguments;
        this.result = result;
        this.ok = ok;
        this.durationMs = durationMs;
        this.createdAt = createdAt;
    }

    public Long getId() { return id; }
    public String getConversationId() { return conversationId; }
    public Long getMessageId() { return messageId; }
    public int getSequenceNo() { return sequenceNo; }
    public String getCallId() { return callId; }
    public String getName() { return name; }
    public String getArguments() { return arguments; }
    public String getResult() { return result; }
    public boolean isOk() { return ok; }
    public Long getDurationMs() { return durationMs; }
    public Instant getCreatedAt() { return createdAt; }
}
