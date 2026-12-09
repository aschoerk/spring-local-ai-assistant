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
        // A chained command is never matched by a prefix.
        assertThat(ShellCommand.matches("git status; rm -rf /", "git status")).isFalse();
    }

    @Test
    void suggestsTheCommandNamePlusLeadingArguments() {
        assertThat(ShellCommand.suggestPrefix("mvn -o test")).isEqualTo("mvn");
        assertThat(ShellCommand.suggestPrefix("mvn test -DskipTests")).isEqualTo("mvn test");
        assertThat(ShellCommand.suggestPrefix("git status --short")).isEqualTo("git status");
        assertThat(ShellCommand.suggestPrefix("ls")).isEqualTo("ls");
        assertThat(ShellCommand.suggestPrefix("a; b")).isNull();
    }

    @Test
    void normalisesPrefixesAndRejectsChainedCommands() {
        assertThat(ShellCommand.normalizePrefix("  mvn   test ")).isEqualTo("mvn test");
        assertThat(ShellCommand.normalizePrefix("echo 'a b'")).isEqualTo("echo 'a b'");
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
