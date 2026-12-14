package de.aschoerk.assistant.service;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Locale;

/**
 * Pulls generated images, audio and video out of Responses-API payloads.
 *
 * <p>Providers report non-text output in several shapes, so all of them are accepted:</p>
 * <ul>
 *   <li>{@code image_generation_call} output items with a base64 {@code result}
 *       (OpenAI's hosted image tool, also used by OpenRouter)</li>
 *   <li>{@code output_audio} content parts with base64 {@code data}</li>
 *   <li>streamed {@code response.output_audio.delta} chunks, accumulated per round</li>
 *   <li>any {@code *video*} output item carrying base64 {@code result}/{@code data}</li>
 * </ul>
 */
final class MediaItems {

    private MediaItems() {
    }

    /** Collects the media of one finished output item. */
    static void fromOutputItem(JsonNode item, StreamRound round) {
        if (item == null || !item.isObject()) {
            return;
        }
        String type = item.path("type").asText("");
        switch (type) {
            case "image_generation_call", "openrouter:image_generation" -> {
                String result = item.path("result").asText("");
                if (!result.isEmpty()) {
                    // OpenRouter returns a full data: URL here, OpenAI raw base64.
                    String mime = dataUrlMime(result);
                    round.addMedia("image",
                        mime != null ? mime : imageMime(item.path("output_format").asText("")),
                        stripDataUrl(result));
                }
            }
            case "message" -> {
                for (JsonNode part : item.path("content")) {
                    fromContentPart(part, round);
                }
            }
            default -> {
                if (type.toLowerCase(Locale.ROOT).contains("video")) {
                    String data = firstNonBlank(item.path("result"), item.path("data"),
                        item.path("b64_json"));
                    if (!data.isEmpty()) {
                        round.addMedia("video", videoMime(item.path("output_format").asText("")), data);
                    }
                }
            }
        }
    }

    /** Collects one content part of an output message ({@code output_audio}, ...). */
    static void fromContentPart(JsonNode part, StreamRound round) {
        if (part == null || !part.isObject()) {
            return;
        }
        String type = part.path("type").asText("");
        if ("output_audio".equals(type) || "audio".equals(type)) {
            String data = firstNonBlank(part.path("data"), part.path("audio"),
                part.path("b64_json"));
            if (!data.isEmpty()) {
                round.addMedia("audio", audioMime(part.path("format").asText("")), data);
            }
        } else if ("output_image".equals(type) || "image".equals(type)) {
            String data = firstNonBlank(part.path("data"), part.path("b64_json"));
            if (!data.isEmpty()) {
                round.addMedia("image", imageMime(part.path("format").asText("")), data);
            }
        }
    }

    /** Appends a streamed audio delta; the round flushes it into one media item. */
    static void audioDelta(JsonNode node, StreamRound round) {
        String delta = node.path("delta").asText("");
        if (!delta.isEmpty()) {
            round.audio.append(delta);
        }
        String format = node.path("format").asText("");
        if (!format.isEmpty()) {
            round.audioFormat = format;
        }
    }

    /** MIME type for an image output format ({@code png}, {@code jpeg}, ...). */
    static String imageMime(String format) {
        return switch (normalize(format)) {
            case "jpg", "jpeg" -> "image/jpeg";
            case "webp" -> "image/webp";
            case "gif" -> "image/gif";
            case "svg" -> "image/svg+xml";
            default -> "image/png";
        };
    }

    /** MIME type for an audio output format ({@code wav}, {@code mp3}, ...). */
    static String audioMime(String format) {
        return switch (normalize(format)) {
            case "mp3", "mpeg" -> "audio/mpeg";
            case "m4a", "mp4" -> "audio/mp4";
            case "webm" -> "audio/webm";
            case "ogg", "oga" -> "audio/ogg";
            case "pcm" -> "audio/pcm";
            default -> "audio/wav";
        };
    }

    /** MIME type for a video output format. */
    static String videoMime(String format) {
        return switch (normalize(format)) {
            case "webm" -> "video/webm";
            case "mov", "quicktime" -> "video/quicktime";
            default -> "video/mp4";
        };
    }

    /** File extension for a MIME type, used for the stored attachment name. */
    static String extension(String mimeType) {
        return switch (mimeType == null ? "" : mimeType.toLowerCase(Locale.ROOT)) {
            case "image/jpeg" -> ".jpg";
            case "image/webp" -> ".webp";
            case "image/gif" -> ".gif";
            case "image/svg+xml" -> ".svg";
            case "image/png" -> ".png";
            case "audio/mpeg" -> ".mp3";
            case "audio/mp4" -> ".m4a";
            case "audio/webm" -> ".webm";
            case "audio/ogg" -> ".ogg";
            case "audio/pcm" -> ".pcm";
            case "audio/wav" -> ".wav";
            case "video/webm" -> ".webm";
            case "video/quicktime" -> ".mov";
            case "video/mp4" -> ".mp4";
            default -> ".bin";
        };
    }

    private static String normalize(String format) {
        return format == null ? "" : format.trim().toLowerCase(Locale.ROOT);
    }

    /**
     * MIME type of a {@code data:<mime>;base64,<bytes>} URL, or {@code null} when the
     * value is plain base64. OpenRouter's image models return the data URL form.
     */
    static String dataUrlMime(String value) {
        if (value == null || !value.startsWith("data:")) {
            return null;
        }
        int comma = value.indexOf(',');
        int semicolon = value.indexOf(';');
        if (comma < 0 || semicolon < 0 || semicolon > comma) {
            return null;
        }
        String mime = value.substring(5, semicolon).trim();
        return mime.isEmpty() ? null : mime;
    }

    /** The base64 payload of a data URL, or the value itself when it is plain base64. */
    static String stripDataUrl(String value) {
        if (value == null || !value.startsWith("data:")) {
            return value;
        }
        int comma = value.indexOf(',');
        return comma < 0 ? value : value.substring(comma + 1);
    }

    private static String firstNonBlank(JsonNode... nodes) {
        for (JsonNode node : nodes) {
            String value = node == null ? "" : node.asText("");
            if (!value.isBlank()) {
                return value;
            }
        }
        return "";
    }
}
