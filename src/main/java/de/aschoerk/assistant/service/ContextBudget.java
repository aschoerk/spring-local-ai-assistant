package de.aschoerk.assistant.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * Keeps one request inside the model's context window, and does it in a way that leaves
 * the request prefix alone for as long as possible.
 *
 * <p>Two marks decide when: compaction starts above {@link #HIGH_WATER} of the budget and
 * cuts down to {@link #LOW_WATER} in one step. Between the marks a request only grows by
 * appending, so its prefix stays byte-identical and the provider's prompt cache keeps
 * hitting. A budget held at the limit would push one turn out on every request and lose
 * the cache every time.</p>
 *
 * <p>What is given up, in this order, each step only while the usage is still above the
 * low-water mark: tool outputs of earlier rounds (oldest first, cut down to a stub),
 * replayed reasoning of earlier rounds, assistant text of earlier turns, whole turns from
 * the front, and finally a summary standing in for the dropped span. The newest round's
 * items are never touched: they are what the model is working on.</p>
 *
 * <p>Cut rules, because a malformed request costs more than a cache miss: a
 * {@code function_call} is never separated from its {@code function_call_output} (turns
 * are cut at user-message boundaries, and a call and its output always live in the same
 * turn), the first message stays a user message, and the system prompt and the tool
 * schemas are not part of the list at all — their size is passed in as
 * {@code fixedChars} and only subtracted from the budget.</p>
 *
 * <p>The token count is an estimate: characters divided by a chars-per-token ratio that
 * starts at {@link #DEFAULT_CHARS_PER_TOKEN} and is corrected against the
 * {@code promptTokens} the provider reported for the request that was just sent
 * ({@link #calibrate(int, int)}). That self-corrects for code and CJK, where a flat
 * four-characters-per-token guess is off by a factor of two.</p>
 */
final class ContextBudget {

    /** Compaction starts above this share of the budget. */
    static final double HIGH_WATER = 0.85;

    /** ...and cuts down to this share, so the next compaction is a whole band away. */
    static final double LOW_WATER = 0.50;

    /** Chars per token assumed before the provider has reported a real count. */
    static final double DEFAULT_CHARS_PER_TOKEN = 4.0;

    /** Bounds for the calibrated ratio; outside these the measurement is not a measurement. */
    private static final double MIN_CHARS_PER_TOKEN = 1.5;
    private static final double MAX_CHARS_PER_TOKEN = 12.0;

    /** Token cost assumed for one image part; its base64 length says nothing about it. */
    private static final int IMAGE_TOKENS = 1000;

    /** Per-item framing cost (type, role, call ids). */
    private static final int ITEM_OVERHEAD_TOKENS = 4;

    /**
     * Tool outputs are cut to these sizes in turn, oldest output first, until the usage is
     * below the low-water mark. The last level leaves only the note that something was cut.
     */
    private static final int[] TOOL_OUTPUT_KEEP_LEVELS = {8000, 2000, 500, 0};

    /**
     * Outputs shorter than this are never cut. Cutting them frees nothing worth the loss,
     * and it would cost the model results it can still use while whole turns are dropped.
     */
    private static final int MIN_TOOL_OUTPUT_CUT_CHARS = 1000;

    /** Prefix of the message that stands in for a dropped span. */
    static final String SUMMARY_PREFIX =
        "[Summary of the earlier conversation, dropped to fit the context window]\n";

    /**
     * One compaction event. {@code step} names the last step that had to be taken, or is
     * empty when nothing was cut.
     */
    record Result(boolean compacted, int beforeTokens, int afterTokens, String step) {
        static final Result NONE = new Result(false, 0, 0, "");
    }

    /** Produces the text that stands in for a dropped span. */
    interface Summarizer {
        /** @return the summary, or {@code null} when none could be produced. */
        String summarize(List<Map<String, Object>> dropped);
    }

    private final int budgetTokens;
    private final int fixedChars;
    private double charsPerToken;

    /**
     * @param budgetTokens the room the request may use, in tokens
     * @param fixedChars   characters of the parts that are never cut (system prompt, tool
     *                     schemas); they are subtracted from the budget
     * @param charsPerToken the ratio to start with
     */
    ContextBudget(int budgetTokens, int fixedChars, double charsPerToken) {
        this.budgetTokens = Math.max(1, budgetTokens);
        this.fixedChars = Math.max(0, fixedChars);
        this.charsPerToken = clampRatio(charsPerToken);
    }

    // ------------------------------------------------------------------ measuring

    /** Estimated tokens of the whole request: the fixed parts plus the item list. */
    int usageTokens(List<Map<String, Object>> input) {
        return fixedTokens() + estimateTokens(input, charsPerToken);
    }

    int budgetTokens() {
        return budgetTokens;
    }

    double charsPerToken() {
        return charsPerToken;
    }

    /** Tokens the system prompt and the tool schemas take, at the current ratio. */
    int fixedTokens() {
        return tokensForChars(fixedChars, charsPerToken);
    }

    static int tokensForChars(int chars, double charsPerToken) {
        return chars <= 0 ? 0 : (int) Math.ceil(chars / clampRatio(charsPerToken));
    }

    /** Estimated tokens of one item list, without the fixed parts. */
    static int estimateTokens(List<Map<String, Object>> items, double charsPerToken) {
        double ratio = clampRatio(charsPerToken);
        int tokens = 0;
        for (Map<String, Object> item : items) {
            tokens += ITEM_OVERHEAD_TOKENS + nodeTokens(item, ratio);
        }
        return tokens;
    }

    /** Characters of one item list, for the calibration against the provider's count. */
    static int estimateChars(List<Map<String, Object>> items) {
        int chars = 0;
        for (Map<String, Object> item : items) {
            chars += nodeChars(item);
        }
        return chars;
    }

    private static int nodeTokens(Object node, double charsPerToken) {
        if (node instanceof String text) {
            return (int) Math.ceil(text.length() / charsPerToken);
        }
        if (node instanceof Map<?, ?> map) {
            if ("input_image".equals(map.get("type"))) {
                return IMAGE_TOKENS;
            }
            int tokens = 0;
            for (Object value : map.values()) {
                tokens += nodeTokens(value, charsPerToken);
            }
            return tokens;
        }
        if (node instanceof List<?> list) {
            int tokens = 0;
            for (Object value : list) {
                tokens += nodeTokens(value, charsPerToken);
            }
            return tokens;
        }
        return 0;
    }

    private static int nodeChars(Object node) {
        if (node instanceof String text) {
            return text.length();
        }
        if (node instanceof Map<?, ?> map) {
            if ("input_image".equals(map.get("type"))) {
                return 0;
            }
            int chars = 0;
            for (Object value : map.values()) {
                chars += nodeChars(value);
            }
            return chars;
        }
        if (node instanceof List<?> list) {
            int chars = 0;
            for (Object value : list) {
                chars += nodeChars(value);
            }
            return chars;
        }
        return 0;
    }

    /**
     * Corrects the chars-per-token ratio against what the provider actually billed for the
     * request that was just sent. A provider that reports no usage leaves the ratio alone.
     */
    void calibrate(int requestChars, Integer promptTokens) {
        if (requestChars <= 0 || promptTokens == null || promptTokens <= 0) {
            return;
        }
        charsPerToken = clampRatio((double) requestChars / promptTokens);
    }

    private static double clampRatio(double ratio) {
        if (Double.isNaN(ratio) || ratio <= 0) {
            return DEFAULT_CHARS_PER_TOKEN;
        }
        return Math.max(MIN_CHARS_PER_TOKEN, Math.min(MAX_CHARS_PER_TOKEN, ratio));
    }

    private int highWaterTokens() {
        return (int) (budgetTokens * HIGH_WATER);
    }

    private int lowWaterTokens() {
        return (int) (budgetTokens * LOW_WATER);
    }

    /** Characters the summarizer may be given; half the budget leaves room for its answer. */
    int summaryInputChars() {
        return (int) (budgetTokens * LOW_WATER * charsPerToken);
    }

    // ------------------------------------------------------------------ compacting

    /**
     * Compacts {@code input} in place when it is above the high-water mark.
     *
     * @param newestRoundFrom index where the items of the most recent round start, or
     *                        {@code -1} when no round has run yet; those items are kept
     * @param summarizer      used for the last step, may be {@code null}
     */
    Result compact(List<Map<String, Object>> input, int newestRoundFrom, Summarizer summarizer) {
        int before = usageTokens(input);
        if (before <= highWaterTokens()) {
            return Result.NONE;
        }
        int target = lowWaterTokens();
        int protectFrom = protectFrom(input, newestRoundFrom);
        String step = "";

        int elided = elideToolOutputs(input, protectFrom, target);
        if (elided > 0) {
            step = "tool outputs";
        }

        if (usageTokens(input) > target) {
            int removed = dropOldest(input, protectFrom, target, ContextBudget::isReasoning);
            protectFrom -= removed;
            if (removed > 0) {
                step = "replayed reasoning";
            }
        }

        if (usageTokens(input) > target) {
            int removed = dropOldest(input, protectFrom, target, ContextBudget::isAssistantText);
            protectFrom -= removed;
            if (removed > 0) {
                step = "assistant text";
            }
        }

        if (usageTokens(input) > target) {
            List<Map<String, Object>> dropped = new ArrayList<>();
            dropLeadingTurns(input, protectFrom, target, dropped);
            if (!dropped.isEmpty()) {
                step = "leading turns";
                String summary = summarizer == null ? null : summarizer.summarize(dropped);
                if (summary != null && !summary.isBlank()) {
                    // One user message at the cut point. Folding it into the system prompt
                    // would move the change to the front of the request and invalidate the
                    // whole prefix on every compaction.
                    input.add(0, ConversationItems.userMessageItem(
                        SUMMARY_PREFIX + summary, List.of()));
                    step = "leading turns, summarized";
                }
            }
        }

        return new Result(true, before, usageTokens(input),
            step.isEmpty() ? "nothing left to cut" : step);
    }

    /**
     * Where the items that must survive start: the newest round's items, which are what
     * the model is working on. Without a previous round nothing is protected — the current
     * question is safe anyway, because none of the steps cuts a user message and the last
     * turn is never dropped.
     */
    private static int protectFrom(List<Map<String, Object>> input, int newestRoundFrom) {
        return newestRoundFrom < 0 ? input.size() : Math.min(newestRoundFrom, input.size());
    }

    /**
     * Cuts tool outputs of earlier rounds down to a stub, oldest first, in the levels of
     * {@link #TOOL_OUTPUT_KEEP_LEVELS}. Stops as soon as the usage is below the target, so
     * a compaction that only needed a little room leaves the rest of the outputs whole.
     */
    private int elideToolOutputs(List<Map<String, Object>> input, int protectFrom, int target) {
        int elided = 0;
        for (int keep : TOOL_OUTPUT_KEEP_LEVELS) {
            for (int i = 0; i < input.size() && i < protectFrom; i++) {
                if (usageTokens(input) <= target) {
                    return elided;
                }
                Map<String, Object> item = input.get(i);
                if (!"function_call_output".equals(item.get("type"))) {
                    continue;
                }
                int before = item.get("output") instanceof String s ? s.length() : 0;
                if (before <= MIN_TOOL_OUTPUT_CUT_CHARS) {
                    continue;
                }
                Map<String, Object> cut = ConversationItems.truncatedToolOutput(item, keep);
                if (cut == null) {
                    continue;
                }
                input.set(i, cut);
                int after = cut.get("output") instanceof String s ? s.length() : 0;
                elided += Math.max(0, before - after);
            }
        }
        return elided;
    }

    /** Removes matching items before {@code protectFrom}, oldest first, until under target. */
    private int dropOldest(List<Map<String, Object>> input, int protectFrom, int target,
                           Predicate<Map<String, Object>> matches) {
        int removed = 0;
        int limit = protectFrom;
        for (int i = 0; i < input.size() && i < limit; ) {
            if (usageTokens(input) <= target) {
                break;
            }
            if (matches.test(input.get(i))) {
                input.remove(i);
                limit--;
                removed++;
            } else {
                i++;
            }
        }
        return removed;
    }

    /**
     * Drops whole turns from the front, one at a time, until the usage is below the target.
     * A turn runs from one user message up to the next, so the cut never separates a
     * {@code function_call} from its output and never leaves a non-user item at the front.
     * The last turn — the question being answered — is never dropped, and neither is
     * anything from {@code protectFrom} on.
     */
    private void dropLeadingTurns(List<Map<String, Object>> input, int protectFrom, int target,
                                  List<Map<String, Object>> dropped) {
        while (usageTokens(input) > target) {
            int cut = turnCut(input);
            if (cut <= 0 || cut > protectFrom) {
                return;
            }
            dropped.addAll(input.subList(0, cut));
            input.subList(0, cut).clear();
            protectFrom -= cut;
        }
    }

    /** Index of the second user message: everything before it is the oldest whole turn. */
    private static int turnCut(List<Map<String, Object>> input) {
        int seen = 0;
        for (int i = 0; i < input.size(); i++) {
            if (isUserMessage(input.get(i))) {
                if (seen == 1) {
                    return i;
                }
                seen++;
            }
        }
        return -1;
    }

    private static boolean isUserMessage(Map<String, Object> item) {
        return "message".equals(item.get("type")) && "user".equals(item.get("role"));
    }

    private static boolean isReasoning(Map<String, Object> item) {
        return "reasoning".equals(item.get("type"));
    }

    private static boolean isAssistantText(Map<String, Object> item) {
        return "message".equals(item.get("type")) && "assistant".equals(item.get("role"));
    }

    // ------------------------------------------------------------------ transcript

    /**
     * The dropped items as plain text, for the summary call. Reasoning items are left out:
     * they are a plan that was already carried out.
     */
    static String transcript(List<Map<String, Object>> items) {
        StringBuilder out = new StringBuilder();
        for (Map<String, Object> item : items) {
            String line = transcriptLine(item);
            if (line != null && !line.isBlank()) {
                out.append(line).append('\n');
            }
        }
        return out.toString();
    }

    private static String transcriptLine(Map<String, Object> item) {
        Object type = item.get("type");
        if ("function_call".equals(type)) {
            return "Tool call " + item.get("name") + "(" + item.get("arguments") + ")";
        }
        if ("function_call_output".equals(type)) {
            return "Tool result: " + contentText(item.get("output"));
        }
        if ("message".equals(type)) {
            String role = String.valueOf(item.get("role"));
            return ("user".equals(role) ? "User: " : "Assistant: ") + contentText(item.get("content"));
        }
        return null;
    }

    private static String contentText(Object content) {
        if (content instanceof String text) {
            return text;
        }
        if (content instanceof List<?> parts) {
            StringBuilder out = new StringBuilder();
            for (Object part : parts) {
                if (part instanceof Map<?, ?> map && map.get("text") instanceof String text) {
                    out.append(text);
                } else {
                    out.append("[image]");
                }
            }
            return out.toString();
        }
        return "";
    }

    /** Keeps the first and the last half of {@code text}, for a transcript over the cap. */
    static String headAndTail(String text, int keepChars) {
        if (text.length() <= keepChars || keepChars <= 0) {
            return text;
        }
        int head = keepChars / 2;
        int tail = keepChars - head;
        return text.substring(0, head)
            + "\n[... " + (text.length() - keepChars) + " chars omitted ...]\n"
            + text.substring(text.length() - tail);
    }
}
