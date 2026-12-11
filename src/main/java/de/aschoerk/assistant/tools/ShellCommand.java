package de.aschoerk.assistant.tools;

import java.util.ArrayList;
import java.util.List;

/**
 * Parsing helpers for the shell allowlist.
 *
 * <p>A command line is split into <em>segments</em> at the shell operators {@code |},
 * {@code ||}, {@code &&} and {@code ;}. Each segment is one command part. An allowlist
 * entry describes exactly one command part: a command name plus optional parameters,
 * for example {@code git status}, {@code mvn test} or {@code cat foo}. A pipeline or
 * chain is approved part by part, so an entry never needs to carry the operator that
 * follows its part — {@code git status} covers the first part of
 * {@code git status && rm -rf /}, and the {@code rm -rf /} part is still asked about on
 * its own.</p>
 *
 * <p>Entries must not contain command substitutions or redirections ({@code $(...)},
 * backticks, {@code <}, {@code >}), because such a part cannot be matched safely by a
 * prefix.</p>
 *
 * <p>Matching is token based: the entry's tokens must be the first tokens of the
 * segment, so {@code git status} matches {@code git status --short} but not
 * {@code git statusx}.</p>
 */
public final class ShellCommand {

    private ShellCommand() {
    }

    /**
     * One command part of a pipeline or chain, together with the operator that follows
     * it ({@code |}, {@code ||}, {@code &&}, {@code ;} or {@code ""} for the last part).
     */
    public record Segment(String text, String separator) {
    }

    /**
     * Splits a command into tokens, honouring single quotes, double quotes and
     * backslash escapes. Returns {@code null} for unbalanced quotes.
     */
    public static List<String> tokens(String command) {
        if (command == null) {
            return null;
        }
        List<String> tokens = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inSingle = false;
        boolean inDouble = false;
        boolean escaped = false;
        boolean hasToken = false;
        for (int i = 0; i < command.length(); i++) {
            char c = command.charAt(i);
            if (escaped) {
                current.append(c);
                escaped = false;
                hasToken = true;
                continue;
            }
            if (c == '\\' && !inSingle) {
                escaped = true;
                hasToken = true;
                continue;
            }
            if (inSingle) {
                if (c == '\'') {
                    inSingle = false;
                } else {
                    current.append(c);
                }
                hasToken = true;
                continue;
            }
            if (inDouble) {
                if (c == '"') {
                    inDouble = false;
                } else {
                    current.append(c);
                }
                hasToken = true;
                continue;
            }
            if (c == '\'') {
                inSingle = true;
                hasToken = true;
                continue;
            }
            if (c == '"') {
                inDouble = true;
                hasToken = true;
                continue;
            }
            if (Character.isWhitespace(c)) {
                if (hasToken) {
                    tokens.add(current.toString());
                    current.setLength(0);
                    hasToken = false;
                }
                continue;
            }
            current.append(c);
            hasToken = true;
        }
        if (escaped || inSingle || inDouble) {
            return null;
        }
        if (hasToken) {
            tokens.add(current.toString());
        }
        return tokens;
    }

    /**
     * True when {@code command} is one command invocation: the parser yields exactly one
     * part. Quoted text, command substitutions and redirections stay inside that part;
     * a pipeline, chain or compound command yields more than one part.
     */
    public static boolean isSingleCommand(String command) {
        List<Segment> segments = segments(command);
        return segments != null && segments.size() == 1;
    }

    /**
     * Splits a command line into its parts. The parts are the simple commands of the
     * line, each with the operator that follows it ({@code |}, {@code |&}, {@code &&},
     * {@code ||}, {@code ;}, {@code &} or {@code ""} for the last part).
     *
     * <p>Parsing is done with the ANTLR bash grammar (see {@link BashCommandParser}), so
     * quoting, command substitution, redirections and compound commands are understood
     * and a part is never split at an operator inside a quoted string or a substitution.
     * When the grammar rejects the line (for example a legacy allowlist entry with a
     * trailing operator such as {@code git status &&}), the hand-written splitter is
     * used as a fallback.</p>
     *
     * <p>Returns {@code null} when the line cannot be split at all (empty input, a
     * syntax error the fallback also rejects, or unbalanced quotes).</p>
     */
    public static List<Segment> segments(String command) {
        List<BashCommandParser.Part> parts = BashCommandParser.parts(command);
        if (parts != null) {
            List<Segment> segments = new ArrayList<>(parts.size());
            for (BashCommandParser.Part part : parts) {
                segments.add(new Segment(part.text(), part.separator()));
            }
            return segments;
        }
        return legacySegments(command);
    }

