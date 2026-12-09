package de.aschoerk.assistant.tools;

import de.aschoerk.assistant.config.AppProperties;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.*;
import java.util.Objects;
import java.util.stream.Collectors;

@Component
public class FileTools {

    private final AppProperties props;

    public FileTools(AppProperties props) {
        this.props = props;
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

    @Tool(description = "Read the text content of a file under the allowed base path. Relative path only. Max ~100KB.")
    public String readFile(String relativePath) {
        try {
            Path p = resolveSafe(relativePath);
            if (!Files.isRegularFile(p)) return "Not a regular file";
            long size = Files.size(p);
            if (size > 100_000) return "File too large";
            return Files.readString(p);
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }
    }

    @Tool(description = "Write or overwrite a text file under the allowed base path. Relative path only.")
    public String writeFile(String relativePath, String content) {
        try {
            Path p = resolveSafe(relativePath);
            Files.createDirectories(p.getParent());
            Files.writeString(p, content);
            return "Wrote " + relativePath + " (" + content.length() + " chars)";
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }
    }
}
