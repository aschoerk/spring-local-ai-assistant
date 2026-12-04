package de.aschoerk.assistant.web;

import de.aschoerk.assistant.history.ChatHistoryService;
import de.aschoerk.assistant.service.AiClientService;
import de.aschoerk.assistant.service.ChatAnswer;
import jakarta.annotation.PreDestroy;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Chat endpoint plus the persisted conversation history.
 *
 * <ul>
 *   <li>{@code POST   /api/chat}               – ask the model; without a {@code conversationId} a new conversation is started</li>
 *   <li>{@code POST   /api/chat/stream}        – same, but streams thinking, tool calls and answer deltas as Server-Sent Events</li>
 *   <li>{@code GET    /api/conversations}      – conversations, newest activity first</li>
 *   <li>{@code GET    /api/conversations/{id}} – a conversation with all of its messages</li>
 *   <li>{@code PUT    /api/conversations/{id}} – rename a conversation</li>
 *   <li>{@code DELETE /api/conversations/{id}} – delete a conversation and its messages</li>
 * </ul>
 */
@RestController
@RequestMapping("/api")
public class ChatController {

    private final AiClientService ai;
    private final ChatHistoryService history;
    private final ExecutorService streamExecutor = Executors.newVirtualThreadPerTaskExecutor();

    public ChatController(AiClientService ai, ChatHistoryService history) {
        this.ai = ai;
        this.history = history;
    }

    @PreDestroy
    void shutdownStreamExecutor() {
        streamExecutor.shutdownNow();
    }

    @PostMapping("/chat")
    public Map<String, Object> chat(@RequestBody(required = false) ChatRequest body) {
        ChatRequest request = body == null ? new ChatRequest("", null) : body;
        String message = request.message() == null ? "" : request.message().trim();
        if (message.isBlank()) {
            return Map.of("reply", "Please send a message.");
        }

        PreparedChat prepared = prepareChat(request.conversationId(), message);

        ChatAnswer answer;
        try {
            answer = ai.chat(prepared.turns(), message);
        } catch (Exception e) {
            String reply = "Error calling model (" + ai.describeCurrent() + "): " + e.getMessage();
            answer = new ChatAnswer(reply, ai.currentModel(), null, null, null);
        }
        history.append(prepared.conversationId(), ChatHistoryService.ROLE_ASSISTANT, answer.content(),
            answer.model(), answer.promptTokens(), answer.completionTokens(),
            answer.cacheReadTokens(), answer.cacheWriteTokens(), answer.costUsd());
        return answerView(prepared.conversationId(), answer);
    }

    /**
     * Streaming variant of {@link #chat}. Emits these Server-Sent Events:
     * {@code meta} (conversation id/title/model), {@code thinking} (reasoning delta),
     * {@code delta} (answer text), {@code tool-call}, {@code tool-result},
     * {@code done} (the same payload {@code /api/chat} returns) and {@code error}.
     */
    @PostMapping(value = "/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter chatStream(@RequestBody(required = false) ChatRequest body) {
        ChatRequest request = body == null ? new ChatRequest("", null) : body;
        String message = request.message() == null ? "" : request.message().trim();
        SseEmitter emitter = new SseEmitter(0L);

        if (message.isBlank()) {
            emit(emitter, "error", Map.of("message", "Please send a message."));
            emitter.complete();
            return emitter;
        }

        PreparedChat prepared;
        try {
            prepared = prepareChat(request.conversationId(), message);
        } catch (RuntimeException e) {
            emit(emitter, "error", Map.of("message", errorMessage(e)));
            emitter.complete();
            return emitter;
        }

        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("conversationId", prepared.conversationId());
        meta.put("title", history.titleOf(prepared.conversationId()));
        meta.put("model", ai.currentModel());
        emit(emitter, "meta", meta);

        streamExecutor.execute(() -> {
            try {
                ChatAnswer answer = ai.streamChat(prepared.turns(), message,
                    (type, data) -> emit(emitter, type, data));
                history.append(prepared.conversationId(), ChatHistoryService.ROLE_ASSISTANT,
                    answer.content(), answer.model(), answer.promptTokens(), answer.completionTokens(),
                    answer.cacheReadTokens(), answer.cacheWriteTokens(), answer.costUsd());
                emit(emitter, "done", answerView(prepared.conversationId(), answer));
                emitter.complete();
            } catch (Exception e) {
                String error = errorMessage(e);
                try {
                    history.append(prepared.conversationId(), ChatHistoryService.ROLE_ASSISTANT,
                        "Error calling model: " + error, ai.currentModel());
                } catch (RuntimeException ignored) {
                    // history persistence must not keep the emitter open
                }                emit(emitter, "error", Map.of("message", error));
                emitter.complete();
            }
        });
        return emitter;
    }

