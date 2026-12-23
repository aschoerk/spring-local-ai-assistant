package de.aschoerk.assistant.service;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Token usage summed over all model rounds of one answer. */
final class UsageTotals {

    Integer prompt;
    Integer completion;
    Integer cacheRead;
    Integer cacheWrite;
    BigDecimal providerCost;
    int rounds;
    int roundsWithProviderCost;
    final List<Integer> roundPrompts = new ArrayList<>();

    void add(StreamRound round) {
        rounds++;
        if (round.promptTokens != null) {
            roundPrompts.add(round.promptTokens);
        }
        prompt = plus(prompt, round.promptTokens);
        completion = plus(completion, round.completionTokens);
        cacheRead = plus(cacheRead, round.cacheReadTokens);
        cacheWrite = plus(cacheWrite, round.cacheWriteTokens);
        if (round.providerCost != null) {
            providerCost = providerCost == null ? round.providerCost : providerCost.add(round.providerCost);
            roundsWithProviderCost++;
        }
    }

    /**
     * Adds a call that is not a round of the answer — the summary the context compaction
     * asks for. Its tokens are billed and belong in the totals, but it is not a round the
     * answer needed, so it stays out of the round statistics.
     */
    void addAuxiliary(StreamRound round) {
        prompt = plus(prompt, round.promptTokens);
        completion = plus(completion, round.completionTokens);
        cacheRead = plus(cacheRead, round.cacheReadTokens);
        cacheWrite = plus(cacheWrite, round.cacheWriteTokens);
        // A provider-reported charge stays out of providerCost: providerCostComplete() counts
        // the rounds that reported one, and an extra call would break that count.
    }

    /** Only trustworthy when every round reported its charge. */
    boolean providerCostComplete() {
        return rounds > 0 && roundsWithProviderCost == rounds;
    }

    ChatAnswer.RoundStats roundStats() {
        if (roundPrompts.isEmpty()) {
            return new ChatAnswer.RoundStats(rounds, null, null, null, null);
        }
        List<Integer> sorted = new ArrayList<>(roundPrompts);
        Collections.sort(sorted);
        int n = sorted.size();
        int median = (n % 2 == 1)
            ? sorted.get(n / 2)
            : (int) Math.round((sorted.get(n / 2 - 1) + sorted.get(n / 2)) / 2.0);
        int sum = 0;
        for (int v : sorted) {
            sum += v;
        }
        int avg = (int) Math.round((double) sum / n);
        int last = roundPrompts.get(roundPrompts.size() - 1);
        int max = sorted.get(n - 1);
        return new ChatAnswer.RoundStats(rounds, last, avg, median, max);
    }

    boolean known() {
        return prompt != null || completion != null;
    }

    private static Integer plus(Integer total, Integer value) {
        if (value == null) {
            return total;
        }
        return total == null ? value : total + value;
    }
}
