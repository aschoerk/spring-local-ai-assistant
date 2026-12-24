package de.aschoerk.assistant.tools;

import de.aschoerk.assistant.config.AppProperties;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Runs Maven builds under the allowed base path without going through the shell.
 *
 * <p>The command is built as an argument list and run directly: no shell, no quoting, no
 * approval question and no allowlist entry. That makes it usable with
 * {@code SHELL_ENABLED=false}, where a build would otherwise be impossible.</p>
 *
 * <p>Only a fixed set of lifecycle goals is offered. Arbitrary goals, plugin prefixes
 * ({@code exec:java}, {@code dependency:get}) and {@code -D} properties are refused, so
 * the tool cannot be used as a way around a switched-off shell tool.</p>
 */
@Component
public class MavenTools {

    /** Environment variables passed to Maven. Everything else (API keys, tokens) is dropped. */
    private static final List<String> ENV_PASSTHROUGH =
        List.of("PATH", "HOME", "LANG", "LC_ALL", "LC_CTYPE", "TERM", "TZ", "USER", "LOGNAME", "JAVA_HOME");

    /** The lifecycle goals the model may ask for. */
    private static final Set<String> ALLOWED_GOALS =
        Set.of("validate", "compile", "test", "package", "verify", "clean");

    /** A test filter is a class name, optionally with a wildcard — never a shell fragment. */
    private static final Pattern TEST_FILTER = Pattern.compile("[A-Za-z0-9_.$*]+");

    private final AppProperties props;
    private final String mvnExecutable;
    /** {@code setpriv} path when available, so Maven runs with no-new-privs. */
    private final String setprivExecutable;
    /** {@code bwrap} path when available; used to mask the configuration directory. */
    private final String bwrapExecutable;

    public MavenTools(AppProperties props) {
        this.props = props;
        this.mvnExecutable = findMvn();
        this.setprivExecutable = Sandbox.detectSetpriv();
        this.bwrapExecutable = Sandbox.detectBwrap();
    }

    private static String findMvn() {
        for (String candidate : List.of("/usr/bin/mvn", "/usr/local/bin/mvn", "/bin/mvn")) {
            if (Files.isExecutable(Paths.get(candidate))) {
                return candidate;
            }
        }
        return "mvn";
    }

    private Path basePath() {
        return Paths.get(props.getAllowedBasePath()).toAbsolutePath().normalize();
    }

    private Path resolveSafe(String relative) throws IOException {
        Path basePath = basePath();
        Path resolved = basePath.resolve(relative == null || relative.isBlank() ? "." : relative)
            .normalize();
        if (!resolved.startsWith(basePath)) {
            throw new IOException("Path traversal attempt blocked: " + relative);
        }
        if (props.isProtected(resolved)) {
            throw new IOException("Path is protected (settings files and the configuration "
                + "directory are off limits): " + relative);
        }
        return resolved;
    }

    /** The directory the build runs in: the given path, or the base path itself. */
    private Path projectDir(String relativePath) throws IOException {
        Path dir = resolveSafe(relativePath);
        if (Files.isRegularFile(dir)) {
            dir = dir.getParent();
        }
        if (!Files.isDirectory(dir)) {
            throw new IOException("Not a directory: " + relativePath);
        }
        return dir;
    }

