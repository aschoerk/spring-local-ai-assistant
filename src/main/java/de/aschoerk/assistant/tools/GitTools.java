package de.aschoerk.assistant.tools;

import de.aschoerk.assistant.config.AppProperties;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.stereotype.Component;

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

/**
 * Read-only git queries under the allowed base path.
 *
 * <p>Each command is built as an argument list and run directly, without a shell: no
 * quoting, no operators, no approval question and no allowlist entry. Only inspection
 * commands are offered here — {@code commit}, {@code push}, {@code checkout} and the
 * rest stay on the shell path, where the approval dialog and the allowlists apply.</p>
 */
@Component
public class GitTools {

    private static final List<String> ENV_PASSTHROUGH =
        List.of("PATH", "HOME", "LANG", "LC_ALL", "LC_CTYPE", "TERM", "TZ", "USER", "LOGNAME");

    private final AppProperties props;
    private final String gitExecutable;

    public GitTools(AppProperties props) {
        this.props = props;
        this.gitExecutable = findGit();
    }

    private static String findGit() {
        for (String candidate : List.of("/usr/bin/git", "/usr/local/bin/git", "/bin/git")) {
            if (Files.isExecutable(Paths.get(candidate))) {
                return candidate;
            }
        }
        return "git";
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

    /** The directory a git command runs in: the given path, or the base path itself. */
    private Path repoDir(String relativePath) throws IOException {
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
        Show the working tree status of the git repository under the allowed base path \\
        (git status --short --branch). relativePath is any directory inside the \\
        repository; the repository root is found from there.""")
    public String gitStatus(String relativePath) {
        return run(relativePath, List.of("status", "--short", "--branch"));
    }

    @Tool(description = """
        Show the uncommitted changes as a diff (git diff --stat, plus the full diff when \\
        path is given). relativePath is a directory inside the repository; path optionally \\
        limits the diff to one file or directory inside the allowed base path.""")
    public String gitDiff(String relativePath, String path) {
        List<String> args = new ArrayList<>(List.of("diff"));
        if (path == null || path.isBlank()) {
            args.add("--stat");
        } else {
            try {
                Path target = resolveSafe(path);
                args.add("--");
                args.add(basePath().relativize(target).toString());
            } catch (IOException e) {
                return "Error: " + e.getMessage();
            }
        }
        return run(relativePath, args);
    }

    @Tool(description = """
        Show the most recent commits of the repository under the allowed base path as \\
        one line per commit (git log --oneline). count defaults to 10 and is capped at \\
        100.""")
    public String gitLog(String relativePath, Integer count) {
        int n = count == null || count <= 0 ? 10 : Math.min(count, 100);
        return run(relativePath, List.of("log", "-n", String.valueOf(n), "--oneline"));
    }

    /** Runs one git command in the repository directory and returns its output. */
    private String run(String relativePath, List<String> gitArgs) {
        Path dir;
        try {
            dir = repoDir(relativePath);
        } catch (IOException e) {
            return "Error: " + e.getMessage();
        }
        if (!Files.exists(dir.resolve(".git")) && !hasGitDirUpwards(dir)) {
            return "Not a git repository: " + relativePath;
        }
        List<String> command = new ArrayList<>();
        command.add(gitExecutable);
        command.add("-C");
        command.add(dir.toString());
        command.add("--no-pager");
        command.addAll(gitArgs);

        ProcessBuilder builder = new ProcessBuilder(command);
        builder.directory(dir.toFile());
        Map<String, String> env = builder.environment();
        env.clear();
        for (String name : ENV_PASSTHROUGH) {
            String value = System.getenv(name);
            if (value != null && !value.isBlank()) {
                env.put(name, value);
            }
        }
        env.putIfAbsent("PATH", "/usr/local/bin:/usr/bin:/bin");
        // Never let git prompt for credentials or open an editor.
        env.put("GIT_TERMINAL_PROMPT", "0");
        env.put("GIT_PAGER", "cat");
        builder.redirectErrorStream(true);

        try {
            Process process = builder.start();
            String output;
            try (InputStream in = process.getInputStream()) {
                output = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            if (!process.waitFor(props.getShellTimeoutSeconds(), TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return "Error: git " + String.join(" ", gitArgs)
                    + " did not finish within " + props.getShellTimeoutSeconds() + " s";
            }
            int exit = process.exitValue();
            String trimmed = output.stripTrailing();
            if (exit != 0) {
                return "Error: git " + String.join(" ", gitArgs) + " exited with " + exit
                    + (trimmed.isEmpty() ? "" : ":\n" + truncate(trimmed));
            }
            return trimmed.isEmpty() ? "(no output)" : truncate(trimmed);
        } catch (IOException e) {
            return "Error: could not run git: " + e.getMessage();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "Error: git " + String.join(" ", gitArgs) + " was interrupted";
        }
    }

    private static boolean hasGitDirUpwards(Path dir) {
        for (Path p = dir.getParent(); p != null; p = p.getParent()) {
            if (Files.exists(p.resolve(".git"))) {
                return true;
            }
        }
        return false;
    }

    private String truncate(String text) {
        int max = props.getShellMaxOutputChars();
        if (text.length() <= max) {
            return text;
        }
        return text.substring(0, max) + "\n...(truncated at " + max + " chars)";
    }

    /** True when git is available; used by tests and diagnostics. */
    boolean gitAvailable() {
        try {
            Process process = new ProcessBuilder(gitExecutable, "--version")
                .redirectErrorStream(true).start();
            process.getInputStream().readAllBytes();
            return process.waitFor(5, TimeUnit.SECONDS) && process.exitValue() == 0;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
