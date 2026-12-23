package de.aschoerk.assistant.service;

import de.aschoerk.assistant.config.AppProperties;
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
 * Asks the user whether the model may use more tool rounds once the configured limit
 * ({@code app.max-tool-rounds}) is reached.
 *
 * <p>The chat UI answers through {@code POST /api/rounds/{id}}; the answer carries how
 * many rounds to add. Without an interactive listener (a blocking API call, a direct
 * service invocation) or without an answer within
 * {@code app.round-limit-timeout-seconds}, the answer is {@code 0} and the caller falls
 * back to its default: withhold the tools and ask the model for a summary.</p>
 */
@Service
public class RoundLimitService {

    private static final Logger LOG = LoggerFactory.getLogger(RoundLimitService.class);

    /** What the user decided when asked for more rounds. */
    public enum Decision {
        /** Keep going for the requested number of extra rounds. */
        CONTINUE,
        /** Stop calling tools and ask the model for a summary. */
        STOP,
        /** Nobody answered in time: behave like {@link #STOP}. */
        TIMEOUT
    }

    /** One question waiting for an answer. */
    public record PendingQuestion(String id, int roundsUsed, int limit, int offeredRounds,
                                  long requestedAt) {
    }

    private record Answer(Decision decision, int rounds) {
    }

    private record Pending(PendingQuestion question, CompletableFuture<Answer> answer) {
    }

    private final AppProperties props;
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();

    public RoundLimitService(AppProperties props) {
        this.props = props;
    }

    /**
     * Asks whether {@code rounds} more tool rounds may run after the current limit of
     * {@code limit} rounds is used up.
     *
     * @param listener receives the {@code round-limit} event; may be {@code null}
     * @return the number of rounds to add, {@code 0} when the caller should summarize
     */
    public int askForMoreRounds(ChatEventListener listener, int roundsUsed, int limit) {
        if (listener == null || !listener.interactive()) {
            return 0;
        }
        int offered = offeredRounds(limit);
        String id = UUID.randomUUID().toString();
        CompletableFuture<Answer> answer = new CompletableFuture<>();
        PendingQuestion question = new PendingQuestion(id, roundsUsed, limit, offered,
            System.currentTimeMillis());
        pending.put(id, new Pending(question, answer));

        Map<String, Object> event = new LinkedHashMap<>();
        event.put("id", id);
        event.put("roundsUsed", roundsUsed);
        event.put("limit", limit);
        event.put("offeredRounds", offered);
        event.put("timeoutSeconds", props.getRoundLimitTimeoutSeconds());
        listener.onEvent("round-limit", event);
        LOG.info("Round limit ({}) reached after {} round(s), asking for {} more", limit,
            roundsUsed, offered);

        try {
            Answer result = answer.get(Math.max(1, props.getRoundLimitTimeoutSeconds()),
                TimeUnit.SECONDS);
            LOG.info("Round limit question {} answered: {} ({} round(s))", id, result.decision(),
                result.rounds());
            return result.decision() == Decision.CONTINUE ? result.rounds() : 0;
        } catch (TimeoutException e) {
            LOG.info("Round limit question {} timed out, asking for a summary", id);
            return 0;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 0;
        } catch (ExecutionException e) {
            LOG.warn("Round limit question {} failed: {}", id, e.toString());
            return 0;
        } finally {
            pending.remove(id);
        }
    }

    /**
     * The number of extra rounds the dialog offers: the explicitly configured
     * {@code app.round-limit-extra-rounds} when it is positive, otherwise the limit of the
     * answer that reached it, so the offer follows the model's own budget or, when it has
     * none, the setting on the settings page.
     */
    private int offeredRounds(int limit) {
        int configured = props.getRoundLimitExtraRounds();
        int rounds = configured > 0 ? configured : (limit > 0 ? limit : props.getMaxToolRounds());
        return Math.max(1, rounds);
    }

    /**
     * Answers a pending question. {@code rounds} is the number of extra rounds for
     * {@code CONTINUE}; a {@code null} or out-of-range value falls back to the offered
     * number. Returns {@code false} when the id is unknown (already answered or timed out).
     */
    public boolean answer(String id, String decision, Integer rounds) {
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
        int offered = entry.question().offeredRounds();
        int chosen = rounds == null || rounds < 1 || rounds > 100 ? offered : rounds;
        return entry.answer().complete(new Answer(parsed, parsed == Decision.CONTINUE ? chosen : 0));
    }

    /** The questions currently waiting for an answer, oldest first. */
    public List<PendingQuestion> pending() {
        List<PendingQuestion> list = new ArrayList<>();
        for (Pending entry : pending.values()) {
            list.add(entry.question());
        }
        list.sort((a, b) -> Long.compare(a.requestedAt(), b.requestedAt()));
        return list;
    }
}
