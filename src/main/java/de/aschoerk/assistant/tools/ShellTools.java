package de.aschoerk.assistant.tools;

import de.aschoerk.assistant.config.AppProperties;
import de.aschoerk.assistant.service.ChatEventListener;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Runs shell commands on the local machine as the current (non-privileged) user.
 * Privilege-escalation commands are rejected; everything else is allowed.
 *
 * <p>Commands run inside a <a href="https://github.com/containers/bubblewrap">bubblewrap</a>
 * sandbox when it is available: the configuration directory (which holds
 * {@code ai-settings.json} with the API key) is replaced by an empty, read-only tmpfs,
 * and the environment is scrubbed down to a small allowlist so secrets passed to the
 * JVM as environment variables do not leak through {@code env}.</p>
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

    /**
     * Environment variables passed into the sandbox. Everything else — notably
     * {@code AI_API_KEY} / {@code OPENROUTER_API_KEY} — is dropped.
     */
    private static final List<String> PASSTHROUGH_ENV =
        List.of("PATH", "HOME", "LANG", "LC_ALL", "LC_CTYPE", "TERM", "TZ", "USER", "LOGNAME", "SHELL");

    private final AppProperties props;
    private final ShellApprovalService approvals;
    private final String shellExecutable;
    /** {@code setpriv} path when available, so commands run with no-new-privs. */
    private final String setprivExecutable;
    /** {@code bwrap} path when available; used to mask the configuration directory. */
    private final String bwrapExecutable;

    @org.springframework.beans.factory.annotation.Autowired
    public ShellTools(AppProperties props, ShellApprovalService approvals) {
        this.props = props;
        this.approvals = approvals;
        this.shellExecutable = detectShell();
        this.setprivExecutable = detectSetpriv();
        this.bwrapExecutable = detectBwrap();
    }

    /**
     * Shell tools without an approval prompt: commands always run with the configured
     * timeout. Used by tests and by direct (non-chat) invocations.
     */
    public ShellTools(AppProperties props) {
        this(props, new ShellApprovalService(props, null));
    }

    /** True when bubblewrap is installed, so commands can run inside the sandbox. */
    public boolean isSandboxAvailable() {
        return bwrapExecutable != null;
    }

    private static String detectShell() {
        for (String candidate : List.of("/bin/bash", "/usr/bin/bash", "/bin/sh", "/usr/bin/sh")) {
            if (new File(candidate).canExecute()) {
                return candidate;
            }
        }
        return "sh";
    }

    /**
     * {@code setpriv --no-new-privs} makes setuid binaries (sudo, su, pkexec) unable to gain
     * privileges for the command and everything it starts. This is the kernel-level backstop
     * behind the command filter: even a bypass cannot escalate.
     */
    private static String detectSetpriv() {
        for (String candidate : List.of("/usr/bin/setpriv", "/bin/setpriv")) {
            if (new File(candidate).canExecute()) {
                return candidate;
            }
        }
        return null;
    }

    private static String detectBwrap() {
        for (String candidate : List.of("/usr/bin/bwrap", "/bin/bwrap", "/usr/local/bin/bwrap")) {
            if (new File(candidate).canExecute()) {
                return candidate;
            }
        }
        return null;
    }

    @Tool(description = """
        Execute a shell command on the local machine as the current non-privileged user and return \
        its exit code, stdout and stderr. Use this for anything the other tools cannot do: \
        inspecting processes, git, package listings, running scripts, grepping, etc. \
        Privilege-escalation commands (sudo, su, doas, pkexec) are rejected. \
        Commands run non-interactively, so avoid programs that wait for input; \
        add flags such as -y, --no-pager or redirect stdin where needed. \
        The command has a limited runtime, so long-running processes should be started detached \
        (e.g. with nohup ... &) or avoided. The user is asked whether the command may run \
        without that timeout; allowlisted command prefixes run unbounded right away. \
        The configuration directory (settings files, API key) is not readable or writable from \
        the shell, and only a small set of environment variables is passed through.""")
    public String runShellCommand(String command, String workingDirectory) {
        if (!props.isShellEnabled()) {
            return "Shell tool is disabled. Enable it on the settings page.";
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

        List<Path> maskedDirs = maskedDirectories();
        List<Path> maskedFileList = maskedFiles(maskedDirs);
        if (props.isShellSandbox() && bwrapExecutable == null
                && !(maskedDirs.isEmpty() && maskedFileList.isEmpty())) {
            return "Error: the shell sandbox is unavailable (bubblewrap is not installed), so the " +
                "settings files could be read. Install 'bwrap' or set SHELL_SANDBOX=false " +
                "to accept that risk.";
        }

        ShellApprovalService.Decision decision = approvals.requestApproval(
            command, ToolInvocationContext.listener());
        if (decision == ShellApprovalService.Decision.DENY) {
            return "Refused: the user did not allow this command to run.";
        }
        // ALLOW_ONCE / ALLOW_SESSION / ALLOW_FOREVER run without a timeout; TIMEOUT (nobody
        // answered) and ALWAYS_ASK (the user wants to be asked again) fall back to the
        // configured limit so an unattended run cannot hang.
        boolean unbounded = decision != ShellApprovalService.Decision.TIMEOUT
            && decision != ShellApprovalService.Decision.ALWAYS_ASK;

        Process proc = null;
        try {
            int timeoutSeconds = props.getShellTimeoutSeconds();
            List<String> argv = new ArrayList<>();
            if (setprivExecutable != null) {
                // Kernel backstop: no setuid binary may gain privileges from here on.
                argv.add(setprivExecutable);
                argv.add("--no-new-privs");
            }
            if (props.isShellSandbox() && bwrapExecutable != null) {
                argv.addAll(sandboxArguments(cwd, maskedDirs, maskedFileList));
            }
            argv.add(shellExecutable);
            argv.add("-c");
            argv.add(command);
            ProcessBuilder pb = new ProcessBuilder(argv);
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

            boolean finished = unbounded
                ? waitUnbounded(process)
                : process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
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

            String err = stderr.toString(StandardCharsets.UTF_8);
            if (finished && process.exitValue() != 0 && err.startsWith("bwrap:")) {
                return "Error: the shell sandbox could not be started: " + err.trim()
                    + "\nInstall bubblewrap or set SHELL_SANDBOX=false to run commands unsandboxed.";
            }

            StringBuilder sb = new StringBuilder();
            sb.append("exitCode: ").append(finished ? process.exitValue() : "timeout");
            if (!finished) {
                sb.append(" (killed after ").append(timeoutSeconds).append("s)");
            } else if (unbounded) {
                sb.append(" (no timeout)");
            }
            sb.append("\nworkingDirectory: ").append(cwd);
            sb.append("\nstdout:\n").append(truncate(stdout.toString(StandardCharsets.UTF_8)));
            sb.append("\nstderr:\n").append(truncate(err));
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

    /** Waits for the process without a timeout; returns false only when interrupted. */
    private static boolean waitUnbounded(Process process) {
        try {
            process.waitFor();
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * The directories replaced by an empty tmpfs inside the sandbox. The allowed base path
     * is excluded: it is bound back afterwards, so a sandbox directory nested in the
     * configuration directory stays usable.
     */
    private List<Path> maskedDirectories() {
        List<Path> masked = new ArrayList<>();
        Path base = props.allowedBaseDirectory();
        for (Path dir : props.protectedDirectories()) {
            if (dir.getParent() == null) {
                continue; // never mask "/" — that would wipe /dev, /proc and the base bind
            }
            if (base != null && dir.equals(base)) {
                continue; // the user explicitly shared the configuration directory
            }
            if (!Files.isDirectory(dir)) {
                continue;
            }
            masked.add(dir);
        }
        return masked;
    }

    /**
     * The settings files replaced by {@code /dev/null} inside the sandbox. Files inside a
     * masked directory are skipped — the directory mask already hides them.
     */
    private List<Path> maskedFiles(List<Path> maskedDirs) {
        List<Path> masked = new ArrayList<>();
        for (Path file : props.protectedFiles()) {
            if (!Files.isRegularFile(file)) {
                continue;
            }
            boolean insideMaskedDir = false;
            for (Path dir : maskedDirs) {
                if (file.startsWith(dir)) {
                    insideMaskedDir = true;
                    break;
                }
            }
            if (!insideMaskedDir) {
                masked.add(file);
            }
        }
        return masked;
    }

    /**
     * bubblewrap arguments that bind the host read-write, mask the configuration
     * directories and settings files, re-bind the allowed base path and scrub the
     * environment.
     */
    private List<String> sandboxArguments(Path cwd, List<Path> maskedDirs, List<Path> maskedFiles) {
        List<String> args = new ArrayList<>();
        args.add(bwrapExecutable);
        args.add("--bind");
        args.add("/");
        args.add("/");
        args.add("--dev");
        args.add("/dev");
        args.add("--proc");
        args.add("/proc");
        args.add("--unshare-ipc");
        args.add("--unshare-uts");
        args.add("--unshare-cgroup-try");
        args.add("--die-with-parent");
        args.add("--new-session");

        // Environment: only a small allowlist, so AI_API_KEY and friends never show up in `env`.
        args.add("--clearenv");
        Map<String, String> env = new LinkedHashMap<>();
        for (String name : PASSTHROUGH_ENV) {
            String value = System.getenv(name);
            if (value != null && !value.isBlank()) {
                env.put(name, value);
            }
        }
        env.putIfAbsent("PATH", "/usr/local/bin:/usr/bin:/bin");
        env.put("TMPDIR", "/tmp");
        for (Map.Entry<String, String> entry : env.entrySet()) {
            args.add("--setenv");
            args.add(entry.getKey());
            args.add(entry.getValue());
        }

        for (Path dir : maskedDirs) {
            args.add("--tmpfs");
            args.add(dir.toString());
        }

        Path base = props.allowedBaseDirectory();
        if (base != null && Files.isDirectory(base)) {
            args.add("--bind");
            args.add(base.toString());
            args.add(base.toString());
        }

        // Read-only only after the base path was bound back: bwrap cannot create a mount
        // point inside a read-only tmpfs, and a bind mount stays writable when its parent
        // is remounted read-only.
        for (Path dir : maskedDirs) {
            args.add("--remount-ro");
            args.add(dir.toString());
        }

        // Individual settings files: an empty, read-only /dev/null in their place.
        for (Path file : maskedFiles) {
            args.add("--ro-bind");
            args.add("/dev/null");
            args.add(file.toString());
        }

        args.add("--chdir");
        args.add(cwd.toString());
        args.add("--");
        return args;
    }

    private Path resolveWorkingDirectory(String workingDirectory) throws IOException {
        Path basePath = Paths.get(props.getAllowedBasePath()).toAbsolutePath().normalize();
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
        if (props.isProtected(resolved)) {
            throw new IOException("working directory is in the protected configuration directory: " + resolved);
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
        int limit = props.getShellMaxOutputChars() * 4; // bytes, generous: UTF-8 can be up to 4 bytes/char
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
        int maxOutputChars = props.getShellMaxOutputChars();
        if (text.length() <= maxOutputChars) {
            return text;
        }
        return text.substring(0, maxOutputChars) + "\n...(truncated at " + maxOutputChars + " chars)";
    }
}
