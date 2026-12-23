package de.aschoerk.assistant.service;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The context budget: it stays out of the way below the high-water mark, and above it cuts
 * in the order that costs the least — tool outputs first, whole turns last.
 */
class ContextBudgetTest {

    /** 4000 tokens at 4 chars per token: high-water 3400 tokens (13600 chars), low 8000 chars. */
    private static ContextBudget budget() {
        return new ContextBudget(4000, 0, 4.0);
    }

    /** 1000 tokens: high-water 850 tokens (3400 chars), low-water 500 tokens (2000 chars). */
    private static ContextBudget smallBudget() {
        return new ContextBudget(1000, 0, 4.0);
    }

    @Test
    void aRequestBelowTheHighWaterMarkIsLeftAlone() {
        List<Map<String, Object>> input = items(
            user("hello"), assistant("hi there"), user("how are you?"));

        ContextBudget.Result result = budget().compact(input, -1, null);

        assertThat(result.compacted()).isFalse();
        assertThat(input).hasSize(3);
    }

    @Test
    void theOldestToolOutputIsCutFirstAndTheNewestRoundStaysWhole() {
        List<Map<String, Object>> input = items(
            user("read the big file"),
            call("c1"), output("c1", 20_000),
            user("now read the small one"),
            call("c2"), output("c2", 2_000));
        int newestRoundFrom = 4;

        ContextBudget.Result result = budget().compact(input, newestRoundFrom, null);

        assertThat(result.compacted()).isTrue();
        assertThat(result.step()).isEqualTo("tool outputs");
        assertThat(outputOf(input, "c1").length()).isLessThan(4_000);
        assertThat(outputOf(input, "c2")).hasSize(2_000);
        // Nothing was dropped: cutting the output was enough to get below the low-water mark.
        assertThat(input).hasSize(6);
    }

    @Test
    void replayedReasoningIsDroppedWhenCuttingTheOutputsIsNotEnough() {
        List<Map<String, Object>> input = items(
            user("q1"),
            reasoning("r".repeat(4_000)),
            call("c1"), output("c1", 100),
            user("q2"),
            call("c2"), output("c2", 100));

        ContextBudget.Result result = smallBudget().compact(input, 5, null);

        assertThat(result.step()).isEqualTo("replayed reasoning");
        assertThat(input).noneMatch(item -> "reasoning".equals(item.get("type")));
        assertThat(outputOf(input, "c1")).hasSize(100);
        assertThat(outputOf(input, "c2")).hasSize(100);
    }

    @Test
    void assistantTextIsDroppedBeforeWholeTurnsAre() {
        List<Map<String, Object>> input = items(
            user("q1"), assistant("a".repeat(4_000)),
            user("q2"), assistant("b".repeat(4_000)));

        ContextBudget.Result result = smallBudget().compact(input, -1, null);

        assertThat(result.step()).isEqualTo("assistant text");
        assertThat(input).noneMatch(item -> "assistant".equals(item.get("role")));
        // Both questions are still there: only text was given up, no turn.
        assertThat(input).hasSize(2);
        assertThat(input.get(0)).containsEntry("role", "user");
    }

    @Test
    void wholeTurnsAreDroppedFromTheFrontAtAUserBoundary() {
        List<Map<String, Object>> input = items(
            user("q1 " + "x".repeat(3_000)),
            call("c1"), output("c1", 500),
            user("q2 " + "y".repeat(3_000)),
            user("q3"));

        ContextBudget.Result result = smallBudget().compact(input, -1, null);

        assertThat(result.step()).isEqualTo("leading turns");
        assertThat(input.get(0)).containsEntry("role", "user");
        assertThat(input.get(input.size() - 1).get("content")).isEqualTo("q3");
        // The call went with the turn that held it, so no call is left without its output.
        assertThat(input).noneMatch(item -> "function_call".equals(item.get("type")));
        assertThat(input).noneMatch(item -> "function_call_output".equals(item.get("type")));
    }

    @Test
    void theQuestionBeingAnsweredIsNeverDropped() {
        List<Map<String, Object>> input = items(user("z".repeat(20_000)));

        ContextBudget.Result result = smallBudget().compact(input, -1, null);

        assertThat(result.compacted()).isTrue();
        assertThat(input).hasSize(1);
        assertThat(input.get(0).get("content")).isEqualTo("z".repeat(20_000));
    }

