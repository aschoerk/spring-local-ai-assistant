package de.aschoerk.assistant.service;

import de.aschoerk.assistant.config.AiSettings;
import de.aschoerk.assistant.config.AppProperties;
import de.aschoerk.assistant.history.AttachmentService;
import de.aschoerk.assistant.history.ChatHistoryService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The chat/tool loop: streams Responses-API rounds, executes the tools the model asks
 * for, and accounts token usage and cost.
 *
 * <p>All model traffic goes through the OpenAI-compatible <em>Responses</em> API
 * ({@code POST /v1/responses}); the older chat-completions protocol is not used.</p>
 *
 * <p>The heavy lifting is delegated: {@link ResponsesStreamClient} sends and reads one
 * round, {@link StreamEventParser} decodes its events, {@link ToolCallExecutor} runs the
 * tools, {@link ConversationItems} builds the {@code input[]} items and
 * {@link CostEstimator} prices the answer.</p>
 */
@Service
public class ChatService {

    private static final Logger LOG = LoggerFactory.getLogger(ChatService.class);

    /** Safety net: at most this many model rounds (tool calls included) per answer. */
    private static final int MAX_STREAM_STEPS = 12;

    private final LlmSettingsService settings;
    private final ToolRegistry tools;
    private final SystemPromptBuilder prompts;
    private final ResponsesStreamClient streamClient;
    private final ToolCallExecutor toolExecutor;
    private final CostEstimator costEstimator;

    public ChatService(LlmSettingsService settings,
                       ModelPricingService pricing,
                       ToolRegistry tools,
                       SystemPromptBuilder prompts,
                       ProviderHttp http,
                       AppProperties props) {
        this.settings = settings;
        this.tools = tools;
        this.prompts = prompts;
        this.streamClient = new ResponsesStreamClient(http, new StreamEventParser(),
            props.getAi().getStreamIdleTimeoutSeconds());
        this.toolExecutor = new ToolCallExecutor(tools);
        this.costEstimator = new CostEstimator(pricing);
    }

    public ChatAnswer chat(String message) {
        return chat(List.of(), message);
    }

    /**
     * Blocking variant of {@link #streamChat} for API clients that do not consume events.
     * It uses the same single implementation so that token usage, prompt-cache discounts
     * and tool rounds are accounted identically on both endpoints.
     */
    public ChatAnswer chat(List<ChatHistoryService.ChatTurn> history, String message) {
        return streamChat(history, message, ChatEventListener.NOOP);
    }

    /** Blocking variant that also sends the images of the current message. */
    public ChatAnswer chat(List<ChatHistoryService.ChatTurn> history, String message,
                           List<AttachmentService.AttachmentImage> images) {
        return streamChat(history, message, ChatEventListener.NOOP, null, images);
    }

    /**
     * Streams an answer while executing the tools the model asks for. The method blocks
     * until the answer is complete and reports progress through {@code listener}:
     * reasoning text ({@code thinking}), answer text ({@code delta}) and tool activity
     * ({@code tool-call} / {@code tool-result}).
     *
     * <p>Tool execution is driven here rather than by a framework client: the Responses
     * stream reports function calls as its own items, and each one has to be answered
     * with a matching {@code function_call_output} before the next round.</p>
     */
    public ChatAnswer streamChat(List<ChatHistoryService.ChatTurn> history, String message,
                                 ChatEventListener listener) {
        return streamChat(history, message, listener, null, List.of());
    }

    /**
     * Streaming variant that also knows the conversation id, so the attachment tools can
     * list and read the files of the current chat.
     */
    public ChatAnswer streamChat(List<ChatHistoryService.ChatTurn> history, String message,
                                 ChatEventListener listener, String conversationId) {
        return streamChat(history, message, listener, conversationId, List.of());
    }

