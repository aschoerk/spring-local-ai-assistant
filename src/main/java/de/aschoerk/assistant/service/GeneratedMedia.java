package de.aschoerk.assistant.service;

import java.util.Base64;

/**
 * A non-text artifact a model produced while answering: an image, an audio clip or a
 * video. The bytes are kept base64-encoded because that is how the Responses API
 * delivers them ({@code image_generation_call.result}, {@code output_audio.data}).
 *
 * <p>{@code kind} is the coarse category the UI uses to pick a renderer
 * ({@code image}, {@code audio} or {@code video}); {@code mimeType} is the exact type
 * used for the data URL and for the stored attachment.</p>
 */
public record GeneratedMedia(String kind, String mimeType, String base64) {

    /** The media as a {@code data:} URL, so the browser can show it before it is stored. */
    public String dataUrl() {
        return "data:" + mimeType + ";base64," + base64;
    }

    /** The decoded bytes, ready to be written as an attachment. */
    public byte[] bytes() {
        return Base64.getMimeDecoder().decode(base64);
    }

    /** File extension for the MIME type, used for the stored attachment name. */
    public String extension() {
        return MediaItems.extension(mimeType);
    }
}
