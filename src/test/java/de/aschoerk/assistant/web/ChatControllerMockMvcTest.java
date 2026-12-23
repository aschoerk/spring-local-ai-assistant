package de.aschoerk.assistant.web;

import de.aschoerk.assistant.history.ChatHistoryService;
import de.aschoerk.assistant.service.ChatAnswer;
import de.aschoerk.assistant.service.ChatEventListener;
import de.aschoerk.assistant.service.ChatService;
import de.aschoerk.assistant.service.LlmSettingsService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * MockMvc slice tests for {@link ChatController}: new chats, continued chats and the
 * conversation history endpoints.
 */
@WebMvcTest(ChatController.class)
@TestPropertySource(properties = "app.sse-heartbeat=50ms")
class ChatControllerMockMvcTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private ChatService chat;

    @MockitoBean
    private LlmSettingsService settings;

    @MockitoBean
    private ChatHistoryService history;

    @MockitoBean
    private de.aschoerk.assistant.service.ModelCapabilityService capabilities;

    @MockitoBean
    private de.aschoerk.assistant.history.AttachmentService attachments;

    @SuppressWarnings("null")
    @Test
    void chatWithoutConversationIdStartsANewConversation() throws Exception {
        when(history.titleOf("new-id")).thenReturn("hello there");
        when(history.createConversation("hello there")).thenReturn("new-id");
        when(chat.chat(anyList(), eq("hello there"), anyList(), any(), any(), any()))
            .thenReturn(new ChatAnswer("hi!", "mock-model", 12, 34, new java.math.BigDecimal("0.000123")));

        mockMvc.perform(post("/api/chat")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"message\":\"hello there\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.reply").value("hi!"))
            .andExpect(jsonPath("$.conversationId").value("new-id"))
            .andExpect(jsonPath("$.title").value("hello there"))
            .andExpect(jsonPath("$.model").value("mock-model"))
            .andExpect(jsonPath("$.promptTokens").value(12))
            .andExpect(jsonPath("$.completionTokens").value(34))
            .andExpect(jsonPath("$.costUsd").value(0.000123));

        verify(history).append("new-id", ChatHistoryService.ROLE_USER, "hello there", null,
            null, null, null, null, null, null, List.of());
        verify(history).append("new-id", ChatHistoryService.ROLE_ASSISTANT, "hi!", "mock-model",
            12, 34, null, null, new java.math.BigDecimal("0.000123"), null, null, List.of());
    }

    @SuppressWarnings("null")
    @Test
    void chatContinuesAnExistingConversationWithItsHistory() throws Exception {
        when(history.titleOf("old-id")).thenReturn("earlier chat");
        List<ChatHistoryService.ChatTurn> turns = List.of(
            new ChatHistoryService.ChatTurn(ChatHistoryService.ROLE_USER, "first question"),
            new ChatHistoryService.ChatTurn(ChatHistoryService.ROLE_ASSISTANT, "first answer"));
        when(history.turnsForLlm("old-id")).thenReturn(turns);
        when(chat.chat(eq(turns), eq("follow up"), anyList(), any(), any(), any())).thenReturn(new ChatAnswer("second answer", "mock-model", 5, 6, null));

        mockMvc.perform(post("/api/chat")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"message\":\"follow up\",\"conversationId\":\"old-id\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.reply").value("second answer"))
            .andExpect(jsonPath("$.conversationId").value("old-id"));

        verify(history, never()).createConversation(any());
        verify(chat).chat(turns, "follow up", List.of(), null, null, null);
    }

    @SuppressWarnings("null")
    @Test
    void unknownConversationIdFallsBackToANewConversation() throws Exception {
        when(history.titleOf("gone")).thenReturn(null);
        when(history.createConversation("hello")).thenReturn("fresh");
        when(chat.chat(anyList(), eq("hello"), anyList(), any(), any(), any())).thenReturn(new ChatAnswer("hi", "mock-model", 1, 1, null));
        when(history.titleOf("fresh")).thenReturn("hello");

        mockMvc.perform(post("/api/chat")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"message\":\"hello\",\"conversationId\":\"gone\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.conversationId").value("fresh"));
    }

    @Test
    void returnsHistoryOfAConversation() throws Exception {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", "abc");
        view.put("title", "disk usage");
        view.put("messages", List.of(Map.of("role", "user", "content", "df -h?")));
        when(history.conversation("abc")).thenReturn(view);

        mockMvc.perform(get("/api/conversations/abc"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.title").value("disk usage"))
            .andExpect(jsonPath("$.messages[0].content").value("df -h?"));
    }

    @Test
    void missingConversationReturnsNotFound() throws Exception {
        when(history.conversation("nope")).thenReturn(null);

        mockMvc.perform(get("/api/conversations/nope"))
            .andExpect(status().isNotFound());
    }

    @Test
    void deleteRemovesTheConversation() throws Exception {
        when(history.deleteConversation("abc")).thenReturn(true);

        mockMvc.perform(delete("/api/conversations/abc"))
            .andExpect(status().isNoContent());

        verify(history).deleteConversation("abc");
    }

    @SuppressWarnings("null")
    @Test
    void editingAMessageReturnsTheStoredContent() throws Exception {
        Map<String, Object> updated = new LinkedHashMap<>();
        updated.put("id", 42L);
        updated.put("role", "assistant");
        updated.put("content", "# corrected");
        when(history.updateMessageContent(42L, "# corrected")).thenReturn(updated);

        mockMvc.perform(put("/api/messages/42")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"content\":\"# corrected\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.id").value(42))
            .andExpect(jsonPath("$.content").value("# corrected"));
    }

    @SuppressWarnings("null")
    @Test
    void editingAMessageWithEmptyContentIsRejected() throws Exception {
        when(history.updateMessageContent(42L, "  ")).thenReturn(null);

        mockMvc.perform(put("/api/messages/42")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"content\":\"  \"}"))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.error").exists());
    }

    @SuppressWarnings("null")
    @Test
    void editingAUserMessageTruncatesAndResendsIt() throws Exception {
        when(history.truncateFromMessage(42L))
            .thenReturn(new ChatHistoryService.TruncatedMessage("old-id", ChatHistoryService.ROLE_USER));
        when(history.titleOf("old-id")).thenReturn("earlier chat");
        List<ChatHistoryService.ChatTurn> turns = List.of(
            new ChatHistoryService.ChatTurn(ChatHistoryService.ROLE_USER, "first question"),
            new ChatHistoryService.ChatTurn(ChatHistoryService.ROLE_ASSISTANT, "first answer"));
        when(history.turnsForLlm("old-id")).thenReturn(turns);
        when(chat.chat(eq(turns), eq("edited question"), anyList(), any(), any(), any()))
            .thenReturn(new ChatAnswer("new answer", "mock-model", 5, 6, null));

        mockMvc.perform(post("/api/chat")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"message\":\"edited question\",\"conversationId\":\"old-id\",\"editMessageId\":42}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.reply").value("new answer"))
            .andExpect(jsonPath("$.conversationId").value("old-id"));

        verify(history).truncateFromMessage(42L);
        verify(history).append("old-id", ChatHistoryService.ROLE_USER, "edited question", null,
            null, null, null, null, null, null, List.of());
        verify(chat).chat(turns, "edited question", List.of(), null, null, null);
    }

    @Test
    void editingAnUnknownMessageIsRejected() throws Exception {
        when(history.truncateFromMessage(999L)).thenReturn(null);

        mockMvc.perform(post("/api/chat")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"message\":\"edited\",\"editMessageId\":999}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.error").exists());
    }

    @Test
    void downloadsAConversationAsMarkdown() throws Exception {
        when(history.conversationMarkdown("abc")).thenReturn("# disk usage\n\n## User\n\ndf -h?\n");
        when(history.titleOf("abc")).thenReturn("disk usage");

        mockMvc.perform(get("/api/conversations/abc/markdown"))
            .andExpect(status().isOk())
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                .header().string("Content-Disposition",
                    org.hamcrest.Matchers.containsString("disk-usage.md")))
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                .content().string(org.hamcrest.Matchers.containsString("# disk usage")));
    }

    @Test
    void markdownDownloadOfAnUnknownConversationIsNotFound() throws Exception {
        when(history.conversationMarkdown("nope")).thenReturn(null);

        mockMvc.perform(get("/api/conversations/nope/markdown"))
            .andExpect(status().isNotFound());
    }

    @Test
    void streamEndpointEmitsThinkingDeltasAndDone() throws Exception {
        when(history.titleOf("new-id")).thenReturn("hello there");
        when(history.createConversation("hello there")).thenReturn("new-id");
        doAnswer(invocation -> {
            ChatEventListener listener = invocation.getArgument(2);
            listener.onEvent("thinking", Map.of("text", "pondering"));
            listener.onEvent("delta", Map.of("text", "hi!"));
            return new ChatAnswer("hi!", "mock-model", 1200, 34, new java.math.BigDecimal("0.00143"),
                1024, null, ChatAnswer.COST_ESTIMATED, null);
        }).when(chat).streamChat(anyList(), eq("hello there"), any(ChatEventListener.class), any(), anyList(), any(), any(), any());

        @SuppressWarnings("null")
        MvcResult result = mockMvc.perform(post("/api/chat/stream")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"message\":\"hello there\"}"))
            .andExpect(request().asyncStarted())
            .andReturn();

        // The emitter completes on a worker thread: wait for it before dispatching,
        // otherwise this races and intermittently fails with "async result not set".
        result.getAsyncResult(5_000);
        mockMvc.perform(asyncDispatch(result)).andExpect(status().isOk());

        String body = result.getResponse().getContentAsString();
        assertThat(body)
            .contains("event:meta")
            .contains("event:thinking")
            .contains("event:delta")
            .contains("event:done")
            .contains("pondering")
            .contains("hi!")
            .contains("\"cacheReadTokens\":1024")
            .contains("\"costSource\":\"estimated\"");

        verify(history).append("new-id", ChatHistoryService.ROLE_USER, "hello there", null,
            null, null, null, null, null, null, List.of());
        verify(history).append("new-id", ChatHistoryService.ROLE_ASSISTANT, "hi!", "mock-model",
            1200, 34, 1024, null, new java.math.BigDecimal("0.00143"), null, null, List.of());
    }

    /**
     * The shell tool only asks the user for approval when the listener reports
     * {@code interactive() == true}. Passing a method reference ({@code stream::send})
     * instead of the {@code SseStream} silently skipped every approval, so the command
     * ran without the dialog. Guard against that regression.
     */
    @Test
    void streamEndpointPassesAnInteractiveListenerToTheModel() throws Exception {
        when(history.titleOf("new-id")).thenReturn("run it");
        when(history.createConversation("run it")).thenReturn("new-id");
        doAnswer(invocation -> {
            ChatEventListener listener = invocation.getArgument(2);
            assertThat(listener.interactive())
                .as("the chat stream must let the shell tool ask for approval")
                .isTrue();
            return new ChatAnswer("ok", "mock-model", 1, 1, null);
        }).when(chat).streamChat(anyList(), eq("run it"), any(ChatEventListener.class), any(), anyList(), any(), any(), any());

        @SuppressWarnings("null")
        MvcResult result = mockMvc.perform(post("/api/chat/stream")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"message\":\"run it\"}"))
            .andExpect(request().asyncStarted())
            .andReturn();

        result.getAsyncResult(5_000);
        mockMvc.perform(asyncDispatch(result)).andExpect(status().isOk());
    }

    @Test
    void streamEndpointReportsModelErrors() throws Exception {
        when(history.titleOf("new-id")).thenReturn("hello");
        when(history.createConversation("hello")).thenReturn("new-id");
        when(chat.streamChat(anyList(), eq("hello"), any(ChatEventListener.class), any(), anyList(), any(), any(), any()))
            .thenThrow(new IllegalStateException("no provider configured"));

        @SuppressWarnings("null")
        MvcResult result = mockMvc.perform(post("/api/chat/stream")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"message\":\"hello\"}"))
            .andExpect(request().asyncStarted())
            .andReturn();

        // The emitter completes on a worker thread: wait for it before dispatching,
        // otherwise this races and intermittently fails with "async result not set".
        result.getAsyncResult(5_000);
        mockMvc.perform(asyncDispatch(result)).andExpect(status().isOk());

        assertThat(result.getResponse().getContentAsString())
            .contains("event:error")
            .contains("no provider configured");
    }

    /**
     * A tool call can keep the answer silent for a minute. Without keep-alive frames
     * browsers and proxies drop the idle response, which the user sees as
     * "Error in input stream" instead of an answer.
     */
    @Test
    void streamEndpointKeepsAliveWhileTheProviderIsSilent() throws Exception {
        when(history.titleOf("new-id")).thenReturn("hello");
        when(history.createConversation("hello")).thenReturn("new-id");
        doAnswer(invocation -> {
            try {
                // Stand-in for a long tool call: nothing is emitted for a while.
                Thread.sleep(400);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            ChatEventListener listener = invocation.getArgument(2);
            listener.onEvent("delta", Map.of("text", "late answer"));
            return new ChatAnswer("late answer", "mock-model", 1, 1, null);
        }).when(chat).streamChat(anyList(), eq("hello"), any(ChatEventListener.class), any(), anyList(), any(), any(), any());

        @SuppressWarnings("null")
        MvcResult result = mockMvc.perform(post("/api/chat/stream")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"message\":\"hello\"}"))
            .andExpect(request().asyncStarted())
            .andReturn();

        // The emitter completes on a worker thread: wait for it before dispatching,
        // otherwise this races and intermittently fails with "async result not set".
        result.getAsyncResult(5_000);
        mockMvc.perform(asyncDispatch(result)).andExpect(status().isOk());

        assertThat(result.getResponse().getContentAsString())
            .as("a silent stream must be padded with SSE comments")
            .contains(":keep-alive")
            .contains("late answer")
            .contains("event:done");
    }

    /** The UI renders tool activity, so the controller must relay those events verbatim. */
    @Test
    void streamEndpointForwardsToolCallAndToolResultEvents() throws Exception {
        when(history.titleOf("new-id")).thenReturn("which cpu?");
        when(history.createConversation("which cpu?")).thenReturn("new-id");
        doAnswer(invocation -> {
            ChatEventListener listener = invocation.getArgument(2);
            listener.onEvent("tool-call", Map.of(
                "id", "call_1", "name", "getSystemInfo", "arguments", "{}"));
            listener.onEvent("tool-result", Map.of(
                "id", "call_1", "name", "getSystemInfo", "ok", true, "durationMs", 7,
                "chars", 24, "result", "cpuModel=Mock CPU", "truncated", false));
            listener.onEvent("delta", Map.of("text", "You have 8 cores."));
            return new ChatAnswer("You have 8 cores.", "mock-model", 10, 6, null);
        }).when(chat).streamChat(anyList(), eq("which cpu?"), any(ChatEventListener.class), any(), anyList(), any(), any(), any());

        @SuppressWarnings("null")
        MvcResult result = mockMvc.perform(post("/api/chat/stream")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"message\":\"which cpu?\"}"))
            .andExpect(request().asyncStarted())
            .andReturn();

        // The emitter completes on a worker thread: wait for it before dispatching,
        // otherwise this races and intermittently fails with "async result not set".
        result.getAsyncResult(5_000);
        mockMvc.perform(asyncDispatch(result)).andExpect(status().isOk());

        assertThat(result.getResponse().getContentAsString())
            .contains("event:tool-call")
            .contains("event:tool-result")
            .contains("\"name\":\"getSystemInfo\"")
            .contains("\"ok\":true")
            .contains("\"result\":\"cpuModel=Mock CPU\"")
            .contains("You have 8 cores.");
    }

    /**
     * Attachments uploaded beforehand are linked to the stored user message and their
     * extracted text is added to the message the model receives.
     */
    @SuppressWarnings("null")
    @Test
    void chatLinksAttachmentsAndAddsTheirTextToTheModelInput() throws Exception {
        when(history.titleOf("new-id")).thenReturn("summarise");
        when(history.createConversation("summarise")).thenReturn("new-id");
        when(history.append("new-id", ChatHistoryService.ROLE_USER, "summarise", null,
            null, null, null, null, null, null, List.of("att-1"))).thenReturn(7L);
        when(history.attachmentTexts(7L)).thenReturn(List.of(
            new de.aschoerk.assistant.history.AttachmentService.AttachmentText(
                "notes.md", "text/markdown", "# Title\nbody")));
        when(chat.chat(anyList(), org.mockito.ArgumentMatchers.contains("--- Attachment: notes.md"), anyList(), any(), any(), any()))
            .thenReturn(new ChatAnswer("done", "mock-model", 1, 1, null));

        mockMvc.perform(post("/api/chat")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"message\":\"summarise\",\"attachmentIds\":[\"att-1\"]}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.reply").value("done"));

        verify(history).append("new-id", ChatHistoryService.ROLE_USER, "summarise", null,
            null, null, null, null, null, null, List.of("att-1"));
    }

    /**
     * Images are only forwarded to the model when it is known to accept image input;
     * a text-only model must not receive them (it would reject the request).
     */
    @SuppressWarnings("null")
    @Test
    void imagesAreForwardedOnlyWhenTheModelSupportsThem() throws Exception {
        when(history.titleOf("new-id")).thenReturn("look");
        when(history.createConversation("look")).thenReturn("new-id");
        when(history.append("new-id", ChatHistoryService.ROLE_USER, "look", null,
            null, null, null, null, null, null, List.of("img-1"))).thenReturn(9L);
        when(history.attachmentTexts(9L)).thenReturn(List.of());
        when(settings.currentModel()).thenReturn("vision-model");
        when(capabilities.supportsImages(any(), eq("vision-model"))).thenReturn(true);
        when(history.attachmentImages(9L)).thenReturn(List.of(
            new de.aschoerk.assistant.history.AttachmentService.AttachmentImage(
                "shot.png", "image/png", "QUJD")));
        when(chat.chat(anyList(), any(), anyList(), any(), any(), any()))
            .thenReturn(new ChatAnswer("a cat", "vision-model", 1, 1, null));

        mockMvc.perform(post("/api/chat")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"message\":\"look\",\"attachmentIds\":[\"img-1\"]}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.reply").value("a cat"));

        verify(chat).chat(anyList(), any(),
            org.mockito.ArgumentMatchers.argThat(list -> list != null && list.size() == 1), any(),
            any(), any());
    }

    @SuppressWarnings("null")
    @Test
    void imagesAreNotForwardedToATextOnlyModel() throws Exception {
        when(history.titleOf("new-id")).thenReturn("look");
        when(history.createConversation("look")).thenReturn("new-id");
        when(history.append("new-id", ChatHistoryService.ROLE_USER, "look", null,
            null, null, null, null, null, null, List.of("img-1"))).thenReturn(9L);
        when(history.attachmentTexts(9L)).thenReturn(List.of());
        when(settings.currentModel()).thenReturn("text-model");
        when(capabilities.supportsImages(any(), eq("text-model"))).thenReturn(false);
        when(chat.chat(anyList(), any(), anyList(), any(), any(), any()))
            .thenReturn(new ChatAnswer("cannot see it", "text-model", 1, 1, null));

        mockMvc.perform(post("/api/chat")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"message\":\"look\",\"attachmentIds\":[\"img-1\"]}"))
            .andExpect(status().isOk());

        verify(chat).chat(anyList(), any(), eq(List.of()), any(), any(), any());
        verify(history, never()).attachmentImages(9L);
    }

    /**
     * The composer can pick another model for a single message; it must reach the service
     * as an override and must not change the active model.
     */
    @SuppressWarnings("null")
    @Test
    void perMessageModelIsForwardedAsAnOverride() throws Exception {
        when(history.titleOf("new-id")).thenReturn("draw");
        when(history.createConversation("draw")).thenReturn("new-id");
        when(chat.chat(anyList(), eq("draw a cat"), anyList(), eq("image-model"), any(), any()))
            .thenReturn(new ChatAnswer("here", "image-model", 1, 1, null));

        mockMvc.perform(post("/api/chat")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"message\":\"draw a cat\",\"model\":\"image-model\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.model").value("image-model"));

        verify(chat).chat(anyList(), eq("draw a cat"), anyList(), eq("image-model"), any(), any());
        verify(settings, never()).selectModel(any());
    }

    /**
     * Once the browser is gone nobody can answer the shell approval or round-limit
     * question. The listener must then report {@code interactive() == false}, so the
     * tools fall back immediately instead of waiting out their timeout for an answer
     * that can never arrive.
     */
    @Test
    void streamListenerStopsBeingInteractiveWhenTheClientGoesAway() throws Exception {
        java.util.concurrent.atomic.AtomicReference<ChatEventListener> listenerRef =
            new java.util.concurrent.atomic.AtomicReference<>();
        when(history.titleOf("new-id")).thenReturn("run it");
        when(history.createConversation("run it")).thenReturn("new-id");
        doAnswer(invocation -> {
            ChatEventListener listener = invocation.getArgument(2);
            listenerRef.set(listener);
            assertThat(listener.interactive())
                .as("while the browser is connected it can answer the tools' questions")
                .isTrue();
            listener.onEvent("delta", Map.of("text", "partial"));
            return new ChatAnswer("partial", "mock-model", 1, 1, null);
        }).when(chat).streamChat(anyList(), eq("run it"), any(ChatEventListener.class), any(), anyList(), any(), any(), any());

        @SuppressWarnings("null")
        MvcResult result = mockMvc.perform(post("/api/chat/stream")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"message\":\"run it\"}"))
            .andExpect(request().asyncStarted())
            .andReturn();

        result.getAsyncResult(5_000);
        mockMvc.perform(asyncDispatch(result)).andExpect(status().isOk());

        // Once the stream is closed nothing can be asked any more, so a tool that asks
        // afterwards must not wait for an answer that can never arrive.
        assertThat(listenerRef.get().interactive())
            .as("a closed stream cannot ask the user anything")
            .isFalse();

        // The answer is stored even though the stream is over.
        verify(history).append("new-id", ChatHistoryService.ROLE_ASSISTANT, "partial", "mock-model",
            1, 1, null, null, null, null, null, List.of());
    }
}
