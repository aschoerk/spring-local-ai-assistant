package de.aschoerk.assistant.web;

import de.aschoerk.assistant.service.RoundLimitService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * Answers the "may the model use more tool rounds?" question the chat UI shows when the
 * configured round limit is reached.
 *
 * <ul>
 *   <li>{@code GET  /api/rounds}      – questions waiting for an answer</li>
 *   <li>{@code POST /api/rounds/{id}} – answer one ({@code decision}: CONTINUE or STOP;
 *       optional {@code rounds} for CONTINUE)</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/rounds")
public class RoundLimitController {

    private final RoundLimitService rounds;

    public RoundLimitController(RoundLimitService rounds) {
        this.rounds = rounds;
    }

    @GetMapping
    public List<RoundLimitService.PendingQuestion> pending() {
        return rounds.pending();
    }

    @PostMapping("/{id}")
    public ResponseEntity<?> answer(@PathVariable String id,
                                    @RequestBody(required = false) Map<String, Object> body) {
        String decision = body == null || body.get("decision") == null
            ? null : String.valueOf(body.get("decision"));
        Integer count = null;
        if (body != null && body.get("rounds") instanceof Number number) {
            count = number.intValue();
        }
        if (decision == null || decision.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "decision is required."));
        }
        if (!rounds.answer(id, decision, count)) {
            return ResponseEntity.status(404).body(Map.of(
                "error", "Unknown or already answered round-limit question: " + id));
        }
        return ResponseEntity.ok(Map.of("ok", true, "decision", decision.toUpperCase()));
    }
}
