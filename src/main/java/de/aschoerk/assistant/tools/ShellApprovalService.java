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
 * parameters), never complete command lines; see {@link ShellCommand}. A pipeline or
 * chain is approved part by part: every part that is not allowlisted is asked about
 * separately, so an entry never carries the operator that follows its part.</p>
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
        /**
         * Always ask about this prefix, even when an allowlist entry would otherwise let
         * it run without the timeout. The prefix is persisted in the settings file.
         */
        ALWAYS_ASK,
        /** Nobody answered in time: run with the normal timeout. */
        TIMEOUT
    }

    /** One question waiting for an answer. */
    public record PendingApproval(String id, String command, String prefix,
                                  List<String> prefixes, long requestedAt) {
    }

    /** The user's answer: the decision plus the prefix it applies to. */
    private record Answer(Decision decision, String prefix) {
    }

    private record Pending(PendingApproval approval, CompletableFuture<Answer> answer) {
    }

    /** The outcome for a whole command line: the decision and the parts it covers. */
    public record Approval(Decision decision, List<String> prefixes) {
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
     * <p>A pipeline or chain is approved part by part: every part that is not already
     * allowlisted is asked about separately. The command may run unbounded only when
     * every part is allowed; a single {@code DENY} refuses the whole command, and a
     * timeout falls back to the normal timeout.</p>
     *
     * <p>Without an interactive listener (a blocking API call, a direct tool invocation)
     * nobody can answer, so the command runs with the normal timeout right away.</p>
     *
     * @param listener receives the {@code shell-approval} event; may be {@code null}
     * @return the decision, never {@code null}
     */
    public Decision requestApproval(String command, ChatEventListener listener) {
        return requestApprovalDetailed(command, listener).decision();
    }

    /**
     * Like {@link #requestApproval(String, ChatEventListener)} but also returns the
     * prefixes the decision covers.
     */
    public Approval requestApprovalDetailed(String command, ChatEventListener listener) {
        List<ShellCommand.Segment> segments = ShellCommand.segments(command);
        if (segments == null) {
            // Not a command line that can be approved part by part.
            return new Approval(Decision.TIMEOUT, List.of());
        }
        List<String> allowed = new ArrayList<>();
        Decision strongest = null;
        for (ShellCommand.Segment segment : segments) {
            String prefix = ShellCommand.suggestPrefixForSegment(segment);
            if (prefix == null) {
                return new Approval(Decision.TIMEOUT, List.of());
            }
            // The always-ask list wins over every allowlist: a broad entry such as "git"
            // must not silently cover "git push" when "git push" is marked always-ask.
            if (matchesAny(props.getShellAlwaysAsk(), segment)) {
                if (listener == null || !listener.interactive()) {
                    return new Approval(Decision.TIMEOUT, List.of());
                }
                Decision decision = ask(command, segment, listener);
                if (decision == Decision.DENY) {
                    return new Approval(Decision.DENY, List.of());
                }
                if (decision == Decision.TIMEOUT) {
                    return new Approval(Decision.TIMEOUT, List.of());
                }
                allowed.add(prefix);
                strongest = strongest(strongest, decision);
                continue;
            }
            if (matchesAny(sessionAllowlist(), segment)) {
                allowed.add(prefix);
                strongest = strongest(strongest, Decision.ALLOW_SESSION);
                continue;
            }
            if (matchesAny(props.getShellAllowlist(), segment)) {
                allowed.add(prefix);
                strongest = strongest(strongest, Decision.ALLOW_FOREVER);
                continue;
            }
            if (listener == null || !listener.interactive()) {
                return new Approval(Decision.TIMEOUT, List.of());
            }
            Decision decision = ask(command, segment, listener);
            if (decision == Decision.DENY) {
                return new Approval(Decision.DENY, List.of());
            }
            if (decision == Decision.TIMEOUT) {
                return new Approval(Decision.TIMEOUT, List.of());
            }
            allowed.add(prefix);
            strongest = strongest(strongest, decision);
        }
        return new Approval(strongest == null ? Decision.ALLOW_ONCE : strongest, allowed);
    }

    /** The stronger of two allow decisions; {@code ALLOW_FOREVER} beats the others. */
    private static Decision strongest(Decision current, Decision candidate) {
        if (current == null) {
            return candidate;
        }
        if (current == Decision.ALLOW_FOREVER || candidate == Decision.ALLOW_FOREVER) {
            return Decision.ALLOW_FOREVER;
        }
        if (current == Decision.ALLOW_SESSION || candidate == Decision.ALLOW_SESSION) {
            return Decision.ALLOW_SESSION;
        }
        if (current == Decision.ALWAYS_ASK || candidate == Decision.ALWAYS_ASK) {
            return Decision.ALWAYS_ASK;
        }
        return Decision.ALLOW_ONCE;
    }

    /** Asks the user about one command part and applies the answer. */
    private Decision ask(String command, ShellCommand.Segment segment, ChatEventListener listener) {
        String prefix = ShellCommand.suggestPrefixForSegment(segment);
        List<String> prefixes = ShellCommand.prefixCandidatesForSegment(segment);
        if (prefixes.isEmpty()) {
            prefixes = List.of(prefix);
        }
        String id = UUID.randomUUID().toString();
        CompletableFuture<Answer> answer = new CompletableFuture<>();
        PendingApproval approval = new PendingApproval(id, segment.text(), prefix, prefixes,
            System.currentTimeMillis());
        pending.put(id, new Pending(approval, answer));

        Map<String, Object> event = new LinkedHashMap<>();
        event.put("id", id);
        event.put("command", command);
        event.put("segment", segment.text());
        event.put("separator", segment.separator());
        event.put("prefix", prefix);
        event.put("prefixes", prefixes);
        event.put("timeoutSeconds", props.getShellApprovalTimeoutSeconds());
        listener.onEvent("shell-approval", event);
        LOG.info("Shell approval requested ({}): {} -> prefix '{}'", id, segment.text(), prefix);

        try {
            Answer result = answer.get(Math.max(1, props.getShellApprovalTimeoutSeconds()),
                TimeUnit.SECONDS);
            apply(result.decision(), result.prefix());
            LOG.info("Shell approval {} answered: {} ({})", id, result.decision(), result.prefix());
            return result.decision();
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
        return answer(id, decision, null);
    }

    /**
     * Answers a pending question, choosing which of the offered prefixes the decision
     * applies to. A {@code null} or unknown prefix falls back to the suggested prefix.
     * Returns {@code false} when the id is unknown (already answered or timed out).
     */
    public boolean answer(String id, String decision, String prefix) {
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
        if (entry == null) {
            return false;
        }
        String chosen = entry.approval().prefix();
        if (prefix != null && !prefix.isBlank()) {
            String normalized = ShellCommand.normalizePrefix(prefix);
            if (normalized != null && entry.approval().prefixes().contains(normalized)) {
                chosen = normalized;
            }
        }
        return entry.answer().complete(new Answer(parsed, chosen));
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

    /** Prefixes that must always be asked about (persisted in the settings file). */
    public List<String> alwaysAskList() {
        return List.copyOf(props.getShellAlwaysAsk());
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
            // The settings service is the single writer of the persisted lists.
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
            case ALWAYS_ASK -> {
                if (toolSettings != null) {
                    toolSettings.addPersistentAlwaysAsk(prefix);
                } else {
                    List<String> updated = new ArrayList<>(props.getShellAlwaysAsk());
                    if (!updated.contains(prefix)) {
                        updated.add(prefix);
                        props.setShellAlwaysAsk(updated);
                    }
                }
            }
            default -> {
                // ALLOW_ONCE, DENY and TIMEOUT change nothing
            }
        }
    }

    private static boolean matchesAny(List<String> prefixes, ShellCommand.Segment segment) {
        if (prefixes == null) {
            return false;
        }
        for (String prefix : prefixes) {
            if (ShellCommand.matchesSegment(segment, prefix)) {
                return true;
            }
        }
        return false;
    }
}
