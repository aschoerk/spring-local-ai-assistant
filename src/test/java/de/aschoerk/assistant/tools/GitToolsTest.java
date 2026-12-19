package de.aschoerk.assistant.tools;

import de.aschoerk.assistant.config.AppProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Unit tests for {@link GitTools} against a throwaway repository in the temp dir.
 */
class GitToolsTest {

    private static GitTools tools(Path base) {
        AppProperties props = new AppProperties();
        props.setAllowedBasePath(base.toString());
        return new GitTools(props);
    }

    private static void git(Path dir, String... args) throws Exception {
        java.util.List<String> command = new java.util.ArrayList<>();
        command.add("git");
        command.add("-C");
        command.add(dir.toString());
        command.addAll(java.util.List.of(args));
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.environment().put("GIT_AUTHOR_NAME", "Test");
        builder.environment().put("GIT_AUTHOR_EMAIL", "test@example.com");
        builder.environment().put("GIT_COMMITTER_NAME", "Test");
        builder.environment().put("GIT_COMMITTER_EMAIL", "test@example.com");
        builder.redirectErrorStream(true);
        Process process = builder.start();
        process.getInputStream().readAllBytes();
        int exit = process.waitFor();
        if (exit != 0) {
            throw new IllegalStateException("git " + String.join(" ", args) + " exited " + exit);
        }
    }

    @BeforeEach
    void requireGit() {
        assumeTrue(tools(Path.of(".")).gitAvailable(), "git is not installed");
    }

    @Test
    void reportsStatusDiffAndLog(@TempDir Path base) throws Exception {
        git(base, "init", "-q", "-b", "main");
        Files.writeString(base.resolve("a.txt"), "one\n");
        git(base, "add", "a.txt");
        git(base, "commit", "-q", "-m", "first commit");
        Files.writeString(base.resolve("a.txt"), "one\ntwo\n");

        GitTools tools = tools(base);

        assertThat(tools.gitStatus(null)).contains("main").contains("a.txt");
        assertThat(tools.gitDiff(null, null)).contains("a.txt");
        assertThat(tools.gitDiff(null, "a.txt")).contains("+two");
        assertThat(tools.gitLog(null, 5)).contains("first commit");
    }

    @Test
    void refusesPathsThatEscapeTheAllowedBase(@TempDir Path base) {
        assertThat(tools(base).gitStatus("../elsewhere"))
            .isEqualTo("Error: Path traversal attempt blocked: ../elsewhere");
    }

    @Test
    void reportsADirectoryThatIsNotARepository(@TempDir Path base) throws Exception {
        Files.createDirectories(base.resolve("plain"));

        assertThat(tools(base).gitStatus("plain")).isEqualTo("Not a git repository: plain");
        assertThat(tools(base).gitStatus("missing")).isEqualTo("Error: Not a directory: missing");
    }

    @Test
    void refusesTheSettingsFiles(@TempDir Path base) throws Exception {
        Path settings = base.resolve("ai-settings.json");
        Files.writeString(settings, "{}");

        AppProperties props = new AppProperties();
        props.setAllowedBasePath(base.toString());
        props.getAi().setSettingsFile(settings.toString());
        props.setToolsSettingsFile(base.resolve("tool-settings.json").toString());
        GitTools tools = new GitTools(props);

        assertThat(tools.gitStatus("ai-settings.json"))
            .isEqualTo("Error: Path is protected (settings files and the configuration "
                + "directory are off limits): ai-settings.json");
    }
}
