package de.aschoerk.assistant.history;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface ChatMessageRepository extends JpaRepository<ChatMessageEntity, Long> {

    List<ChatMessageEntity> findByConversationIdOrderBySequenceNoAsc(String conversationId);

    Optional<ChatMessageEntity> findTopByConversationIdOrderBySequenceNoDesc(String conversationId);

    long countByConversationId(String conversationId);

    void deleteByConversationId(String conversationId);
}
