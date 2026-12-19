package de.aschoerk.assistant.service;

import de.aschoerk.assistant.config.AppProperties;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/** Tests for {@link RoundLimitService}: the question, the answer and the timeout. */
class RoundLimitServiceTest {

    private static AppProperties props() {
        AppProperties props = new AppProperties();
        props.setRoundLimitTimeoutSeconds(2);
        props.setRoundLimitExtraRounds(5);
        return props;
    }

    /** A listener that records events and answers through {@code onEvent}. */
    private static ChatEventListener interactive(java.util.function.Consumer<Map<String, Object>> onEvent) {
        return new ChatEventListener() {
            @Override
            public void onEvent(String type, Map<String, Object> data) {
                onEvent.accept(data);
            }

            @Override
            public boolean interactive() {
                return true;
            }
        };
    }

    @Test
    void aNonInteractiveListenerIsNotAsked() {
        RoundLimitService service = new RoundLimitService(props());
        List<Map<String, Object>> events = new ArrayList<>();

        int extra = service.askForMoreRounds((type, data) -> events.add(data), 12, 12);

        assertThat(extra).isZero();
        assertThat(events).isEmpty();
        assertThat(service.pending()).isEmpty();
    }

    @Test
    void continueReturnsTheOfferedRounds() {
        RoundLimitService service = new RoundLimitService(props());
        AtomicReference<String> id = new AtomicReference<>();
        ChatEventListener listener = interactive(data -> {
            id.set(String.valueOf(data.get("id")));
            CompletableFuture.runAsync(() -> service.answer(id.get(), "CONTINUE", null));
        });

        int extra = service.askForMoreRounds(listener, 12, 12);

        assertThat(extra).isEqualTo(5);
        assertThat(service.pending()).isEmpty();
    }

    @Test
    void continueWithAnExplicitCountUsesThatCount() {
        RoundLimitService service = new RoundLimitService(props());
        ChatEventListener listener = interactive(data -> {
            String id = String.valueOf(data.get("id"));
            CompletableFuture.runAsync(() -> service.answer(id, "CONTINUE", 3));
        });

        assertThat(service.askForMoreRounds(listener, 12, 12)).isEqualTo(3);
    }

    @Test
    void stopReturnsZero() {
        RoundLimitService service = new RoundLimitService(props());
        ChatEventListener listener = interactive(data -> {
            String id = String.valueOf(data.get("id"));
            CompletableFuture.runAsync(() -> service.answer(id, "STOP", null));
        });

        assertThat(service.askForMoreRounds(listener, 12, 12)).isZero();
    }

    @Test
    void theEventCarriesTheLimitAndTheOfferedRounds() {
        RoundLimitService service = new RoundLimitService(props());
        List<Map<String, Object>> events = new ArrayList<>();
        ChatEventListener listener = interactive(data -> {
            events.add(data);
            String id = String.valueOf(data.get("id"));
            CompletableFuture.runAsync(() -> service.answer(id, "STOP", null));
        });

        service.askForMoreRounds(listener, 7, 12);

        assertThat(events).hasSize(1);
        assertThat(events.get(0)).containsEntry("roundsUsed", 7)
            .containsEntry("limit", 12)
            .containsEntry("offeredRounds", 5)
            .containsEntry("timeoutSeconds", 2)
            .containsKey("id");
    }

    @Test
    void anUnansweredQuestionTimesOutToZero() {
        AppProperties props = props();
        props.setRoundLimitTimeoutSeconds(1);
        RoundLimitService service = new RoundLimitService(props);
        ChatEventListener listener = interactive(data -> { });

        long start = System.nanoTime();
        int extra = service.askForMoreRounds(listener, 12, 12);

        assertThat(extra).isZero();
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).isGreaterThanOrEqualTo(900);
        assertThat(service.pending()).isEmpty();
    }

    @Test
    void answeringAnUnknownIdOrWithTimeoutIsRefused() {
        RoundLimitService service = new RoundLimitService(props());

        assertThat(service.answer("nope", "CONTINUE", null)).isFalse();
        assertThat(service.answer(null, "CONTINUE", null)).isFalse();
        assertThat(service.answer("nope", "TIMEOUT", null)).isFalse();
        assertThat(service.answer("nope", "not-a-decision", null)).isFalse();
    }

    @Test
    void aPendingQuestionIsListedWhileItWaits() throws Exception {
        RoundLimitService service = new RoundLimitService(props());
        // The listener runs synchronously right after the question is registered, so the
        // latch gives the test a point at which the question is guaranteed to be pending.
        CountDownLatch asked = new CountDownLatch(1);
        ChatEventListener listener = interactive(data -> {
            String id = String.valueOf(data.get("id"));
            asked.countDown();
            CompletableFuture.runAsync(() -> {
                try {
                    Thread.sleep(150);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                service.answer(id, "STOP", null);
            });
        });

        CompletableFuture<Integer> result = CompletableFuture.supplyAsync(
            () -> service.askForMoreRounds(listener, 12, 12));

        assertThat(asked.await(5, TimeUnit.SECONDS)).isTrue();
        List<RoundLimitService.PendingQuestion> pending = service.pending();
        assertThat(pending).hasSize(1);
        assertThat(pending.get(0).limit()).isEqualTo(12);
        assertThat(result.join()).isZero();
    }
}
