package de.aschoerk.assistant.service;

import de.aschoerk.assistant.config.AiSettings;
import de.aschoerk.assistant.config.AppProperties;
import de.aschoerk.assistant.config.ModelSettings;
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

    /** Attempts per round: a second one only when the server could not parse the tool call. */
    private static final int ROUND_ATTEMPTS = 2;

    /**
     * Appended before the retry of a round whose tool call the server could not parse. The
     * model never saw the failed attempt, so it has to be told what to write differently.
     */
    private static final String TOOL_CALL_RETRY_HINT = "Your previous tool call could not be "
        + "read: its arguments were cut off before the JSON was complete. Make the tool call "
        + "again and write its arguments as one complete, compact JSON object.";

    /** Smallest budget the compaction works with, whatever the model settings say. */
    private static final int MIN_CONTEXT_BUDGET_TOKENS = 2000;

    /**
     * Instructions for the one call that summarizes a span the compaction had to drop, so
     * the model keeps what was said in it instead of losing it.
     */
    private static final String SUMMARY_SYSTEM_PROMPT =
        "You condense the earlier part of a conversation between a user and an assistant "
        + "that no longer fits in the context window. Write a compact summary in the "
        + "language of the conversation: what the user asked for, what was decided or found, "
        + "which files and tools were involved, and what is still open. Keep facts, names, "
        + "paths and numbers. No preamble, no headings, no commentary about the summary.";

    private final LlmSettingsService settings;
    private final ToolRegistry tools;
    private final SystemPromptBuilder prompts;
    private final ResponsesStreamClient streamClient;
    private final ProviderHttp http;
    private final OpenRouterImageClient imageClient;
    private final ToolCallExecutor toolExecutor;
    private final CostEstimator costEstimator;
    private final ModelCapabilityService capabilities;
    private final AppProperties props;
    private final RoundLimitService roundLimit;
    private final LoopNoticeService loopNotice;
    private final SteerService steers;

    public ChatService(LlmSettingsService settings,
                       ModelPricingService pricing,
                       ToolRegistry tools,
                       SystemPromptBuilder prompts,
                       ProviderHttp http,
                       AppProperties props,
                       ModelCapabilityService capabilities,
                       RoundLimitService roundLimit,
                       LoopNoticeService loopNotice,
                       SteerService steers) {
        this.settings = settings;
        this.tools = tools;
        this.prompts = prompts;
        this.capabilities = capabilities;
        this.props = props;
        this.roundLimit = roundLimit;
        this.loopNotice = loopNotice;
        this.steers = steers;
        this.http = http;
        this.streamClient = new ResponsesStreamClient(http, new StreamEventParser(),
            props.getAi().getStreamIdleTimeoutSeconds(), props.getAi().getStreamMaxBufferBytes());
        this.imageClient = new OpenRouterImageClient(http, props.getAi().getImageTimeoutSeconds(),
            props.getAi().getStreamMaxBufferBytes());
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
     * Blocking variant that can send one message to another connection, with the API key
     * the browser holds for it.
     */
    public ChatAnswer chat(List<ChatHistoryService.ChatTurn> history, String message,
                           List<AttachmentService.AttachmentImage> images, String modelOverride,
                           String connectionOverride, String apiKey) {
        return streamChat(history, message, ChatEventListener.NOOP, null, images, modelOverride,
            connectionOverride, apiKey);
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
        return streamChat(history, message, listener, conversationId, images, modelOverride,
            null, null);
    }

    /**
     * Streaming variant that can send this answer to another connection and carries the
     * API key the browser holds for it. The key is used for this answer only and is never
     * stored; {@code null} falls back to the configured {@code app.ai.api-key}.
     */
    public ChatAnswer streamChat(List<ChatHistoryService.ChatTurn> history, String message,
                                 ChatEventListener listener, String conversationId,
                                 List<AttachmentService.AttachmentImage> images,
                                 String modelOverride, String connectionOverride,
                                 String apiKey) {
        AiSettings active = activeSettings(modelOverride, connectionOverride, apiKey);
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
        // change must not alter the bound of a loop that is already running. The model may
        // have its own budget; the installation-wide value is the fallback.
        int maxToolRounds = Math.max(1, active.maxToolRounds(props.getMaxToolRounds()));
        // The per-model layer decides which tools this model may use.
        ModelSettings modelSettings = active.modelSettings();

        List<Map<String, Object>> input = conversationInput(history, message, images);
        // An image-generation model produces pictures natively (OpenRouter) or through the
        // provider's hosted image tool (OpenAI); the produced media is attached to the answer.
        boolean imageGeneration = capabilities.producesImages(active, active.model());
        // OpenRouter serves image-generation models only on its Image API: POST /responses
        // for such a model is answered with HTTP 404 ("…is an image generation model and
        // cannot be used with the chat/completions endpoint. Use the /api/v1/images
        // endpoint instead."). The answer is then one Image-API call, not a chat round.
        if (imageGeneration && http.isOpenRouter(endpoint.baseUrl())) {
            return generateImage(endpoint, active, message, images, events);
        }
        // Image-generation models generally do not support function calling. Offering the
        // chat tools makes OpenRouter reject the request outright ("No endpoints found that
        // support tool use"), so no tools are sent to them.
        List<Map<String, Object>> toolSchemas =
            imageGeneration ? List.of() : tools.schemas(modelSettings);
        String systemPrompt = imageGeneration
            ? prompts.buildForImageGeneration(persona)
            : prompts.build(persona, modelSettings);
        StringBuilder answer = new StringBuilder();
        List<GeneratedMedia> media = new ArrayList<>();
        List<ChatAnswer.ToolCallRecord> toolCallRecords = new ArrayList<>();
        UsageTotals totals = new UsageTotals();
        // The context budget of this answer, read once like the persona and the round limit:
        // the model's window minus the room its answer needs. System prompt and tool schemas
        // are part of every request but are never cut, so only their size is subtracted.
        int contextWindow = modelSettings.maxContextWindow() != null
            ? modelSettings.maxContextWindow()
            : props.getChatHistory().getDefaultContextWindow();
        int reserve = modelSettings.maxOutputTokens() != null
            ? modelSettings.maxOutputTokens()
            : props.getChatHistory().getDefaultReserveTokens();
        int fixedChars = systemPrompt.length() + ContextBudget.estimateChars(toolSchemas);
        ContextBudget budget = new ContextBudget(
            Math.max(MIN_CONTEXT_BUDGET_TOKENS, contextWindow - reserve), fixedChars,
            props.getChatHistory().getCharsPerToken());
        ContextBudget.Summarizer summarizer = summarizer(endpoint, active, totals, budget);
        // Items appended by the most recent round. They are what the model is working on, so
        // the compaction keeps them and cuts into what came before.
        int newestRoundItems = 0;
        boolean toolLimitReached = true;
        int[] fetchCalls = {0};
        int limit = maxToolRounds;
        // The question is asked once per answer: a granted extension must not lead to
        // another question when the extended limit is reached, or a user who keeps
        // answering CONTINUE would never get an answer.
        boolean askedForMoreRounds = false;

        for (int step = 0; step < limit; step++) {
            // Compaction starts above the high-water mark and cuts down to the low-water
            // mark, so between the two the request only grows by appending and the cached
            // prefix stays valid. Everything in "input" at this point comes from earlier
            // rounds; the current round's tool results are only appended after the request.
            int newestRoundFrom = newestRoundItems == 0 ? -1 : input.size() - newestRoundItems;
            ContextBudget.Result compaction = budget.compact(input, newestRoundFrom, summarizer);
            if (compaction.compacted()) {
                LOG.info("Round {}: context compacted from ~{} to ~{} token(s), last step: {}",
                    step + 1, compaction.beforeTokens(), compaction.afterTokens(),
                    compaction.step());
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
            int roundStart = input.size();
            int requestChars = fixedChars + ContextBudget.estimateChars(input);
            StreamRound round = runRound(endpoint, active, input, toolSchemas, events, step,
                systemPrompt, imageGeneration);
            newestRoundItems = input.size() - roundStart;
            // The provider's own count for the request that was just sent corrects the
            // estimate for the next one, which is what makes it hold for code and CJK.
            budget.calibrate(requestChars, round.promptTokens);
            logCacheShare(step + 1, round);
            totals.add(round);
            answer.append(round.text);
            media.addAll(round.media);

            // The reasoning of this round repeated itself. Whether the model is told is the
            // user's call; a granted notice goes into the steer queue, so it reaches the
            // model the same way a steer does and needs no replay logic of its own.
            LoopDetector.Finding loop = round.loop.finding();
            if (loop != null && loopNotice.askToNotify(events, loop)) {
                String notice = LoopNoticeService.noticeText(loop);
                steers.steer(conversationId, notice);
                LOG.info("Loop notice queued for round {}: {}", step + 1, Texts.abbreviate(notice));
            }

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
                newestRoundItems = input.size() - roundStart;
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
                // An item with nothing to replay is dropped: llama-server rejects a
                // reasoning item whose content array is empty, and it sends one as the
                // first, still in_progress version of every reasoning item.
                if (ConversationItems.replayableReasoning(reasoning)) {
                    input.add(ConversationItems.reasoningItem(reasoning));
                }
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
                toolExecutor.execute(call, input, events, fetchCalls, conversationId,
                    toolCallRecords, modelSettings);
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
            input.add(ConversationItems.userMessageItem(
                "Stop using tools. Summarize what you found and answer the question now.", List.of()));
            // The final round is a request of its own, so it is compacted as well. The tool
            // results of the last round stay whole: they are what the model must summarize.
            int newestRoundFrom = newestRoundItems == 0
                ? -1 : input.size() - 1 - newestRoundItems;
            ContextBudget.Result compaction = budget.compact(input, newestRoundFrom, summarizer);
            if (compaction.compacted()) {
                LOG.info("Final round: context compacted from ~{} to ~{} token(s), last step: {}",
                    compaction.beforeTokens(), compaction.afterTokens(), compaction.step());
            }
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
     * Logs how much of the prompt the provider served from its cache. A compaction shows up
     * here as one round with a near-zero share that recovers on the next one; a share that
     * stays near zero while the prompt is large means the cadence is wrong — the band
     * between the marks is too narrow, or something ahead of the cut changes between
     * requests.
     */
    private static void logCacheShare(int roundNumber, StreamRound round) {
        if (round.promptTokens == null || round.promptTokens <= 0) {
            return;
        }
        int cached = round.cacheReadTokens == null ? 0 : round.cacheReadTokens;
        LOG.info("Round {}: {} prompt token(s), {} from the cache ({}%)", roundNumber,
            round.promptTokens, cached, Math.round(100.0 * cached / round.promptTokens));
    }

    /**
     * The summarizer the compaction uses when it has to drop whole turns: one tool-less
     * round over the dropped span, so the model keeps the gist of what was said in it. The
     * transcript is capped at half the budget, so the call itself always fits; a call that
     * fails costs the summary, not the answer.
     */
    private ContextBudget.Summarizer summarizer(ProviderEndpoint endpoint, AiSettings active,
                                                UsageTotals totals, ContextBudget budget) {
        return dropped -> {
            String transcript = ContextBudget.transcript(dropped);
            if (transcript.isBlank()) {
                return null;
            }
            int cap = budget.summaryInputChars();
            if (transcript.length() > cap) {
                transcript = ContextBudget.headAndTail(transcript, cap);
            }
            StreamRound round = new StreamRound();
            try {
                streamClient.post(endpoint, active,
                    List.of(ConversationItems.userMessageItem(transcript, List.of())),
                    List.of(), round, ChatEventListener.NOOP, 0, SUMMARY_SYSTEM_PROMPT);
            } catch (RuntimeException e) {
                LOG.warn("Compaction: the summary call failed ({}), the span is dropped "
                    + "without a summary", Texts.abbreviate(Texts.rootMessage(e), 200));
                return null;
            }
            totals.addAuxiliary(round);
            String summary = round.text.toString().trim();
            LOG.info("Compaction: summarized {} char(s) of dropped history into {} char(s)",
                transcript.length(), summary.length());
            return summary.isEmpty() ? null : summary;
        };
    }

    /**
     * The settings to use for one answer: the active connection, or the one requested for
     * this message, with the requested model and the API key the browser sent. An unknown
     * model is rejected instead of being sent to the provider, so a typo cannot silently
     * switch to a model the user never configured.
     */
    private AiSettings activeSettings(String modelOverride, String connectionOverride,
                                      String apiKey) {
        AiSettings active = settings.current();
        if (Texts.hasText(connectionOverride)) {
            try {
                active = active.withConnection(connectionOverride.trim());
            } catch (IllegalArgumentException e) {
                throw new IllegalStateException(e.getMessage());
            }
        }
        if (Texts.hasText(modelOverride)) {
            String candidate = modelOverride.trim();
            if (!active.availableModels().contains(candidate)) {
                throw new IllegalStateException("Model '" + candidate
                    + "' is not in the list of available models.");
            }
            active = active.withModel(candidate);
        }
        if (Texts.hasText(apiKey)) {
            active = active.withApiKey(apiKey.trim());
        }
        return active;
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
                    // A typed message item: llama-server cannot determine the type of an
                    // item that carries only role and content, and refuses the whole
                    // request with "Cannot determine type of 'item'".
                    input.add(ConversationItems.assistantTextItem(content));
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

    /**
     * One answer from an OpenRouter image-generation model: the message text is the prompt
     * and the attached images are the reference images, sent to {@code POST /api/v1/images}.
     * The answer carries the picture(s) and no text — the image is the answer.
     */
    private ChatAnswer generateImage(ProviderEndpoint endpoint, AiSettings active, String message,
                                     List<AttachmentService.AttachmentImage> images,
                                     ChatEventListener events) {
        String prompt = message == null ? "" : message.trim();
        if (prompt.isEmpty()) {
            throw new IllegalStateException("An image-generation model needs a description of "
                + "the picture in the message text; attached files alone are not a prompt.");
        }
        OpenRouterImageClient.Result result =
            imageClient.generate(endpoint, active, prompt, images, events);
        String costSource = result.cost() != null ? ChatAnswer.COST_PROVIDER : null;
        return new ChatAnswer("", active.model(), result.promptTokens(), result.completionTokens(),
            result.cost(), null, null, costSource, null, List.copyOf(result.media()));
    }

    /**
     * Sends one round and logs its outcome.
     *
     * <p>A round whose tool call the model server could not parse is sent once more:
     * llama-server truncates such a call at the output or context limit, either answering
     * the request with HTTP 500 or reporting it as completed with the broken call in it.
     * The truncation is not reproducible often enough to give up after the first one, and
     * a round that produced no answer text has shown the user nothing a retry could
     * duplicate.</p>
     */
    private StreamRound runRound(ProviderEndpoint endpoint, AiSettings active,
                                 List<Map<String, Object>> input,
                                 List<Map<String, Object>> toolSchemas,
                                 ChatEventListener events, int step, String systemPrompt,
                                 boolean imageGeneration) {
        long roundStart = System.nanoTime();
        StreamRound round = new StreamRound();
        for (int attempt = 1; ; attempt++) {
            RuntimeException refusal = null;
            try {
                streamClient.post(endpoint, active, input, toolSchemas, round, events, step,
                    systemPrompt, imageGeneration);
            } catch (RuntimeException e) {
                if (!MalformedToolCalls.reportedBy(e)) {
                    throw e;
                }
                refusal = e;
            }
            // A round the server accepted can still carry a tool call whose arguments were
            // cut off mid-JSON: llama-server then reports the response as completed and
            // hands the broken call back instead of failing the request.
            ToolCallDraft unreadable = refusal == null
                ? MalformedToolCalls.unreadableCall(round) : null;
            if (refusal == null && unreadable == null) {
                break;
            }
            // Text was streamed to the UI as it arrived and cannot be taken back; tool
            // calls and media are only committed by the caller after this method returns.
            boolean retryable = refusal != null
                ? nothingStreamed(round)
                : round.text.isEmpty();
            if (attempt >= ROUND_ATTEMPTS || !retryable) {
                throw new IllegalStateException(refusal != null
                    ? MalformedToolCalls.explanation(active.baseUrl(), refusal)
                    : MalformedToolCalls.truncatedExplanation(active.baseUrl(), unreadable),
                    refusal);
            }
            LOG.warn("Round {}: the model server could not parse the tool call it generated "
                    + "({}) — retrying the round once.",
                step + 1, refusal != null
                    ? Texts.abbreviate(Texts.rootMessage(refusal), 300)
                    : MalformedToolCalls.describe(unreadable));
            input.add(ConversationItems.userMessageItem(TOOL_CALL_RETRY_HINT, List.of()));
            round = new StreamRound();
        }
        LOG.info("Stream round {}: {} chunk(s), status={}, {} answer char(s), "
                + "{} tool call(s), {} media item(s) ({} ms)",
            step + 1, round.chunks, round.finishReason, round.text.length(),
            round.toolCalls.size(), round.media.size(), Texts.elapsedMillis(roundStart));
        return round;
    }

    /** True while a failed round produced nothing at all, so re-sending it duplicates nothing. */
    private static boolean nothingStreamed(StreamRound round) {
        return !round.receivedAny && round.text.isEmpty() && round.toolCalls.isEmpty();
    }
}
