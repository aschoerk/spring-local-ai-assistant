package de.aschoerk.assistant.tools;

import java.util.ArrayList;
import java.util.List;

/**
 * Parsing helpers for the shell allowlist.
 *
 * <p>A command line is split into <em>segments</em> at the shell operators {@code |},
 * {@code ||}, {@code &&} and {@code ;}. Each segment is one command part; the operator
 * that follows it is kept with it. An allowlist entry describes exactly one segment: a
 * command name plus optional parameters, optionally followed by the operator, for
 * example {@code git status}, {@code mvn test} or {@code cat foo |}. A pipeline is
 * therefore approved part by part, and the prefix of a part ends with its operator so
 * that it cannot accidentally cover the next part.</p>
 *
 * <p>Entries must not contain command substitutions or redirections ({@code $(...)},
 * backticks, {@code <}, {@code >}), because such a part cannot be matched safely by a
 * prefix.</p>
 *
 * <p>Matching is token based: the entry's tokens must be the first tokens of the
 * segment, so {@code git status} matches {@code git status --short} but not
 * {@code git statusx}. The trailing operator must match exactly.</p>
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
     * True when {@code command} is one command invocation: no unquoted separators,
     * pipes, command substitutions or redirections. Quoted text is literal, except
     * that {@code $} and backticks stay special inside double quotes.
     */
    public static boolean isSingleCommand(String command) {
        if (command == null || command.isBlank()) {
            return false;
        }
        boolean inSingle = false;
        boolean inDouble = false;
        boolean escaped = false;
        for (int i = 0; i < command.length(); i++) {
            char c = command.charAt(i);
            if (escaped) {
                escaped = false;
                continue;
            }
            if (c == '\\' && !inSingle) {
                escaped = true;
                continue;
            }
            if (inSingle) {
                if (c == '\'') {
                    inSingle = false;
                }
                continue;
            }
            if (inDouble) {
                if (c == '"') {
                    inDouble = false;
                } else if (c == '$' || c == '`') {
                    return false;
                }
                continue;
            }
            if (c == '\'') {
                inSingle = true;
                continue;
            }
            if (c == '"') {
                inDouble = true;
                continue;
            }
            if (c == ';' || c == '&' || c == '|' || c == '`' || c == '$'
                || c == '(' || c == ')' || c == '<' || c == '>' || c == '\n' || c == '\r') {
                return false;
            }
        }
        return !inSingle && !inDouble && !escaped;
    }

    /**
     * Splits a command line into its parts at the unquoted operators {@code |},
     * {@code ||}, {@code &&} and {@code ;}. Each part keeps the operator that follows
     * it; the last part has an empty separator. Returns {@code null} when the line
     * contains syntax that cannot be approved part by part: command substitutions
     * ({@code $(...)}, backticks), redirections ({@code <}, {@code >}), a background
     * {@code &}, parentheses, newlines, unbalanced quotes or an empty part.
     */
    public static List<Segment> segments(String command) {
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
     * that need it. The entry must describe exactly one command part, optionally
     * followed by its operator ({@code |}, {@code ||}, {@code &&} or {@code ;}).
     * Returns {@code null} when the entry is empty, too long or not one part.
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
        return join(tokens) + separatorSuffix(segment.separator());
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
     * trailing operator must match exactly, so {@code git status} does not cover the
     * first part of {@code git status && rm -rf /}.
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
        if (!prefixSegment.separator().equals(segment.separator())) {
            return false;
        }
        List<String> commandTokens = tokens(segment.text());
        List<String> prefixTokens = tokens(prefixSegment.text());
        if (commandTokens == null || prefixTokens == null || prefixTokens.isEmpty()
            || prefixTokens.size() > commandTokens.size()) {
            return false;
        }
        for (int i = 0; i < prefixTokens.size(); i++) {
            if (!prefixTokens.get(i).equals(commandTokens.get(i))) {
                return false;
            }
        }
        return true;
    }

    /** How many prefixes the approval dialog offers at most. */
    public static final int MAX_PREFIX_CANDIDATES = 10;

    /**
     * The prefixes the approval dialog offers for a whole command line: every token
     * prefix of every part, each ending with that part's operator, at most
     * {@link #MAX_PREFIX_CANDIDATES} entries. Returns an empty list when the line
     * cannot be approved part by part.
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
     * of the part, each ending with the part's operator.
     */
    public static List<String> prefixCandidatesForSegment(Segment segment) {
        if (segment == null) {
            return List.of();
        }
        List<String> tokens = tokens(segment.text());
        if (tokens == null || tokens.isEmpty()) {
            return List.of();
        }
        List<String> candidates = new ArrayList<>();
        int max = Math.min(tokens.size(), MAX_PREFIX_CANDIDATES);
        for (int end = 1; end <= max; end++) {
            String candidate = join(tokens.subList(0, end)) + separatorSuffix(segment.separator());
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
     * plus its leading non-option arguments, stopping before the first option, followed
     * by the part's operator.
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
        return join(tokens.subList(0, end)) + separatorSuffix(segment.separator());
    }

    private static String separatorSuffix(String separator) {
        return separator == null || separator.isEmpty() ? "" : " " + separator;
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
