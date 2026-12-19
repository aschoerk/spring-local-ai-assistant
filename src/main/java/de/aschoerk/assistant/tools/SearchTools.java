package de.aschoerk.assistant.tools;

import de.aschoerk.assistant.config.AppProperties;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Stream;

/**
 * Text search under the allowed base path, without going through the shell.
 *
 * <p>Same sandbox as {@link FileTools}: the path is resolved against
 * {@code app.allowed-base-path} and protected files and directories are skipped. A search
 * therefore works with the shell tool switched off and without an approval question.</p>
 */
@Component
public class SearchTools {

    /** Files larger than this are skipped instead of being read into memory. */
    private static final long MAX_FILE_BYTES = 5L * 1024 * 1024;
    /** Hard cap on the number of reported matches. */
    private static final int MAX_MATCHES = 200;

    private final AppProperties props;

    public SearchTools(AppProperties props) {
        this.props = props;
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

    @Tool(description = """
        Search the text files under the allowed base path for a regular expression and \\
        return one line per match as path:line: text. Relative paths only. relativePath \\
        defaults to the base path itself and may name a single file; glob optionally \\
        limits the search to file names matching it, e.g. *.java or *.md. The settings \\
        files and the configuration directory are skipped, as are binary files and files \\
        larger than 5 MB. Prefer this over runShellCommand with grep: it needs no shell \\
        approval and stays available when shell access is switched off.""")
    public String grepFiles(String pattern, String relativePath, String glob) {
        if (pattern == null || pattern.isEmpty()) {
            return "Error: pattern must not be empty.";
        }
        Pattern compiled;
        try {
            compiled = Pattern.compile(pattern);
        } catch (PatternSyntaxException e) {
            return "Error: invalid regular expression: " + e.getDescription();
        }
        PathMatcher matcher = null;
        if (glob != null && !glob.isBlank()) {
            try {
                matcher = FileSystems.getDefault().getPathMatcher("glob:" + glob.trim());
            } catch (IllegalArgumentException e) {
                return "Error: invalid glob: " + glob;
            }
        }
        try {
            Path start = resolveSafe(relativePath);
            if (!Files.exists(start)) {
                return "Path does not exist";
            }
            List<String> matches = new ArrayList<>();
            boolean truncated = false;
            int[] files = {0};
            if (Files.isRegularFile(start)) {
                files[0]++;
                truncated = searchFile(start, compiled, matches);
            } else {
                final PathMatcher nameMatcher = matcher;
                List<Path> candidates;
                try (Stream<Path> walk = Files.walk(start)) {
                    candidates = walk.filter(Files::isRegularFile)
                        .filter(p -> !props.isProtected(p))
                        .filter(p -> nameMatcher == null
                            || nameMatcher.matches(p.getFileName()))
                        .sorted()
                        .toList();
                }
                for (Path file : candidates) {
                    files[0]++;
                    if (searchFile(file, compiled, matches)) {
                        truncated = true;
                        break;
                    }
                }
            }
            if (matches.isEmpty()) {
                return "No matches in " + files[0] + " file(s)";
            }
            StringBuilder out = new StringBuilder(String.join("\n", matches));
            if (truncated) {
                out.append("\n[... stopped after ").append(matches.size())
                    .append(" matches; narrow the pattern, the path or the glob]");
            }
            return out.toString();
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }
    }

    /** Adds the matches of one file; returns true when the match cap was reached. */
    private boolean searchFile(Path file, Pattern pattern, List<String> matches) {
        try {
            if (Files.size(file) > MAX_FILE_BYTES) {
                return false;
            }
            String content = Files.readString(file);
            if (content.indexOf('\0') >= 0) {
                return false; // binary
            }
            Path base = basePath();
            String name = base.relativize(file).toString();
            String[] lines = content.split("\r?\n", -1);
            for (int i = 0; i < lines.length; i++) {
                if (pattern.matcher(lines[i]).find()) {
                    matches.add(name + ":" + (i + 1) + ": " + lines[i]);
                    if (matches.size() >= MAX_MATCHES) {
                        return true;
                    }
                }
            }
            return false;
        } catch (IOException e) {
            // An unreadable file (permissions, race) is skipped rather than failing the search.
            return false;
        }
    }
}
