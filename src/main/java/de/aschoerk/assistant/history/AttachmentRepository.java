package de.aschoerk.assistant.history;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface AttachmentRepository extends JpaRepository<AttachmentEntity, String> {

    List<AttachmentEntity> findByConversationIdOrderByCreatedAtAsc(String conversationId);

    List<AttachmentEntity> findByMessageIdOrderByCreatedAtAsc(Long messageId);

    List<AttachmentEntity> findByIdIn(List<String> ids);

    void deleteByMessageId(Long messageId);

    void deleteByConversationId(String conversationId);
}