    @Test
    void theDroppedSpanIsReplacedByOneSummaryMessageAtTheCutPoint() {
        List<Map<String, Object>> input = items(
            user("q1 " + "x".repeat(3_000)),
            assistant("a1"),
            user("q2 " + "y".repeat(3_000)),
            user("q3"));
        List<Map<String, Object>> seen = new ArrayList<>();

        ContextBudget.Result result = smallBudget().compact(input, -1, dropped -> {
            seen.addAll(dropped);
            return "the user asked about q1 and q2";
        });

        assertThat(result.step()).isEqualTo("leading turns, summarized");
        assertThat(seen).isNotEmpty();
        assertThat(input.get(0)).containsEntry("role", "user");
        assertThat(String.valueOf(input.get(0).get("content")))
            .startsWith(ContextBudget.SUMMARY_PREFIX)
            .contains("the user asked about q1 and q2");
        // The summary is the first message; the question still comes last.
        assertThat(input.get(input.size() - 1).get("content")).isEqualTo("q3");
    }

    @Test
    void theTranscriptLeavesOutReasoningAndKeepsTheText() {
        String transcript = ContextBudget.transcript(items(
            user("what is in the file?"),
            reasoning("let me think"),
            call("c1"), output("c1", 5),
            assistant("it contains x")));

        assertThat(transcript).contains("User: what is in the file?");
        assertThat(transcript).contains("Tool call readFile(");
        assertThat(transcript).contains("Tool result: xxxxx");
        assertThat(transcript).contains("Assistant: it contains x");
        assertThat(transcript).doesNotContain("let me think");
    }

    @Test
    void theEstimateIsCorrectedByWhatTheProviderReported() {
        ContextBudget budget = budget();
        List<Map<String, Object>> input = items(user("x".repeat(4_000)));
        int before = budget.usageTokens(input);

        // The provider billed 2000 tokens for 4000 characters: two chars per token, not four.
        budget.calibrate(4_000, 2_000);

        assertThat(budget.charsPerToken()).isEqualTo(2.0);
        assertThat(budget.usageTokens(input)).isGreaterThan(before);
    }

    @Test
    void aProviderWithoutUsageLeavesTheRatioAlone() {
        ContextBudget budget = budget();

        budget.calibrate(4_000, null);

        assertThat(budget.charsPerToken()).isEqualTo(ContextBudget.DEFAULT_CHARS_PER_TOKEN);
    }

    @Test
    void theFixedPartsCountAgainstTheBudgetButAreNeverCut() {
        // The same list, once with room for the system prompt and once without.
        List<Map<String, Object>> roomy = items(user("x".repeat(4_000)));
        List<Map<String, Object>> tight = items(user("x".repeat(4_000)));

        assertThat(new ContextBudget(4000, 0, 4.0).compact(roomy, -1, null).compacted()).isFalse();
        // 20000 characters of system prompt and tool schemas eat the budget of the request.
        assertThat(new ContextBudget(4000, 20_000, 4.0).compact(tight, -1, null).compacted())
            .isTrue();
        assertThat(tight).hasSize(1);
    }

    // ------------------------------------------------------------------ helpers

    @SafeVarargs
    private static List<Map<String, Object>> items(Map<String, Object>... items) {
        return new ArrayList<>(List.of(items));
    }

    private static Map<String, Object> user(String text) {
        return ConversationItems.userMessageItem(text, List.of());
    }

    private static Map<String, Object> assistant(String text) {
        return ConversationItems.assistantTextItem(text);
    }

    private static Map<String, Object> call(String callId) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("type", "function_call");
        item.put("call_id", callId);
        item.put("name", "readFile");
        item.put("arguments", "{}");
        return item;
    }

    private static Map<String, Object> output(String callId, int chars) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("type", "function_call_output");
        item.put("call_id", callId);
        item.put("output", "x".repeat(chars));
        return item;
    }

    private static Map<String, Object> reasoning(String text) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("type", "reasoning");
        item.put("content", List.of(Map.of("type", "reasoning_text", "text", text)));
        return item;
    }

    private static String outputOf(List<Map<String, Object>> input, String callId) {
        for (Map<String, Object> item : input) {
            if ("function_call_output".equals(item.get("type"))
                    && callId.equals(item.get("call_id"))) {
                return String.valueOf(item.get("output"));
            }
        }
        throw new AssertionError("no output for " + callId);
    }
}
