package de.aschoerk.assistant.history;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

public interface ChatMessageRepository extends JpaRepository<ChatMessageEntity, Long> {

    List<ChatMessageEntity> findByConversationIdOrderBySequenceNoAsc(String conversationId);

    Optional<ChatMessageEntity> findTopByConversationIdOrderBySequenceNoDesc(String conversationId);

    long countByConversationId(String conversationId);

    void deleteByConversationId(String conversationId);

    /** Totals (messages, tokens, estimated cost) per conversation, in one query. */
    @Query("""
        select m.conversationId as conversationId,
               count(m) as messageCount,
               coalesce(sum(m.promptTokens), 0) as promptTokens,
               coalesce(sum(m.completionTokens), 0) as completionTokens,
               coalesce(sum(m.costUsd), 0) as costUsd
          from ChatMessageEntity m
         group by m.conversationId
        """)
    List<ConversationTotals> totalsByConversation();

    interface ConversationTotals {
        String getConversationId();
        long getMessageCount();
        Long getPromptTokens();
        Long getCompletionTokens();
        BigDecimal getCostUsd();
    }
}
