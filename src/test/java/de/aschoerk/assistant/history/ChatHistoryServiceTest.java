package de.aschoerk.assistant.history;

import de.aschoerk.assistant.config.AppProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies that requests and answers are persisted and can be replayed later.
 * {@link DataJpaTest} replaces the file-based H2 database with an in-memory one.
 */
@DataJpaTest
class ChatHistoryServiceTest {

    @Autowired
    private ConversationRepository conversations;

    @Autowired
    private ChatMessageRepository messages;

    private ChatHistoryService history;

    @BeforeEach
    void setUp() {
        history = new ChatHistoryService(conversations, messages, new AppProperties());
    }

    @Test
    void storesTurnsInOrderAndReplaysThemForTheLlm() {
        String id = history.createConversation("What is the disk usage?\nsecond line ignored");
        history.append(id, ChatHistoryService.ROLE_USER, "What is the disk usage?", null);
        history.append(id, ChatHistoryService.ROLE_ASSISTANT, "The root disk is 42% full.", "mock-model");
        history.append(id, ChatHistoryService.ROLE_USER, "And the home disk?", null);
        history.append(id, ChatHistoryService.ROLE_ASSISTANT, "Home is 12% full.", "mock-model");

        List<ChatHistoryService.ChatTurn> turns = history.turnsForLlm(id);

        assertThat(turns).extracting(ChatHistoryService.ChatTurn::role)
            .containsExactly("user", "assistant", "user", "assistant");
        assertThat(turns).extracting(ChatHistoryService.ChatTurn::content)
            .containsExactly("What is the disk usage?", "The root disk is 42% full.",
                "And the home disk?", "Home is 12% full.");
        assertThat(turns.get(1).isUser()).isFalse();
    }

    @Test
    void titleComesFromTheFirstLine() {
        String id = history.createConversation("  Summarise the log file\nand this line is dropped  ");

        assertThat(history.titleOf(id)).isEqualTo("Summarise the log file");
    }

    @Test
    void listsConversationsNewestActivityFirst() {
        String first = history.createConversation("first chat");
        history.append(first, ChatHistoryService.ROLE_USER, "first chat", null);
        String second = history.createConversation("second chat");
        history.append(second, ChatHistoryService.ROLE_USER, "second chat", null);

        List<Map<String, Object>> list = history.listConversations();

        assertThat(list).hasSize(2);
        assertThat(list.get(0).get("id")).isEqualTo(second);
        assertThat(list.get(0).get("messageCount")).isEqualTo(1L);
    }

    @Test
    void conversationReturnsAllMessagesOfOnlyThatChat() {
        String kept = history.createConversation("kept");
        String other = history.createConversation("other");
        history.append(kept, ChatHistoryService.ROLE_USER, "hello", null);
        history.append(other, ChatHistoryService.ROLE_USER, "ignored", null);

        Map<String, Object> view = history.conversation(kept);

        assertThat(view).isNotNull();
        assertThat(view.get("title")).isEqualTo("kept");
        List<?> stored = (List<?>) view.get("messages");
        assertThat(stored).hasSize(1);
        assertThat(((Map<?, ?>) stored.get(0)).get("content")).isEqualTo("hello");
        assertThat(history.conversation("does-not-exist")).isNull();
    }

    @Test
    void historyWindowIsLimited() {
        AppProperties props = new AppProperties();
        props.getChatHistory().setMaxHistoryMessages(2);
        ChatHistoryService limited = new ChatHistoryService(conversations, messages, props);
        String id = limited.createConversation("long chat");
        for (int i = 0; i < 6; i++) {
            limited.append(id, ChatHistoryService.ROLE_USER, "message " + i, null);
        }

        assertThat(limited.turnsForLlm(id)).extracting(ChatHistoryService.ChatTurn::content)
            .containsExactly("message 4", "message 5");
    }

    @Test
    void deletingAConversationRemovesItsMessages() {
        String id = history.createConversation("temporary");
        history.append(id, ChatHistoryService.ROLE_USER, "hello", null);

        assertThat(history.deleteConversation(id)).isTrue();

        assertThat(history.conversation(id)).isNull();
        assertThat(messages.countByConversationId(id)).isZero();
        assertThat(history.deleteConversation(id)).isFalse();
    }

    @Test
    void renamingUpdatesTheSidebarTitle() {
        String id = history.createConversation("old title");

        Map<String, Object> renamed = history.renameConversation(id, "new title");

        assertThat(renamed).isNotNull();
        assertThat(renamed.get("title")).isEqualTo("new title");
        assertThat(history.renameConversation(id, "  ")).isNull();
    }
}
