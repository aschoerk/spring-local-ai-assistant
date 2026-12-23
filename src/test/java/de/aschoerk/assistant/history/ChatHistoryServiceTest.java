package de.aschoerk.assistant.history;

import de.aschoerk.assistant.config.AppProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;

import java.math.BigDecimal;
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

    @Autowired
    private AttachmentRepository attachmentRepository;

    @Autowired
    private ToolCallRepository toolCallRepository;

    private ChatHistoryService history;

    @BeforeEach
    void setUp() {
        history = new ChatHistoryService(conversations, messages, toolCallRepository,
            new AttachmentService(attachmentRepository, new AppProperties()), new AppProperties());
    }

    @SuppressWarnings("null")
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

    @SuppressWarnings("null")
    @Test
    void theWholeStoredConversationIsHandedToTheContextBudget() {
        AppProperties props = new AppProperties();
        ChatHistoryService service = new ChatHistoryService(conversations, messages, toolCallRepository,
            new AttachmentService(attachmentRepository, props), props);
        String id = service.createConversation("long chat");
        for (int i = 0; i < 6; i++) {
            service.append(id, ChatHistoryService.ROLE_USER, "message " + i, null);
        }

        // No window is applied here: a fixed one would slide by a turn per message and
        // invalidate the cached prompt prefix on every request. ContextBudget decides.
        assertThat(service.turnsForLlm(id)).extracting(ChatHistoryService.ChatTurn::content)
            .containsExactly("message 0", "message 1", "message 2", "message 3", "message 4",
                "message 5");
    }

    @Test
    void editingAMessageReplacesOnlyItsContent() {
        String id = history.createConversation("edit chat");
        history.append(id, ChatHistoryService.ROLE_USER, "question", null);
        Long messageId = history.append(id, ChatHistoryService.ROLE_ASSISTANT, "original answer",
            "mock-model", 100, 20, new BigDecimal("0.0001"));

        Map<String, Object> updated = history.updateMessageContent(messageId, "corrected **answer**");

        assertThat(updated).isNotNull();
        assertThat(updated.get("content")).isEqualTo("corrected **answer**");
        assertThat(updated.get("role")).isEqualTo(ChatHistoryService.ROLE_ASSISTANT);
        // Usage and price still describe the model call that produced the original text.
        assertThat(updated.get("promptTokens")).isEqualTo(100);
        assertThat(updated.get("completionTokens")).isEqualTo(20);
        assertThat((BigDecimal) updated.get("costUsd")).isEqualByComparingTo("0.0001");

        List<?> stored = (List<?>) history.conversation(id).get("messages");
        assertThat(((Map<?, ?>) stored.get(1)).get("content")).isEqualTo("corrected **answer**");
        assertThat(((Map<?, ?>) stored.get(1)).get("id")).isEqualTo(messageId);
    }

    @Test
    void editingAMessageRejectsUnknownIdsAndBlankContent() {
        String id = history.createConversation("edit chat");
        Long messageId = history.append(id, ChatHistoryService.ROLE_ASSISTANT, "answer", "mock-model");

        assertThat(history.updateMessageContent(9999L, "nope")).isNull();
        assertThat(history.updateMessageContent(messageId, "   ")).isNull();
        assertThat(history.updateMessageContent(null, "x")).isNull();
    }

    @Test
    void messagesExposeTheirIdForEditing() {
        String id = history.createConversation("ids");
        Long messageId = history.append(id, ChatHistoryService.ROLE_USER, "hello", null);

        List<?> stored = (List<?>) history.conversation(id).get("messages");

        assertThat(((Map<?, ?>) stored.get(0)).get("id")).isEqualTo(messageId);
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

    @Test    void sumsTokenUsageAndCostPerConversation() {
        String id = history.createConversation("cost chat");
        history.append(id, ChatHistoryService.ROLE_USER, "question 1", null);
        history.append(id, ChatHistoryService.ROLE_ASSISTANT, "answer 1", "mock-model",
            100, 50, new BigDecimal("0.00015000"));
        history.append(id, ChatHistoryService.ROLE_USER, "question 2", null);
        history.append(id, ChatHistoryService.ROLE_ASSISTANT, "answer 2", "mock-model",
            200, 80, new BigDecimal("0.00028000"));

        Map<String, Object> view = history.conversation(id);

        assertThat(view).isNotNull();
        assertThat(view.get("promptTokens")).isEqualTo(300L);
        assertThat(view.get("completionTokens")).isEqualTo(130L);
        assertThat((BigDecimal) view.get("costUsd")).isEqualByComparingTo("0.00043000");

        List<Map<String, Object>> list = history.listConversations();
        assertThat(list.get(0).get("messageCount")).isEqualTo(4L);
        assertThat((BigDecimal) list.get(0).get("costUsd")).isEqualByComparingTo("0.00043000");

        List<?> stored = (List<?>) view.get("messages");
        Map<?, ?> secondAnswer = (Map<?, ?>) stored.get(3);
        assertThat(secondAnswer.get("promptTokens")).isEqualTo(200);
        assertThat(secondAnswer.get("completionTokens")).isEqualTo(80);
    }

    @Test
    void storesPerRoundPromptStatisticsAndWeightsTheConversationMean() {
        String id = history.createConversation("round stats");
        history.append(id, ChatHistoryService.ROLE_USER, "question", null);
        history.append(id, ChatHistoryService.ROLE_ASSISTANT, "answer 1", "mock-model",
            300, 50, null, null, null,
            new de.aschoerk.assistant.service.ChatAnswer.RoundStats(2, 200, 150, 150, 200));
        history.append(id, ChatHistoryService.ROLE_ASSISTANT, "answer 2", "mock-model",
            900, 60, null, null, null,
            new de.aschoerk.assistant.service.ChatAnswer.RoundStats(4, 400, 300, 300, 400));

        Map<String, Object> view = history.conversation(id);

        assertThat(view).isNotNull();
        // 2 rounds * 150 + 4 rounds * 300 = 1500 over 6 rounds.
        assertThat(view.get("requestCount")).isEqualTo(6L);
        assertThat(view.get("avgPromptTokens")).isEqualTo(250);

        List<?> stored = (List<?>) view.get("messages");
        Map<?, ?> firstAnswer = (Map<?, ?>) stored.get(1);
        assertThat(firstAnswer.get("requestCount")).isEqualTo(2);
        assertThat(firstAnswer.get("avgPromptTokens")).isEqualTo(150);
        assertThat(firstAnswer.get("medianPromptTokens")).isEqualTo(150);
    }

    @Test
    void conversationsWithoutPricingReportNoCost() {
        String id = history.createConversation("free chat");
        history.append(id, ChatHistoryService.ROLE_USER, "hello", null);
        history.append(id, ChatHistoryService.ROLE_ASSISTANT, "hi", "local-model");

        Map<String, Object> view = history.conversation(id);

        assertThat(view).isNotNull();
        assertThat(view.get("costUsd")).isNull();
        assertThat(view.get("promptTokens")).isEqualTo(0L);
    }

    @Test    void renamingUpdatesTheSidebarTitle() {
        String id = history.createConversation("old title");

        Map<String, Object> renamed = history.renameConversation(id, "new title");

        assertThat(renamed).isNotNull();
        assertThat(renamed.get("title")).isEqualTo("new title");
        assertThat(history.renameConversation(id, "  ")).isNull();
    }

    @Test
    void storesToolCallsWithTheirResultsAndReplaysThemForTheLlm() {
        String id = history.createConversation("tool chat");
        history.append(id, ChatHistoryService.ROLE_USER, "which cpu?", null);
        history.append(id, ChatHistoryService.ROLE_ASSISTANT, "8 cores", "mock-model",
            null, null, null, null, null, null, null,
            List.of(new de.aschoerk.assistant.service.ChatAnswer.ToolCallRecord(
                "call_1", "getSystemInfo", "{}", "cpuModel=Mock CPU", true, 7L)));

        List<ChatHistoryService.ChatTurn> turns = history.turnsForLlm(id);

        assertThat(turns).hasSize(2);
        assertThat(turns.get(0).toolCalls()).isEmpty();
        assertThat(turns.get(1).toolCalls()).hasSize(1);
        de.aschoerk.assistant.service.ChatAnswer.ToolCallRecord call = turns.get(1).toolCalls().get(0);
        assertThat(call.callId()).isEqualTo("call_1");
        assertThat(call.name()).isEqualTo("getSystemInfo");
        assertThat(call.arguments()).isEqualTo("{}");
        assertThat(call.result()).isEqualTo("cpuModel=Mock CPU");
        assertThat(call.ok()).isTrue();
        assertThat(call.durationMs()).isEqualTo(7L);

        // The UI view of the conversation exposes the same calls.
        List<?> stored = (List<?>) history.conversation(id).get("messages");
        Map<?, ?> answer = (Map<?, ?>) stored.get(1);
        List<?> calls = (List<?>) answer.get("toolCalls");
        assertThat(calls).hasSize(1);
        assertThat(((Map<?, ?>) calls.get(0)).get("name")).isEqualTo("getSystemInfo");
        assertThat(((Map<?, ?>) calls.get(0)).get("result")).isEqualTo("cpuModel=Mock CPU");
    }

    @Test
    void truncatingFromAMessageRemovesItAndEverythingAfterIt() {
        String id = history.createConversation("edit chat");
        history.append(id, ChatHistoryService.ROLE_USER, "first question", null);
        history.append(id, ChatHistoryService.ROLE_ASSISTANT, "first answer", "mock-model");
        Long secondQuestion = history.append(id, ChatHistoryService.ROLE_USER, "second question", null);
        history.append(id, ChatHistoryService.ROLE_ASSISTANT, "second answer", "mock-model",
            null, null, null, null, null, null, null,
            List.of(new de.aschoerk.assistant.service.ChatAnswer.ToolCallRecord(
                "call_1", "getSystemInfo", "{}", "ok", true, 1L)));

        ChatHistoryService.TruncatedMessage truncated = history.truncateFromMessage(secondQuestion);

        assertThat(truncated).isNotNull();
        assertThat(truncated.conversationId()).isEqualTo(id);
        assertThat(truncated.role()).isEqualTo(ChatHistoryService.ROLE_USER);
        assertThat(history.turnsForLlm(id)).extracting(ChatHistoryService.ChatTurn::content)
            .containsExactly("first question", "first answer");
        assertThat(toolCallRepository.findByConversationIdOrderByMessageIdAscSequenceNoAsc(id)).isEmpty();
        assertThat(history.truncateFromMessage(9999L)).isNull();
        assertThat(history.truncateFromMessage(null)).isNull();
    }

    @Test
    void conversationMarkdownContainsTitleMessagesAttachmentsAndToolCalls() {
        String id = history.createConversation("export chat");
        history.append(id, ChatHistoryService.ROLE_USER, "hello", null);
        history.append(id, ChatHistoryService.ROLE_ASSISTANT, "**hi** there", "mock-model",
            null, null, null, null, null, null, null,
            List.of(new de.aschoerk.assistant.service.ChatAnswer.ToolCallRecord(
                "call_1", "getSystemInfo", "{}", "cpuModel=Mock CPU", true, 7L)));

        String md = history.conversationMarkdown(id);

        assertThat(md).isNotNull();
        assertThat(md).contains("# export chat");
        assertThat(md).contains("## User");
        assertThat(md).contains("hello");
        assertThat(md).contains("## Assistant");
        assertThat(md).contains("**hi** there");
        assertThat(md).contains("getSystemInfo");
        assertThat(md).contains("cpuModel=Mock CPU");
        assertThat(history.conversationMarkdown("does-not-exist")).isNull();
    }

    @Test
    void deletingAConversationRemovesItsToolCalls() {
        String id = history.createConversation("tool chat");
        history.append(id, ChatHistoryService.ROLE_ASSISTANT, "answer", "mock-model",
            null, null, null, null, null, null, null,
            List.of(new de.aschoerk.assistant.service.ChatAnswer.ToolCallRecord(
                "call_1", "getSystemInfo", "{}", "ok", true, 1L)));

        assertThat(history.deleteConversation(id)).isTrue();

        assertThat(toolCallRepository.findByConversationIdOrderByMessageIdAscSequenceNoAsc(id)).isEmpty();
    }
}
