package de.aschoerk.assistant.tools;

import de.aschoerk.assistant.config.AppProperties;
import de.aschoerk.assistant.service.FileChangeService;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.Reader;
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
        + "offset is the character offset to start reading at (default 0); limit is the maximum "
        + "number of characters to return (default 100000). When the file is longer, the result "
        + "ends with a truncation trailer that names the line the cut fell on and the next offset "
        + "to continue from, so the continuation can be aimed at a line in a file with long lines.")
    public String readFile(String relativePath, Integer offset, Integer limit) {
        try {
            Path p = resolveSafe(relativePath);
            if (!Files.isRegularFile(p)) return "Not a regular file";
            int start = offset == null ? 0 : offset;
            int max = limit == null ? 100_000 : limit;
            if (start < 0) return "Error: offset must not be negative";
            if (max <= 0) return "Error: limit must be positive";
            try (Reader reader = Files.newBufferedReader(p)) {
                char[] buf = new char[8192];
                // Read (not skip) up to the offset: counting the newlines passed is what lets
                // the trailer name a line instead of only a character position.
                long skipped = 0;
                long line = 1;
                int n;
                while (skipped < start) {
                    n = reader.read(buf, 0, (int) Math.min(buf.length, start - skipped));
                    if (n <= 0) break;
                    for (int i = 0; i < n; i++) {
                        if (buf[i] == '\n') line++;
                    }
                    skipped += n;
                }
                StringBuilder out = new StringBuilder(Math.min(max, 8192));
                while (out.length() < max
                        && (n = reader.read(buf, 0, Math.min(buf.length, max - out.length()))) != -1) {
                    out.append(buf, 0, n);
                }
                // Count the remaining characters so the trailer can report the total size.
                long total = skipped + out.length();
                boolean truncated = false;
                while ((n = reader.read(buf)) != -1) {
                    total += n;
                    truncated = true;
                }
                if (truncated) {
                    long end = skipped + out.length();
                    for (int i = 0; i < out.length(); i++) {
                        if (out.charAt(i) == '\n') line++;
                    }
                    out.append("\n[... truncated at char ").append(end)
                        .append(" of ").append(total)
                        .append(", line ").append(line)
                        .append(", continue with offset=").append(end).append("]");
                }
                return out.toString();
            }
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }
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
