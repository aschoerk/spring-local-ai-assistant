package de.aschoerk.assistant.tools;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Unit tests for the allowlist parsing and matching in {@link ShellCommand}. */
class ShellCommandTest {

    @Test
    void splitsTokensHonouringQuotesAndEscapes() {
        assertThat(ShellCommand.tokens("git status --short"))
            .containsExactly("git", "status", "--short");
        assertThat(ShellCommand.tokens("echo 'a b' \"c d\""))
            .containsExactly("echo", "a b", "c d");
        assertThat(ShellCommand.tokens("echo a\\ b"))
            .containsExactly("echo", "a b");
        assertThat(ShellCommand.tokens("echo 'unbalanced")).isNull();
    }

    @Test
    void acceptsOnlySingleCommands() {
        assertThat(ShellCommand.isSingleCommand("mvn test")).isTrue();
        assertThat(ShellCommand.isSingleCommand("git log --oneline -5")).isTrue();
        assertThat(ShellCommand.isSingleCommand("echo 'a; b'")).isTrue();
        // Substitutions and redirections stay inside one command.
        assertThat(ShellCommand.isSingleCommand("echo $(id)")).isTrue();
        assertThat(ShellCommand.isSingleCommand("echo `id`")).isTrue();
        assertThat(ShellCommand.isSingleCommand("echo hi > out.txt")).isTrue();
        assertThat(ShellCommand.isSingleCommand("echo \"$HOME\"")).isTrue();

        assertThat(ShellCommand.isSingleCommand("a; b")).isFalse();
        assertThat(ShellCommand.isSingleCommand("a && b")).isFalse();
        assertThat(ShellCommand.isSingleCommand("a | b")).isFalse();
        assertThat(ShellCommand.isSingleCommand("")).isFalse();
    }

    @Test
    void matchesTokenPrefixesNotSubstrings() {
        assertThat(ShellCommand.matches("git status --short", "git status")).isTrue();
        assertThat(ShellCommand.matches("git status", "git status")).isTrue();
        assertThat(ShellCommand.matches("git statusx", "git status")).isFalse();
        assertThat(ShellCommand.matches("git", "git status")).isFalse();
        // A prefix covers one part regardless of the operator that follows it; the next
        // part is matched (and asked about) on its own.
        assertThat(ShellCommand.matches("git status; rm -rf /", "git status")).isTrue();
        assertThat(ShellCommand.matches("git status; rm -rf /", "rm -rf /")).isTrue();
        // Any part of a pipeline may match.
        assertThat(ShellCommand.matches("cat foo | grep bar", "grep bar")).isTrue();
        assertThat(ShellCommand.matches("cat foo | grep bar", "cat foo")).isTrue();
        assertThat(ShellCommand.matches("cat foo | grep bar", "cat")).isTrue();
    }

    @Test
    void splitsPipelinesAndChainsIntoParts() {
        assertThat(ShellCommand.segments("cat foo | grep bar"))
            .containsExactly(new ShellCommand.Segment("cat foo", "|"),
                             new ShellCommand.Segment("grep bar", ""));
        assertThat(ShellCommand.segments("a && b || c ; d"))
            .containsExactly(new ShellCommand.Segment("a", "&&"),
                             new ShellCommand.Segment("b", "||"),
                             new ShellCommand.Segment("c", ";"),
                             new ShellCommand.Segment("d", ""));
        assertThat(ShellCommand.segments("echo 'a | b'"))
            .containsExactly(new ShellCommand.Segment("echo 'a | b'", ""));
        // Command substitutions and redirections stay inside their part.
        assertThat(ShellCommand.segments("echo $(id)"))
            .containsExactly(new ShellCommand.Segment("echo $(id)", ""));
        assertThat(ShellCommand.segments("echo hi > out.txt"))
            .containsExactly(new ShellCommand.Segment("echo hi > out.txt", ""));
        assertThat(ShellCommand.segments("sleep 5 &"))
            .containsExactly(new ShellCommand.Segment("sleep 5", "&"));
        // Genuinely invalid syntax is still rejected.
        assertThat(ShellCommand.segments("a | | b")).isNull();
        assertThat(ShellCommand.segments("")).isNull();
    }

    @Test
    void suggestsTheCommandNamePlusLeadingArguments() {
        assertThat(ShellCommand.suggestPrefix("mvn -o test")).isEqualTo("mvn");
        assertThat(ShellCommand.suggestPrefix("mvn test -DskipTests")).isEqualTo("mvn test");
        assertThat(ShellCommand.suggestPrefix("git status --short")).isEqualTo("git status");
        assertThat(ShellCommand.suggestPrefix("ls")).isEqualTo("ls");
        // The suggested prefix of a part never carries the part's operator.
        assertThat(ShellCommand.suggestPrefix("cat foo | grep bar"))
            .isEqualTo("cat foo");
        assertThat(ShellCommand.suggestPrefix("mvn test && echo ok"))
            .isEqualTo("mvn test");
        // A part with a command substitution is suggested as the whole part.
        assertThat(ShellCommand.suggestPrefix("echo $(id)")).isEqualTo("echo '$(id)'");
    }

