package de.aschoerk.assistant.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.aschoerk.assistant.config.AppProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The settings that belong to the machine the server runs on: absolute paths, the address
 * of the local SearXNG, whether a shell is available, how long builds may take and which
 * connection new messages go to.
 *
 * <p>They live in {@code host-settings.<hostId>.json} next to the shared settings files,
 * so a shared or synced {@code tool-settings.json} / {@code ai-settings.json} cannot
 * carry one host's paths to another. The shared files stay the fallback layer: a value
 * that is not in the host file is read from there.</p>
 *
 * <p>The host id comes from {@code app.host-id}, else the host name. When neither yields a
 * usable id nothing is read or written and every value stays in the shared files.</p>
 */
@Service
public class HostSettingsService {

    private static final Logger LOG = LoggerFactory.getLogger(HostSettingsService.class);

    private final AppProperties props;
    private final ObjectMapper mapper = new ObjectMapper();

    public HostSettingsService(AppProperties props) {
        this.props = props;
    }

    /** The sanitised id of this machine, or "" when none can be resolved. */
    public String hostId() {
        return props.hostId();
    }

    /** The file of this machine, or {@code null} when no host id can be resolved. */
    public Path file() {
        return props.hostSettingsPath();
    }

    public boolean available() {
        return file() != null;
    }

    public boolean exists() {
        Path file = file();
        return file != null && Files.isRegularFile(file);
    }

    /** The raw content of this machine's file; empty when there is none or it is unreadable. */
    public Map<String, Object> read() {
        Path file = file();
        if (file == null || !Files.isRegularFile(file)) {
            return Map.of();
        }
        try {
            JsonNode root = mapper.readTree(Files.readString(file));
            if (!root.isObject()) {
                return Map.of();
            }
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<String, JsonNode> e : root.properties()) {
                out.put(e.getKey(), mapper.convertValue(e.getValue(), Object.class));
            }
            return out;
        } catch (Exception e) {
            LOG.warn("Could not read host settings from {}: {}", file, e.toString());
            return Map.of();
        }
    }

    public String text(String key) {
        Object value = read().get(key);
        return value instanceof String s && !s.isBlank() ? s : null;
    }

    public Boolean bool(String key) {
        Object value = read().get(key);
        return value instanceof Boolean b ? b : null;
    }

    public Integer integer(String key) {
        Object value = read().get(key);
        if (value instanceof Number n) {
            return n.intValue();
        }
        if (value instanceof String s) {
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    public List<String> list(String key) {
        Object value = read().get(key);
        if (!(value instanceof List<?> raw)) {
            return null;
        }
        List<String> out = new ArrayList<>();
        for (Object entry : raw) {
            if (entry != null && !entry.toString().isBlank()) {
                out.add(entry.toString().trim());
            }
        }
        return out;
    }

    /** Merges the given keys into this machine's file, leaving the others untouched. */
    public synchronized void putAll(Map<String, Object> values) {
        Path file = file();
        if (file == null || values == null || values.isEmpty()) {
            return;
        }
        Map<String, Object> data = new LinkedHashMap<>(read());
        data.putAll(values);
        write(file, data);
    }

    public synchronized void put(String key, Object value) {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put(key, value);
        putAll(values);
    }

    /** Removes one key from this machine's file; the shared value applies again. */
    public synchronized void remove(String key) {
        Path file = file();
        if (file == null) {
            return;
        }
        Map<String, Object> data = new LinkedHashMap<>(read());
        if (data.remove(key) != null) {
            write(file, data);
        }
    }

    /** Drops this machine's file entirely: every machine-class value falls back to shared. */
    public synchronized boolean delete() {
        Path file = file();
        if (file == null || !Files.isRegularFile(file)) {
            return false;
        }
        try {
            Files.delete(file);
            LOG.info("Deleted host settings {}; shared values apply again", file);
            return true;
        } catch (IOException e) {
            LOG.warn("Could not delete host settings {}: {}", file, e.toString());
            return false;
        }
    }

    /** What the settings page shows about this machine's file. */
    public Map<String, Object> view() {
        Map<String, Object> view = new LinkedHashMap<>();
        Path file = file();
        view.put("id", hostId());
        view.put("file", file == null ? "" : file.toString());
        view.put("available", file != null);
        view.put("exists", exists());
        view.put("overriddenKeys", new ArrayList<>(read().keySet()));
        return view;
    }

    private void write(Path file, Map<String, Object> data) {
        try {
            Path parent = file.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(file, mapper.writerWithDefaultPrettyPrinter().writeValueAsString(data));
            try {
                Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
            } catch (UnsupportedOperationException ignored) {
                // non-POSIX file system
            }
        } catch (IOException e) {
            LOG.warn("Could not persist host settings to {}: {}", file, e.toString());
        }
    }
}
