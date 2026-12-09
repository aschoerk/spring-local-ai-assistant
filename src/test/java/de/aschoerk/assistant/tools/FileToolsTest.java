package de.aschoerk.assistant.tools;

import de.aschoerk.assistant.config.AppProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link FileTools}: reading, writing, listing and the sandbox that keeps
 * the model inside {@code app.allowed-base-path}.
 */
class FileToolsTest {

    private static FileTools tools(Path base) {
        AppProperties props = new AppProperties();
        props.setAllowedBasePath(base.toString());
        return new FileTools(props);
    }

    @Test
    void writeThenReadRoundTrips(@TempDir Path base) {
        FileTools tools = tools(base);

        assertThat(tools.writeFile("notes/hello.txt", "hi there"))
            .isEqualTo("Wrote notes/hello.txt (8 chars)");
        // writeFile creates the parent directories itself.
        assertThat(base.resolve("notes/hello.txt")).exists();
        assertThat(tools.readFile("notes/hello.txt")).isEqualTo("hi there");
    }

    @Test
    void writeOverwritesAnExistingFile(@TempDir Path base) throws Exception {
        Files.writeString(base.resolve("a.txt"), "old content");
        FileTools tools = tools(base);

        tools.writeFile("a.txt", "new");

        assertThat(tools.readFile("a.txt")).isEqualTo("new");
    }

    @Test
    void listsTheBaseDirectoryAndSubdirectories(@TempDir Path base) throws Exception {
        Files.createDirectories(base.resolve("sub"));
        Files.writeString(base.resolve("a.txt"), "a");
        Files.writeString(base.resolve("sub/b.txt"), "b");
        FileTools tools = tools(base);

        // Order is up to the file system, so only membership is asserted.
        assertThat(tools.listFiles(null)).contains("a.txt", "sub");
        assertThat(tools.listFiles(".")).contains("a.txt", "sub");
        assertThat(tools.listFiles("sub")).isEqualTo("b.txt");
    }

    @Test
    void refusesPathsThatEscapeTheAllowedBase(@TempDir Path base) {
        FileTools tools = tools(base);

        assertThat(tools.readFile("../secret.txt"))
            .isEqualTo("Error: Path traversal attempt blocked: ../secret.txt");
        assertThat(tools.writeFile("../evil.sh", "rm -rf /"))
            .isEqualTo("Error: Path traversal attempt blocked: ../evil.sh");
        assertThat(tools.listFiles("../../"))
            .startsWith("Error: Path traversal attempt blocked");
    }

    @Test
    void normalizesPathsThatStayInsideTheBase(@TempDir Path base) throws Exception {
        Files.createDirectories(base.resolve("sub"));
        Files.writeString(base.resolve("inside.txt"), "ok");

        assertThat(tools(base).readFile("sub/../inside.txt")).isEqualTo("ok");
    }

    @Test
    void reportsMissingFilesDirectoriesAndNonFiles(@TempDir Path base) throws Exception {
        Files.createDirectories(base.resolve("sub"));
        FileTools tools = tools(base);

        assertThat(tools.readFile("nope.txt")).isEqualTo("Not a regular file");
        assertThat(tools.readFile("sub")).isEqualTo("Not a regular file");
        assertThat(tools.listFiles("nope")).isEqualTo("Path does not exist");
        assertThat(tools.listFiles("sub")).isEqualTo(""); // empty directory: no entries
    }

    @Test
    void refusesFilesAboveTheSizeLimit(@TempDir Path base) throws Exception {
        Files.writeString(base.resolve("big.txt"), "x".repeat(100_001));

        assertThat(tools(base).readFile("big.txt")).isEqualTo("File too large");
    }

    // ------------------------------------------------- config directory protection

    @Test
    void refusesTheSettingsFiles(@TempDir Path base) throws Exception {
        Path settings = base.resolve("ai-settings.json");
        Files.writeString(settings, "{\"apiKey\":\"sk-secret\"}");

        AppProperties props = new AppProperties();
        props.setAllowedBasePath(base.toString());
        props.getAi().setSettingsFile(settings.toString());
        props.setToolsSettingsFile(base.resolve("tool-settings.json").toString());
        FileTools tools = new FileTools(props);

        assertThat(tools.readFile("ai-settings.json"))
            .isEqualTo("Error: Path is protected (settings files and the configuration "
                + "directory are off limits): ai-settings.json");
        assertThat(tools.writeFile("ai-settings.json", "{}"))
            .isEqualTo("Error: Path is protected (settings files and the configuration "
                + "directory are off limits): ai-settings.json");
        // Other files in the same directory stay usable.
        assertThat(tools.writeFile("notes.txt", "ok")).isEqualTo("Wrote notes.txt (2 chars)");
    }

    @Test
    void refusesEverythingInsideTheConfiguredConfigDirectory(@TempDir Path base) throws Exception {
        Path config = Files.createDirectories(base.resolve("config"));
        Files.writeString(config.resolve("ai-settings.json"), "{\"apiKey\":\"sk-secret\"}");

        AppProperties props = new AppProperties();
        props.setAllowedBasePath(base.toString());
        props.setConfigDir(config.toString());
        FileTools tools = new FileTools(props);

        assertThat(tools.readFile("config/ai-settings.json"))
            .isEqualTo("Error: Path is protected (settings files and the configuration "
                + "directory are off limits): config/ai-settings.json");
        assertThat(tools.listFiles("config"))
            .isEqualTo("Error: Path is protected (settings files and the configuration "
                + "directory are off limits): config");
    }

    @Test
    void keepsTheBasePathUsableWhenItIsNestedInTheConfigDirectory(@TempDir Path root) throws Exception {
        Path base = Files.createDirectories(root.resolve("shared"));
        Files.writeString(root.resolve("ai-settings.json"), "{\"apiKey\":\"sk-secret\"}");

        AppProperties props = new AppProperties();
        props.setAllowedBasePath(base.toString());
        props.setConfigDir(root.toString());
        FileTools tools = new FileTools(props);

        assertThat(tools.writeFile("notes.txt", "ok")).isEqualTo("Wrote notes.txt (2 chars)");
        assertThat(tools.readFile("notes.txt")).isEqualTo("ok");
    }
}
