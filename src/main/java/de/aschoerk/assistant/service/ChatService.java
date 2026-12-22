package de.aschoerk.assistant.service;

import de.aschoerk.assistant.config.AiSettings;
import de.aschoerk.assistant.config.AppProperties;
import de.aschoerk.assistant.history.AttachmentService;
import de.aschoerk.assistant.history.ChatHistoryService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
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

    private final LlmSettingsService settings;
    private final ToolRegistry tools;
    private final SystemPromptBuilder prompts;
    private final ResponsesStreamClient streamClient;
    private final ToolCallExecutor toolExecutor;
    private final CostEstimator costEstimator;
    private final ModelCapabilityService capabilities;
    private final AppProperties props;
    private final RoundLimitService roundLimit;
    private final SteerService steers;

    public ChatService(LlmSettingsService settings,
                       ModelPricingService pricing,
                       ToolRegistry tools,
                       SystemPromptBuilder prompts,
                       ProviderHttp http,
                       AppProperties props,
                       ModelCapabilityService capabilities,
                       RoundLimitService roundLimit,
                       SteerService steers) {
        this.settings = settings;
        this.tools = tools;
        this.prompts = prompts;
        this.capabilities = capabilities;
        this.props = props;
        this.roundLimit = roundLimit;
        this.steers = steers;
        this.streamClient = new ResponsesStreamClient(http, new StreamEventParser(),
            props.getAi().getStreamIdleTimeoutSeconds(), props.getAi().getStreamMaxBufferBytes());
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
     * Blocking variant with a per-message model override, so a single message can be sent
     * to another model (e.g. an image-generation model) without changing the active one.
     */
    public ChatAnswer chat(List<ChatHistoryService.ChatTurn> history, String message,
                           List<AttachmentService.AttachmentImage> images, String modelOverride) {
        return streamChat(history, message, ChatEventListener.NOOP, null, images, modelOverride);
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
        return streamChat(history, message, listener, conversationId, images, null);
    }

    /**
     * Streaming variant with a per-message model override. The override only applies to
     * this answer; the persisted active model is left untouched. It must be one of the
     * models offered by the settings page.
     */
    public ChatAnswer streamChat(List<ChatHistoryService.ChatTurn> history, String message,
                                 ChatEventListener listener, String conversationId,
                                 List<AttachmentService.AttachmentImage> images,
                                 String modelOverride) {
        AiSettings active = activeSettings(modelOverride);
        ProviderEndpoint endpoint = ProviderEndpoint.resolve(active.baseUrl());
        String validation = settings.validate(active);
        if (validation != null) {
            throw new IllegalStateException(validation);
        }
        ChatEventListener events = listener == null ? ChatEventListener.NOOP : listener;

        // Read the persona once per answer: the prompt is rebuilt on every stream round, so
        // a mid-answer edit of the file must not change the instructions between rounds.
        String persona = prompts.loadPersona();
        // Read the round limit once per answer, like the persona: a mid-answer settings
        // change must not alter the bound of a loop that is already running.
        int maxToolRounds = Math.max(1, props.getMaxToolRounds());

        List<Map<String, Object>> input = conversationInput(history, message, images);
        // An image-generation model produces pictures natively (OpenRouter) or through the
        // provider's hosted image tool (OpenAI); the produced media is attached to the answer.
        boolean imageGeneration = capabilities.producesImages(active, active.model());
        // Image-generation models generally do not support function calling. Offering the
        // chat tools makes OpenRouter reject the request outright ("No endpoints found that
        // support tool use"), so no tools are sent to them.
        List<Map<String, Object>> toolSchemas = imageGeneration ? List.of() : tools.schemas();
        String systemPrompt = imageGeneration
            ? prompts.buildForImageGeneration(persona)
            : prompts.build(persona);
        StringBuilder answer = new StringBuilder();
        List<GeneratedMedia> media = new ArrayList<>();
        List<ChatAnswer.ToolCallRecord> toolCallRecords = new ArrayList<>();
        UsageTotals totals = new UsageTotals();
        boolean toolLimitReached = true;
        int[] fetchCalls = {0};
        int limit = maxToolRounds;
        // The question is asked once per answer: a granted extension must not lead to
        // another question when the extended limit is reached, or a user who keeps
        // answering CONTINUE would never get an answer.
        boolean askedForMoreRounds = false;

        for (int step = 0; step < limit; step++) {
            // Everything in "input" at this point comes from earlier rounds; the current
            // round's tool results are only appended after the request. Shrink the old
            // outputs so the model can still act on what it just fetched.
            int elided = ConversationItems.elidePreviousToolOutputs(input);
            if (elided > 0) {
                LOG.info("Round {}: elided {} char(s) from earlier tool outputs", step + 1, elided);
            }
            // A steer that arrived while the previous round was streaming is read before
            // this round starts, so the model answers it instead of finishing its old plan.
            String pendingSteer = steers.drain(conversationId);
            if (pendingSteer != null) {
                input.add(ConversationItems.userMessageItem(pendingSteer, List.of()));
                Map<String, Object> steerEvent = new LinkedHashMap<>();
                steerEvent.put("text", pendingSteer);
                steerEvent.put("skipped", 0);
                events.onEvent("steer", steerEvent);
                LOG.info("Steer applied before round {}: {}", step + 1,
                    Texts.abbreviate(pendingSteer));
            }
            StreamRound round = runRound(endpoint, active, input, toolSchemas, events, step,
                systemPrompt, imageGeneration);
            totals.add(round);
            answer.append(round.text);
            media.addAll(round.media);

            if (round.toolCalls.isEmpty()) {
                // A steer that arrived while the model was writing its answer still has to
                // be read: it gets one more round instead of being dropped.
                String lateSteer = steers.drain(conversationId);
                if (lateSteer == null || step + 1 >= limit) {
                    if (lateSteer != null) {
                        // No round left to read it in: keep it for the next message.
                        steers.steer(conversationId, lateSteer);
                    }
                    toolLimitReached = false;
                    break;
                }
                if (!round.text.isEmpty()) {
                    // The text the model already wrote stays in the conversation, so it
                    // knows what the steer is a reaction to.
                    input.add(ConversationItems.assistantTextItem(round.text.toString()));
                }
                input.add(ConversationItems.userMessageItem(lateSteer, List.of()));
                Map<String, Object> lateEvent = new LinkedHashMap<>();
                lateEvent.put("text", lateSteer);
                lateEvent.put("skipped", 0);
                events.onEvent("steer", lateEvent);
                LOG.info("Steer applied after the answer of round {}: {}", step + 1,
                    Texts.abbreviate(lateSteer));
                continue;
            }
            // The reasoning of this round is replayed ahead of its tool calls, so the next
            // round knows why the model asked for them instead of deriving its plan again.
            for (Map<String, Object> reasoning : round.reasoningItems.values()) {
                input.add(ConversationItems.reasoningItem(reasoning));
            }
            if (!round.text.isEmpty()) {
                // Keep the intermediate text in the conversation replayed to the model.
                input.add(ConversationItems.assistantTextItem(round.text.toString()));
            }
            List<ToolCallDraft> calls = new ArrayList<>(round.toolCalls.values());
            for (int i = 0; i < calls.size(); i++) {
                ToolCallDraft call = calls.get(i);
                // A function call and its output belong together, in that order.
                input.add(ConversationItems.functionCallItem(call));
                // A steer the user sent while this answer was running cuts the round short:
                // the remaining calls are answered as skipped and the next round reads the
                // steer instead of the plan the model made before it.
                String steer = steers.drain(conversationId);
                if (steer != null) {
                    for (int j = i; j < calls.size(); j++) {
                        ToolCallDraft skipped = calls.get(j);
                        if (j > i) {
                            input.add(ConversationItems.functionCallItem(skipped));
                        }
                        input.add(ConversationItems.skippedCallOutput(skipped, steer));
                    }
                    input.add(ConversationItems.userMessageItem(steer, List.of()));
                    Map<String, Object> steerEvent = new LinkedHashMap<>();
                    steerEvent.put("text", steer);
                    steerEvent.put("skipped", calls.size() - i);
                    events.onEvent("steer", steerEvent);
                    LOG.info("Steer applied after {} of {} call(s): {}", i, calls.size(),
                        Texts.abbreviate(steer));
                    break;
                }
                toolExecutor.execute(call, input, events, fetchCalls, conversationId, toolCallRecords);
            }
            if (step + 1 == limit && toolLimitReached && !askedForMoreRounds) {
                // The limit is used up and the model still wants tools. In the chat UI the
                // user is asked whether it may keep going; without an interactive listener
                // or without an answer this returns 0 and the loop ends below.
                askedForMoreRounds = true;
                int extra = roundLimit.askForMoreRounds(events, step + 1, limit);
                if (extra > 0) {
                    limit += extra;
                    LOG.info("Round limit raised to {} ({} more round(s) allowed)", limit, extra);
                }
            }
        }

        if (toolLimitReached) {
            // The model kept asking for tools until the round limit. Withhold the tools
            // and ask once more so it has to summarize what it found instead of failing.
            LOG.info("Tool round limit ({}) reached, asking for a final answer without tools",
                limit);
            input.add(Map.of("role", "user", "content",
                "Stop using tools. Summarize what you found and answer the question now."));
            StreamRound finalRound = runRound(endpoint, active, input, List.of(), events,
                limit, systemPrompt, imageGeneration);
            totals.add(finalRound);
            answer.append(finalRound.text);
            media.addAll(finalRound.media);
        }

        if (answer.isEmpty() && media.isEmpty()) {
            // Reasoning models can spend the whole output budget on their chain of thought.
            // An empty bubble would look like a hang, so say what happened instead.
            throw new IllegalStateException(toolLimitReached
                ? "The model kept calling tools for " + limit + " rounds and never "
                    + "produced an answer, even after being asked to summarize. Try a more "
                    + "specific request or a different model."
                : "The model finished without any answer text (reasoning only). It probably "
                    + "hit its output token limit — try a shorter request or a different model.");
        }

        CostEstimator.CostEstimate cost = costEstimator.estimate(active, totals);
        return new ChatAnswer(answer.toString(), active.model(), totals.prompt, totals.completion,
            cost.amount(), totals.cacheRead, totals.cacheWrite, cost.source(), totals.roundStats(),
            List.copyOf(media), List.copyOf(toolCallRecords));
    }

    /**
     * The settings to use for one answer: the active ones, or a copy with the requested
     * per-message model. An unknown model is rejected instead of being sent to the
     * provider, so a typo cannot silently switch to a model the user never configured.
     */
    private AiSettings activeSettings(String modelOverride) {
        AiSettings active = settings.current();
        if (!Texts.hasText(modelOverride)) {
            return active;
        }
        String candidate = modelOverride.trim();
        if (!settings.availableModels().contains(candidate)) {
            throw new IllegalStateException("Model '" + candidate
                + "' is not in the list of available models.");
        }
        return active.withModel(candidate);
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
                    // Replay the tool calls and their results of this earlier answer, so
                    // the model sees what it already looked up instead of calling the
                    // tools again (the Responses equivalent of Anthropic's
                    // tool_use/tool_result history blocks).
                    if (turn.toolCalls() != null) {
                        for (ChatAnswer.ToolCallRecord call : turn.toolCalls()) {
                            input.add(ConversationItems.functionCallItem(call));
                            input.add(ConversationItems.functionCallOutputItem(call));
                        }
                    }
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
                                 ChatEventListener events, int step, String systemPrompt,
                                 boolean imageGeneration) {
        StreamRound round = new StreamRound();
        long roundStart = System.nanoTime();
        streamClient.post(endpoint, active, input, toolSchemas, round, events, step, systemPrompt,
            imageGeneration);
        LOG.info("Stream round {}: {} chunk(s), status={}, {} answer char(s), "
                + "{} tool call(s), {} media item(s) ({} ms)",
            step + 1, round.chunks, round.finishReason, round.text.length(),
            round.toolCalls.size(), round.media.size(), Texts.elapsedMillis(roundStart));
        return round;
    }
}