    /**
     * The original hand-written splitter. It only understands quotes and the operators
     * {@code |}, {@code ||}, {@code &&} and {@code ;}, and rejects command substitutions,
     * redirections and parentheses. It is kept as a fallback for inputs the grammar
     * rejects, such as legacy allowlist entries with a trailing operator.
     *
     * <p>Package-private so the fallback can be tested directly.</p>
     */
    static List<Segment> legacySegments(String command) {
        if (command == null || command.isBlank()) {
            return null;
        }
        List<Segment> segments = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inSingle = false;
        boolean inDouble = false;
        boolean escaped = false;
        for (int i = 0; i < command.length(); i++) {
            char c = command.charAt(i);
            if (escaped) {
                current.append(c);
                escaped = false;
                continue;
            }
            if (c == '\\' && !inSingle) {
                current.append(c);
                escaped = true;
                continue;
            }
            if (inSingle) {
                current.append(c);
                if (c == '\'') {
                    inSingle = false;
                }
                continue;
            }
            if (inDouble) {
                current.append(c);
                if (c == '"') {
                    inDouble = false;
                } else if (c == '$' || c == '`') {
                    return null;
                }
                continue;
            }
            if (c == '\'') {
                inSingle = true;
                current.append(c);
                continue;
            }
            if (c == '"') {
                inDouble = true;
                current.append(c);
                continue;
            }
            if (c == '|' || c == '&' || c == ';') {
                String separator;
                if (c == ';') {
                    separator = ";";
                } else if (i + 1 < command.length() && command.charAt(i + 1) == c) {
                    separator = c == '|' ? "||" : "&&";
                    i++;    
                } else if (c == '|') {
                    separator = "|";
                } else {
                    return null; // a lone '&' backgrounds the command
                }
                String text = current.toString().trim();
                if (text.isEmpty()) {
                    return null; // leading or doubled operator
                }
                segments.add(new Segment(text, separator));
                current.setLength(0);
                continue;
            }
            if (c == '`' || c == '$' || c == '(' || c == ')' || c == '<' || c == '>'
                || c == '\n' || c == '\r') {
                return null;
            }
            current.append(c);
        }
        if (escaped || inSingle || inDouble) {
            return null;
        }
        String text = current.toString().trim();
        if (!text.isEmpty()) {
            segments.add(new Segment(text, ""));
        }
        return segments.isEmpty() ? null : segments;
    }