    @GetMapping("/conversations")
    public List<Map<String, Object>> conversations() {
        return history.listConversations();
    }

    @GetMapping("/conversations/{id}")
    public ResponseEntity<?> conversation(@PathVariable String id) {
        Map<String, Object> conversation = history.conversation(id);
        if (conversation == null) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(conversation);
    }

    @PutMapping("/conversations/{id}")
    public ResponseEntity<?> rename(@PathVariable String id,
                                    @RequestBody(required = false) Map<String, String> body) {
        String title = body == null ? null : body.get("title");
        Map<String, Object> renamed = history.renameConversation(id, title);
        if (renamed == null) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(renamed);
    }

    @DeleteMapping("/conversations/{id}")
    public ResponseEntity<?> delete(@PathVariable String id) {
        if (!history.deleteConversation(id)) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/system")
    public Map<String, String> system() {
        // direct endpoint for the UI dashboard
        return Map.of("info", "Use the chat or call the tool via LLM");
    }

    // -------------------------------------------------------------------- helpers

    /**
     * Resolves or starts the conversation, records the user message and returns the
     * id plus the previous turns that go into the model context.
     */
    @SuppressWarnings("null")
    private PreparedChat prepareChat(String requestedId, String message) {
        String conversationId;
        List<ChatHistoryService.ChatTurn> turns;
        if (requestedId != null && !requestedId.isBlank() && history.titleOf(requestedId) != null) {
            conversationId = requestedId;
            turns = history.turnsForLlm(requestedId);
        } else {
            conversationId = history.createConversation(message);
            turns = List.of();
        }
        history.append(conversationId, ChatHistoryService.ROLE_USER, message, null);
        return new PreparedChat(conversationId, turns);
    }

    /** The payload both chat endpoints return/report once the answer is complete. */
    private Map<String, Object> answerView(String conversationId, ChatAnswer answer) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("reply", answer.content());
        out.put("conversationId", conversationId);
        out.put("title", history.titleOf(conversationId));
        out.put("model", answer.model());
        out.put("promptTokens", answer.promptTokens());
        out.put("completionTokens", answer.completionTokens());
        out.put("cacheReadTokens", answer.cacheReadTokens());
        out.put("cacheWriteTokens", answer.cacheWriteTokens());
        out.put("costUsd", answer.costUsd());
        out.put("costSource", answer.costSource());
        Map<String, Object> conversation = history.conversation(conversationId);
        if (conversation != null) {
            out.put("chatCostUsd", conversation.get("costUsd"));
            out.put("chatPromptTokens", conversation.get("promptTokens"));
            out.put("chatCompletionTokens", conversation.get("completionTokens"));
            out.put("chatCacheReadTokens", conversation.get("cacheReadTokens"));
        }
        return out;
    }

    @SuppressWarnings("null")
    private static void emit(SseEmitter emitter, String event, Map<String, Object> data) {
        try {
            emitter.send(SseEmitter.event().name(event).data(data, MediaType.APPLICATION_JSON));
        } catch (IOException | IllegalStateException e) {
            // The browser went away; the answer is still persisted when it completes.
        }
    }

    private static String errorMessage(Throwable e) {
        String message = e.getMessage();
        return message == null || message.isBlank() ? e.getClass().getSimpleName() : message;
    }

    private record PreparedChat(String conversationId, List<ChatHistoryService.ChatTurn> turns) {
    }
}
