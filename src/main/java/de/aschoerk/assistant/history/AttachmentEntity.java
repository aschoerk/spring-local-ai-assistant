package de.aschoerk.assistant.history;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Lob;
import jakarta.persistence.Table;

import java.time.Instant;

/**
 * A file the user attached to a chat message.
 *
 * <p>The bytes live on disk (see {@code app.attachments.dir}); this row keeps the
 * metadata so the attachment can be listed, downloaded and found again after a
 * restart. {@code messageId} is {@code null} until the attachment is sent with a
 * message, which lets the browser upload first and reference the ids afterwards.</p>
 */
@Entity
@Table(name = "chat_attachment",
       indexes = {
           @Index(name = "idx_chat_attachment_conversation", columnList = "conversation_id"),
           @Index(name = "idx_chat_attachment_message", columnList = "message_id")
       })
public class AttachmentEntity {

    @Id
    @Column(name = "id", nullable = false, updatable = false, length = 36)
    private String id;

    /** Conversation the attachment belongs to; {@code null} while it is still unlinked. */
    @Column(name = "conversation_id", length = 36)
    private String conversationId;

    /** Message the attachment was sent with; {@code null} until the message is stored. */
    @Column(name = "message_id")
    private Long messageId;

    /** Original file name as chosen by the user. */
    @Column(name = "filename", nullable = false, length = 400)
    private String filename;

    /** Detected or declared MIME type, e.g. {@code image/png} or {@code text/plain}. */
    @Column(name = "mime_type", nullable = false, length = 200)
    private String mimeType;

    @Column(name = "size_bytes", nullable = false)
    private long sizeBytes;

    /** SHA-256 of the bytes, so identical uploads can be recognised. */
    @Column(name = "sha256", length = 64)
    private String sha256;

    /** Path of the stored bytes, relative to the attachment directory. */
    @Column(name = "stored_path", nullable = false, length = 500)
    private String storedPath;

    /** Text extracted from a text-like file, handed to the model. */
    @Lob
    @Column(name = "extracted_text")
    private String extractedText;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    protected AttachmentEntity() {
        // for JPA
    }

    public AttachmentEntity(String id, String conversationId, String filename, String mimeType,
                            long sizeBytes, String sha256, String storedPath,
                            String extractedText, Instant createdAt) {
        this.id = id;
        this.conversationId = conversationId;
        this.filename = filename;
        this.mimeType = mimeType;
        this.sizeBytes = sizeBytes;
        this.sha256 = sha256;
        this.storedPath = storedPath;
        this.extractedText = extractedText;
        this.createdAt = createdAt;
    }

    public String getId() { return id; }
    public String getConversationId() { return conversationId; }
    public Long getMessageId() { return messageId; }
    public String getFilename() { return filename; }
    public String getMimeType() { return mimeType; }
    public long getSizeBytes() { return sizeBytes; }
    public String getSha256() { return sha256; }
    public String getStoredPath() { return storedPath; }
    public String getExtractedText() { return extractedText; }
    public Instant getCreatedAt() { return createdAt; }

    public void setConversationId(String conversationId) { this.conversationId = conversationId; }
    public void setMessageId(Long messageId) { this.messageId = messageId; }
}