    /**
     * Streaming variant that additionally sends the images attached to the current
     * message as multimodal {@code input_image} parts, so a vision-capable model can
     * actually see them.
     */
    public ChatAnswer streamChat(List<ChatHistoryService.ChatTurn> history, String message,
                                 ChatEventListener listener, String conversationId,
                                 List<AttachmentService.AttachmentImage> images) {
        AiSettings active = settings.current();
        ProviderEndpoint endpoint = ProviderEndpoint.resolve(active.baseUrl());
        String validation = settings.validate(active);
        if (validation != null) {
            throw new IllegalStateException(validation);
        }
        ChatEventListener events = listener == null ? ChatEventListener.NOOP : listener;

        // Read the persona once per answer: the prompt is rebuilt on every stream round, so
        // a mid-answer edit of the file must not change the instructions between rounds.
        String persona = prompts.loadPersona();
        String systemPrompt = prompts.build(persona);

        List<Map<String, Object>> input = conversationInput(history, message, images);
        List<Map<String, Object>> toolSchemas = tools.schemas();
        StringBuilder answer = new StringBuilder();
        UsageTotals totals = new UsageTotals();
        boolean toolLimitReached = true;
        int[] fetchCalls = {0};

        for (int step = 0; step < MAX_STREAM_STEPS; step++) {
            // Everything in "input" at this point comes from earlier rounds; the current
            // round's tool results are only appended after the request. Shrink the old
            // outputs so the model can still act on what it just fetched.
            int elided = ConversationItems.elidePreviousToolOutputs(input);
            if (elided > 0) {
                LOG.info("Round {}: elided {} char(s) from earlier tool outputs", step + 1, elided);
            }
            StreamRound round = runRound(endpoint, active, input, toolSchemas, events, step, systemPrompt);
            totals.add(round);
            answer.append(round.text);

            if (round.toolCalls.isEmpty()) {
                toolLimitReached = false;
                break;
            }
            if (!round.text.isEmpty()) {
                // Keep the intermediate text in the conversation replayed to the model.
                input.add(ConversationItems.assistantTextItem(round.text.toString()));
            }
            for (ToolCallDraft call : round.toolCalls.values()) {
                // A function call and its output belong together, in that order.
                input.add(ConversationItems.functionCallItem(call));
                toolExecutor.execute(call, input, events, fetchCalls, conversationId);
            }
        }

        if (toolLimitReached) {
            // The model kept asking for tools until the round limit. Withhold the tools
            // and ask once more so it has to summarize what it found instead of failing.
            LOG.info("Tool round limit ({}) reached, asking for a final answer without tools",
                MAX_STREAM_STEPS);
            input.add(Map.of("role", "user", "content",
                "Stop using tools. Summarize what you found and answer the question now."));
            StreamRound finalRound = runRound(endpoint, active, input, List.of(), events,
                MAX_STREAM_STEPS, systemPrompt);
            totals.add(finalRound);
            answer.append(finalRound.text);
        }

        if (answer.isEmpty()) {
            // Reasoning models can spend the whole output budget on their chain of thought.
            // An empty bubble would look like a hang, so say what happened instead.
            throw new IllegalStateException(toolLimitReached
                ? "The model kept calling tools for " + MAX_STREAM_STEPS + " rounds and never "
                    + "produced an answer, even after being asked to summarize. Try a more "
                    + "specific request or a different model."
                : "The model finished without any answer text (reasoning only). It probably "
                    + "hit its output token limit — try a shorter request or a different model.");
        }

        CostEstimator.CostEstimate cost = costEstimator.estimate(active, totals);
        return new ChatAnswer(answer.toString(), active.model(), totals.prompt, totals.completion,
            cost.amount(), totals.cacheRead, totals.cacheWrite, cost.source(), totals.roundStats());
    }

    /** Builds the {@code input[]} array from the history plus the new user message. */
    private static List<Map<String, Object>> conversationInput(
            List<ChatHistoryService.ChatTurn> history, String message,
            List<AttachmentService.AttachmentImage> images) {
        List<Map<String, Object>> input = new ArrayList<>();
        if (history != null) {
            for (ChatHistoryService.ChatTurn turn : history) {
                if (turn.content() == null || turn.content().isBlank()) {
                    continue;
                }
                String content = withAttachments(turn.content(), turn.attachments());
                if (turn.isUser()) {
                    input.add(ConversationItems.userMessageItem(content, turn.images()));
                } else {
                    input.add(Map.of("role", "assistant", "content", content));
                }
            }
        }
        input.add(ConversationItems.userMessageItem(message, images));
        return input;
    }

    /**
     * Appends the extracted text of a turn's attachments to its content, so the model
     * sees the file contents inline. Binary attachments without text are named only.
     */
    public static String withAttachments(String content, List<AttachmentService.AttachmentText> attachments) {
        if (attachments == null || attachments.isEmpty()) {
            return content;
        }
        StringBuilder out = new StringBuilder(content);
        for (AttachmentService.AttachmentText a : attachments) {
            out.append("\n\n--- Attachment: ").append(a.filename())
                .append(" (").append(a.mimeType()).append(") ---\n");
            if (a.text() == null || a.text().isBlank()) {
                out.append("(binary file, contents not shown)");
            } else {
                out.append(a.text());
            }
        }
        return out.toString();
    }

    /** Sends one round and logs its outcome. */
    private StreamRound runRound(ProviderEndpoint endpoint, AiSettings active,
                                 List<Map<String, Object>> input,
                                 List<Map<String, Object>> toolSchemas,
                                 ChatEventListener events, int step, String systemPrompt) {
        StreamRound round = new StreamRound();
        long roundStart = System.nanoTime();
        streamClient.post(endpoint, active, input, toolSchemas, round, events, step, systemPrompt);
        LOG.info("Stream round {}: {} chunk(s), status={}, {} answer char(s), "
                + "{} tool call(s) ({} ms)",
            step + 1, round.chunks, round.finishReason, round.text.length(),
            round.toolCalls.size(), Texts.elapsedMillis(roundStart));
        return round;
    }
}
