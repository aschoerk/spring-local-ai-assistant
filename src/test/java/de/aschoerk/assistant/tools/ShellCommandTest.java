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

        assertThat(ShellCommand.isSingleCommand("a; b")).isFalse();
        assertThat(ShellCommand.isSingleCommand("a && b")).isFalse();
        assertThat(ShellCommand.isSingleCommand("a | b")).isFalse();
        assertThat(ShellCommand.isSingleCommand("echo $(id)")).isFalse();
        assertThat(ShellCommand.isSingleCommand("echo `id`")).isFalse();
        assertThat(ShellCommand.isSingleCommand("echo hi > out.txt")).isFalse();
        assertThat(ShellCommand.isSingleCommand("echo \"$HOME\"")).isFalse();
        assertThat(ShellCommand.isSingleCommand("")).isFalse();
    }

    @Test
    void matchesTokenPrefixesNotSubstrings() {
        assertThat(ShellCommand.matches("git status --short", "git status")).isTrue();
        assertThat(ShellCommand.matches("git status", "git status")).isTrue();
        assertThat(ShellCommand.matches("git statusx", "git status")).isFalse();
        assertThat(ShellCommand.matches("git", "git status")).isFalse();
        // A prefix without an operator does not cover a part that is followed by one.
        assertThat(ShellCommand.matches("git status; rm -rf /", "git status")).isFalse();
        assertThat(ShellCommand.matches("git status; rm -rf /", "git status ;")).isTrue();
        // Any part of a pipeline may match.
        assertThat(ShellCommand.matches("cat foo | grep bar", "grep bar")).isTrue();
        assertThat(ShellCommand.matches("cat foo | grep bar", "cat foo |")).isTrue();
        assertThat(ShellCommand.matches("cat foo | grep bar", "cat foo")).isFalse();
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
        // Not approvable part by part.
        assertThat(ShellCommand.segments("echo $(id)")).isNull();
        assertThat(ShellCommand.segments("echo hi > out.txt")).isNull();
        assertThat(ShellCommand.segments("sleep 5 &")).isNull();
        assertThat(ShellCommand.segments("a | | b")).isNull();
        assertThat(ShellCommand.segments("")).isNull();
    }

    @Test
    void suggestsTheCommandNamePlusLeadingArguments() {
        assertThat(ShellCommand.suggestPrefix("mvn -o test")).isEqualTo("mvn");
        assertThat(ShellCommand.suggestPrefix("mvn test -DskipTests")).isEqualTo("mvn test");
        assertThat(ShellCommand.suggestPrefix("git status --short")).isEqualTo("git status");
        assertThat(ShellCommand.suggestPrefix("ls")).isEqualTo("ls");
        // The suggested prefix of a part ends with the part's operator.
        assertThat(ShellCommand.suggestPrefix("cat foo | grep bar"))
            .isEqualTo("cat foo |");
        assertThat(ShellCommand.suggestPrefix("mvn test && echo ok"))
            .isEqualTo("mvn test &&");
        assertThat(ShellCommand.suggestPrefix("echo $(id)")).isNull();
    }

    @Test
    void offersEveryTokenPrefixUpToTheLimit() {
        assertThat(ShellCommand.prefixCandidates("git status --short"))
            .containsExactly("git", "git status", "git status --short");
        assertThat(ShellCommand.prefixCandidates("ls")).containsExactly("ls");
        assertThat(ShellCommand.prefixCandidates("echo $(id)")).isEmpty();
        assertThat(ShellCommand.prefixCandidates(null)).isEmpty();

        // Every part contributes candidates, each ending with its operator.
        assertThat(ShellCommand.prefixCandidates("cat foo | grep bar"))
            .containsExactly("cat |", "cat foo |", "grep", "grep bar");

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
        // One part plus its operator is a valid entry; two parts are not.
        assertThat(ShellCommand.normalizePrefix("cat foo |")).isEqualTo("cat foo |");
        assertThat(ShellCommand.normalizePrefix("mvn test &&")).isEqualTo("mvn test &&");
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
}
