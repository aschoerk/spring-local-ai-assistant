package de.aschoerk.assistant.tools;

import de.aschoerk.assistant.config.AppProperties;
import de.aschoerk.assistant.service.FileChangeService;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.file.*;
import java.util.Objects;
import java.util.stream.Collectors;

@Component
public class FileTools {

    private final AppProperties props;
    /** Keeps the original of every file the assistant overwrites (see the changes page). */
    private final FileChangeService changes;

    /** Used by Spring; the one-argument constructor below serves tests that do not care. */
    @org.springframework.beans.factory.annotation.Autowired
    public FileTools(AppProperties props, FileChangeService changes) {
        this.props = props;
        this.changes = changes;
    }

    public FileTools(AppProperties props) {
        this(props, new FileChangeService(props));
    }

    private Path basePath() {
        return Paths.get(props.getAllowedBasePath()).toAbsolutePath().normalize();
    }

    private Path resolveSafe(String relative) throws IOException {
        Path basePath = basePath();
        Path resolved = basePath.resolve(relative).normalize();
        if (!resolved.startsWith(basePath)) {
            throw new IOException("Path traversal attempt blocked: " + relative);
        }
        if (props.isProtected(resolved)) {
            throw new IOException("Path is protected (settings files and the configuration " +
                "directory are off limits): " + relative);
        }
        return resolved;
    }

    @Tool(description = "List files and directories under the allowed base path. Use relative paths only.")
    public String listFiles(String relativePath) {
        try {
            Path p = resolveSafe(relativePath == null || relativePath.isBlank() ? "." : relativePath);
            if (!Files.exists(p)) return "Path does not exist";
            if (!Files.isDirectory(p)) return "Not a directory";
            return Files.list(p)
                .map(f -> Objects.requireNonNull(f.getFileName()).toString())
                .collect(Collectors.joining("\n"));
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }
    }

    @Tool(description = "Read the text content of a file under the allowed base path. Relative path only. "
        + "The part to read is picked by line, like sed -n <start>,<end>p: startLine is the "
        + "1-based line to start at (default 1) and endLine the last line to include (omit "
        + "endLine to read to the end of the file). The result is cut at the shell output limit "
        + "or 80 characters per selected line, whichever is larger. When the result is cut "
        + "short, it ends with a truncation trailer that names the line to continue from, so "
        + "the continuation can be aimed at a line in a file with long lines.")
    public String readFile(String relativePath, Integer startLine, Integer endLine) {
        try {
            Path p = resolveSafe(relativePath);
            if (!Files.isRegularFile(p)) return "Not a regular file";
            int from = startLine == null ? 1 : startLine;
            if (from < 1) return "Error: startLine must be at least 1";
            if (endLine != null && endLine < from) return "Error: endLine must not be before startLine";
            long lines = endLine != null ? (long) endLine - from + 1
                : Math.max(0L, (long) countLines(p) - from + 1);
            return readLines(p, from, endLine, maxChars(lines));
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }
    }

    /**
     * The character budget for reading {@code lines} lines: the shell output limit, or 80
     * characters per line, whichever is larger.
     */
    private int maxChars(long lines) {
        long perLine = lines <= 0 ? 0 : lines * 80L;
        return (int) Math.min(Integer.MAX_VALUE, Math.max(props.getShellMaxOutputChars(), perLine));
    }

    /** Counts the lines of {@code p}, counting a final line without newline as a line. */
    private int countLines(Path p) throws IOException {
        int lines = 0;
        try (BufferedReader reader = Files.newBufferedReader(p)) {
            while (reader.readLine() != null) lines++;
        }
        return lines;
    }

    /**
     * Returns lines {@code startLine} to {@code endLine} (both inclusive, 1-based), joined by
     * newlines, cut at {@code max} characters with a trailer naming the line to continue from.
     */
    private String readLines(Path p, int startLine, Integer endLine, int max) throws IOException {
        StringBuilder out = new StringBuilder();
        try (BufferedReader reader = Files.newBufferedReader(p)) {
            String text;
            int line = 0;
            while ((text = reader.readLine()) != null) {
                line++;
                if (line < startLine) continue;
                if (endLine != null && line > endLine) break;
                int sep = out.length() == 0 ? 0 : 1;
                if (out.length() + sep + text.length() > max) {
                    if (out.length() == 0) {
                        // The first selected line alone is longer than the limit.
                        return text.substring(0, max) + "\n[... truncated at char " + max
                            + " of line " + line + "]";
                    }
                    out.append("\n[... truncated at line ").append(line - 1)
                        .append(", continue with startLine=").append(line).append(']');
                    return out.toString();
                }
                if (sep == 1) out.append('\n');
                out.append(text);
            }
        }
        return out.toString();
    }

