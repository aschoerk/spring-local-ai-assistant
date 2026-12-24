package de.aschoerk.assistant.service;

import de.aschoerk.assistant.config.ModelSettings;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The fetch budget of one answer and how a further search resets it. */
class ToolCallExecutorTest {

    private static final String HITS = "SearXNG results for \"spring boot\" (1 shown):\n1. Spring Boot";
    private static final String NO_HITS = "SearXNG returned no results for \"spring boot\".";
    private static final String SEARCH_DOWN = "Search failed: SearXNG is not reachable at http://localhost:8888.";

    private final ToolRegistry tools = mock(ToolRegistry.class);
    private final ToolCallExecutor executor = new ToolCallExecutor(tools);
    private final List<Map<String, Object>> input = new ArrayList<>();
    private final List<ChatAnswer.ToolCallRecord> records = new ArrayList<>();
    private final int[] fetchCalls = {0};

    @BeforeEach
    void allowEveryTool() {
        when(tools.isEnabled(anyString(), any())).thenReturn(true);
        when(tools.isEnabled(anyString())).thenReturn(true);
    }

    @Test
    void fourthFetchOfAnAnswerIsRefused() {
        when(tools.execute(anyString(), anyString())).thenReturn("page text");

        for (int i = 0; i < 3; i++) {
            call("fetchUrl");
        }
        String fourth = call("fetchUrl");

        assertThat(fourth).contains("Fetch budget for this answer is used up");
        assertThat(fetchCalls[0]).isEqualTo(3);
    }

    @Test
    void searchWithHitsResetsTheFetchBudget() {
        when(tools.execute(anyString(), anyString())).thenReturn("page text");
        for (int i = 0; i < 3; i++) {
            call("fetchUrl");
        }
        assertThat(call("fetchUrl")).contains("Fetch budget for this answer is used up");

        when(tools.execute(anyString(), anyString())).thenReturn(HITS);
        call("webSearch");
        assertThat(fetchCalls[0]).isZero();

        when(tools.execute(anyString(), anyString())).thenReturn("page text");
        assertThat(call("fetchUrl")).isEqualTo("page text");
        assertThat(fetchCalls[0]).isEqualTo(1);
    }

    @Test
    void searchWithoutHitsLeavesTheBudgetUsedUp() {
        when(tools.execute(anyString(), anyString())).thenReturn("page text");
        for (int i = 0; i < 3; i++) {
            call("fetchUrl");
        }

        when(tools.execute(anyString(), anyString())).thenReturn(NO_HITS);
        call("webSearch");
        assertThat(fetchCalls[0]).isEqualTo(3);

        when(tools.execute(anyString(), anyString())).thenReturn("page text");
        assertThat(call("fetchUrl")).contains("Fetch budget for this answer is used up");
    }

    @Test
    void failedSearchLeavesTheBudgetUsedUp() {
        when(tools.execute(anyString(), anyString())).thenReturn("page text");
        for (int i = 0; i < 3; i++) {
            call("fetchUrl");
        }

        when(tools.execute(anyString(), anyString())).thenReturn(SEARCH_DOWN);
        call("webSearch");
        assertThat(fetchCalls[0]).isEqualTo(3);

        when(tools.execute(anyString(), anyString())).thenReturn("page text");
        assertThat(call("fetchUrl")).contains("Fetch budget for this answer is used up");
    }

    /** Runs one tool call and returns the result text the model would receive. */
    private String call(String name) {
        ToolCallDraft draft = new ToolCallDraft();
        draft.name = name;
        draft.setArguments("{}");
        executor.execute(draft, input, ChatEventListener.NOOP, fetchCalls, "conv-1", records,
            ModelSettings.EMPTY);
        Map<String, Object> output = input.get(input.size() - 1);
        return String.valueOf(output.get("output"));
    }
}
