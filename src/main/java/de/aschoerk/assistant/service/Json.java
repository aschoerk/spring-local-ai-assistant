package de.aschoerk.assistant.service;

import com.fasterxml.jackson.databind.JsonNode;

import java.math.BigDecimal;

/** JSON accessors for provider payloads (usage, pricing, Responses output). */
final class Json {

    private Json() {
    }

    static BigDecimal decimal(JsonNode node) {
        String text = node.asText("");
        if (text.isBlank()) {
            return null;
        }
        try {
            return new BigDecimal(text.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** First field of {@code node} that holds a number, e.g. one of several cache-price spellings. */
    static BigDecimal firstDecimal(JsonNode node, String... fields) {
        for (String field : fields) {
            if (node.has(field)) {
                BigDecimal value = decimal(node.path(field));
                if (value != null) {
                    return value;
                }
            }
        }
        return null;
    }

    /** Integer value of a JSON number, {@code null} when the field is absent or not numeric. */
    static Integer intOrNull(JsonNode node) {
        return node.isNumber() ? node.asInt() : null;
    }

    /**
     * Input tokens served from the prompt cache. DeepSeek reports them as
     * {@code prompt_cache_hit_tokens}, OpenAI and OpenRouter as
     * {@code prompt_tokens_details.cached_tokens}.
     */
    static Integer cacheReadTokens(JsonNode usage) {
        Integer deepSeek = intOrNull(usage.path("prompt_cache_hit_tokens"));
        if (deepSeek != null) {
            return deepSeek;
        }
        return intOrNull(usage.path("prompt_tokens_details").path("cached_tokens"));
    }

    /** Input tokens written to the prompt cache; only some providers bill (and report) these. */
    static Integer cacheWriteTokens(JsonNode usage) {
        Integer explicit = intOrNull(usage.path("prompt_cache_write_tokens"));
        if (explicit != null) {
            return explicit;
        }
        return intOrNull(usage.path("prompt_tokens_details").path("cache_write_tokens"));
    }

    /** Answer text of a Responses object: the {@code output[].content[].text} parts joined. */
    static String outputText(JsonNode response) {
        // Convenience field that some OpenAI-compatible servers (and the official SDKs) add.
        String direct = response.path("output_text").asText("");
        if (!direct.isBlank()) {
            return direct;
        }
        StringBuilder text = new StringBuilder();
        for (JsonNode item : response.path("output")) {
            if (!"message".equals(item.path("type").asText(""))) {
                continue;
            }
            for (JsonNode part : item.path("content")) {
                String value = part.path("text").asText("");
                if (!value.isEmpty()) {
                    text.append(value);
                }
            }
        }
        return text.toString();
    }

    /** Human-readable message of an {@code error} object or string. */
    static String errorText(JsonNode error) {
        if (error.isTextual()) {
            return error.asText();
        }
        if (error.isObject()) {
            return Texts.firstNonBlank(error.path("message").asText(""), error.toString());
        }
        return String.valueOf(error);
    }
}