    @Test
    void offersEveryTokenPrefixUpToTheLimit() {
        assertThat(ShellCommand.prefixCandidates("git status --short"))
            .containsExactly("git", "git status", "git status --short");
        assertThat(ShellCommand.prefixCandidates("ls")).containsExactly("ls");
        // A part with a command substitution only offers the whole part.
        assertThat(ShellCommand.prefixCandidates("echo $(id)"))
            .containsExactly("echo '$(id)'");
        assertThat(ShellCommand.prefixCandidates(null)).isEmpty();

        // Every part contributes candidates, none carrying the operator.
        assertThat(ShellCommand.prefixCandidates("cat foo | grep bar"))
            .containsExactly("cat", "cat foo", "grep", "grep bar");

        // At most MAX_PREFIX_CANDIDATES entries, starting with the bare command name.
        String longCommand = "cmd a b c d e f g h i j k l";
        List<String> candidates = ShellCommand.prefixCandidates(longCommand);
        assertThat(candidates).hasSize(ShellCommand.MAX_PREFIX_CANDIDATES);
        assertThat(candidates.get(0)).isEqualTo("cmd");
        assertThat(candidates.get(candidates.size() - 1)).isEqualTo("cmd a b c d e f g h i");
    }

    @Test
    void normalisesPrefixesAndRejectsChainedCommands() {
        assertThat(ShellCommand.normalizePrefix("  mvn   test ")).isEqualTo("mvn test");
        assertThat(ShellCommand.normalizePrefix("echo 'a b'")).isEqualTo("echo 'a b'");
        // A trailing operator is dropped, so legacy entries keep working.
        assertThat(ShellCommand.normalizePrefix("cat foo |")).isEqualTo("cat foo");
        assertThat(ShellCommand.normalizePrefix("mvn test &&")).isEqualTo("mvn test");
        assertThat(ShellCommand.normalizePrefix("git show ;")).isEqualTo("git show");
        // Two parts are not a valid entry.
        assertThat(ShellCommand.normalizePrefix("a && b")).isNull();
        assertThat(ShellCommand.normalizePrefix("   ")).isNull();
        assertThat(ShellCommand.normalizePrefix(null)).isNull();
    }

    @Test
    void normalisedPrefixesStillMatchTheOriginalCommand() {
        List<String> prefixes = List.of("mvn test", "git status");
        assertThat(ShellCommand.matches("mvn test -DskipTests", prefixes.get(0))).isTrue();
        assertThat(ShellCommand.matches("git status --short", prefixes.get(1))).isTrue();
    }

    // ------------------------------------------------------- legacy fallback splitter

    @Test
    void legacySplitterHandlesPipelinesAndChains() {
        assertThat(ShellCommand.legacySegments("cat foo | grep bar"))
            .containsExactly(new ShellCommand.Segment("cat foo", "|"),
                             new ShellCommand.Segment("grep bar", ""));
        assertThat(ShellCommand.legacySegments("a && b || c ; d"))
            .containsExactly(new ShellCommand.Segment("a", "&&"),
                             new ShellCommand.Segment("b", "||"),
                             new ShellCommand.Segment("c", ";"),
                             new ShellCommand.Segment("d", ""));
        // A lone '&' backgrounds the command, which the legacy splitter refuses.
        assertThat(ShellCommand.legacySegments("sleep 5 &")).isNull();
    }

    @Test
    void legacySplitterKeepsQuotedOperatorsInsideThePart() {
        assertThat(ShellCommand.legacySegments("echo 'a | b'"))
            .containsExactly(new ShellCommand.Segment("echo 'a | b'", ""));
        assertThat(ShellCommand.legacySegments("git commit -m \"fix: a && b\""))
            .containsExactly(new ShellCommand.Segment("git commit -m \"fix: a && b\"", ""));
        // A backslash-escaped operator is literal text, not a separator.
        assertThat(ShellCommand.legacySegments("echo a\\|b"))
            .containsExactly(new ShellCommand.Segment("echo a\\|b", ""));
    }

    @Test
    void legacySplitterRejectsSubstitutionsAndRedirections() {
        assertThat(ShellCommand.legacySegments("echo $(id)")).isNull();
        assertThat(ShellCommand.legacySegments("echo `id`")).isNull();
        assertThat(ShellCommand.legacySegments("echo \"$HOME\"")).isNull();
        assertThat(ShellCommand.legacySegments("echo hi > out.txt")).isNull();
        assertThat(ShellCommand.legacySegments("cat < in.txt")).isNull();
        assertThat(ShellCommand.legacySegments("(cd /tmp && ls)")).isNull();
        assertThat(ShellCommand.legacySegments("echo a\nb")).isNull();
    }

    @Test
    void legacySplitterRejectsMalformedInput() {
        assertThat(ShellCommand.legacySegments(null)).isNull();
        assertThat(ShellCommand.legacySegments("   ")).isNull();
        assertThat(ShellCommand.legacySegments("| leading")).isNull();
        assertThat(ShellCommand.legacySegments("a ||| b")).isNull();
        assertThat(ShellCommand.legacySegments("echo 'unbalanced")).isNull();
        assertThat(ShellCommand.legacySegments("echo \"unbalanced")).isNull();
        assertThat(ShellCommand.legacySegments("echo trailing\\")).isNull();
    }

    @Test
    void legacySplitterTrimsWhitespaceAroundParts() {
        assertThat(ShellCommand.legacySegments("  git status   &&   echo ok  "))
            .containsExactly(new ShellCommand.Segment("git status", "&&"),
                             new ShellCommand.Segment("echo ok", ""));
    }

    @Test
    void segmentsFallsBackToTheLegacySplitterForATrailingOperator() {
        // The grammar rejects a dangling operator, so the fallback must handle it.
        assertThat(ShellCommand.segments("git status &&"))
            .containsExactly(new ShellCommand.Segment("git status", "&&"));
        assertThat(ShellCommand.normalizePrefix("git status &&")).isEqualTo("git status");
    }
}
