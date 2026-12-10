package de.aschoerk.assistant.tools;

import de.aschoerk.assistant.config.AppProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Unit tests for {@link ShellTools}: command execution, output capture, the
 * privilege-escalation filter and the timeout/EOF handling.
 *
 * <p>These run real short-lived commands, so they need a POSIX shell (the project
 * already relies on one in production).</p>
 */
class ShellToolsTest {

    private static AppProperties props(Path base) {
        AppProperties props = new AppProperties();
        props.setAllowedBasePath(base.toString());
        // These tests cover command execution, not the sandbox: run them unsandboxed so
        // they do not depend on bubblewrap being installed.
        props.setShellSandbox(false);
        return props;
    }

    private static ShellTools tools(Path base) {
        return new ShellTools(props(base));
    }

    @Test
    void runsACommandAndCapturesStdout(@TempDir Path base) {
        String out = tools(base).runShellCommand("echo hello", null);

        assertThat(out)
            .contains("exitCode: 0")
            .contains("stdout:\nhello");
    }

    @Test
    void reportsTheExitCodeAndStderr(@TempDir Path base) {
        String out = tools(base).runShellCommand("echo oops >&2; exit 3", null);

        assertThat(out)
            .contains("exitCode: 3")
            .contains("stderr:\noops");
    }

    @Test
    void runsInTheRequestedSubdirectory(@TempDir Path base) throws Exception {
        Files.createDirectories(base.resolve("sub"));

        String out = tools(base).runShellCommand("pwd", "sub");

        assertThat(out).contains("workingDirectory: "
            + base.toAbsolutePath().normalize().resolve("sub"));
    }

    @Test
    void rejectsAnUnknownWorkingDirectory(@TempDir Path base) {
        String out = tools(base).runShellCommand("pwd", "does-not-exist");

        assertThat(out).startsWith("Error: working directory does not exist");
    }

    @Test
    void givesCommandsAnImmediateEofOnStdin(@TempDir Path base) {
        // Without the closed stdin this would block until the timeout.
        String out = tools(base).runShellCommand("cat", null);

        assertThat(out).contains("exitCode: 0");
    }

    @Test
    void killsCommandsThatRunTooLong(@TempDir Path base) {
        AppProperties props = props(base);
        props.setShellTimeoutSeconds(1);

        String out = new ShellTools(props).runShellCommand("sleep 30", null);

        assertThat(out).contains("exitCode: timeout (killed after 1s)");
    }

    @Test
    void refusesPrivilegeEscalationCommands(@TempDir Path base) {
        ShellTools tools = tools(base);

        assertThat(tools.runShellCommand("sudo ls /root", null))
            .startsWith("Refused: command contains privilege escalation (sudo)");
        assertThat(tools.runShellCommand("su -c id", null))
            .startsWith("Refused: command contains privilege escalation (su)");
        assertThat(tools.runShellCommand("doas -u root id", null))
            .startsWith("Refused:");
    }

    @Test
    void refusesPrivilegeEscalationHiddenBehindWrappersSeparatorsOrSubstitution(@TempDir Path base) {
        ShellTools tools = tools(base);

        // Leading env assignment plus a wrapper.
        assertThat(tools.runShellCommand("env FOO=1 sudo id", null)).startsWith("Refused:");
        assertThat(tools.runShellCommand("FOO=1 sudo id", null)).startsWith("Refused:");
        // After a pipeline / command list separator.
        assertThat(tools.runShellCommand("echo hi | sudo tee /etc/x", null)).startsWith("Refused:");
        assertThat(tools.runShellCommand("true && sudo id", null)).startsWith("Refused:");
        // Inside a command substitution or a subshell.
        assertThat(tools.runShellCommand("echo $(sudo id)", null)).startsWith("Refused:");
        assertThat(tools.runShellCommand("(sudo id)", null)).startsWith("Refused:");
    }

    @Test
    void doesNotRefuseHarmlessCommandsMentioningForbiddenWords(@TempDir Path base) {
        // 'suspend'/'superuser' must not trip the word-level check.
        assertThat(tools(base).runShellCommand("echo supersudo", null))
            .contains("exitCode: 0")
            .contains("supersudo");
    }

    @Test
    void isDisabledByConfiguration(@TempDir Path base) {
        AppProperties props = props(base);
        props.setShellEnabled(false);

        assertThat(new ShellTools(props).runShellCommand("echo hi", null))
            .isEqualTo("Shell tool is disabled. Enable it on the settings page.");
    }

    @Test
    void rejectsAnEmptyCommand(@TempDir Path base) {
        assertThat(tools(base).runShellCommand("   ", null))
            .isEqualTo("Error: command must not be empty.");
    }

    // ------------------------------------------------- config directory protection

