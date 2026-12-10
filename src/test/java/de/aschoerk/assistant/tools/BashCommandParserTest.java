package de.aschoerk.assistant.tools;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Unit tests for {@link BashCommandParser}: splitting a command line into its parts. */
class BashCommandParserTest {

    @Test
    void splitsPipelinesAndChains() {
        assertThat(BashCommandParser.parts("cat foo | grep bar"))
            .containsExactly(new BashCommandParser.Part("cat foo", "|"),
                             new BashCommandParser.Part("grep bar", ""));
        assertThat(BashCommandParser.parts("a && b || c ; d"))
            .containsExactly(new BashCommandParser.Part("a", "&&"),
                             new BashCommandParser.Part("b", "||"),
                             new BashCommandParser.Part("c", ";"),
                             new BashCommandParser.Part("d", ""));
    }

    @Test
    void keepsQuotedOperatorsInsideThePart() {
        assertThat(BashCommandParser.parts("echo 'a | b'"))
            .containsExactly(new BashCommandParser.Part("echo 'a | b'", ""));
        assertThat(BashCommandParser.parts("grep -r 'a|b' ."))
            .containsExactly(new BashCommandParser.Part("grep -r 'a|b' .", ""));
        assertThat(BashCommandParser.parts("git commit -m \"fix: a && b\""))
            .containsExactly(new BashCommandParser.Part("git commit -m \"fix: a && b\"", ""));
    }

    @Test
    void keepsCommandSubstitutionInsideThePart() {
        assertThat(BashCommandParser.parts("echo $(date +%Y) | tee log.txt"))
            .containsExactly(new BashCommandParser.Part("echo $(date +%Y)", "|"),
                             new BashCommandParser.Part("tee log.txt", ""));
        assertThat(BashCommandParser.parts("VAR=$(cmd) && echo $VAR"))
            .containsExactly(new BashCommandParser.Part("VAR=$(cmd)", "&&"),
                             new BashCommandParser.Part("echo $VAR", ""));
    }

    @Test
    void keepsRedirectionsWithTheirCommand() {
        assertThat(BashCommandParser.parts("ls > out.txt"))
            .containsExactly(new BashCommandParser.Part("ls > out.txt", ""));
        assertThat(BashCommandParser.parts("cat file 2>/dev/null | wc -l"))
            .containsExactly(new BashCommandParser.Part("cat file 2>/dev/null", "|"),
                             new BashCommandParser.Part("wc -l", ""));
    }

    @Test
    void handlesRealWorldCommands() {
        assertThat(BashCommandParser.parts("mvn test -DskipTests"))
            .containsExactly(new BashCommandParser.Part("mvn test -DskipTests", ""));
        assertThat(BashCommandParser.parts("find . -name \"*.java\" -exec grep -l foo {} \\;"))
            .containsExactly(new BashCommandParser.Part(
                "find . -name \"*.java\" -exec grep -l foo {} \\;", ""));
        // An unquoted & is a background operator, exactly as bash treats it.
        assertThat(BashCommandParser.parts("curl -s https://x/y?a=1&b=2"))
            .containsExactly(new BashCommandParser.Part("curl -s https://x/y?a=1", "&"),
                             new BashCommandParser.Part("b=2", ""));
        assertThat(BashCommandParser.parts("curl -s \"https://x/y?a=1&b=2\""))
            .containsExactly(new BashCommandParser.Part("curl -s \"https://x/y?a=1&b=2\"", ""));
    }

    @Test
    void expandsCompoundCommandsIntoTheirSimpleCommands() {
        assertThat(BashCommandParser.parts("if [ -f foo ]; then echo yes; fi"))
            .containsExactly(new BashCommandParser.Part("[ -f foo ]", ";"),
                             new BashCommandParser.Part("echo yes", ";"));
        assertThat(BashCommandParser.parts("for i in 1 2 3; do echo $i; done"))
            .containsExactly(new BashCommandParser.Part("echo $i", ";"));
        assertThat(BashCommandParser.parts("f() { echo hi; }"))
            .containsExactly(new BashCommandParser.Part("echo hi", ";"));
    }

    @Test
    void reportsSyntaxErrorsAsNotSplittable() {
        assertThat(BashCommandParser.parts("a | | b")).isNull();
        assertThat(BashCommandParser.parts("")).isNull();
        assertThat(BashCommandParser.parts(null)).isNull();
    }

    @Test
    void exposesTheRawParseTree() {
        assertThat(BashCommandParser.parseTree("git status --short")).isNotNull();
        assertThat(BashCommandParser.parseTree("a | | b")).isNull();
    }
}
