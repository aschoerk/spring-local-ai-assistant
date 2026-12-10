package de.aschoerk.assistant.web;

import de.aschoerk.assistant.service.ToolSettingsService;
import de.aschoerk.assistant.tools.CommandHelpService;
import de.aschoerk.assistant.tools.ShellApprovalService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Answers the shell tool's "may this run without a timeout?" questions and manages the
 * allowlists.
 *
 * <ul>
 *   <li>{@code GET  /api/shell/approvals}          – questions waiting for an answer</li>
 *   <li>{@code POST /api/shell/approvals/{id}}     – answer one ({@code decision}: ALLOW_ONCE,
 *       ALLOW_SESSION, ALLOW_FOREVER, ALWAYS_ASK or DENY; optional {@code prefix} picks one
 *       of the offered prefixes)</li>
 *   <li>{@code GET  /api/shell/allowlist}          – session, persistent and always-ask prefixes</li>
 *   <li>{@code GET  /api/shell/help?name=git}      – manual page or {@code --help} output for one
 *       bare command name, so the dialog can explain a command before it is allowed</li>
 *   <li>{@code POST /api/shell/allowlist}          – add a prefix ({@code scope}:
 *       session|forever|always-ask)</li>
 *   <li>{@code DELETE /api/shell/allowlist}        – remove a prefix ({@code scope}:
 *       session|forever|always-ask)</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/shell")
public class ShellApprovalController {

    private final ShellApprovalService approvals;
    private final ToolSettingsService toolSettings;
    private final CommandHelpService commandHelp;

    public ShellApprovalController(ShellApprovalService approvals,
                                   ToolSettingsService toolSettings,
                                   CommandHelpService commandHelp) {
        this.approvals = approvals;
        this.toolSettings = toolSettings;
        this.commandHelp = commandHelp;
    }

    @GetMapping("/approvals")
    public List<ShellApprovalService.PendingApproval> pending() {
        return approvals.pending();
    }

    @PostMapping("/approvals/{id}")
    public ResponseEntity<?> answer(@PathVariable String id,
                                    @RequestBody(required = false) Map<String, String> body) {
        String decision = body == null ? null : body.get("decision");
        String prefix = body == null ? null : body.get("prefix");
        if (decision == null || decision.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "decision is required."));
        }
        if (!approvals.answer(id, decision, prefix)) {
            return ResponseEntity.status(404).body(Map.of(
                "error", "Unknown or already answered approval: " + id));
        }
        return ResponseEntity.ok(Map.of("ok", true, "decision", decision.toUpperCase()));
    }

    /**
     * Help text for one bare command name, shown in the approval dialog. Never runs the
     * pending command line and never touches the allowlists. The optional {@code sub} is
     * the second component of the command line, so {@code git commit} shows the commit
     * page; it is ignored for commands that do not use {@code help} as a subcommand.
     */
    @GetMapping("/help")
    public ResponseEntity<?> help(@RequestParam(required = false) String name,
                                  @RequestParam(required = false) String sub) {
        Map<String, Object> result = commandHelp.help(name, sub);
        if (result.containsKey("error")) {
            return ResponseEntity.badRequest().body(result);
        }
        return ResponseEntity.ok(result);
    }

    @GetMapping("/allowlist")
    public Map<String, Object> allowlist() {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("session", approvals.sessionAllowlist());
        view.put("forever", approvals.persistentAllowlist());
        view.put("alwaysAsk", approvals.alwaysAskList());
        return view;
    }

    @PostMapping("/allowlist")
    public ResponseEntity<?> add(@RequestBody(required = false) Map<String, String> body) {
        String prefix = body == null ? null : body.get("prefix");
        String scope = body == null || body.get("scope") == null ? "session" : body.get("scope");
        if ("always-ask".equalsIgnoreCase(scope)) {
            String normalized = toolSettings.addPersistentAlwaysAsk(prefix);
            if (normalized == null) {
                return ResponseEntity.badRequest().body(Map.of("error",
                    "A prefix must be one command part (name plus optional parameters) — "
                        + "no $(...), backticks, redirections or shell operators."));
            }
            return ResponseEntity.ok(allowlist());
        }
        if ("forever".equalsIgnoreCase(scope)) {
            String normalized = toolSettings.addPersistentAllowlist(prefix);
            if (normalized == null) {
                return ResponseEntity.badRequest().body(Map.of("error",
                    "A prefix must be one command part (name plus optional parameters) — "
                        + "no $(...), backticks, redirections or shell operators."));
            }
            return ResponseEntity.ok(allowlist());
        }
        String normalized = approvals.allowForSession(prefix);
        if (normalized == null) {
            return ResponseEntity.badRequest().body(Map.of("error",
                "A prefix must be one command part (name plus optional parameters) — "
                    + "no $(...), backticks, redirections or shell operators."));
        }
        return ResponseEntity.ok(allowlist());
    }

    @DeleteMapping("/allowlist")
    public ResponseEntity<?> remove(@RequestParam(required = false) String prefix,
                                    @RequestParam(required = false, defaultValue = "session") String scope) {
        if (prefix == null || prefix.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "prefix is required."));
        }
        if ("always-ask".equalsIgnoreCase(scope)) {
            toolSettings.removePersistentAlwaysAsk(prefix);
        } else if ("forever".equalsIgnoreCase(scope)) {
            toolSettings.removePersistentAllowlist(prefix);
        } else {
            approvals.revokeSession(prefix);
        }
        return ResponseEntity.ok(allowlist());
    }
}
