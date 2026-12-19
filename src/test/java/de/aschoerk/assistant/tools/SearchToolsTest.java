package de.aschoerk.assistant.tools;

import de.aschoerk.assistant.config.AppProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link SearchTools}: the text search and the sandbox that keeps it
 * inside {@code app.allowed-base-path}.
 */
class SearchToolsTest {

    private static SearchTools tools(Path base) {
        AppProperties props = new AppProperties();
        props.setAllowedBasePath(base.toString());
        return new SearchTools(props);
    }

    @Test
    void findsMatchesWithPathAndLineNumber(@TempDir Path base) throws Exception {
        Files.createDirectories(base.resolve("sub"));
        Files.writeString(base.resolve("a.txt"), "first\nneedle here\nlast\n");
        Files.writeString(base.resolve("sub/b.txt"), "nothing\nneedle again\n");

        String result = tools(base).grepFiles("needle", null, null);

        assertThat(result).contains("a.txt:2: needle here");
        assertThat(result).contains("sub/b.txt:2: needle again");
    }

    @Test
    void searchesASingleFileWhenThePathNamesOne(@TempDir Path base) throws Exception {
        Files.writeString(base.resolve("a.txt"), "needle\n");
        Files.writeString(base.resolve("b.txt"), "needle\n");

        assertThat(tools(base).grepFiles("needle", "a.txt", null))
            .isEqualTo("a.txt:1: needle");
    }

    @Test
    void limitsTheSearchWithAGlob(@TempDir Path base) throws Exception {
        Files.writeString(base.resolve("A.java"), "needle\n");
        Files.writeString(base.resolve("B.md"), "needle\n");

        assertThat(tools(base).grepFiles("needle", null, "*.java"))
            .isEqualTo("A.java:1: needle");
    }

    @Test
    void reportsNoMatches(@TempDir Path base) throws Exception {
        Files.writeString(base.resolve("a.txt"), "hello\n");

        assertThat(tools(base).grepFiles("needle", null, null))
            .isEqualTo("No matches in 1 file(s)");
    }

    @Test
    void skipsBinaryFiles(@TempDir Path base) throws Exception {
        Files.write(base.resolve("bin.dat"), new byte[] {0, 1, 2, 'n', 'e', 'e', 'd', 'l', 'e'});
        Files.writeString(base.resolve("a.txt"), "needle\n");

        assertThat(tools(base).grepFiles("needle", null, null))
            .isEqualTo("a.txt:1: needle");
    }

    @Test
    void refusesPathsThatEscapeTheAllowedBase(@TempDir Path base) {
        assertThat(tools(base).grepFiles("x", "../secret.txt", null))
            .isEqualTo("Error: Path traversal attempt blocked: ../secret.txt");
    }

    @Test
    void refusesTheSettingsFiles(@TempDir Path base) throws Exception {
        Path settings = base.resolve("ai-settings.json");
        Files.writeString(settings, "{\"apiKey\":\"sk-secret\"}");

        AppProperties props = new AppProperties();
        props.setAllowedBasePath(base.toString());
        props.getAi().setSettingsFile(settings.toString());
        props.setToolsSettingsFile(base.resolve("tool-settings.json").toString());
        SearchTools tools = new SearchTools(props);

        assertThat(tools.grepFiles("sk-secret", null, null))
            .isEqualTo("No matches in 0 file(s)");
        assertThat(tools.grepFiles("sk-secret", "ai-settings.json", null))
            .isEqualTo("Error: Path is protected (settings files and the configuration "
                + "directory are off limits): ai-settings.json");
    }

    @Test
    void reportsMissingPathsAndInvalidPatterns(@TempDir Path base) {
        SearchTools tools = tools(base);

        assertThat(tools.grepFiles("x", "nope", null)).isEqualTo("Path does not exist");
        assertThat(tools.grepFiles("", null, null)).isEqualTo("Error: pattern must not be empty.");
        assertThat(tools.grepFiles("(", null, null))
            .startsWith("Error: invalid regular expression");
        assertThat(tools.grepFiles("x", null, "["))
            .startsWith("Error: invalid glob");
    }
}
