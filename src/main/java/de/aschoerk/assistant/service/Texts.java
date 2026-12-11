package de.aschoerk.assistant.service;

/** Small string/exception helpers shared by the LLM services. */
final class Texts {

    private Texts() {
    }

    static String abbreviate(String text) {
        return abbreviate(text, 500);
    }

    static String abbreviate(String text, int maxChars) {
        if (text == null) {
            return "";
        }
        String single = text.replace("\r", "").replace("\n", " ");
        return single.length() <= maxChars ? single : single.substring(0, maxChars) + "...";
    }

    static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    static String blankToNull(String value) {
        return hasText(value) ? value : null;
    }

    static String firstNonBlank(String... values) {
        for (String value : values) {
            if (hasText(value)) {
                return value;
            }
        }
        return "";
    }

    static long elapsedMillis(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }

    static boolean hasCause(Throwable t, Class<? extends Throwable> type) {
        for (Throwable current = t; current != null; current = current.getCause()) {
            if (type.isInstance(current)) {
                return true;
            }
            if (current.getCause() == current) {
                break;
            }
        }
        return false;
    }

    static String rootMessage(Throwable t) {
        StringBuilder sb = new StringBuilder(t.getClass().getSimpleName());
        if (t.getMessage() != null) {
            sb.append(": ").append(abbreviate(t.getMessage()));
        }
        Throwable root = t;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        if (root != t) {
            sb.append(" (cause: ").append(root.getClass().getSimpleName());
            if (root.getMessage() != null) {
                sb.append(": ").append(abbreviate(root.getMessage()));
            }
            sb.append(")");
        }
        return sb.toString();
    }
}
