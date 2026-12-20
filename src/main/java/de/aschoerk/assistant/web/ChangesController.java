package de.aschoerk.assistant.web;

import de.aschoerk.assistant.service.FileChangeService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The files the assistant overwrote, with the original captured before the first write.
 *
 * <ul>
 *   <li>{@code GET  /api/changes} – tracked files with their status
 *       ({@code added}, {@code modified}, {@code deleted}, {@code unchanged})</li>
 *   <li>{@code GET  /api/changes/diff?path=…} – the original and the current text of one
 *       file, for the diff editor</li>
 *   <li>{@code POST /api/changes/accept?path=…} – the current content becomes the new
 *       original; the file leaves the list</li>
 *   <li>{@code POST /api/changes/reset?path=…} – the captured original is written back
 *       (or the file is deleted when it was created by the assistant)</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/changes")
public class ChangesController {

    private final FileChangeService changes;

    public ChangesController(FileChangeService changes) {
        this.changes = changes;
    }

    @GetMapping
    public List<Map<String, Object>> list() {
        return changes.list().stream().map(FileChangeService::view).toList();
    }

    @GetMapping("/diff")
    public ResponseEntity<?> diff(@RequestParam("path") String path) {
        FileChangeService.FileDiff diff = changes.diff(path);
        if (diff == null) {
            return ResponseEntity.status(404)
                .body(Map.of("error", "Not a tracked file: " + path));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("path", diff.path());
        body.put("status", diff.status().name().toLowerCase(java.util.Locale.ROOT));
        body.put("original", diff.original());
        body.put("modified", diff.modified());
        body.put("language", diff.language());
        return ResponseEntity.ok(body);
    }

    @PostMapping("/accept")
    public ResponseEntity<?> accept(@RequestParam("path") String path) {
        if (!changes.accept(path)) {
            return ResponseEntity.status(404)
                .body(Map.of("error", "Not a tracked file: " + path));
        }
        return ResponseEntity.ok(Map.of("ok", true, "path", path));
    }

    @PostMapping("/reset")
    public ResponseEntity<?> reset(@RequestParam("path") String path) {
        if (!changes.reset(path)) {
            return ResponseEntity.status(404)
                .body(Map.of("error", "Not a tracked file, or the reset failed: " + path));
        }
        return ResponseEntity.ok(Map.of("ok", true, "path", path));
    }
}
