package de.aschoerk.assistant.history;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface ConversationRepository extends JpaRepository<Conversation, String> {

    /** Newest activity first, which is how the sidebar lists conversations. */
    List<Conversation> findAllByOrderByUpdatedAtDesc();
}
