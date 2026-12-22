package de.aschoerk.assistant.web;

import de.aschoerk.assistant.service.SteerService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * Queues a message for an answer that is still running, so the tool loop can take it
 * into account before its next tool call.
 *
 * <ul>
 *   <li>{@code GET  /api/steer/{conversationId}} – how many steers are waiting</li>
 *   <li>{@code POST /api/steer/{conversationId}} – queue one ({@code message})</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/steer")
public class SteerController {

    private final SteerService steers;

    public SteerController(SteerService steers) {
        this.steers = steers;
    }

    @GetMapping("/{conversationId}")
    public Map<String, Object> waiting(@PathVariable String conversationId) {
        return Map.of("waiting", steers.waiting(conversationId));
    }

    @PostMapping("/{conversationId}")
    public ResponseEntity<?> steer(@PathVariable String conversationId,
                                   @RequestBody(required = false) Map<String, Object> body) {
        String text = body == null || body.get("message") == null
            ? null : String.valueOf(body.get("message"));
        if (text == null || text.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "message is required."));
        }
        int waiting = steers.steer(conversationId, text);
        return ResponseEntity.ok(Map.of("ok", true, "waiting", waiting));
    }
}
