package de.aschoerk.assistant.tools;

import java.util.ArrayList;
import java.util.List;

/**
 * Parsing helpers for the shell allowlist.
 *
 * <p>An allowlist entry is a <em>single command prefix</em>: a command name plus
 * optional parameters, for example {@code git status} or {@code mvn test}. It must
 * not contain shell syntax that chains commands or substitutes text ({@code ;},
 * {@code &&}, {@code |}, {@code $(...)}, backticks, redirections), because such a
 * line is not one command and cannot be matched safely by a prefix.</p>
 *
 * <p>Matching is token based: the entry's tokens must be the first tokens of the
 * command, so {@code git status} matches {@code git status --short} but not
 * {@code git statusx}.</p>
 */
public final class ShellCommand {

    private ShellCommand() {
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
     * Normalises an allowlist entry: trims, collapses whitespace and re-quotes tokens
     * that need it. Returns {@code null} when the entry is empty, too long or not a
     * single command.
     */
    public static String normalizePrefix(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || trimmed.length() > 200) {
            return null;
        }
        if (!isSingleCommand(trimmed)) {
            return null;
        }
        List<String> tokens = tokens(trimmed);
        if (tokens == null || tokens.isEmpty()) {
            return null;
        }
        return join(tokens);
    }

    /** True when {@code command} starts with the allowlist entry {@code prefix}. */
    public static boolean matches(String command, String prefix) {
        if (command == null || prefix == null) {
            return false;
        }
        if (!isSingleCommand(command) || !isSingleCommand(prefix)) {
            return false;
        }
        List<String> commandTokens = tokens(command);
        List<String> prefixTokens = tokens(prefix);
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

    /**
     * The prefix suggested in the approval dialog: the command name plus its leading
     * non-option arguments, stopping before the first option. Returns {@code null}
     * when the command is not a single command.
     */
    public static String suggestPrefix(String command) {
        if (command == null || !isSingleCommand(command)) {
            return null;
        }
        List<String> tokens = tokens(command);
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
