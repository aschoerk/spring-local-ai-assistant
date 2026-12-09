package de.aschoerk.assistant.tools;

import de.aschoerk.assistant.config.AppProperties;
import de.aschoerk.assistant.service.ChatEventListener;
import de.aschoerk.assistant.service.ToolSettingsService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Asks the user whether a shell command may run <em>without</em> the timeout, and keeps
 * the allowlists that answer this question for the future.
 *
 * <p>Every shell command that is not already allowlisted triggers a question in the chat
 * UI. The user can allow it once, for the current session, or forever (persisted to
 * {@code tool-settings.json} and editable on the settings page). If nobody answers within
 * {@code app.shell-approval-timeout-seconds}, the command runs with the normal timeout —
 * so an unattended assistant never blocks forever.</p>
 *
 * <p>Allowlist entries are single command prefixes (command name plus optional
 * parameters), never complete command lines; see {@link ShellCommand}.</p>
 */
@Service
public class ShellApprovalService {

    private static final Logger LOG = LoggerFactory.getLogger(ShellApprovalService.class);

    /** What the user decided for one command. */
    public enum Decision {
        /** Run without timeout, this time only. */
        ALLOW_ONCE,
        /** Run without timeout and remember the prefix for this session. */
        ALLOW_SESSION,
        /** Run without timeout and persist the prefix in the settings file. */
        ALLOW_FOREVER,
        /** Do not run the command at all. */
        DENY,
        /** Nobody answered in time: run with the normal timeout. */
        TIMEOUT
    }

    /** One question waiting for an answer. */
    public record PendingApproval(String id, String command, String prefix, long requestedAt) {
    }

    private record Pending(PendingApproval approval, CompletableFuture<Decision> answer) {
    }

    private final AppProperties props;
    private final ToolSettingsService toolSettings;
    /** Prefixes allowed for this JVM run only; never persisted. */
    private final List<String> sessionAllowlist = new ArrayList<>();
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();

    public ShellApprovalService(AppProperties props, ToolSettingsService toolSettings) {
        this.props = props;
        this.toolSettings = toolSettings;
    }

    /**
     * Decides how {@code command} may run. Returns immediately when an allowlist already
     * matches; otherwise asks the user through {@code listener} and waits for the answer.
     *
     * <p>Without an interactive listener (a blocking API call, a direct tool invocation)
     * nobody can answer, so the command runs with the normal timeout right away.</p>
     *
     * @param listener receives the {@code shell-approval} event; may be {@code null}
     * @return the decision, never {@code null}
     */
    public Decision requestApproval(String command, ChatEventListener listener) {
        String prefix = ShellCommand.suggestPrefix(command);
        if (prefix == null) {
            // Not a single command: a prefix cannot describe it, so never allowlist it.
            return Decision.TIMEOUT;
        }
        if (matchesAny(sessionAllowlist(), command)) {
            return Decision.ALLOW_SESSION;
        }
        if (matchesAny(props.getShellAllowlist(), command)) {
            return Decision.ALLOW_FOREVER;
        }
        if (listener == null || !listener.interactive()) {
            return Decision.TIMEOUT;
        }

        String id = UUID.randomUUID().toString();
        CompletableFuture<Decision> answer = new CompletableFuture<>();
        PendingApproval approval = new PendingApproval(id, command, prefix, System.currentTimeMillis());
        pending.put(id, new Pending(approval, answer));

        Map<String, Object> event = new LinkedHashMap<>();
        event.put("id", id);
        event.put("command", command);
        event.put("prefix", prefix);
        event.put("timeoutSeconds", props.getShellApprovalTimeoutSeconds());
        if (listener != null) {
            listener.onEvent("shell-approval", event);
        }
        LOG.info("Shell approval requested ({}): {} -> prefix '{}'", id, command, prefix);

        try {
            Decision decision = answer.get(Math.max(1, props.getShellApprovalTimeoutSeconds()),
                TimeUnit.SECONDS);
            apply(decision, prefix);
            LOG.info("Shell approval {} answered: {}", id, decision);
            return decision;
        } catch (TimeoutException e) {
            LOG.info("Shell approval {} timed out, running with the normal timeout", id);
            return Decision.TIMEOUT;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Decision.TIMEOUT;
        } catch (ExecutionException e) {
            LOG.warn("Shell approval {} failed: {}", id, e.toString());
            return Decision.TIMEOUT;
        } finally {
            pending.remove(id);
        }
    }

    /**
     * Answers a pending question. Returns {@code false} when the id is unknown (already
     * answered or timed out).
     */
    public boolean answer(String id, String decision) {
        if (id == null || decision == null) {
            return false;
        }
        Decision parsed;
        try {
            parsed = Decision.valueOf(decision.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return false;
        }
        if (parsed == Decision.TIMEOUT) {
            return false; // not an answer the user can give
        }
        Pending entry = pending.get(id);
        return entry != null && entry.answer().complete(parsed);
    }

    /** The questions currently waiting for an answer, oldest first. */
    public List<PendingApproval> pending() {
        List<PendingApproval> list = new ArrayList<>();
        for (Pending entry : pending.values()) {
            list.add(entry.approval());
        }
        list.sort((a, b) -> Long.compare(a.requestedAt(), b.requestedAt()));
        return list;
    }

    /** Prefixes allowed for this session only. */
    public List<String> sessionAllowlist() {
        synchronized (sessionAllowlist) {
            return List.copyOf(sessionAllowlist);
        }
    }

    /** Prefixes allowed forever (persisted in the settings file). */
    public List<String> persistentAllowlist() {
        return List.copyOf(props.getShellAllowlist());
    }

    /** Adds a prefix to the session allowlist; returns the normalised prefix or null. */
    public String allowForSession(String prefix) {
        String normalized = ShellCommand.normalizePrefix(prefix);
        if (normalized == null) {
            return null;
        }
        synchronized (sessionAllowlist) {
            if (!sessionAllowlist.contains(normalized)) {
                sessionAllowlist.add(normalized);
            }
        }
        return normalized;
    }

    /** Removes a prefix from the session allowlist. */
    public boolean revokeSession(String prefix) {
        String normalized = ShellCommand.normalizePrefix(prefix);
        if (normalized == null) {
            return false;
        }
        synchronized (sessionAllowlist) {
            return sessionAllowlist.remove(normalized);
        }
    }

    private void apply(Decision decision, String prefix) {
        switch (decision) {
            case ALLOW_SESSION -> allowForSession(prefix);
            // The settings service is the single writer of the persisted list.
            case ALLOW_FOREVER -> {
                if (toolSettings != null) {
                    toolSettings.addPersistentAllowlist(prefix);
                } else {
                    List<String> updated = new ArrayList<>(props.getShellAllowlist());
                    if (!updated.contains(prefix)) {
                        updated.add(prefix);
                        props.setShellAllowlist(updated);
                    }
                }
            }
            default -> {
                // ALLOW_ONCE, DENY and TIMEOUT change nothing
            }
        }
    }

    private static boolean matchesAny(List<String> prefixes, String command) {
        if (prefixes == null) {
            return false;
        }
        for (String prefix : prefixes) {
            if (ShellCommand.matches(command, prefix)) {
                return true;
            }
        }
        return false;
    }
}
