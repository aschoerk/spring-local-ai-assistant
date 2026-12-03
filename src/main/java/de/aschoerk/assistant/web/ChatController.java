package de.aschoerk.assistant.web;

import de.aschoerk.assistant.history.ChatHistoryService;
import de.aschoerk.assistant.service.AiClientService;
import de.aschoerk.assistant.service.ChatAnswer;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Chat endpoint plus the persisted conversation history.
 *
 * <ul>
 *   <li>{@code POST   /api/chat}               – ask the model; without a {@code conversationId} a new conversation is started</li>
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

    public ChatController(AiClientService ai, ChatHistoryService history) {
        this.ai = ai;
        this.history = history;
    }

    @PostMapping("/chat")
    public Map<String, Object> chat(@RequestBody(required = false) ChatRequest body) {
        ChatRequest request = body == null ? new ChatRequest("", null) : body;
        String message = request.message() == null ? "" : request.message().trim();
        if (message.isBlank()) {
            return Map.of("reply", "Please send a message.");
        }

        String requestedId = request.conversationId();
        @SuppressWarnings("null")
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

        String reply;
        ChatAnswer answer;
        try {
            answer = ai.chat(turns, message);
            reply = answer.content();
        } catch (Exception e) {
            reply = "Error calling model (" + ai.describeCurrent() + "): " + e.getMessage();
            answer = new ChatAnswer(reply, ai.currentModel(), null, null, null);
        }
        history.append(conversationId, ChatHistoryService.ROLE_ASSISTANT, reply, answer.model(),
            answer.promptTokens(), answer.completionTokens(), answer.costUsd());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("reply", reply);
        out.put("conversationId", conversationId);
        out.put("title", history.titleOf(conversationId));
        out.put("model", answer.model());
        out.put("promptTokens", answer.promptTokens());
        out.put("completionTokens", answer.completionTokens());
        out.put("costUsd", answer.costUsd());
        Map<String, Object> conversation = history.conversation(conversationId);
        if (conversation != null) {
            out.put("chatCostUsd", conversation.get("costUsd"));
            out.put("chatPromptTokens", conversation.get("promptTokens"));
            out.put("chatCompletionTokens", conversation.get("completionTokens"));
        }
        return out;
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
}