    @Tool(description = "Write or overwrite a text file under the allowed base path. Relative path only.")
    public String writeFile(String relativePath, String content) {
        try {
            Path p = resolveSafe(relativePath);
            changes.capture(relativePath, p);
            Files.createDirectories(p.getParent());
            Files.writeString(p, content);
            return "Wrote " + relativePath + " (" + content.length() + " chars)";
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }
    }

    @Tool(description = """
        Replace one exact occurrence of oldText with newText in an existing text file under \
        the allowed base path. Relative path only. oldText must match the file content \
        exactly, including whitespace and line endings, and must occur exactly once: the \
        edit is refused when it matches nothing or more than once, so include enough \
        surrounding lines to make it unique. Prefer this over writeFile for changing part of \
        a file, because only the changed text has to be sent, not the whole file. The result \
        includes the lines around the edit as they now read, so the change can be checked \
        without reading the file again.""")
    public String editFile(String relativePath, String oldText, String newText) {
        try {
            Path p = resolveSafe(relativePath);
            if (!Files.isRegularFile(p)) {
                return "Not a regular file: " + relativePath;
            }
            if (oldText == null || oldText.isEmpty()) {
                return "Error: oldText must not be empty. Use writeFile to create a file.";
            }
            String replacement = newText == null ? "" : newText;
            String content = Files.readString(p);
            int first = content.indexOf(oldText);
            if (first < 0) {
                return "Error: oldText not found in " + relativePath
                    + ". Nothing was changed; read the file again and copy the text exactly.";
            }
            int count = 1;
            for (int next = content.indexOf(oldText, first + 1); next >= 0;
                    next = content.indexOf(oldText, next + 1)) {
                count++;
            }
            if (count > 1) {
                return "Error: oldText matches " + count + " times in " + relativePath
                    + " (first at char " + first + "). Nothing was changed; include more "
                    + "surrounding lines so the match is unique.";
            }
            String updated = content.substring(0, first) + replacement
                + content.substring(first + oldText.length());
            changes.capture(relativePath, p);
            Files.writeString(p, updated);
            return "Edited " + relativePath + " (replaced " + oldText.length()
                + " chars with " + replacement.length() + " chars at char " + first + ")\n"
                + changedLines(updated, first, replacement);
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }
    }

    @Tool(description = """
        Delete a file under the allowed base path. Relative path only. Use it to remove \
        files you created during the session, or a file the user asked to delete. A file \
        that existed before the assistant touched it is kept as a tracked change (status \
        deleted) so the user can restore it from the changes page; a file the assistant \
        created itself simply disappears. Directories are not deleted.""")
    public String deleteFile(String relativePath) {
        try {
            Path p = resolveSafe(relativePath);
            if (!Files.exists(p)) {
                return "Not a regular file: " + relativePath;
            }
            if (Files.isDirectory(p)) {
                return "Refusing to delete a directory: " + relativePath
                    + " (deleteFile removes single files only)";
            }
            changes.captureDeletion(relativePath, p);
            Files.delete(p);
            return "Deleted " + relativePath;
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }
    }

    /** Lines shown before and after an edit in the result of {@link #editFile}. */
    private static final int EDIT_CONTEXT_LINES = 2;

    /**
     * The lines around an edit as they now read, numbered, so the caller can see the
     * replacement landed where it meant it to. The replaced text may span several lines;
     * the window covers all of them plus {@link #EDIT_CONTEXT_LINES} on either side.
     */
    private static String changedLines(String updated, int editStart, String replacement) {
        int startLine = 1;
        for (int i = 0; i < editStart && i < updated.length(); i++) {
            if (updated.charAt(i) == '\n') startLine++;
        }
        int endLine = startLine;
        for (int i = 0; i < replacement.length(); i++) {
            if (replacement.charAt(i) == '\n') endLine++;
        }
        String[] lines = updated.split("\n", -1);
        // A trailing newline is the end of the last line, not a line of its own.
        int lineCount = lines.length;
        if (lineCount > 1 && lines[lineCount - 1].isEmpty()) {
            lineCount--;
        }
        int from = Math.max(1, startLine - EDIT_CONTEXT_LINES);
        int to = Math.min(lineCount, endLine + EDIT_CONTEXT_LINES);
        StringBuilder sb = new StringBuilder(from == to ? "line " + from
            : "lines " + from + '-' + to).append(" now read:");
        for (int n = from; n <= to; n++) {
            sb.append('\n').append(n).append("| ").append(lines[n - 1]);
        }
        return sb.toString();
    }
}
