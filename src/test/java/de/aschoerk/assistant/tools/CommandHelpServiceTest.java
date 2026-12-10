package de.aschoerk.assistant.tools;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link CommandHelpService}: the name validation, the process runner and
 * the output cap.
 *
 * <p>The runner is exercised with fake scripts in a temp directory, so the tests do not
 * depend on the host's man pages or on which commands are installed.</p>
 */
class CommandHelpServiceTest {

    /** A service whose {@code man} is guaranteed to be missing. */
    private static CommandHelpService serviceWithoutMan() {
        return new CommandHelpService(null, null);
    }

    @Test
    void rejectsACommandLineInsteadOfABareName() {
        CommandHelpService service = serviceWithoutMan();

        for (String bad : new String[] {null, "", "   ", "git status", "git; rm -rf /",
                "cat /etc/passwd", "$(id)", "`id`", "a".repeat(65), "git|less"}) {
            Map<String, Object> result = service.help(bad);
            assertThat(result).as("input: %s", bad).containsKey("error");
        }
    }

    @Test
    void acceptsPlainCommandNames() {
        CommandHelpService service = serviceWithoutMan();

        // A name that certainly has no man page and no --help: the ladder ends in "none".
        Map<String, Object> result = service.help("definitely-not-a-real-command-xyz");

        assertThat(result).doesNotContainKey("error");
        assertThat(result.get("name")).isEqualTo("definitely-not-a-real-command-xyz");
        assertThat(result.get("via")).isEqualTo("none");
        assertThat(String.valueOf(result.get("text"))).contains("No help available");
    }

    @Test
    void fallsBackToHelpFlagWhenManIsMissing(@TempDir Path tempDir) throws Exception {
        Path script = tempDir.resolve("fakecmd");
        Files.writeString(script, "#!/bin/sh\nif [ \"$1\" = \"--help\" ]; then echo 'FAKE USAGE'; exit 0; fi\nexit 1\n");
        script.toFile().setExecutable(true);

        CommandHelpService service = serviceWithoutMan();
        CommandHelpService.Result result = service.run(java.util.List.of(script.toString(), "--help"));

        assertThat(result).isNotNull();
        assertThat(result.exitCode()).isZero();
        assertThat(result.text()).contains("FAKE USAGE");
    }

    @Test
    void mergesStderrIntoTheHelpText(@TempDir Path tempDir) throws Exception {
        Path script = tempDir.resolve("stderrhelp");
        Files.writeString(script, "#!/bin/sh\necho 'usage on stderr' >&2\nexit 2\n");
        script.toFile().setExecutable(true);

        CommandHelpService service = serviceWithoutMan();
        CommandHelpService.Result result = service.run(java.util.List.of(script.toString(), "--help"));

        assertThat(result).isNotNull();
        assertThat(result.exitCode()).isEqualTo(2);
        assertThat(result.text()).contains("usage on stderr");
    }

    @Test
    void truncatesLongHelpText() {
        String longText = "x".repeat(CommandHelpService.MAX_CHARS + 500);

        String truncated = CommandHelpService.truncate(longText);

        assertThat(truncated).hasSize(CommandHelpService.MAX_CHARS);
        assertThat(CommandHelpService.truncate("short")).isEqualTo("short");
        assertThat(CommandHelpService.truncate(null)).isEmpty();
    }
}
