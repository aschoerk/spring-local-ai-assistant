package de.aschoerk.assistant.service;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The loop detector must fire on a chain of thought that repeats itself and stay silent
 * on text that only looks repetitive because it is prose about one subject.
 */
class LoopDetectorTest {

    @Test
    void aVerbatimLoopIsReported() {
        LoopDetector detector = new LoopDetector();
        String block = "the cache is invalidated before the write so the reader cannot see "
            + "a stale entry and the retry loop keeps running until the timeout expires ";
        LoopDetector.Finding finding = feed(detector, block.repeat(20));

        assertThat(finding).isNotNull();
        assertThat(finding.reason()).isEqualTo("recurring-block");
        assertThat(finding.streak()).isGreaterThanOrEqualTo(8);
        assertThat(finding.sample()).contains("the cache is invalidated");
    }

    @Test
    void aLongLoopIsReportedEvenWhenTheBlockIsLong() {
        LoopDetector detector = new LoopDetector();
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < 30; i++) {
            text.append("I need to look at the file once more because the previous read ")
                .append("may have been truncated, so let me read it again from the top ")
                .append("and check whether the change is there, which it is not, so I ")
                .append("will read it once more and see whether the line moved ")
                .append("somewhere else in the meantime, and then decide ");
        }

        LoopDetector.Finding finding = feed(detector, text.toString());

        assertThat(finding).isNotNull();
        assertThat(finding.reason()).isEqualTo("recurring-block");
    }

    @Test
    void aLoopThatCountsUpIsReported() {
        LoopDetector detector = new LoopDetector();
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < 40; i++) {
            text.append("attempt ").append(i).append(" failed, so I will try the same call ")
                .append("again with the same arguments and check the result once more ");
        }

        LoopDetector.Finding finding = feed(detector, text.toString());

        assertThat(finding).isNotNull();
        assertThat(finding.reason()).isEqualTo("recurring-block");
    }

    @Test
    void aLoopThatVariesOneSlotIsReported() {
        LoopDetector detector = new LoopDetector();
        String[] names = {"alpha", "beta", "gamma", "delta", "epsilon", "zeta"};
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < 90; i++) {
            text.append("checking the value of ").append(names[i % names.length])
                .append(" in the configuration and confirming that it matches what the ")
                .append("documentation says it should be before moving on to the next ");
        }

        LoopDetector.Finding finding = feed(detector, text.toString());

        assertThat(finding).isNotNull();
    }

    @Test
    void aLoopThatReordersTheSamePhrasesIsReported() {
        LoopDetector detector = new LoopDetector();
        String[] phrases = {
            "I should check the log file for the error message first ",
            "the test fails because the fixture is missing from the sandbox ",
            "let me read the configuration again and compare the values ",
            "the retry sends the same request and the server rejects it ",
            "perhaps the model name in the settings does not match the server ",
            "the timeout is too short for a build that runs the whole suite ",
            "I need to see what the tool returned before deciding anything ",
            "the header is missing so the filter rejects the request ",
        };
        StringBuilder text = new StringBuilder();
        long seed = 12345;
        for (int i = 0; i < 60; i++) {
            // A fixed pseudo-random order, so the same phrases come round again without
            // any block ever recurring verbatim.
            seed = (seed * 6364136223846793005L + 1442695040888963407L);
            int pick = (int) Math.floorMod(seed >> 33, phrases.length);
            text.append(phrases[pick]);
        }

        LoopDetector.Finding finding = feed(detector, text.toString());

        assertThat(finding).isNotNull();
        assertThat(finding.reason()).isEqualTo("distinct-ratio");
    }

    @Test
    void aNumericTableIsNotReported() {
        LoopDetector detector = new LoopDetector();
        StringBuilder text = new StringBuilder("The measurements are:\n");
        for (int i = 0; i < 120; i++) {
            text.append(i).append(" ").append(i * 3).append(" ").append(i * 7).append('\n');
        }

        assertThat(feed(detector, text.toString())).isNull();
    }

    @Test
    void aShortRepetitionIsNotReported() {
        LoopDetector detector = new LoopDetector();
        String text = "the retry loop keeps running until the timeout expires ".repeat(6);

        assertThat(feed(detector, text)).isNull();
    }

    @Test
    void proseAboutOneSubjectIsNotReported() {
        LoopDetector detector = new LoopDetector();

        assertThat(feed(detector, variedProse())).isNull();
    }

    @Test
    void aFindingIsReportedOnlyOnce() {
        LoopDetector detector = new LoopDetector();
        String block = "the retry loop keeps running until the timeout expires and then it "
            + "starts again from the beginning of the same call ";
        List<LoopDetector.Finding> findings = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            LoopDetector.Finding finding = detector.accept(block);
            if (finding != null) {
                findings.add(finding);
            }
        }

        assertThat(findings).hasSize(1);
        assertThat(detector.finding()).isNotNull();
    }

    @Test
    void deltasSplitMidWordAreJoined() {
        LoopDetector detector = new LoopDetector();
        String block = "the retry loop keeps running until the timeout expires and then it "
            + "starts again from the beginning of the same call ";
        String text = block.repeat(12);
        LoopDetector.Finding finding = null;
        for (int i = 0; i < text.length(); i += 7) {
            LoopDetector.Finding step =
                detector.accept(text.substring(i, Math.min(text.length(), i + 7)));
            if (step != null) {
                finding = step;
            }
        }

        assertThat(finding).isNotNull();
        assertThat(finding.reason()).isEqualTo("recurring-block");
    }

    private static LoopDetector.Finding feed(LoopDetector detector, String text) {
        LoopDetector.Finding finding = null;
        for (int i = 0; i < text.length(); i += 40) {
            LoopDetector.Finding step =
                detector.accept(text.substring(i, Math.min(text.length(), i + 40)));
            if (step != null) {
                finding = step;
            }
        }
        return finding;
    }

    /** Reasoning-shaped text: long, on one subject, but never the same words twice. */
    private static String variedProse() {
        String[] sentences = {
            "The failure comes from the tool call, not from the model itself.",
            "I should read the configuration file before changing anything in it.",
            "The sandbox masks the home directory, so the test cannot see the fixture.",
            "Perhaps the timeout is too short for a build that runs the whole suite.",
            "Let me check whether the endpoint is reachable from inside the namespace.",
            "If the header is missing, the filter rejects the request with a 401.",
            "The cache key includes the model name, so switching models misses it.",
            "A retry would duplicate the tool result, which the model then sees twice.",
            "The round budget counts tool calls, so a long answer uses only one round.",
            "I have not looked at the log yet, and the log is where the reason is.",
            "Reading the test first would tell me what the code is expected to do.",
            "The parser ignores a chunk it cannot decode instead of failing the round.",
            "Two signals are better than one here, because either can be fooled alone.",
            "Compaction cuts the history back to the low-water mark, not to zero.",
            "The steer is kept for the next round when there is no round left.",
            "Nothing in the stream says the model has finished thinking about it.",
        };
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < 60; i++) {
            text.append(sentences[(i * 7 + i / 3) % sentences.length]).append(' ');
        }
        return text.toString();
    }
}
