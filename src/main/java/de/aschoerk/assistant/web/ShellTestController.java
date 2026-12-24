package de.aschoerk.assistant.web;

import de.aschoerk.assistant.config.AppProperties;
import de.aschoerk.assistant.service.ChatEventListener;
import de.aschoerk.assistant.tools.SandboxCheck;
import de.aschoerk.assistant.tools.ShellApprovalService;
import de.aschoerk.assistant.tools.ShellCommand;
import de.aschoerk.assistant.tools.ShellTools;
import de.aschoerk.assistant.tools.ToolInvocationContext;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Manual test page for the shell tool: runs a command through the real
 * {@link ShellTools} so the approval dialog, the allowlists, the timeout and the
 * directory restrictions can be exercised without involving the model.
 *
 * <ul>
 *   <li>{@code GET  /angular/shell-test}       – the page</li>
 *   <li>{@code GET  /api/shell-test/info}      – effective settings and restrictions</li>
 *   <li>{@code POST /api/shell-test/run}       – run a command, streaming SSE events
 *       ({@code shell-approval}, {@code result}, {@code error})</li>
 * </ul>
 *
 * <p>The approval question is answered through the same
 * {@code POST /api/shell/approvals/{id}} endpoint the chat UI uses, so the dialog
 * behaves exactly as it does during a chat.</p>
 */
@RestController
@RequestMapping("/api/shell-test")
public class ShellTestController {

    private static final Logger LOG = LoggerFactory.getLogger(ShellTestController.class);

    private final ShellTools shellTools;
    private final ShellApprovalService approvals;
    private final AppProperties props;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    public ShellTestController(ShellTools shellTools, ShellApprovalService approvals,
                               AppProperties props) {
        this.shellTools = shellTools;
        this.approvals = approvals;
        this.props = props;
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }

    /** Everything the page needs to explain what will happen to a command. */
    @GetMapping("/info")
    public Map<String, Object> info() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("shellEnabled", props.isShellEnabled());
        out.put("allowedBasePath", props.getAllowedBasePath());
        out.put("allowedBasePathExists", exists(props.allowedBaseDirectory()));
        out.put("shellTimeoutSeconds", props.getShellTimeoutSeconds());
        out.put("shellMaxOutputChars", props.getShellMaxOutputChars());
        out.put("approvalTimeoutSeconds", props.getShellApprovalTimeoutSeconds());
        out.put("shellSandbox", props.isShellSandbox());
        out.put("sandboxAvailable", shellTools.isSandboxAvailable());
        out.put("configProtectionDisabled", props.isConfigProtectionDisabled());
        Path configDir = props.configDirectory();
        out.put("configDir", configDir == null ? "" : configDir.toString());
        out.put("protectedFiles", props.protectedFiles().stream().map(Path::toString).toList());
        out.put("persistentAllowlist", approvals.persistentAllowlist());
        out.put("sessionAllowlist", approvals.sessionAllowlist());
        out.put("alwaysAsk", approvals.alwaysAskList());
        return out;
    }

    /**
     * Probes the sandbox from the inside and reports which tools still work and which
     * lost something to the read-only root or the empty {@code $HOME}.
     */
    @GetMapping("/sandbox-check")
    public Map<String, Object> sandboxCheck() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("results", SandboxCheck.run(props).stream().map(result -> {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("tool", result.tool());
            entry.put("status", result.status());
            entry.put("detail", result.detail());
            return entry;
        }).toList());
        return out;
    }

    /**
     * Runs {@code command} through {@link ShellTools} and streams the outcome. The
     * approval question is forwarded as a {@code shell-approval} event; the browser
     * answers it via {@code POST /api/shell/approvals/{id}}.
     */
    @PostMapping(value = "/run", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter run(@RequestBody(required = false) Map<String, String> body) {
        String command = body == null ? null : body.get("command");
        String workingDirectory = body == null ? null : body.get("workingDirectory");
        SseEmitter emitter = new SseEmitter(0L);

        if (command == null || command.isBlank()) {
            send(emitter, "error", Map.of("message", "Enter a command to run."));
            emitter.complete();
            return emitter;
        }

        // Report what the page can expect before the tool decides anything.
        Map<String, Object> plan = new LinkedHashMap<>();
        plan.put("command", command);
        plan.put("singleCommand", ShellCommand.isSingleCommand(command));
        plan.put("suggestedPrefix", ShellCommand.suggestPrefix(command));
        plan.put("prefixCandidates", ShellCommand.prefixCandidates(command));
        List<ShellCommand.Segment> segments = ShellCommand.segments(command);
        plan.put("segments", segments == null ? List.of() : segments.stream()
            .map(s -> Map.of("text", s.text(), "separator", s.separator()))
            .toList());
        plan.put("allowlisted", isAllowlisted(command));
        send(emitter, "plan", plan);

        executor.execute(() -> {
            long start = System.nanoTime();
            try {
                // Interactive: the page shows the approval dialog and answers it through
                // POST /api/shell/approvals/{id}, exactly like the chat UI does.
                ChatEventListener listener = new ChatEventListener() {
                    @Override
                    public void onEvent(String type, Map<String, Object> data) {
                        send(emitter, type, data);
                    }

                    @Override
                    public boolean interactive() {
                        return true;
                    }
                };
                String result = ToolInvocationContext.withListener(listener,
                    () -> shellTools.runShellCommand(command, workingDirectory));
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("result", result);
                out.put("durationMs", (System.nanoTime() - start) / 1_000_000);
                send(emitter, "result", out);
            } catch (RuntimeException | Error e) {
                LOG.warn("Shell test failed: {}", e.toString());
                send(emitter, "error", Map.of("message", String.valueOf(e.getMessage())));
            } finally {
                emitter.complete();
            }
        });
        return emitter;
    }

    /** True when every part of the command is covered by an allowlist entry. */
    private boolean isAllowlisted(String command) {
        List<ShellCommand.Segment> segments = ShellCommand.segments(command);
        if (segments == null) {
            return false;
        }
        for (ShellCommand.Segment segment : segments) {
            if (!isAllowlisted(segment)) {
                return false;
            }
        }
        return true;
    }

    private boolean isAllowlisted(ShellCommand.Segment segment) {
        // An always-ask entry wins over the allowlists, so the part is not "allowlisted".
        for (String prefix : approvals.alwaysAskList()) {
            if (ShellCommand.matchesSegment(segment, prefix)) {
                return false;
            }
        }
        for (String prefix : approvals.sessionAllowlist()) {
            if (ShellCommand.matchesSegment(segment, prefix)) {
                return true;
            }
        }
        for (String prefix : approvals.persistentAllowlist()) {
            if (ShellCommand.matchesSegment(segment, prefix)) {
                return true;
            }
        }
        return false;
    }

    private static boolean exists(Path path) {
        return path != null && Files.isDirectory(path);
    }

    private static void send(SseEmitter emitter, String event, Map<String, Object> data) {
        try {
            emitter.send(SseEmitter.event().name(event).data(data, MediaType.APPLICATION_JSON));
        } catch (IOException | IllegalStateException e) {
            // The browser went away; the command still finishes on the server.
        }
    }
}
