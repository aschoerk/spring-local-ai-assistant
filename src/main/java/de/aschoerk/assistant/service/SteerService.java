package de.aschoerk.assistant.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Holds the messages the user sends while an answer is still running, so the tool loop
 * can pick them up between two tool calls instead of waiting for the answer to end.
 *
 * <p>A steer is queued per conversation by {@code POST /api/chat/steer} and drained by
 * {@link ChatService#streamChat} before each tool call. Draining takes the oldest queued
 * text and leaves the rest for the following rounds, so a burst of steers is applied in
 * the order it was typed.</p>
 *
 * <p>Unlike {@link RoundLimitService} this is not a question with a timeout: a steer that
 * nobody drains simply stays queued, and is dropped when the answer it was meant for has
 * already finished.</p>
 */
@Service
public class SteerService {

    private static final Logger LOG = LoggerFactory.getLogger(SteerService.class);

    private final Map<String, Deque<String>> pending = new ConcurrentHashMap<>();

    /**
     * Queues a steer for {@code conversationId}.
     *
     * @return the number of steers now waiting for that conversation
     */
    public int steer(String conversationId, String text) {
        if (conversationId == null || conversationId.isBlank() || text == null || text.isBlank()) {
            return 0;
        }
        Deque<String> queue = pending.computeIfAbsent(conversationId, key -> new ArrayDeque<>());
        synchronized (queue) {
            queue.addLast(text.trim());
            LOG.info("Steer queued for conversation {} ({} waiting)", conversationId, queue.size());
            return queue.size();
        }
    }

    /**
     * Takes the oldest waiting steer of {@code conversationId}, or {@code null} when there
     * is none. The entry is removed, so the caller has to act on it.
     */
    public String drain(String conversationId) {
        if (conversationId == null || conversationId.isBlank()) {
            return null;
        }
        Deque<String> queue = pending.get(conversationId);
        if (queue == null) {
            return null;
        }
        synchronized (queue) {
            String text = queue.pollFirst();
            if (queue.isEmpty()) {
                pending.remove(conversationId, queue);
            }
            return text;
        }
    }

    /** Drops everything queued for a conversation, e.g. when it is deleted. */
    public void clear(String conversationId) {
        if (conversationId != null) {
            pending.remove(conversationId);
        }
    }

    /** The number of steers waiting for a conversation. */
    public int waiting(String conversationId) {
        Deque<String> queue = conversationId == null ? null : pending.get(conversationId);
        if (queue == null) {
            return 0;
        }
        synchronized (queue) {
            return queue.size();
        }
    }
}
