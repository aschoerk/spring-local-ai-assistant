package de.aschoerk.assistant.web;

import de.aschoerk.assistant.service.LoopNoticeService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The loop-notice questions: {@code GET /api/loop} lists the open ones, so a page that
 * was reloaded while an answer was running still finds them, and {@code POST
 * /api/loop/{id}} answers one with {@code {"decision":"NOTIFY"}} or
 * {@code {"decision":"IGNORE"}}.
 */
@RestController
@RequestMapping("/api/loop")
public class LoopNoticeController {

    private final LoopNoticeService loopNotice;

    public LoopNoticeController(LoopNoticeService loopNotice) {
        this.loopNotice = loopNotice;
    }

    @GetMapping
    public List<LoopNoticeService.PendingQuestion> pending() {
        return loopNotice.pendingQuestions();
    }

    @PostMapping("/{id}")
    public ResponseEntity<Map<String, Object>> answer(@PathVariable String id,
                                                      @RequestBody(required = false) Map<String, Object> body) {
        Object raw = body == null ? null : body.get("decision");
        String decision = raw == null ? "" : String.valueOf(raw);
        Optional<LoopNoticeService.Decision> answer = loopNotice.answer(id, decision);
        if (answer.isEmpty()) {
            return ResponseEntity.status(404).body(Map.of(
                "error", "Unknown or already answered loop question: " + id));
        }
        return ResponseEntity.ok(Map.of("ok", true, "decision", answer.get().name()));
    }
}
