package de.aschoerk.assistant.web;

import de.aschoerk.assistant.history.ChatHistoryService;
import de.aschoerk.assistant.service.ChatAnswer;
import de.aschoerk.assistant.service.ChatEventListener;
import de.aschoerk.assistant.service.ChatService;
import de.aschoerk.assistant.service.LlmSettingsService;
import de.aschoerk.assistant.service.ModelCapabilityService;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Chat endpoint plus the persisted conversation history.
 *
 * <ul>
 *   <li>{@code POST   /api/chat}               – ask the model; without a {@code conversationId} a new conversation is started</li>
 *   <li>{@code POST   /api/chat/stream}        – same, but streams thinking, tool calls and answer deltas as Server-Sent Events</li>
 *   <li>{@code GET    /api/conversations}      – conversations, newest activity first</li>
 *   <li>{@code GET    /api/conversations/{id}} – a conversation with all of its messages</li>
 *   <li>{@code PUT    /api/conversations/{id}} – rename a conversation</li>
 *   <li>{@code PUT    /api/messages/{id}}      – replace the Markdown content of one message</li>
 *   <li>{@code DELETE /api/conversations/{id}} – delete a conversation and its messages</li>
 * </ul>
 */
@RestController
@RequestMapping("/api")
public class ChatController {

    private static final Logger LOG = LoggerFactory.getLogger(ChatController.class);

    /**
     * The API key the browser holds for the connection this request talks to. The server
     * stores no key, so every chat request carries the one that belongs to it; the header
     * is only read for the duration of that request.
     */
    public static final String PROVIDER_KEY_HEADER = "X-Provider-Key";

    /**
     * The connection this request should use instead of the active one. Lets the chat page
     * send a single message to another configured connection without switching the active
     * one; the connection itself (URL, model list) is stored server-side, only the key
     * travels with the request.
     */
    public static final String PROVIDER_CONNECTION_HEADER = "X-Provider-Connection";

    private final ChatService chat;
    private final LlmSettingsService settings;
    private final ChatHistoryService history;
    private final ModelCapabilityService capabilities;
    private final de.aschoerk.assistant.history.AttachmentService attachments;
    private final Duration heartbeatInterval;
    private final ExecutorService streamExecutor = Executors.newVirtualThreadPerTaskExecutor();

