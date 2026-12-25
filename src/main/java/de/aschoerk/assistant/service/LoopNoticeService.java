package de.aschoerk.assistant.service;

import de.aschoerk.assistant.config.AppProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Asks the user whether the model is to be told that its reasoning started repeating
 * itself.
 *
 * <p>The {@link LoopDetector} reports a probable loop while the reasoning is still
 * streaming. Whether the model should be interrupted with a notice is a judgement the
 * user makes: a model that is re-reading its own plan can recover by itself, and a
 * notice costs a round and changes what the model does. The chat UI shows the question
 * next to the reasoning it refers to and answers through {@code /api/loop/{id}}; a
 * listener that is not {@link ChatEventListener#interactive()} gets no question and no
 * notice.</p>
 */
@Service
public class LoopNoticeService {

    private static final Logger LOG = LoggerFactory.getLogger(LoopNoticeService.class);

    /** What the user decided when asked whether the model is to be told. */
    public enum Decision {
        /** Tell the model that its reasoning was repeating itself. */
        NOTIFY,
        /** Leave the model alone. */
        IGNORE
    }

    /** One question waiting for an answer. */
    public record PendingQuestion(String id, String reason, int words, int streak,
                                  double distinctRatio, String sample, long requestedAt) {
    }

    private record Answer(Decision decision) {
    }

    private record Pending(PendingQuestion question, CompletableFuture<Answer> future) {
    }

    private final AppProperties props;
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();
    private final AtomicLong ids = new AtomicLong();

    public LoopNoticeService(AppProperties props) {
        this.props = props;
    }

    /**
     * Asks the user whether the model is to be told about a finding and waits for the
     * answer.
     *
     * @return {@code true} when the model is to be told; {@code false} when the user
     *         said no, when nobody answered within {@code app.loop-notice-timeout-seconds}
     *         and when the listener cannot ask
     */
    public boolean askToNotify(ChatEventListener listener, LoopDetector.Finding finding) {
        if (listener == null || !listener.interactive()) {
            LOG.info("Loop finding ({}) without an interactive listener, not telling the model: {}",
                finding.reason(), finding.sample());
            return false;
        }
        String id = "loop-" + ids.incrementAndGet();
        PendingQuestion question = new PendingQuestion(id, finding.reason(), finding.words(),
            finding.streak(), finding.distinctRatio(), finding.sample(), System.currentTimeMillis());
        CompletableFuture<Answer> future = new CompletableFuture<>();
        pending.put(id, new Pending(question, future));
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("id", question.id());
        event.put("reason", question.reason());
        event.put("words", question.words());
        event.put("streak", question.streak());
        event.put("distinctRatio", question.distinctRatio());
        event.put("sample", question.sample());
        event.put("timeoutSeconds", props.getLoopNoticeTimeoutSeconds());
        listener.onEvent("loop-question", event);

        int timeout = props.getLoopNoticeTimeoutSeconds();
        try {
            Decision decision = timeout > 0
                ? future.get(timeout, TimeUnit.SECONDS).decision()
                : future.get().decision();
            LOG.info("Loop question {} answered: {}", id, decision);
            return decision == Decision.NOTIFY;
        } catch (TimeoutException e) {
            LOG.info("Loop question {} not answered within {} s, not telling the model", id, timeout);
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (ExecutionException e) {
            LOG.warn("Loop question {} failed: {}", id, e.getCause() == null ? e : e.getCause());
            return false;
        } finally {
            pending.remove(id);
        }
    }

    /** The questions that are still waiting for an answer, oldest first. */
    public List<PendingQuestion> pendingQuestions() {
        List<PendingQuestion> list = new ArrayList<>();
        for (Pending entry : pending.values()) {
            list.add(entry.question());
        }
        list.sort((a, b) -> Long.compare(a.requestedAt(), b.requestedAt()));
        return list;
    }

    /**
     * Answers a question.
     *
     * @return the decision, or empty when the id is unknown or already answered
     */
    public Optional<Decision> answer(String id, String decision) {
        Pending entry = pending.get(id);
        if (entry == null) {
            return Optional.empty();
        }
        Decision parsed;
        try {
            parsed = Decision.valueOf(decision == null ? "" : decision.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
        if (!entry.future().complete(new Answer(parsed))) {
            return Optional.empty();
        }
        return Optional.of(parsed);
    }

    /**
     * The user message that tells the model about the finding. It is a user message
     * because that is the only role every provider accepts mid-conversation, and it
     * names the finding so the model can tell it apart from the user's own words.
     */
    public static String noticeText(LoopDetector.Finding finding) {
        StringBuilder text = new StringBuilder();
        text.append("[loop notice] Your reasoning for the previous step repeated itself (")
            .append(finding.reason());
        if (finding.sample() != null && !finding.sample().isBlank()) {
            text.append(": \"").append(finding.sample()).append('"');
        }
        text.append("). Do not repeat that passage again. Continue from what you had already ")
            .append("established, or say what you cannot determine and answer the question.");
        return text.toString();
    }
}
