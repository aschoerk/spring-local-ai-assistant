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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Builds, serves and tests an Angular project under the allowed base path without going
 * through the shell.
 *
 * <p>Modelled on {@link MavenTools}: the command is an argument list run directly, there
 * is no shell, no quoting, no approval question and no allowlist entry, so Angular
 * development works with {@code SHELL_ENABLED=false}. Only a fixed set of actions is
 * offered ({@code install}, {@code build}, {@code serve}, {@code test}), so the tool
 * cannot be used as a way around a switched-off shell tool: no npm script, no package
 * name, no {@code -D} property and no arbitrary argument can be passed.</p>
 *
 * <p>The Angular CLI is started as {@code node node_modules/@angular/cli/bin/ng.js}, so
 * no {@code npm run} indirection and no {@code .bin} shim is involved. {@code npm} is
 * only used for {@code install}, where the dependency tree has to be resolved from the
 * {@code package.json}.</p>
 *
 * <p>npm needs a writable cache and a writable home directory for its log files. Both are
 * pointed at {@code /tmp} rather than at the real {@code $HOME}, so the run never touches
 * the user's home directory (the configuration directory lives there) and works when
 * that directory is not writable for this process.</p>
 */
@Component
public class AngularTools {

    /** Environment variables passed to node/npm. Everything else (API keys, tokens) is dropped. */
    private static final List<String> ENV_PASSTHROUGH =
        List.of("PATH", "LANG", "LC_ALL", "LC_CTYPE", "TERM", "TZ", "USER", "LOGNAME", "JAVA_HOME");

    /** The actions the model may ask for. */
    private static final List<String> ALLOWED_ACTIONS =
        List.of("install", "build", "serve", "test");

    /** The browser test filter is a spec file path, never a shell fragment. */
    private static final Pattern TEST_FILE = Pattern.compile("[A-Za-z0-9_./-]+");

    /** A grep pattern for the browser test filter: one line of printable characters. */
    private static final Pattern TEST_GREP = Pattern.compile("[\\p{Print}]{1,200}");

    private final AppProperties props;
    private final String nodeExecutable;
    private final String npmCli;
    private final String bwrapExecutable;
    private final String setprivExecutable;

    @org.springframework.beans.factory.annotation.Autowired
    public AngularTools(AppProperties props) {
        this(props, detectNode(), detectNpmCli(), Sandbox.detectBwrap(), Sandbox.detectSetpriv());
    }

