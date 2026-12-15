package de.aschoerk.assistant.history;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface ToolCallRepository extends JpaRepository<ToolCallEntity, Long> {

    List<ToolCallEntity> findByMessageIdOrderBySequenceNoAsc(Long messageId);

    List<ToolCallEntity> findByConversationIdOrderByMessageIdAscSequenceNoAsc(String conversationId);

    void deleteByConversationId(String conversationId);
}
