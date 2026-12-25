package de.aschoerk.assistant.service;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Recognises degenerate repetition ("looping") in a stream of text, typically the chain
 * of thought a reasoning model streams before its answer.
 *
 * <p>Two independent signals are used, both of which healthy text does not produce:</p>
 * <ul>
 *   <li><b>Recurring block.</b> The same {@value #BLOCK} consecutive words have appeared
 *       at least {@value #MIN_BLOCK_REPEATS} times within {@value #MAX_GAP} words, and
 *       that has held for at least {@value #MIN_STREAK} consecutive word positions. A
 *       block repeated twice is not enough: a model may legitimately restate a passage
 *       once. A periodic text of any period shorter than the block trips this, because
 *       every position of the repeat finds its own earlier occurrence.</li>
 *   <li><b>Low distinct-n ratio.</b> Fewer than {@value #MIN_DISTINCT_RATIO} of the
 *       {@value #RATIO_NGRAM}-word windows in the last {@value #WINDOW} words are
 *       distinct. This catches the loop that varies one slot on every pass, which never
 *       repeats a whole block verbatim and so slips past the first signal.</li>
 * </ul>
 *
 * <p>Numbers are folded to a single token before either signal looks at the text, so a
 * loop that counts up ("attempt 1, attempt 2, …") is seen as the repetition it is. A
 * passage that is mostly numbers is exempt from both signals, because folding turns a
 * numeric table into one repeated token and that is not a loop.</p>
 *
 * <p>The thresholds are set so that a finding needs at least four occurrences of the
 * same {@value #BLOCK} words, i.e. roughly 240 words of verbatim repetition, or a
 * {@value #WINDOW}-word window in which two thirds of the n-grams repeat. A finding is
 * reported once per stream.</p>
 */
final class LoopDetector {

    /** Length in words of the block that must not recur. */
    private static final int BLOCK = 60;
    /** How far back the first occurrence of a recurring block may lie. */
    private static final int MAX_GAP = 600;
    /** Occurrences of one block within {@link #MAX_GAP} before it counts as recurring. */
    private static final int MIN_BLOCK_REPEATS = 3;
    /**
     * Consecutive recurring positions before a finding is reported. A block has to have
     * recurred three times before a position counts as recurring, so this needs the block
     * to appear a fourth time.
     */
    private static final int MIN_STREAK = 8;
    /** Window in words over which the distinct-n ratio is measured. */
    private static final int WINDOW = 500;
    /** Length in words of the n-grams compared in the window. */
    private static final int RATIO_NGRAM = 5;
    /** Share of distinct n-grams below which the window counts as degenerate. */
    private static final double MIN_DISTINCT_RATIO = 0.35;
    /** Words between two checks of the distinct-n ratio. */
    private static final int RATIO_CHECK_EVERY = 16;
    /** Words in a block that must carry letters, so a numeric table is not a loop. */
    private static final int MIN_WORDS_IN_BLOCK = 10;
    /** Words in the window that must carry letters, for the same reason. */
    private static final int MIN_WORDS_IN_WINDOW = 50;
    /** Upper bound on the tracked blocks, so a runaway stream cannot grow without end. */
    private static final int MAX_TRACKED_BLOCKS = 50_000;

    /**
     * What the detector found.
     *
     * @param reason        {@code "recurring-block"} or {@code "distinct-ratio"}
     * @param words         words seen when the finding was made
     * @param streak        consecutive recurring positions at that moment
     * @param distinctRatio share of distinct n-grams in the window, {@code 1.0} when the
     *                      first signal fired
     * @param sample        the repeated text, abbreviated
     */
    record Finding(String reason, int words, int streak, double distinctRatio, String sample) {
    }

    /** Where one block was seen: first and last start, and how often within the gap. */
    private record BlockSeen(int firstStart, int lastStart, int count) {
    }

    private final List<String> words = new ArrayList<>();
    /** The words that carry a letter, so a folded numeric table can be told apart. */
    private final BitSet lettered = new BitSet();
    private final StringBuilder partial = new StringBuilder();
    private final Map<Long, BlockSeen> blocks = new HashMap<>();
    private final long[] ngramRing = new long[WINDOW];
    private int ringSize;
    private int ringNext;
    private int blockStreak;
    private Finding finding;

    /** The finding reported so far, or {@code null} while the text looks healthy. */
    Finding finding() {
        return finding;
    }

    /**
     * Feeds one text delta.
     *
     * @return the finding when this delta made the text look degenerate, otherwise
     *         {@code null}; also {@code null} for every delta after the first finding
     */
    Finding accept(String delta) {
        if (delta == null || delta.isEmpty() || finding != null) {
            return null;
        }
        for (int i = 0; i < delta.length(); i++) {
            char c = delta.charAt(i);
            if (Character.isLetterOrDigit(c)) {
                partial.append(c);
            } else {
                endWord();
            }
        }
        return finding;
    }

    /** A word ends at every non-alphanumeric character, so punctuation cannot hide a loop. */
    private void endWord() {
        if (partial.isEmpty()) {
            return;
        }
        String raw = partial.toString();
        partial.setLength(0);
        int i = words.size();
        words.add(normalize(raw));
        if (!allDigits(raw)) {
            lettered.set(i);
        }
        if (i >= RATIO_NGRAM - 1) {
            ngramRing[ringNext] = hash(i - RATIO_NGRAM + 1, RATIO_NGRAM);
            ringNext = (ringNext + 1) % WINDOW;
            if (ringSize < WINDOW) {
                ringSize++;
            }
        }
        if (i >= BLOCK - 1) {
            checkBlock(i);
        }
        if (finding == null && ringSize == WINDOW && i % RATIO_CHECK_EVERY == 0) {
            checkDistinctRatio();
        }
    }

    /** Folds a number of any width to one token, so a counting loop still repeats. */
    private static String normalize(String word) {
        return allDigits(word) ? "0" : word.toLowerCase(Locale.ROOT);
    }

    private static boolean allDigits(String word) {
        for (int i = 0; i < word.length(); i++) {
            if (!Character.isDigit(word.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    /**
     * Looks at the block ending at {@code i}. A block counts as recurring once it has been
     * seen {@value #MIN_BLOCK_REPEATS} times within {@value #MAX_GAP} words; the streak
     * then counts how many consecutive positions are recurring, which is what separates a
     * loop from one coincidentally repeated passage.
     */
    private void checkBlock(int i) {
        int start = i - BLOCK + 1;
        long h = hash(start, BLOCK);
        BlockSeen seen = blocks.get(h);
        boolean recurring = false;
        if (seen == null || start - seen.firstStart() > MAX_GAP) {
            if (blocks.size() >= MAX_TRACKED_BLOCKS) {
                blocks.clear();
            }
            blocks.put(h, new BlockSeen(start, start, 1));
        } else {
            int count = seen.count() + 1;
            blocks.put(h, new BlockSeen(seen.firstStart(), start, count));
            // Comparing the words guards against a hash collision reporting a loop that is
            // not there.
            recurring = count >= MIN_BLOCK_REPEATS && sameWords(seen.lastStart(), start, BLOCK);
        }
        blockStreak = recurring ? blockStreak + 1 : 0;
        if (blockStreak >= MIN_STREAK
            && lettered.get(start, start + BLOCK).cardinality() >= MIN_WORDS_IN_BLOCK) {
            finding = new Finding("recurring-block", words.size(), blockStreak, 1.0,
                sample(start));
        }
    }

    /** Reports a window in which most n-grams occur more than once. */
    private void checkDistinctRatio() {
        int from = Math.max(0, words.size() - WINDOW);
        if (lettered.get(from, words.size()).cardinality() < MIN_WORDS_IN_WINDOW) {
            return;
        }
        Set<Long> distinct = new HashSet<>();
        for (int i = 0; i < WINDOW; i++) {
            distinct.add(ngramRing[i]);
        }
        double ratio = (double) distinct.size() / WINDOW;
        if (ratio < MIN_DISTINCT_RATIO) {
            finding = new Finding("distinct-ratio", words.size(), blockStreak, ratio,
                sample(words.size() - BLOCK));
        }
    }

    private String sample(int start) {
        int from = Math.max(0, Math.min(start, words.size() - 1));
        int to = Math.min(words.size(), from + BLOCK);
        return Texts.abbreviate(String.join(" ", words.subList(from, to)), 240);
    }

    private long hash(int start, int len) {
        long h = 1125899906842597L;
        for (int i = start; i < start + len; i++) {
            h = 31 * h + words.get(i).hashCode();
        }
        return h;
    }

    private boolean sameWords(int a, int b, int len) {
        for (int i = 0; i < len; i++) {
            if (!words.get(a + i).equals(words.get(b + i))) {
                return false;
            }
        }
        return true;
    }
}
