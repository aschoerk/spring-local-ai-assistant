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
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Runs the Playwright UI tests of a project under the allowed base path without going
 * through the shell.
 *
 * <p>Modelled on {@link MavenTools}: the command is an argument list, there is no shell,
 * no quoting, no approval question and no allowlist entry. The run happens inside a
 * bubblewrap sandbox with a read-only root, so the test process can write only under the
 * allowed base path and {@code /tmp}; the configuration directory and the settings files
 * are masked and only a small set of environment variables is passed through.</p>
 *
 * <p>Without bubblewrap the tool refuses to run: a test process that could read the
 * settings files would be a way around the protection the shell tool enforces.</p>
 */
@Component
public class PlaywrightTools {

    /** A spec is a path relative to the project directory, never a shell fragment. */
    private static final Pattern SPEC = Pattern.compile("[A-Za-z0-9_./-]+");

    /** The grep pattern is one line of printable characters. */
    private static final Pattern GREP = Pattern.compile("[\\p{Print}]{1,200}");

    private final AppProperties props;
    private final String nodeExecutable;
    private final String bwrapExecutable;
    private final String setprivExecutable;

    @org.springframework.beans.factory.annotation.Autowired
    public PlaywrightTools(AppProperties props) {
        this(props, detectNode(), Sandbox.detectBwrap(), Sandbox.detectSetpriv());
    }

    /** Seam for tests: pass {@code null} to simulate a missing binary. */
    PlaywrightTools(AppProperties props, String node, String bwrap, String setpriv) {
        this.props = props;
        this.nodeExecutable = node;
        this.bwrapExecutable = bwrap;
        this.setprivExecutable = setpriv;
    }

    private static String detectNode() {
        for (String candidate : List.of("/usr/bin/node", "/usr/local/bin/node", "/bin/node")) {
            if (Files.isExecutable(Paths.get(candidate))) {
                return candidate;
            }
        }
        return null;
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

    /** The directory the tests run in: the given path, or the base path itself. */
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
        Run the Playwright UI tests of a project under the allowed base path and return the \
        console output. relativePath is the directory holding playwright.config.js (defaults \
        to the base path). spec optionally names one test file relative to that directory \
        (e.g. "tests/changes.spec.js"); grep optionally narrows to test titles matching a \
        pattern. The run happens inside a bubblewrap sandbox: the root file system is \
        read-only, only the allowed base path and /tmp are writable, the configuration \
        directory and settings files are masked, and only a small set of environment \
        variables is passed through. It needs no approval question and no command execution. \
        It is killed after the configured Playwright timeout.""")
    public String runPlaywright(String spec, String grep, String relativePath) {
        if (bwrapExecutable == null) {
            return "Error: the JS test tool requires bubblewrap (bwrap) so the configuration "
                + "directory stays hidden from the test process. Install 'bwrap'.";
        }
        if (nodeExecutable == null) {
            return "Error: node was not found on this machine.";
        }
        Path dir;
        try {
            dir = projectDir(relativePath);
        } catch (IOException e) {
            return "Error: " + e.getMessage();
        }
        Path cli = dir.resolve("node_modules/@playwright/test/cli.js");
        if (!Files.isRegularFile(cli)) {
            return "No node_modules/@playwright/test/cli.js in " + dir
                + " — run npm install in the e2e directory first.";
        }
        if (!Files.isRegularFile(dir.resolve("playwright.config.js"))
                && !Files.isRegularFile(dir.resolve("playwright.config.ts"))) {
            return "No playwright.config.js in " + dir
                + " — runPlaywright only runs Playwright projects inside the allowed base path.";
        }
        String specArg = spec == null ? "" : spec.trim();
        if (!specArg.isEmpty()) {
            if (!SPEC.matcher(specArg).matches() || specArg.contains("..")) {
                return "Error: spec must be a test file path relative to the project "
                    + "(letters, digits, _ . / -), got: " + spec;
            }
            Path specPath = dir.resolve(specArg).normalize();
            if (!specPath.startsWith(dir)) {
                return "Error: spec escapes the project directory: " + spec;
            }
            if (!Files.isRegularFile(specPath)) {
                return "Error: test file not found: " + specArg;
            }
        }
        String grepArg = grep == null ? "" : grep.trim();
        if (!grepArg.isEmpty() && !GREP.matcher(grepArg).matches()) {
            return "Error: grep must be one line of at most 200 printable characters.";
        }

        List<String> command = new ArrayList<>();
        if (setprivExecutable != null) {
            command.add(setprivExecutable);
            command.add("--no-new-privs");
        }
        command.addAll(Sandbox.arguments(bwrapExecutable, props, dir, true,
            List.of("PLAYWRIGHT_BROWSERS_PATH"), roBindBack(nodeExecutable)));
        command.add(nodeExecutable);
        command.add(cli.toString());
        command.add("test");
        if (!specArg.isEmpty()) {
            command.add(specArg);
        }
        if (!grepArg.isEmpty()) {
            command.add("--grep");
            command.add(grepArg);
        }
        command.add("--reporter=line");

        ProcessBuilder builder = new ProcessBuilder(command);
        builder.directory(dir.toFile());
        builder.redirectErrorStream(true);

        int timeoutSeconds = Math.max(1, props.getPlaywrightTimeoutSeconds());
        int maxChars = Math.max(100, props.getShellMaxOutputChars());
        Process process = null;
        try {
            process = builder.start();
            // No interactive input: Playwright must never wait on stdin.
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
            sb.append("\ncommand: playwright test");
            if (!specArg.isEmpty()) {
                sb.append(' ').append(specArg);
            }
            if (!grepArg.isEmpty()) {
                sb.append(" --grep ").append(grepArg);
            }
            sb.append("\noutput:\n").append(truncate(output, maxChars));
            return sb.toString();
        } catch (IOException e) {
            return "Error: could not run node: " + e.getMessage();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (process != null) {
                process.destroyForcibly();
            }
            return "Error: playwright test was interrupted";
        }
    }

    /**
     * Paths that must stay readable after {@code $HOME} is replaced by an empty tmpfs:
     * the directory tree that holds {@code node} (an nvm install lives under {@code $HOME})
     * and the Playwright browser cache.
     */
    private static List<Path> roBindBack(String nodeExecutable) {
        List<Path> keep = new ArrayList<>();
        String home = System.getenv("HOME");
        if (home != null && !home.isBlank() && nodeExecutable != null) {
            Path homePath = Path.of(home).toAbsolutePath().normalize();
            Path node = Path.of(nodeExecutable).toAbsolutePath().normalize();
            if (node.startsWith(homePath)) {
                // Bind the top-level directory below HOME that holds node (e.g. ~/.nvm).
                Path top = homePath.relativize(node).getName(0);
                keep.add(homePath.resolve(top));
            }
        }
        String browsers = System.getenv("PLAYWRIGHT_BROWSERS_PATH");
        if (browsers != null && !browsers.isBlank()) {
            keep.add(Path.of(browsers).toAbsolutePath().normalize());
        } else if (home != null && !home.isBlank()) {
            keep.add(Path.of(home).toAbsolutePath().normalize().resolve(".cache/ms-playwright"));
        }
        return keep;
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
}