    /**
     * Normalises an allowlist entry: trims, collapses whitespace and re-quotes tokens
     * that need it. The entry must describe exactly one command part. A trailing
     * operator ({@code |}, {@code ||}, {@code &&} or {@code ;}) is dropped, so legacy
     * entries such as {@code git status &&} become {@code git status}. Returns
     * {@code null} when the entry is empty, too long or not one part.
     */
    public static String normalizePrefix(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || trimmed.length() > 200) {
            return null;
        }
        List<Segment> segments = segments(trimmed);
        if (segments == null || segments.size() != 1) {
            return null;
        }
        Segment segment = segments.get(0);
        List<String> tokens = tokens(segment.text());
        if (tokens == null || tokens.isEmpty()) {
            return null;
        }
        return join(tokens);
    }

    /** True when any part of {@code command} starts with the allowlist entry {@code prefix}. */
    public static boolean matches(String command, String prefix) {
        List<Segment> segments = segments(command);
        if (segments == null) {
            return false;
        }
        for (Segment segment : segments) {
            if (matchesSegment(segment, prefix)) {
                return true;
            }
        }
        return false;
    }

    /**
     * True when {@code segment} starts with the allowlist entry {@code prefix}. The
     * operator that follows the segment is irrelevant: a pipeline or chain is approved
     * part by part, so {@code git status} covers the first part of
     * {@code git status && rm -rf /} while the {@code rm -rf /} part is still asked
     * about separately.
     */
    public static boolean matchesSegment(Segment segment, String prefix) {
        if (segment == null || prefix == null) {
            return false;
        }
        List<Segment> prefixSegments = segments(prefix);
        if (prefixSegments == null || prefixSegments.size() != 1) {
            return false;
        }
        Segment prefixSegment = prefixSegments.get(0);
        List<String> commandTokens = tokens(segment.text());
        List<String> prefixTokens = tokens(prefixSegment.text());
        if (commandTokens == null || prefixTokens == null || prefixTokens.isEmpty()
            || prefixTokens.size() > commandTokens.size()) {
            return false;
        }
        // A part that runs a command substitution (or process substitution) may only be
        // allowlisted as the whole part: a shorter prefix such as "echo" must not cover
        // "echo $(rm -rf /)".
        if (containsSubstitution(segment.text()) && prefixTokens.size() != commandTokens.size()) {
            return false;
        }
        for (int i = 0; i < prefixTokens.size(); i++) {
            if (!prefixTokens.get(i).equals(commandTokens.get(i))) {
                return false;
            }
        }
        return true;
    }

    /**
     * True when {@code text} runs a command substitution ({@code $(...)}, backticks) or a
     * process substitution ({@code <(...)}, {@code >(...)}). Arithmetic expansion
     * {@code $((...))} and variable expansion {@code ${...}} do not run commands and are
     * not counted.
     */
    public static boolean containsSubstitution(String text) {
        if (text == null) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '`') {
                return true;
            }
            if (c == '$' && i + 1 < text.length() && text.charAt(i + 1) == '(') {
                // $(( is arithmetic expansion, not a command substitution.
                if (i + 2 < text.length() && text.charAt(i + 2) == '(') {
                    continue;
                }
                return true;
            }
            if ((c == '<' || c == '>') && i + 1 < text.length() && text.charAt(i + 1) == '(') {
                return true;
            }
        }
        return false;
    }

    /** How many prefixes the approval dialog offers at most. */
    public static final int MAX_PREFIX_CANDIDATES = 10;

    /**
     * The prefixes the approval dialog offers for a whole command line: every token
     * prefix of every part, at most {@link #MAX_PREFIX_CANDIDATES} entries. Returns an
     * empty list when the line cannot be approved part by part.
     */
    public static List<String> prefixCandidates(String command) {
        List<Segment> segments = segments(command);
        if (segments == null) {
            return List.of();
        }
        List<String> candidates = new ArrayList<>();
        for (Segment segment : segments) {
            for (String candidate : prefixCandidatesForSegment(segment)) {
                if (candidates.size() >= MAX_PREFIX_CANDIDATES) {
                    return candidates;
                }
                if (!candidates.contains(candidate)) {
                    candidates.add(candidate);
                }
            }
        }
        return candidates;
    }

    /**
     * The prefixes the approval dialog offers for one command part: every token prefix
     * of the part. A part that runs a command substitution only offers the whole part,
     * because a shorter prefix would also cover a different substitution.
     */
    public static List<String> prefixCandidatesForSegment(Segment segment) {
        if (segment == null) {
            return List.of();
        }
        List<String> tokens = tokens(segment.text());
        if (tokens == null || tokens.isEmpty()) {
            return List.of();
        }
        if (containsSubstitution(segment.text())) {
            return List.of(join(tokens));
        }
        List<String> candidates = new ArrayList<>();
        int max = Math.min(tokens.size(), MAX_PREFIX_CANDIDATES);
        for (int end = 1; end <= max; end++) {
            String candidate = join(tokens.subList(0, end));
            if (!candidates.contains(candidate)) {
                candidates.add(candidate);
            }
        }
        return candidates;
    }

    /**
     * The prefix suggested in the approval dialog for the first part of the command:
     * the command name plus its leading non-option arguments, stopping before the first
     * option, followed by the part's operator. Returns {@code null} when the command
     * cannot be approved part by part.
     */
    public static String suggestPrefix(String command) {
        List<Segment> segments = segments(command);
        if (segments == null || segments.isEmpty()) {
            return null;
        }
        return suggestPrefixForSegment(segments.get(0));
    }

    /**
     * The prefix suggested in the approval dialog for one command part: the command name
     * plus its leading non-option arguments, stopping before the first option.
     */
    public static String suggestPrefixForSegment(Segment segment) {
        if (segment == null) {
            return null;
        }
        List<String> tokens = tokens(segment.text());
        if (tokens == null || tokens.isEmpty()) {
            return null;
        }
        int end = 1;
        while (end < tokens.size() && !tokens.get(end).startsWith("-")) {
            end++;
        }
        return join(tokens.subList(0, end));
    }

    private static String join(List<String> tokens) {
        StringBuilder sb = new StringBuilder();
        for (String token : tokens) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(quote(token));
        }
        return sb.toString();
    }

    /** Single-quotes a token unless it consists only of shell-safe characters. */
    private static String quote(String token) {
        if (token.matches("[A-Za-z0-9_./:=@%+,-]+")) {
            return token;
        }
        return "'" + token.replace("'", "'\\''") + "'";
    }
}
