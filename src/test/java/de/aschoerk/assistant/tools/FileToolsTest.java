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
        assertThat(tools.readFile("notes/hello.txt", null, null, null, null)).isEqualTo("hi there");
    }

    @Test
    void writeOverwritesAnExistingFile(@TempDir Path base) throws Exception {
        Files.writeString(base.resolve("a.txt"), "old content");
        FileTools tools = tools(base);

        tools.writeFile("a.txt", "new");

        assertThat(tools.readFile("a.txt", null, null, null, null)).isEqualTo("new");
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

        assertThat(tools.readFile("../secret.txt", null, null, null, null))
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

        assertThat(tools(base).readFile("sub/../inside.txt", null, null, null, null)).isEqualTo("ok");
    }

    @Test
    void reportsMissingFilesDirectoriesAndNonFiles(@TempDir Path base) throws Exception {
        Files.createDirectories(base.resolve("sub"));
        FileTools tools = tools(base);

        assertThat(tools.readFile("nope.txt", null, null, null, null)).isEqualTo("Not a regular file");
        assertThat(tools.readFile("sub", null, null, null, null)).isEqualTo("Not a regular file");
        assertThat(tools.listFiles("nope")).isEqualTo("Path does not exist");
        assertThat(tools.listFiles("sub")).isEqualTo(""); // empty directory: no entries
    }

    @Test
    void truncatesLargeFilesAndReportsTheNextOffset(@TempDir Path base) throws Exception {
        Files.writeString(base.resolve("big.txt"), "x".repeat(100_001));

        String result = tools(base).readFile("big.txt", null, null, null, null);

        assertThat(result).startsWith("x".repeat(100_000));
        assertThat(result).endsWith(
            "\n[... truncated at char 100000 of 100001, line 1, continue with offset=100000]");
    }

    @Test
    void theTrailerNamesTheLineTheCutFellOn(@TempDir Path base) throws Exception {
        // Three lines of ten characters each; the cut lands inside the second line.
        Files.writeString(base.resolve("lines.txt"), "0123456789\nabcdefghij\nklmnopqrst\n");

        String result = tools(base).readFile("lines.txt", null, 15, null, null);

        assertThat(result).isEqualTo("0123456789\nabcd"
            + "\n[... truncated at char 15 of 33, line 2, continue with offset=15]");
    }

    @Test
    void honoursOffsetAndLimit(@TempDir Path base) throws Exception {
        Files.writeString(base.resolve("text.txt"), "0123456789");
        FileTools tools = tools(base);

        assertThat(tools.readFile("text.txt", 3, 4, null, null))
            .isEqualTo("3456\n[... truncated at char 7 of 10, line 1, continue with offset=7]");
        assertThat(tools.readFile("text.txt", 8, 100, null, null)).isEqualTo("89");
        assertThat(tools.readFile("text.txt", 20, 10, null, null)).isEqualTo("");
    }

    @Test
    void readsALineRangeLikeSed(@TempDir Path base) throws Exception {
        Files.writeString(base.resolve("lines.txt"), "one\ntwo\nthree\nfour\nfive\n");
        FileTools tools = tools(base);

        assertThat(tools.readFile("lines.txt", null, null, 2, 4)).isEqualTo("two\nthree\nfour");
        // No endLine reads to the end of the file.
        assertThat(tools.readFile("lines.txt", null, null, 4, null)).isEqualTo("four\nfive");
        assertThat(tools.readFile("lines.txt", null, null, 3, 3)).isEqualTo("three");
        // A range past the end yields what is there, a start past the end yields nothing.
        assertThat(tools.readFile("lines.txt", null, null, 4, 99)).isEqualTo("four\nfive");
        assertThat(tools.readFile("lines.txt", null, null, 9, null)).isEqualTo("");
        // startLine wins over offset, and a missing trailing newline is not invented.
        assertThat(tools.readFile("lines.txt", 3, null, 1, 1)).isEqualTo("one");
        Files.writeString(base.resolve("nonl.txt"), "a\nb");
        assertThat(tools.readFile("nonl.txt", null, null, 1, 2)).isEqualTo("a\nb");
    }

    @Test
    void aLineRangeIsCutAtTheLimitWithATrailer(@TempDir Path base) throws Exception {
        Files.writeString(base.resolve("lines.txt"), "aaaa\nbbbb\ncccc\ndddd\n");
        FileTools tools = tools(base);

        // Two whole lines fit in 10 characters, the third does not.
        assertThat(tools.readFile("lines.txt", null, 10, 1, null))
            .isEqualTo("aaaa\nbbbb\n[... truncated at line 2, continue with startLine=3]");
        // The first selected line alone exceeds the limit.
        assertThat(tools.readFile("lines.txt", null, 3, 2, 3))
            .isEqualTo("bbb\n[... truncated at char 3 of line 2]");
    }

    @Test
    void rejectsAnImpossibleLineRange(@TempDir Path base) throws Exception {
        Files.writeString(base.resolve("lines.txt"), "one\ntwo\n");
        FileTools tools = tools(base);

        assertThat(tools.readFile("lines.txt", null, null, 0, null))
            .isEqualTo("Error: startLine must be at least 1");
        assertThat(tools.readFile("lines.txt", null, null, 3, 2))
            .isEqualTo("Error: endLine must not be before startLine");
    }

    // ------------------------------------------------- editFile

    @Test
    void editReplacesExactlyOneOccurrence(@TempDir Path base) throws Exception {
        Files.writeString(base.resolve("a.txt"), "one\ntwo\nthree\n");
        FileTools tools = tools(base);

        assertThat(tools.editFile("a.txt", "two", "TWO"))
            .isEqualTo("Edited a.txt (replaced 3 chars with 3 chars at char 4)\n"
                + "lines 1-3 now read:\n1| one\n2| TWO\n3| three");
        assertThat(tools.readFile("a.txt", null, null, null, null)).isEqualTo("one\nTWO\nthree\n");
    }

    @Test
    void editDeletesTextWhenTheReplacementIsEmpty(@TempDir Path base) throws Exception {
        Files.writeString(base.resolve("a.txt"), "keep drop keep\n");
        FileTools tools = tools(base);

        assertThat(tools.editFile("a.txt", " drop", ""))
            .isEqualTo("Edited a.txt (replaced 5 chars with 0 chars at char 4)\n"
                + "line 1 now read:\n1| keep keep");
        assertThat(tools.readFile("a.txt", null, null, null, null)).isEqualTo("keep keep\n");
    }

    @Test
    void editRefusesWhenTheTextIsMissing(@TempDir Path base) throws Exception {
        Files.writeString(base.resolve("a.txt"), "hello\n");
        FileTools tools = tools(base);

        assertThat(tools.editFile("a.txt", "goodbye", "x"))
            .isEqualTo("Error: oldText not found in a.txt. Nothing was changed; "
                + "read the file again and copy the text exactly.");
        assertThat(tools.readFile("a.txt", null, null, null, null)).isEqualTo("hello\n");
    }

    @Test
    void editRefusesAnAmbiguousMatch(@TempDir Path base) throws Exception {
        Files.writeString(base.resolve("a.txt"), "x = 1\nx = 1\n");
        FileTools tools = tools(base);

        assertThat(tools.editFile("a.txt", "x = 1", "x = 2"))
            .isEqualTo("Error: oldText matches 2 times in a.txt (first at char 0). "
                + "Nothing was changed; include more surrounding lines so the match is unique.");
        assertThat(tools.readFile("a.txt", null, null, null, null)).isEqualTo("x = 1\nx = 1\n");
    }

    @Test
    void editShowsTheLinesAroundAMultiLineReplacement(@TempDir Path base) throws Exception {
        Files.writeString(base.resolve("a.txt"),
            "l1\nl2\nl3\nl4\nl5\nl6\nl7\nl8\nl9\nl10\n");
        FileTools tools = tools(base);

        // The replaced text spans lines 5 and 6; the replacement ends on line 7, so the
        // window is lines 3-9.
        assertThat(tools.editFile("a.txt", "l5\nl6", "L5\nL6\nL6b"))
            .isEqualTo("Edited a.txt (replaced 5 chars with 9 chars at char 12)\n"
                + "lines 3-9 now read:\n3| l3\n4| l4\n5| L5\n6| L6\n7| L6b\n8| l7\n9| l8");
    }

    @Test
    void editRefusesPathsThatEscapeTheAllowedBase(@TempDir Path base) {
        FileTools tools = tools(base);

        assertThat(tools.editFile("../evil.sh", "a", "b"))
            .isEqualTo("Error: Path traversal attempt blocked: ../evil.sh");
    }

    @Test
    void editRefusesMissingFilesDirectoriesAndEmptySearchText(@TempDir Path base) throws Exception {
        Files.createDirectories(base.resolve("sub"));
        FileTools tools = tools(base);

        assertThat(tools.editFile("nope.txt", "a", "b")).isEqualTo("Not a regular file: nope.txt");
        assertThat(tools.editFile("sub", "a", "b")).isEqualTo("Not a regular file: sub");
        Files.writeString(base.resolve("a.txt"), "hello\n");
        assertThat(tools.editFile("a.txt", "", "b"))
            .isEqualTo("Error: oldText must not be empty. Use writeFile to create a file.");
        assertThat(tools.editFile("a.txt", null, "b"))
            .isEqualTo("Error: oldText must not be empty. Use writeFile to create a file.");
    }

    @Test
    void editRefusesTheSettingsFiles(@TempDir Path base) throws Exception {
        Path settings = base.resolve("ai-settings.json");
        Files.writeString(settings, "{\"apiKey\":\"sk-secret\"}");

        AppProperties props = new AppProperties();
        props.setAllowedBasePath(base.toString());
        props.getAi().setSettingsFile(settings.toString());
        props.setToolsSettingsFile(base.resolve("tool-settings.json").toString());
        FileTools tools = new FileTools(props);

        assertThat(tools.editFile("ai-settings.json", "sk-secret", "sk-other"))
            .isEqualTo("Error: Path is protected (settings files and the configuration "
                + "directory are off limits): ai-settings.json");
        assertThat(Files.readString(settings)).isEqualTo("{\"apiKey\":\"sk-secret\"}");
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

        assertThat(tools.readFile("ai-settings.json", null, null, null, null))
            .isEqualTo("Error: Path is protected (settings files and the configuration "
                + "directory are off limits): ai-settings.json");
        assertThat(tools.writeFile("ai-settings.json", "{}"))
            .isEqualTo("Error: Path is protected (settings files and the configuration "
                + "directory are off limits): ai-settings.json");
        // Other files in the same directory stay usable.
        assertThat(tools.writeFile("notes.txt", "ok")).isEqualTo("Wrote notes.txt (2 chars)");
    }

    @Test
    void refusesTheApiTokenFile(@TempDir Path base) throws Exception {
        Path tokenFile = base.resolve("api-token");
        Files.writeString(tokenFile, "super-secret-api-token");

        AppProperties props = new AppProperties();
        props.setAllowedBasePath(base.toString());
        props.setApiTokenFile(tokenFile.toString());
        FileTools tools = new FileTools(props);

        assertThat(tools.readFile("api-token", null, null, null, null))
            .isEqualTo("Error: Path is protected (settings files and the configuration "
                + "directory are off limits): api-token");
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

        assertThat(tools.readFile("config/ai-settings.json", null, null, null, null))
            .isEqualTo("Error: Path is protected (settings files and the configuration "
                + "directory are off limits): config/ai-settings.json");
        assertThat(tools.listFiles("config"))
            .isEqualTo("Error: Path is protected (settings files and the configuration "
                + "directory are off limits): config");
    }

    // ------------------------------------------------- deleteFile

    @Test
    void deleteRemovesAFileTheAssistantCreated(@TempDir Path base) throws Exception {
        FileTools tools = tools(base);
        tools.writeFile("scratch/tmp.txt", "temp");

        assertThat(tools.deleteFile("scratch/tmp.txt")).isEqualTo("Deleted scratch/tmp.txt");
        assertThat(base.resolve("scratch/tmp.txt")).doesNotExist();
        // A file the assistant created leaves the changes list on deletion: there is no
        // original to restore.
        assertThat(tools.deleteFile("scratch/tmp.txt"))
            .isEqualTo("Not a regular file: scratch/tmp.txt");
    }

    @Test
    void deleteKeepsAPreExistingFileAsADeletedChange(@TempDir Path base) throws Exception {
        Files.writeString(base.resolve("keep.txt"), "original");
        // Keep the baseline store inside the temp dir instead of the working directory.
        AppProperties props = new AppProperties();
        props.setAllowedBasePath(base.toString());
        props.getChanges().setDir(base.resolve(".changes-store").toString());
        FileTools tools = new FileTools(props);

        assertThat(tools.deleteFile("keep.txt")).isEqualTo("Deleted keep.txt");
        assertThat(base.resolve("keep.txt")).doesNotExist();
        assertThat(base.resolve(".changes-store/manifest.json")).exists();
    }

    @Test
    void deleteRefusesDirectoriesMissingFilesAndTraversal(@TempDir Path base) throws Exception {
        Files.createDirectories(base.resolve("sub"));
        FileTools tools = tools(base);

        assertThat(tools.deleteFile("sub"))
            .isEqualTo("Refusing to delete a directory: sub (deleteFile removes single files only)");
        assertThat(tools.deleteFile("nope.txt")).isEqualTo("Not a regular file: nope.txt");
        assertThat(tools.deleteFile("../evil.sh"))
            .isEqualTo("Error: Path traversal attempt blocked: ../evil.sh");
    }

    @Test
    void deleteRefusesTheSettingsFiles(@TempDir Path base) throws Exception {
        Path settings = base.resolve("ai-settings.json");
        Files.writeString(settings, "{\"apiKey\":\"sk-secret\"}");

        AppProperties props = new AppProperties();
        props.setAllowedBasePath(base.toString());
        props.getAi().setSettingsFile(settings.toString());
        props.setToolsSettingsFile(base.resolve("tool-settings.json").toString());
        FileTools tools = new FileTools(props);

        assertThat(tools.deleteFile("ai-settings.json"))
            .isEqualTo("Error: Path is protected (settings files and the configuration "
                + "directory are off limits): ai-settings.json");
        assertThat(settings).exists();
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
        assertThat(tools.readFile("notes.txt", null, null, null, null)).isEqualTo("ok");
    }
}
