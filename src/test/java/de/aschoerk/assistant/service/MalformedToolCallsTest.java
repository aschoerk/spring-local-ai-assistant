package de.aschoerk.assistant.service;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Which tool-call arguments count as complete: a call whose arguments were cut off at the
 * output or context limit must not reach the tool.
 */
class MalformedToolCallsTest {

    @Test
    void aCompleteJsonObjectIsReadable() {
        assertThat(MalformedToolCalls.parses("{\"query\":\"spring boot 4\",\"timeRange\":\"month\"}"))
            .isTrue();
    }

    @Test
    void emptyArgumentsMeanAnEmptyObject() {
        assertThat(MalformedToolCalls.parses("")).isTrue();
        assertThat(MalformedToolCalls.parses("   ")).isTrue();
        assertThat(MalformedToolCalls.parses(null)).isTrue();
    }

    /** What llama-server hands back when the generation ran into the output limit. */
    @Test
    void argumentsCutOffMidStringAreNotReadable() {
        assertThat(MalformedToolCalls.parses("{\"query\":\"")).isFalse();
        assertThat(MalformedToolCalls.parses("{\"query\":\"spring boot 4\",\"timeRange\":\"month\""))
            .isFalse();
        assertThat(MalformedToolCalls.parses("{")).isFalse();
    }

    @Test
    void argumentsThatAreNotOneObjectAreNotReadable() {
        assertThat(MalformedToolCalls.parses("[\"a\"]")).isFalse();
        assertThat(MalformedToolCalls.parses("\"a\"")).isFalse();
        // Two objects: the second one is what the model was still writing when it was cut off.
        assertThat(MalformedToolCalls.parses("{\"a\":1}{\"b\":2}")).isFalse();
    }

    @Test
    void theFirstBrokenCallOfARoundIsReported() {
        StreamRound round = new StreamRound();
        round.toolCalls.put(0, draft("getSystemInfo", "{}"));
        round.toolCalls.put(1, draft("webSearch", "{\"query\":\""));

        ToolCallDraft broken = MalformedToolCalls.unreadableCall(round);

        assertThat(broken).isNotNull();
        assertThat(broken.name).isEqualTo("webSearch");
    }

    @Test
    void aRoundWhoseCallsAllParseHasNoBrokenCall() {
        StreamRound round = new StreamRound();
        round.toolCalls.put(0, draft("getSystemInfo", "{}"));

        assertThat(MalformedToolCalls.unreadableCall(round)).isNull();
    }

    @Test
    void aReasoningItemNeedsContentOrAnEncryptedBlobToBeReplayed() {
        assertThat(ConversationItems.replayableReasoning(Map.of(
            "type", "reasoning", "content", java.util.List.of(Map.of("type", "reasoning_text", "text", "x")))))
            .isTrue();
        assertThat(ConversationItems.replayableReasoning(Map.of(
            "type", "reasoning", "content", java.util.List.of(), "encrypted_content", "ENCRYPTED-BLOB")))
            .isTrue();
        // What llama-server sends for a round whose reasoning produced no text.
        assertThat(ConversationItems.replayableReasoning(Map.of(
            "type", "reasoning", "content", java.util.List.of(), "encrypted_content", "")))
            .isFalse();
        assertThat(ConversationItems.replayableReasoning(Map.of("type", "reasoning")))
            .isFalse();
    }

    private static ToolCallDraft draft(String name, String arguments) {
        ToolCallDraft draft = new ToolCallDraft();
        draft.name = name;
        draft.setArguments(arguments);
        return draft;
    }
}