    @Tool(description = """
        Run a Maven build on a project with a pom.xml under the allowed base path and return \
        the console output. goals is one or more of validate, compile, test, package, verify, \
        clean (space or comma separated, e.g. "test" or "clean test"); no plugin goals and no \
        -D properties are accepted. testFilter optionally narrows the 'test' goal to one test \
        class or pattern (e.g. "ToolSettingsServiceTest" or "*Settings*Test"). relativePath is \
        the directory holding the pom.xml and defaults to the base path. The build needs no \
        approval question and works when command execution is switched off. It is killed \
        after the configured Maven timeout, so ask for the goals you need rather than a full \
        release build.""")
    public String runMaven(String goals, String testFilter, String relativePath) {
        List<String> goalList = parseGoals(goals);
        if (goalList == null) {
            return "Error: goals must be one or more of " + String.join(", ", sortedGoals())
                + " (got: " + goals + ").";
        }
        String filter = testFilter == null ? "" : testFilter.trim();
        if (!filter.isEmpty() && !TEST_FILTER.matcher(filter).matches()) {
            return "Error: testFilter must be a test class name or pattern (letters, digits, "
                + "underscore, dot, dollar, asterisk), got: " + testFilter;
        }
        if (!filter.isEmpty() && !goalList.contains("test")) {
            return "Error: testFilter only applies to the 'test' goal.";
        }

        Path dir;
        try {
            dir = projectDir(relativePath);
        } catch (IOException e) {
            return "Error: " + e.getMessage();
        }
        if (!Files.isRegularFile(dir.resolve("pom.xml"))) {
            return "No pom.xml in " + (relativePath == null || relativePath.isBlank() ? "." : relativePath)
                + " — runMaven only builds Maven projects inside the allowed base path.";
        }

        List<String> command = new ArrayList<>();
        if (setprivExecutable != null) {
            command.add(setprivExecutable);
            command.add("--no-new-privs");
        }
        boolean sandboxed = props.isShellSandbox() && bwrapExecutable != null;
        if (props.isShellSandbox() && !sandboxed) {
            List<Path> maskedDirs = Sandbox.maskedDirectories(props);
            if (!maskedDirs.isEmpty() || !Sandbox.maskedFiles(props, maskedDirs).isEmpty()) {
                return "Error: the shell sandbox is unavailable (bubblewrap is not installed), so "
                    + "runMaven would expose the settings files. Install 'bwrap' or set "
                    + "SHELL_SANDBOX=false to accept that risk.";
            }
        }
        if (sandboxed) {
            command.addAll(Sandbox.arguments(bwrapExecutable, props, dir,
                List.of("JAVA_HOME"), List.of()));
        }
        command.add(mvnExecutable);
        // Batch mode and no transfer progress: the output stays readable for the model.
        command.add("-B");
        command.add("-ntp");
        // The repository under the base path: inside the sandbox $HOME is an empty tmpfs,
        // so ~/.m2/repository is neither visible nor writable. Passing the property on the
        // command line works for every mvn version, MAVEN_OPTS is set as well.
        Path repository = Sandbox.mavenRepository(props);
        if (repository != null) {
            command.add("-Dmaven.repo.local=" + repository);
        }
        Path settings = Sandbox.mavenSettings(props);
        if (settings != null) {
            command.add("-s");
            command.add(settings.toString());
        }
        command.add("-f");
        command.add(dir.resolve("pom.xml").toString());
        command.addAll(goalList);
        if (!filter.isEmpty()) {
            command.add("-Dtest=" + filter);
        }

        ProcessBuilder builder = new ProcessBuilder(command);
        builder.directory(dir.toFile());
        Map<String, String> env = builder.environment();
        env.clear();
        if (!sandboxed) {
            for (String name : ENV_PASSTHROUGH) {
                String value = System.getenv(name);
                if (value != null && !value.isBlank()) {
                    env.put(name, value);
                }
            }
            env.putIfAbsent("PATH", "/usr/local/bin:/usr/bin:/bin");
            // Without the sandbox $HOME is the real one, but the repository under the base
            // path is the one the sandboxed runs use — keep both on the same repository.
            String mavenOpts = Sandbox.mavenOpts(props);
            if (mavenOpts != null) {
                env.put("MAVEN_OPTS", mavenOpts);
            }
        }
        builder.redirectErrorStream(true);

        int timeoutSeconds = Math.max(1, props.getMavenTimeoutSeconds());
        int maxChars = Math.max(100, props.getShellMaxOutputChars());
        Process process = null;
        try {
            process = builder.start();
            // No interactive input: Maven must never wait on stdin.
            process.getOutputStream().close();
            final Process running = process;
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            Thread reader = Thread.ofVirtual().start(
                () -> drain(running.getInputStream(), buffer, maxChars * 2));

            boolean finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
            if (!finished) {
                process.destroy();
                if (!process.waitFor(3, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                }
            }
            reader.join(5000);
            String output = buffer.toString(StandardCharsets.UTF_8).stripTrailing();

            StringBuilder sb = new StringBuilder();
            sb.append("exitCode: ").append(finished ? process.exitValue() : "timeout");
            if (!finished) {
                sb.append(" (killed after ").append(timeoutSeconds).append("s)");
            }
            sb.append("\nworkingDirectory: ").append(dir);
            sb.append("\ncommand: mvn ").append(String.join(" ", goalList));
            if (!filter.isEmpty()) {
                sb.append(" -Dtest=").append(filter);
            }
            sb.append("\noutput:\n").append(truncate(output, maxChars));
            return sb.toString();
        } catch (IOException e) {
            return "Error: could not run mvn: " + e.getMessage();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (process != null) {
                process.destroyForcibly();
            }
            return "Error: mvn " + String.join(" ", goalList) + " was interrupted";
        }
    }

    /** Splits the goal string and checks every entry against the whitelist. */
    private static List<String> parseGoals(String goals) {
        if (goals == null || goals.isBlank()) {
            return null;
        }
        List<String> parsed = new ArrayList<>();
        for (String raw : goals.trim().split("[\\s,]+")) {
            if (raw.isEmpty()) {
                continue;
            }
            if (!ALLOWED_GOALS.contains(raw)) {
                return null;
            }
            if (!parsed.contains(raw)) {
                parsed.add(raw);
            }
        }
        return parsed.isEmpty() ? null : parsed;
    }

    private static List<String> sortedGoals() {
        return ALLOWED_GOALS.stream().sorted().toList();
    }

    /** Reads the process output, keeping at most {@code limit} bytes but draining the pipe. */
    private static void drain(InputStream in, ByteArrayOutputStream out, int limit) {
        byte[] chunk = new byte[8192];
        try (InputStream stream = in) {
            int read;
            while ((read = stream.read(chunk)) >= 0) {
                int room = limit - out.size();
                if (room > 0) {
                    out.write(chunk, 0, Math.min(read, room));
                }
            }
        } catch (IOException e) {
            // The process was killed or the pipe closed; whatever was read is kept.
        }
    }

    private static String truncate(String text, int max) {
        if (text.length() <= max) {
            return text;
        }
        return text.substring(0, max) + "\n...(truncated at " + max + " chars)";
    }

    /** True when Maven is available; used by tests and diagnostics. */
    boolean mvnAvailable() {
        try {
            Process process = new ProcessBuilder(mvnExecutable, "-v")
                .redirectErrorStream(true).start();
            process.getInputStream().readAllBytes();
            return process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
