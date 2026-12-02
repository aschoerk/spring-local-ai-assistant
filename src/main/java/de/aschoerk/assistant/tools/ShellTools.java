package de.aschoerk.assistant.tools;

import de.aschoerk.assistant.config.AppProperties;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Runs shell commands on the local machine as the current (non-privileged) user.
 * Privilege-escalation commands are rejected; everything else is allowed.
 */
@Component
public class ShellTools {

    /** Commands that would run something as another (usually root) user. */
    private static final Set<String> FORBIDDEN_COMMANDS =
        Set.of("sudo", "sudoedit", "su", "doas", "pkexec", "runas", "setpriv");

    /** Wrappers that may precede the actual command; their options are skipped. */
    private static final Set<String> WRAPPERS =
        Set.of("env", "nohup", "exec", "command", "builtin", "time", "nice",
               "ionice", "stdbuf", "timeout", "xargs", "watch", "setsid");

    private final Path basePath;
    private final boolean enabled;
    private final int timeoutSeconds;
    private final int maxOutputChars;
    private final String shellExecutable;

    public ShellTools(AppProperties props) {
        this.basePath = Paths.get(props.getAllowedBasePath()).toAbsolutePath().normalize();
        this.enabled = props.isShellEnabled();
        this.timeoutSeconds = props.getShellTimeoutSeconds();
        this.maxOutputChars = props.getShellMaxOutputChars();
        this.shellExecutable = detectShell();
    }

    private static String detectShell() {
        for (String candidate : List.of("/bin/bash", "/usr/bin/bash", "/bin/sh", "/usr/bin/sh")) {
            if (new File(candidate).canExecute()) {
                return candidate;
            }
        }
        return "sh";
    }

    @Tool(description = """
        Execute a shell command on the local machine as the current non-privileged user and return \
        its exit code, stdout and stderr. Use this for anything the other tools cannot do: \
        inspecting processes, git, package listings, running scripts, grepping, etc. \
        Privilege-escalation commands (sudo, su, doas, pkexec) are rejected. \
        Commands run non-interactively, so avoid programs that wait for input; \
        add flags such as -y, --no-pager or redirect stdin where needed. \
        The command has a limited runtime, so long-running processes should be started detached \
        (e.g. with nohup ... &) or avoided.""")
    public String runShellCommand(String command, String workingDirectory) {
        if (!enabled) {
            return "Shell tool is disabled (app.shell-enabled=false).";
        }
        if (command == null || command.isBlank()) {
            return "Error: command must not be empty.";
        }
        String violation = checkForbidden(command);
        if (violation != null) {
            return "Refused: command contains privilege escalation (" + violation + "). " +
                "Only non-privileged commands are allowed.";
        }

        Path cwd;
        try {
            cwd = resolveWorkingDirectory(workingDirectory);
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }

        Process proc = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(shellExecutable, "-c", command);
            pb.directory(cwd.toFile());
            pb.redirectErrorStream(false);
            proc = pb.start();
            final Process process = proc;

            // No interactive input: give the command an immediate EOF on stdin.
            process.getOutputStream().close();

            ByteArrayOutputStream stdout = new ByteArrayOutputStream();
            ByteArrayOutputStream stderr = new ByteArrayOutputStream();
            Thread outReader = Thread.ofVirtual().start(() -> drain(process.getInputStream(), stdout));
            Thread errReader = Thread.ofVirtual().start(() -> drain(process.getErrorStream(), stderr));

            boolean finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
            if (!finished) {
                process.destroy();
                if (!process.waitFor(3, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                }
                outReader.join(1000);
                errReader.join(1000);
            } else {
                outReader.join(5000);
                errReader.join(5000);
            }

            StringBuilder sb = new StringBuilder();
            sb.append("exitCode: ").append(finished ? process.exitValue() : "timeout");
            if (!finished) {
                sb.append(" (killed after ").append(timeoutSeconds).append("s)");
            }
            sb.append("\nworkingDirectory: ").append(cwd);
            sb.append("\nstdout:\n").append(truncate(stdout.toString(StandardCharsets.UTF_8)));
            sb.append("\nstderr:\n").append(truncate(stderr.toString(StandardCharsets.UTF_8)));
            return sb.toString();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (proc != null) {
                proc.destroyForcibly();
            }
            return "Error: interrupted while waiting for command.";
        } catch (Exception e) {
            if (proc != null) {
                proc.destroyForcibly();
            }
            return "Error: " + e.getMessage();
        }
    }

    private Path resolveWorkingDirectory(String workingDirectory) throws IOException {
        if (workingDirectory == null || workingDirectory.isBlank() || ".".equals(workingDirectory)) {
            return basePath;
        }
        Path resolved = Paths.get(workingDirectory);
        if (!resolved.isAbsolute()) {
            resolved = basePath.resolve(resolved);
        }
        resolved = resolved.toAbsolutePath().normalize();
        if (!resolved.toFile().isDirectory()) {
            throw new IOException("working directory does not exist: " + resolved);
        }
        return resolved;
    }

    /** Returns the offending token, or null when the command is acceptable. */
    private static String checkForbidden(String command) {
        // Split on shell separators, subshell starts and command substitutions.
        for (String segment : command.split("[;&|\\n`()]|\\$\\(", -1)) {
            String violation = findInCommandPosition(segment);
            if (violation != null) {
                return violation;
            }
        }
        return null;
    }

    /** Walks a single command segment and inspects its command position, skipping wrappers. */
    private static String findInCommandPosition(String segment) {
        String[] words = segment.trim().split("\\s+");
        boolean expectCommand = true;
        for (String word : words) {
            if (word.isEmpty()) {
                continue;
            }
            // Leading environment assignments: FOO=bar sudo ... -> keep looking for the command
            if (expectCommand && word.matches("[A-Za-z_][A-Za-z0-9_]*=.*")) {
                continue;
            }
            if (expectCommand) {
                if (FORBIDDEN_COMMANDS.contains(word.toLowerCase(Locale.ROOT))) {
                    return word;
                }
                if (WRAPPERS.contains(word.toLowerCase(Locale.ROOT))) {
                    expectCommand = false; // skip this wrapper and its options
                    continue;
                }
                return null; // first real word is a harmless command
            }
            // Inside a wrapper: skip its options/arguments until the wrapped command shows up
            if (word.startsWith("-") || word.matches("\\d+(\\.\\d+)?[smhd]?")
                || word.matches("[A-Za-z_][A-Za-z0-9_]*=.*")) {
                continue;
            }
            if (FORBIDDEN_COMMANDS.contains(word.toLowerCase(Locale.ROOT))) {
                return word;
            }
            break;
        }
        return null;
    }

    private void drain(InputStream in, ByteArrayOutputStream sink) {
        byte[] buffer = new byte[8192];
        int limit = maxOutputChars * 4; // bytes, generous: UTF-8 can be up to 4 bytes/char
        try (in) {
            int read;
            while (sink.size() < limit && (read = in.read(buffer)) != -1) {
                int toWrite = Math.min(read, limit - sink.size());
                sink.write(buffer, 0, toWrite);
            }
            // keep draining so the process never blocks on a full pipe
            while (in.read(buffer) != -1) {
                // discard
            }
        } catch (IOException ignored) {
            // stream closed because the process was killed
        }
    }

    private String truncate(String text) {
        if (text == null) {
            return "";
        }
        if (text.length() <= maxOutputChars) {
            return text;
        }
        return text.substring(0, maxOutputChars) + "\n...(truncated at " + maxOutputChars + " chars)";
    }
}
