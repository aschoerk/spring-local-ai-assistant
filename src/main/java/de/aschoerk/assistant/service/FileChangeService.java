package de.aschoerk.assistant.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import de.aschoerk.assistant.config.AppProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Keeps the original of every file the assistant overwrites, so the change can be shown
 * as a diff and accepted or reset.
 *
 * <p>The point in time is defined per file: the first {@code writeFile} or
 * {@code editFile} on a path captures its content (or the fact that it did not exist
 * yet) and that capture is never overwritten until the user accepts the change. A second
 * edit of the same file in the same session therefore still diffs against the original,
 * not against the state after the first edit.</p>
 *
 * <p>The baselines and the manifest live in {@code app.changes.dir}, which resolves
 * inside the configuration directory when one is set; {@link AppProperties#isProtected}
 * keeps that directory away from the file and shell tools, so the model can neither read
 * nor alter the originals.</p>
 */
@Service
public class FileChangeService {

    private static final Logger LOG = LoggerFactory.getLogger(FileChangeService.class);

    /** What the assistant did to a tracked file, relative to the captured original. */
    public enum Status {
        /** The file did not exist before; the assistant created it. */
        ADDED,
        /** The file existed and its content differs now. */
        MODIFIED,
        /** The file existed and the assistant (or something else) removed it. */
        DELETED,
        /** The file is back to the captured content; nothing to accept. */
        UNCHANGED
    }

    /** One tracked file as the changes page shows it. */
    public record TrackedFile(String path, Status status, boolean existed, String capturedAt) {
    }

    /** The two texts the Monaco diff editor needs, plus the status of the file. */
    public record FileDiff(String path, Status status, String original, String modified,
                           String language) {
    }

    private static final String MANIFEST = "manifest.json";

    private final AppProperties props;
    private final ObjectMapper mapper = new ObjectMapper();

    public FileChangeService(AppProperties props) {
        this.props = props;
    }

    // ------------------------------------------------------------------ capturing

    /**
     * Captures the current content of {@code file} as the original, unless the path is
     * already tracked. Called by the file tools <em>before</em> they write.
     *
     * @param relativePath the path as the model passed it, used as the key in the manifest
     */
    public synchronized void capture(String relativePath, Path file) {
        try {
            String key = key(relativePath);
            ObjectNode manifest = readManifest();
            if (manifest.has(key)) {
                return; // the first capture is the original; never overwrite it
            }
            long max = props.getChanges().getMaxFileBytes();
            boolean existed = Files.isRegularFile(file);
            if (existed && max > 0 && Files.size(file) > max) {
                LOG.warn("Not capturing {} for the changes list: {} bytes exceed the {} byte limit",
                    key, Files.size(file), max);
                return;
            }
            String id = UUID.randomUUID().toString();
            ObjectNode entry = manifest.putObject(key);
            entry.put("id", id);
            entry.put("existed", existed);
            entry.put("capturedAt", Instant.now().toString());
            if (existed) {
                Path store = storeDir();
                Files.createDirectories(store);
                Files.copy(file, store.resolve(id + ".orig"),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            writeManifest(manifest);
            LOG.info("Captured original of {} (existed={})", key, existed);
        } catch (IOException e) {
            // Tracking must never break the write itself; the file is still written.
            LOG.warn("Could not capture the original of {}: {}", relativePath, e.getMessage());
        }
    }

    /**
     * Records that the assistant deleted {@code file}. A pre-existing file is captured
     * like before an edit, so the changes page lists it as {@code deleted} and a reset
     * restores it. A file the assistant had created itself leaves the list: it never
     * existed before the session, so there is nothing to show or restore.
     */
    public synchronized void captureDeletion(String relativePath, Path file) {
        capture(relativePath, file);
        String key = key(relativePath);
        ObjectNode manifest = readManifest();
        JsonNode entry = manifest.get(key);
        if (entry != null && !entry.path("existed").asBoolean(false)) {
            manifest.remove(key);
            deleteOriginal(entry.path("id").asText(""));
            writeManifest(manifest);
            LOG.info("Forgot {} after the assistant deleted the file it had created", key);
        }
    }

    // ------------------------------------------------------------------ reading

    /** All tracked files with their current status, sorted by path. */
    public synchronized List<TrackedFile> list() {
        List<TrackedFile> result = new ArrayList<>();
        ObjectNode manifest = readManifest();
        List<String> keys = new ArrayList<>();
        manifest.fieldNames().forEachRemaining(keys::add);
        keys.sort(Comparator.naturalOrder());
        for (String key : keys) {
            JsonNode entry = manifest.path(key);
            boolean existed = entry.path("existed").asBoolean(false);
            result.add(new TrackedFile(key, status(key, entry), existed,
                entry.path("capturedAt").asText("")));
        }
        return result;
    }

    /**
     * The original and the current content of one tracked file, or {@code null} when the
     * path is not tracked.
     */
    public synchronized FileDiff diff(String relativePath) {
        String key = key(relativePath);
        ObjectNode manifest = readManifest();
        JsonNode entry = manifest.get(key);
        if (entry == null) {
            return null;
        }
        boolean existed = entry.path("existed").asBoolean(false);
        String original = existed ? readOriginal(entry.path("id").asText("")) : "";
        String modified = readCurrent(key);
        return new FileDiff(key, status(key, entry), original, modified, language(key));
    }

    // ------------------------------------------------------------------ accepting

    /**
     * Accepts the change: the current content becomes the new original and the path
     * leaves the list. The next write captures it again.
     *
     * @return {@code false} when the path is not tracked
     */
    public synchronized boolean accept(String relativePath) {
        String key = key(relativePath);
        ObjectNode manifest = readManifest();
        JsonNode entry = manifest.remove(key);
        if (entry == null) {
            return false;
        }
        deleteOriginal(entry.path("id").asText(""));
        writeManifest(manifest);
        LOG.info("Accepted the change to {}", key);
        return true;
    }

    /**
     * Resets the file to the captured original: the original bytes are written back, or
     * the file is deleted when it did not exist before. The path leaves the list.
     *
     * @return {@code false} when the path is not tracked
     */
    public synchronized boolean reset(String relativePath) {
        String key = key(relativePath);
        ObjectNode manifest = readManifest();
        JsonNode entry = manifest.get(key);
        if (entry == null) {
            return false;
        }
        Path file = resolve(key);
        if (file == null) {
            return false;
        }
        boolean existed = entry.path("existed").asBoolean(false);
        String id = entry.path("id").asText("");
        try {
            if (existed) {
                Path original = storeDir().resolve(id + ".orig");
                if (Files.isRegularFile(original)) {
                    Files.createDirectories(file.getParent());
                    Files.write(file, Files.readAllBytes(original));
                }
            } else {
                Files.deleteIfExists(file);
            }
        } catch (IOException e) {
            LOG.warn("Could not reset {}: {}", key, e.getMessage());
            return false;
        }
        manifest.remove(key);
        deleteOriginal(id);
        writeManifest(manifest);
        LOG.info("Reset {} to its original", key);
        return true;
    }

    // ------------------------------------------------------------------ internals

    /**
     * Normalises a model-supplied path to the manifest key: forward slashes, no
     * {@code ./} and no {@code ..} segments. A path that escapes the base keeps its
     * leading {@code ..} and is refused by {@link #resolve(String)}.
     */
    static String key(String relativePath) {
        String key = relativePath == null ? "" : relativePath.trim().replace('\\', '/');
        if (key.isEmpty()) {
            return "";
        }
        try {
            return java.nio.file.Paths.get(key).normalize().toString().replace('\\', '/');
        } catch (RuntimeException e) {
            return key;
        }
    }

    private Path storeDir() {
        return props.getChanges().directory(props);
    }

    private Path manifestFile() {
        return storeDir().resolve(MANIFEST);
    }

    private Path resolve(String key) {
        Path base = props.allowedBaseDirectory();
        if (base == null) {
            return null;
        }
        Path resolved = base.resolve(key).normalize();
        return resolved.startsWith(base) ? resolved : null;
    }

    private Status status(String key, JsonNode entry) {
        boolean existed = entry.path("existed").asBoolean(false);
        Path file = resolve(key);
        boolean present = file != null && Files.isRegularFile(file);
        if (!existed) {
            return present ? Status.ADDED : Status.UNCHANGED;
        }
        if (!present) {
            return Status.DELETED;
        }
        String original = readOriginal(entry.path("id").asText(""));
        return original.equals(readCurrent(key)) ? Status.UNCHANGED : Status.MODIFIED;
    }

    private String readOriginal(String id) {
        if (id == null || id.isBlank()) {
            return "";
        }
        Path file = storeDir().resolve(id + ".orig");
        try {
            return Files.isRegularFile(file)
                ? new String(Files.readAllBytes(file), StandardCharsets.UTF_8)
                : "";
        } catch (IOException e) {
            return "";
        }
    }

    private String readCurrent(String key) {
        Path file = resolve(key);
        try {
            return file != null && Files.isRegularFile(file)
                ? new String(Files.readAllBytes(file), StandardCharsets.UTF_8)
                : "";
        } catch (IOException e) {
            return "";
        }
    }

    private void deleteOriginal(String id) {
        if (id == null || id.isBlank()) {
            return;
        }
        try {
            Files.deleteIfExists(storeDir().resolve(id + ".orig"));
        } catch (IOException e) {
            LOG.warn("Could not delete the baseline {}: {}", id, e.getMessage());
        }
    }

    private ObjectNode readManifest() {
        Path file = manifestFile();
        if (!Files.isRegularFile(file)) {
            return mapper.createObjectNode();
        }
        try {
            JsonNode root = mapper.readTree(Files.readString(file));
            return root instanceof ObjectNode object ? object : mapper.createObjectNode();
        } catch (IOException e) {
            LOG.warn("Could not read {}: {}", file, e.getMessage());
            return mapper.createObjectNode();
        }
    }

    private void writeManifest(ObjectNode manifest) {
        try {
            Files.createDirectories(storeDir());
            Files.writeString(manifestFile(),
                mapper.writerWithDefaultPrettyPrinter().writeValueAsString(manifest));
        } catch (IOException e) {
            LOG.warn("Could not write {}: {}", manifestFile(), e.getMessage());
        }
    }

    /** Monaco's language id from the file extension; plain text when unknown. */
    static String language(String path) {
        int dot = path.lastIndexOf('.');
        String ext = dot < 0 ? "" : path.substring(dot + 1).toLowerCase(java.util.Locale.ROOT);
        return switch (ext) {
            case "java" -> "java";
            case "kt" -> "kotlin";
            case "js", "mjs", "cjs" -> "javascript";
            case "ts" -> "typescript";
            case "json" -> "json";
            case "xml", "pom" -> "xml";
            case "html", "htm" -> "html";
            case "css" -> "css";
            case "md", "markdown" -> "markdown";
            case "yml", "yaml" -> "yaml";
            case "sql" -> "sql";
            case "sh", "bash" -> "shell";
            case "py" -> "python";
            case "tsx" -> "typescript";
            default -> "plaintext";
        };
    }

    /** View of a tracked file as the JSON API returns it. */
    public static Map<String, Object> view(TrackedFile file) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("path", file.path());
        view.put("status", file.status().name().toLowerCase(java.util.Locale.ROOT));
        view.put("existed", file.existed());
        view.put("capturedAt", file.capturedAt());
        return view;
    }
}