    @Test
    void refusesAWorkingDirectoryInTheProtectedConfigDirectory(@TempDir Path root) throws Exception {
        Path base = Files.createDirectories(root.resolve("shared"));
        Path config = Files.createDirectories(root.resolve("config"));
        AppProperties props = props(base);
        props.setConfigDir(config.toString());

        String out = new ShellTools(props).runShellCommand("pwd", "../config");

        assertThat(out).startsWith("Error: working directory is in the protected configuration directory");
    }

    @Test
    void masksTheConfigDirectoryInsideTheSandbox(@TempDir Path root) throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/bwrap")), "bubblewrap is not installed");
        Path base = Files.createDirectories(root.resolve("shared"));
        Path config = Files.createDirectories(root.resolve("config"));
        Path settings = config.resolve("ai-settings.json");
        Files.writeString(settings, "{\"apiKey\":\"sk-super-secret\"}");

        AppProperties props = props(base);
        props.setConfigDir(config.toString());
        props.setShellSandbox(true);

        String out = new ShellTools(props).runShellCommand(
            "cat " + settings + " 2>&1; echo x > " + config.resolve("new.json") + " 2>&1; echo done", null);

        assertThat(out)
            .doesNotContain("sk-super-secret")
            .contains("done");
        // The base path stays writable even though it is nested in the masked directory.
        assertThat(new ShellTools(props).runShellCommand("echo hi > inside.txt && cat inside.txt", null))
            .contains("stdout:\nhi");
    }

    @Test
    void masksTheSettingsFilesInsideTheSandbox(@TempDir Path root) throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/bwrap")), "bubblewrap is not installed");
        Path base = Files.createDirectories(root.resolve("shared"));
        Path settings = root.resolve("ai-settings.json");
        Files.writeString(settings, "{\"apiKey\":\"sk-super-secret\"}");

        AppProperties props = props(base);
        props.getAi().setSettingsFile(settings.toString());
        props.setToolsSettingsFile(root.resolve("tool-settings.json").toString());
        props.setShellSandbox(true);

        String out = new ShellTools(props).runShellCommand(
            "cat " + settings + " 2>&1; echo x > " + settings + " 2>&1; echo done", null);

        assertThat(out)
            .doesNotContain("sk-super-secret")
            .contains("done");
        // The rest of the directory stays usable.
        assertThat(new ShellTools(props).runShellCommand("ls " + root + " | wc -l", null))
            .contains("exitCode: 0");
    }

    @Test
    void masksTheApiTokenFileInsideTheSandbox(@TempDir Path root) throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/bwrap")), "bubblewrap is not installed");
        Path base = Files.createDirectories(root.resolve("shared"));
        Path tokenFile = root.resolve("api-token");
        Files.writeString(tokenFile, "super-secret-api-token");

        AppProperties props = props(base);
        props.setApiTokenFile(tokenFile.toString());
        props.setShellSandbox(true);

        Path control = base.resolve("control.txt");
        Files.writeString(control, "visible");

        String out = new ShellTools(props).runShellCommand(
            "cat " + tokenFile + " 2>&1; cat " + control, null);

        // The token file is replaced by an empty, read-only /dev/null: nothing is printed.
        assertThat(out)
            .doesNotContain("super-secret-api-token")
            .contains("visible");
    }

    @Test
    void doesNotLeakEnvironmentSecretsIntoTheSandbox(@TempDir Path root) throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/bwrap")), "bubblewrap is not installed");
        Path base = Files.createDirectories(root.resolve("shared"));
        AppProperties props = props(base);
        props.setShellSandbox(true);

        // The test JVM's environment is what the sandbox scrubs; assert the allowlist only.
        String out = new ShellTools(props).runShellCommand("env | cut -d= -f1 | sort", null);

        assertThat(out)
            .doesNotContain("AI_API_KEY")
            .doesNotContain("OPENROUTER_API_KEY")
            .contains("PATH");
    }

    @Test
    void refusesToRunWhenTheSandboxIsRequiredButMissing(@TempDir Path root) throws Exception {
        Path base = Files.createDirectories(root.resolve("shared"));
        Path config = Files.createDirectories(root.resolve("config"));
        AppProperties props = props(base);
        props.setConfigDir(config.toString());
        props.setShellSandbox(true);

        ShellTools tools = new ShellTools(props);
        // Only meaningful on machines without bubblewrap; with bwrap the command runs sandboxed.
        String out = tools.runShellCommand("echo hi", null);
        if (Files.isExecutable(Path.of("/usr/bin/bwrap"))) {
            assertThat(out).contains("stdout:\nhi");
        } else {
            assertThat(out).startsWith("Error: the shell sandbox is unavailable");
        }
    }
}