    /** Sends SSE keep-alives while a tool call keeps the answer silent. */
    private final ScheduledExecutorService heartbeats = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "sse-heartbeat");
        thread.setDaemon(true);
        return thread;
    });

    public ChatController(ChatService chat, LlmSettingsService settings, ChatHistoryService history,
                          ModelCapabilityService capabilities,
                          de.aschoerk.assistant.history.AttachmentService attachments,
                          @Value("${app.sse-heartbeat:15s}") Duration heartbeatInterval) {
        this.chat = chat;
        this.settings = settings;
        this.history = history;
        this.capabilities = capabilities;
        this.attachments = attachments;
        this.heartbeatInterval = heartbeatInterval == null ? Duration.ZERO : heartbeatInterval;
    }

    @PreDestroy
    void shutdownStreamExecutor() {
        heartbeats.shutdownNow();
        streamExecutor.shutdownNow();
    }

    @PostMapping("/chat")
    public Map<String, Object> chat(@RequestBody(required = false) ChatRequest body,
                                    @RequestHeader(value = PROVIDER_KEY_HEADER, required = false) String providerKey,
                                    @RequestHeader(value = PROVIDER_CONNECTION_HEADER, required = false) String providerConnection) {
        ChatRequest request = body == null ? new ChatRequest("", null) : body;
        String message = request.message() == null ? "" : request.message().trim();
        if (message.isBlank() && request.attachmentIds().isEmpty()) {
            return Map.of("reply", "Please send a message.");
        }
        if (message.isBlank()) {
            message = "(see attached files)";
        }

        String connectionOverride = request.connectionOverride() != null
            ? request.connectionOverride() : blankToNull(providerConnection);

        PreparedChat prepared;
        try {
            prepared = prepareChat(request.conversationId(), message, request.attachmentIds(),
                request.modelOverride(), request.editMessageId(), connectionOverride, providerKey);
        } catch (IllegalArgumentException e) {
            return Map.of("error", e.getMessage());
        }

        ChatAnswer answer;
        try {
            answer = chat.chat(prepared.turns(), prepared.modelMessage(), prepared.images(),
                prepared.modelOverride(), prepared.connectionOverride(), providerKey);
        } catch (Exception e) {
            String reply = "Error calling model (" + settings.describeCurrent() + "): " + e.getMessage();
            answer = new ChatAnswer(reply, settings.currentModel(), null, null, null);
        }
        Long messageId = history.append(prepared.conversationId(), ChatHistoryService.ROLE_ASSISTANT,
            answer.content(), answer.model(), answer.promptTokens(), answer.completionTokens(),
            answer.cacheReadTokens(), answer.cacheWriteTokens(), answer.costUsd(), answer.rounds(),
            null, answer.toolCalls());
        storeGeneratedMedia(prepared.conversationId(), messageId, answer);
        return answerView(prepared.conversationId(), answer, messageId);
    }

    /**
     * Streaming variant of {@link #chat}. Emits these Server-Sent Events:
     * {@code meta} (conversation id/title/model), {@code request} (URL, masked headers and
     * body of each provider call, for the browser-side communication log),
     * {@code response-meta} (HTTP status and headers of the provider's answer),
     * {@code thinking} (reasoning delta), {@code delta} (answer text), {@code tool-call},
     * {@code tool-result}, {@code done} (the same payload {@code /api/chat} returns) and
     * {@code error}.
     */
    @PostMapping(value = "/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter chatStream(@RequestBody(required = false) ChatRequest body,
                                 @RequestHeader(value = PROVIDER_KEY_HEADER, required = false) String providerKey,
                                 @RequestHeader(value = PROVIDER_CONNECTION_HEADER, required = false) String providerConnection) {
        ChatRequest request = body == null ? new ChatRequest("", null) : body;
        String message = request.message() == null ? "" : request.message().trim();
        SseEmitter emitter = new SseEmitter(0L);
        SseStream stream = new SseStream(emitter);

        if (message.isBlank() && request.attachmentIds().isEmpty()) {
            stream.send("error", Map.of("message", "Please send a message."));
            emitter.complete();
            return emitter;
        }
        if (message.isBlank()) {
            message = "(see attached files)";
        }

        String connectionOverride = request.connectionOverride() != null
            ? request.connectionOverride() : blankToNull(providerConnection);

        PreparedChat prepared;
        try {
            prepared = prepareChat(request.conversationId(), message, request.attachmentIds(),
                request.modelOverride(), request.editMessageId(), connectionOverride, providerKey);
        } catch (RuntimeException e) {
            stream.send("error", Map.of("message", errorMessage(e)));
            emitter.complete();
            return emitter;
        }

        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("conversationId", prepared.conversationId());
        meta.put("title", history.titleOf(prepared.conversationId()));
        meta.put("model", prepared.modelOverride() != null
            ? prepared.modelOverride() : settings.currentModel());
        stream.send("meta", meta);

        streamExecutor.execute(() -> {
            try {
                // Pass the SseStream itself, not stream::send: only SseStream overrides
                // interactive() to true, which is what makes the shell approval question
                // reach the browser. A method reference would fall back to the default
                // (non-interactive) and silently skip every approval.
                ChatAnswer answer = chat.streamChat(prepared.turns(), prepared.modelMessage(), stream,
                    prepared.conversationId(), prepared.images(), prepared.modelOverride(),
                    prepared.connectionOverride(), providerKey);
                Long messageId = history.append(prepared.conversationId(), ChatHistoryService.ROLE_ASSISTANT,
                    answer.content(), answer.model(), answer.promptTokens(), answer.completionTokens(),
                    answer.cacheReadTokens(), answer.cacheWriteTokens(), answer.costUsd(), answer.rounds(),
                    null, answer.toolCalls());
                storeGeneratedMedia(prepared.conversationId(), messageId, answer);
                stream.send("done", answerView(prepared.conversationId(), answer, messageId));
                emitter.complete();
            } catch (Exception e) {
                String error = errorMessage(e);
                try {
                    history.append(prepared.conversationId(), ChatHistoryService.ROLE_ASSISTANT,
                        "Error calling model: " + error, settings.currentModel());
                } catch (RuntimeException ignored) {
                    // history persistence must not keep the emitter open
                }
                stream.send("error", Map.of("message", error));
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

    /**
     * Replaces the Markdown content of one stored message — the chat UI opens an
     * editor when an answer is double-clicked.
     */
    @PutMapping("/messages/{id}")
    public ResponseEntity<?> editMessage(@PathVariable Long id,
                                         @RequestBody(required = false) Map<String, String> body) {
        String content = body == null ? null : body.get("content");
        Map<String, Object> updated = history.updateMessageContent(id, content);
        if (updated == null) {
            return ResponseEntity.badRequest().body(Map.of(
                "error", "Unknown message id or empty content."));
        }
        return ResponseEntity.ok(updated);
    }

    /** Downloads a complete conversation as a Markdown file. */
    @GetMapping("/conversations/{id}/markdown")
    public ResponseEntity<?> downloadMarkdown(@PathVariable String id) {
        String markdown = history.conversationMarkdown(id);
        if (markdown == null) {
            return ResponseEntity.notFound().build();
        }
        String title = history.titleOf(id);
        String filename = (title == null || title.isBlank() ? "chat" : title)
            .replaceAll("[^a-zA-Z0-9._-]+", "-").replaceAll("^-+|-+$", "");
        if (filename.isBlank()) {
            filename = "chat";
        }
        return ResponseEntity.ok()
            .contentType(new MediaType("text", "markdown", java.nio.charset.StandardCharsets.UTF_8))
            .header(org.springframework.http.HttpHeaders.CONTENT_DISPOSITION,
                org.springframework.http.ContentDisposition.attachment()
                    .filename(filename + ".md", java.nio.charset.StandardCharsets.UTF_8)
                    .build().toString())
            .body(markdown);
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
     * Resolves or starts the conversation, records the user message (with its
     * attachments) and returns the id plus the previous turns that go into the model
     * context.
     */
    private PreparedChat prepareChat(String requestedId, String message, List<String> attachmentIds,
                                     String modelOverride, Long editMessageId,
                                     String connectionOverride, String providerKey) {
        String conversationId;
        List<ChatHistoryService.ChatTurn> turns;
        if (editMessageId != null) {
            // Editing an earlier user message: drop that message and everything after it,
            // then append the edited text as the current turn.
            ChatHistoryService.TruncatedMessage truncated = history.truncateFromMessage(editMessageId);
            if (truncated == null) {
                throw new IllegalArgumentException("Unknown message id: " + editMessageId);
            }
            conversationId = truncated.conversationId();
            turns = history.turnsForLlm(conversationId);
        } else if (requestedId != null && !requestedId.isBlank() && history.titleOf(requestedId) != null) {
            conversationId = requestedId;
            turns = history.turnsForLlm(requestedId);
        } else {
            conversationId = history.createConversation(message);
            turns = List.of();
        }
        Long userMessageId = history.append(conversationId, ChatHistoryService.ROLE_USER, message, null,
            null, null, null, null, null, null, attachmentIds);
        // The stored content stays the plain message; the model additionally receives the
        // extracted text of the attachments of this turn.
        String modelMessage = ChatService.withAttachments(message,
            history.attachmentTexts(userMessageId));
        // Images are only sent when the model that will answer can actually read them;
        // otherwise the model would reject the request. A per-message model or connection
        // override is checked instead of the active one, so the override decides — and the
        // capability list has to be fetched from the overridden host, not the active one.
        de.aschoerk.assistant.config.AiSettings effective = settings.current();
        if (connectionOverride != null && effective != null) {
            try {
                effective = effective.withConnection(connectionOverride);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(e.getMessage());
            }
        }
        // The capability list is read from the provider, so it needs the key of the
        // connection that will answer — the one the browser sent, not a server-side one.
        if (effective != null && providerKey != null && !providerKey.isBlank()) {
            effective = effective.withApiKey(providerKey.trim());
        }
        String effectiveModel = modelOverride != null ? modelOverride
            : effective != null ? effective.model() : settings.currentModel();
        List<de.aschoerk.assistant.history.AttachmentService.AttachmentImage> images =
            capabilities.supportsImages(effective, effectiveModel)
                ? history.attachmentImages(userMessageId)
                : List.of();
        return new PreparedChat(conversationId, turns, modelMessage, images, modelOverride,
            connectionOverride);
    }

    /** The payload both chat endpoints return/report once the answer is complete. */
    private Map<String, Object> answerView(String conversationId, ChatAnswer answer, Long messageId) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("reply", answer.content());
        out.put("messageId", messageId);
        out.put("conversationId", conversationId);
        out.put("title", history.titleOf(conversationId));
        out.put("model", answer.model());
        out.put("promptTokens", answer.promptTokens());
        out.put("completionTokens", answer.completionTokens());
        out.put("cacheReadTokens", answer.cacheReadTokens());
        out.put("cacheWriteTokens", answer.cacheWriteTokens());
        out.put("costUsd", answer.costUsd());
        out.put("costSource", answer.costSource());
        // Images, audio and video the model produced, as stored attachments.
        out.put("media", history.attachmentsForMessage(messageId));
        // Tool calls the answer made, so the UI can show them after a reload.
        out.put("toolCalls", answer.toolCalls() == null ? List.of() : answer.toolCalls());
        ChatAnswer.RoundStats rs = answer.rounds();
        out.put("requestCount", rs == null ? null : rs.count());
        out.put("lastPromptTokens", rs == null ? null : rs.lastPromptTokens());
        out.put("avgPromptTokens", rs == null ? null : rs.avgPromptTokens());
        out.put("medianPromptTokens", rs == null ? null : rs.medianPromptTokens());
        out.put("maxPromptTokens", rs == null ? null : rs.maxPromptTokens());
        Map<String, Object> conversation = history.conversation(conversationId);
        if (conversation != null) {
            out.put("chatCostUsd", conversation.get("costUsd"));
            out.put("chatPromptTokens", conversation.get("promptTokens"));
            out.put("chatCompletionTokens", conversation.get("completionTokens"));
            out.put("chatCacheReadTokens", conversation.get("cacheReadTokens"));
            out.put("chatRequestCount", conversation.get("requestCount"));
            out.put("chatAvgPromptTokens", conversation.get("avgPromptTokens"));
        }
        return out;
    }

    /**
     * Stores the images, audio clips and videos the model produced as attachments of the
     * answer, so they survive a reload and can be viewed or played in the chat. A storage
     * failure must not lose the answer, so it is only logged.
     */
    private void storeGeneratedMedia(String conversationId, Long messageId, ChatAnswer answer) {
        if (answer.media() == null || answer.media().isEmpty() || messageId == null) {
            return;
        }
        int index = 0;
        for (de.aschoerk.assistant.service.GeneratedMedia media : answer.media()) {
            index++;
            String name = "generated-" + messageId + "-" + index + media.extension();
            try {
                attachments.storeGenerated(name, media.mimeType(), media.bytes(),
                    conversationId, messageId);
            } catch (Exception e) {
                LOG.warn("Could not store generated {}: {}", media.mimeType(), errorMessage(e));
            }
        }
    }

    /**
     * One SSE response. Sends are serialised because the streaming thread, the
     * error handler and the heartbeat all write to the same response; without the
     * lock a long tool call plus a concurrent heartbeat can interleave writes and
     * leave the browser with a truncated chunked body.
     *
     * <p>A tool call can keep the answer silent for a minute or more. Many proxies,
     * port forwarders and browsers drop such an idle response, which surfaces in the
     * browser as {@code TypeError: Error in input stream}. A comment frame every
     * {@code app.sse-heartbeat} seconds keeps the connection open.</p>
     */
    private final class SseStream implements ChatEventListener {

        private final SseEmitter emitter;
        private final ScheduledFuture<?> heartbeat;
        /** Read by {@link #interactive()} on the model thread, written by the emitter callbacks. */
        private volatile boolean closed;

        SseStream(SseEmitter emitter) {
            this.emitter = emitter;
            emitter.onCompletion(() -> stop("completed"));
            emitter.onTimeout(() -> stop("timed out"));
            emitter.onError(error -> stop("client went away: " + errorMessage(error)));
            long periodMillis = heartbeatInterval.toMillis();
            this.heartbeat = periodMillis > 0
                ? heartbeats.scheduleWithFixedDelay(
                    this::keepAlive, periodMillis, periodMillis, TimeUnit.MILLISECONDS)
                : null;
        }

        @Override
        public void onEvent(String event, Map<String, Object> data) {
            send(event, data);
        }

        /**
         * The browser can answer the shell tool's approval question — as long as it is
         * still connected. Once the stream is closed the question would never be shown,
         * so the tools fall back to their default immediately instead of waiting out
         * their timeout.
         */
        @Override
        public boolean interactive() {
            return !closed;
        }

        private synchronized void send(String event, Map<String, Object> data) {
            if (closed) {
                return;
            }
            try {
                sendEvent(emitter, event, data);
            } catch (IOException | IllegalStateException e) {
                // The browser went away; the answer is still persisted when it completes.
                stop("send failed: " + errorMessage(e));
            }
        }

        private synchronized void keepAlive() {
            if (closed) {
                return;
            }
            try {
                emitter.send(SseEmitter.event().comment("keep-alive"));
            } catch (IOException | IllegalStateException e) {
                stop("heartbeat failed: " + errorMessage(e));
            }
        }

        private synchronized void stop(String reason) {
            if (closed) {
                return;
            }
            closed = true;
            if (heartbeat != null) {
                heartbeat.cancel(false);
            }
            if (!"completed".equals(reason)) {
                // Logged so a dropped stream can be diagnosed instead of guessed at.
                LOG.info("Chat stream closed early ({})", reason);
            }
        }
    }

    @SuppressWarnings("null")
    private static void sendEvent(SseEmitter emitter, String event, Map<String, Object> data)
        throws IOException {
        emitter.send(SseEmitter.event().name(event).data(data, MediaType.APPLICATION_JSON));
    }

    private static String errorMessage(Throwable e) {
        String message = e.getMessage();
        return message == null || message.isBlank() ? e.getClass().getSimpleName() : message;
    }

    /** Header values arrive as "" when the client sends the header empty; treat that as absent. */
    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private record PreparedChat(String conversationId, List<ChatHistoryService.ChatTurn> turns,
                                String modelMessage,
                                List<de.aschoerk.assistant.history.AttachmentService.AttachmentImage> images,
                                String modelOverride, String connectionOverride) {
    }
}