    /** Seam for tests: pass {@code null} to simulate a missing binary. */
    AngularTools(AppProperties props, String node, String npmCli, String bwrap, String setpriv) {
        this.props = props;
        this.nodeExecutable = node;
        this.npmCli = npmCli;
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

    /** The npm CLI script, started through node so no {@code npm} shim is needed. */
    private static String detectNpmCli() {
        for (String candidate : List.of(
                "/usr/lib/node_modules/npm/bin/npm-cli.js",
                "/usr/local/lib/node_modules/npm/bin/npm-cli.js")) {
            if (Files.isRegularFile(Paths.get(candidate))) {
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

    /** The directory the Angular CLI runs in: the given path, or the base path itself. */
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
        Build, serve or test an Angular project under the allowed base path and return the \
        console output. action is one of: "install" (npm install, resolves package.json into \
        node_modules), "build" (ng build), "serve" (ng serve on the configured port, killed \
        after the timeout), "test" (ng test, optionally narrowed with testFile and testGrep). \
        relativePath is the directory holding angular.json (e.g. "ui") and defaults to the \
        base path. testFile is one spec file relative to that directory (e.g. \
        "src/app/settings/settings-page.spec.ts"); testGrep narrows the run to test titles \
        matching a pattern. Only these actions are accepted — no npm script name and no \
        arbitrary arguments. It needs no approval question and works when command execution \
        is switched off. The run is killed after the configured Angular timeout.""")
    public String runAngular(String action, String testFile, String testGrep, String relativePath) {
        String act = action == null ? "" : action.trim().toLowerCase();
        if (!ALLOWED_ACTIONS.contains(act)) {
            return "Error: action must be one of " + String.join(", ", ALLOWED_ACTIONS)
                + " (got: " + action + ").";
        }
        if (nodeExecutable == null) {
            return "Error: node was not found on this machine.";
        }
        String fileArg = testFile == null ? "" : testFile.trim();
        if (!fileArg.isEmpty()) {
            if (!"test".equals(act)) {
                return "Error: testFile only applies to the 'test' action.";
            }
            if (!TEST_FILE.matcher(fileArg).matches() || fileArg.contains("..")) {
                return "Error: testFile must be a spec file path relative to the project "
                    + "(letters, digits, _ . / -), got: " + testFile;
            }
        }
        String grepArg = testGrep == null ? "" : testGrep.trim();
        if (!grepArg.isEmpty()) {
            if (!"test".equals(act)) {
                return "Error: testGrep only applies to the 'test' action.";
            }
            if (!TEST_GREP.matcher(grepArg).matches()) {
                return "Error: testGrep must be one line of at most 200 printable characters.";
            }
        }

        Path dir;
        try {
            dir = projectDir(relativePath);
        } catch (IOException e) {
            return "Error: " + e.getMessage();
        }
        if (!Files.isRegularFile(dir.resolve("angular.json"))) {
            return "No angular.json in " + (relativePath == null || relativePath.isBlank() ? "." : relativePath)
                + " — runAngular only runs Angular projects inside the allowed base path.";
        }

        Path ngCli = dir.resolve("node_modules/@angular/cli/bin/ng.js");
        if (!"install".equals(act) && !Files.isRegularFile(ngCli)) {
            return "No node_modules/@angular/cli/bin/ng.js in " + dir
                + " — run the 'install' action first.";
        }
        if ("install".equals(act) && npmCli == null) {
            return "Error: the npm CLI was not found on this machine.";
        }
        if (!fileArg.isEmpty()) {
            Path filePath = dir.resolve(fileArg).normalize();
            if (!filePath.startsWith(dir)) {
                return "Error: testFile escapes the project directory: " + testFile;
            }
            if (!Files.isRegularFile(filePath)) {
                return "Error: test file not found: " + fileArg;
            }
        }

        List<String> ngArgs = new ArrayList<>();
        switch (act) {
            case "install" -> ngArgs.addAll(List.of("install", "--no-audit", "--no-fund"));
            case "build" -> ngArgs.add("build");
            case "serve" -> ngArgs.addAll(List.of("serve", "--no-open"));
            default -> {
                ngArgs.add("test");
                ngArgs.add("--watch=false");
                if (!fileArg.isEmpty()) {
                    ngArgs.add("--include");
                    ngArgs.add(fileArg);
                }
                if (!grepArg.isEmpty()) {
                    ngArgs.add("--grep");
                    ngArgs.add(grepArg);
                }
            }
        }

        List<String> command = new ArrayList<>();
        if (setprivExecutable != null) {
            command.add(setprivExecutable);
            command.add("--no-new-privs");
        }
        if (bwrapExecutable != null) {
            List<String> sandboxArgs = new ArrayList<>(
                Sandbox.arguments(bwrapExecutable, props, dir, true, List.of(), roBindBack(nodeExecutable)));
            // Sandbox.arguments ends with "--". The npm/ng environment goes in front of it:
            // inside the sandbox the inherited HOME is the real one, and npm must not write
            // its cache and logs there.
            int end = sandboxArgs.lastIndexOf("--");
            sandboxArgs.addAll(end, List.of(
                "--setenv", "HOME", "/tmp",
                "--setenv", "npm_config_cache", "/tmp/npm-cache",
                "--setenv", "npm_config_update_notifier", "false",
                "--setenv", "NG_CLI_ANALYTICS", "false",
                "--setenv", "CI", "true"));
            command.addAll(sandboxArgs);
        }
        command.add(nodeExecutable);
        command.add("install".equals(act) ? npmCli : ngCli.toString());
        command.addAll(ngArgs);

        ProcessBuilder builder = new ProcessBuilder(command);
        builder.directory(dir.toFile());
        builder.redirectErrorStream(true);
        Map<String, String> env = builder.environment();
        env.clear();
        for (String name : ENV_PASSTHROUGH) {
            String value = System.getenv(name);
            if (value != null && !value.isBlank()) {
                env.put(name, value);
            }
        }
        env.putIfAbsent("PATH", "/usr/local/bin:/usr/bin:/bin");
        // npm's cache and log directory: never the real home directory, which holds the
        // configuration directory and may be read-only for this process.
        env.put("HOME", "/tmp");
        env.put("npm_config_cache", "/tmp/npm-cache");
        env.put("npm_config_update_notifier", "false");
        env.put("NG_CLI_ANALYTICS", "false");
        env.put("CI", "true");

        int timeoutSeconds = Math.max(1, props.getAngularTimeoutSeconds());
        int maxChars = Math.max(100, props.getShellMaxOutputChars());
        Process process = null;
        try {
            process = builder.start();
            // No interactive input: the CLI must never wait on stdin (serve, prompts).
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
            sb.append("\ncommand: ");
            sb.append("install".equals(act) ? "npm " : "ng ");
            sb.append(String.join(" ", ngArgs));
            sb.append("\noutput:\n").append(truncate(output, maxChars));
            return sb.toString();
        } catch (IOException e) {
            return "Error: could not run node: " + e.getMessage();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (process != null) {
                process.destroyForcibly();
            }
            return "Error: ng " + String.join(" ", ngArgs) + " was interrupted";
        }
    }

    /**
     * Paths that must stay readable after {@code $HOME} is replaced by an empty tmpfs:
     * the directory tree that holds {@code node} (an nvm install lives under {@code $HOME}).
     */
    private static List<Path> roBindBack(String nodeExecutable) {
        List<Path> keep = new ArrayList<>();
        String home = System.getenv("HOME");
        if (home != null && !home.isBlank() && nodeExecutable != null) {
            Path homePath = Path.of(home).toAbsolutePath().normalize();
            Path node = Path.of(nodeExecutable).toAbsolutePath().normalize();
            if (node.startsWith(homePath)) {
                Path top = homePath.relativize(node).getName(0);
                keep.add(homePath.resolve(top));
            }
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

    /** True when node and the npm CLI are available; used by tests and diagnostics. */
    boolean nodeAvailable() {
        if (nodeExecutable == null) {
            return false;
        }
        try {
            Process process = new ProcessBuilder(nodeExecutable, "--version")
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

    /** Exposed for diagnostics: the environment the Angular run gets. */
    Map<String, String> sanitisedEnv() {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("HOME", "/tmp");
        env.put("npm_config_cache", "/tmp/npm-cache");
        return env;
    }
}
