package de.aschoerk.assistant.tools;

import de.aschoerk.assistant.config.AppProperties;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/** Conversion of attachments to text, using the local command-line tools. */
class AttachmentConverterTest {

    private final AttachmentConverter converter = new AttachmentConverter(new AppProperties());

    @Test
    void textFilesAreDecodedDirectly() {
        AttachmentConverter.Conversion c = converter.convert(
            "hello".getBytes(StandardCharsets.UTF_8), "a.txt", "text/plain", null);

        assertThat(c.ok()).isTrue();
        assertThat(c.text()).isEqualTo("hello");
        assertThat(c.tool()).isEqualTo("builtin");
    }

    @Test
    void htmlIsReducedToText() {
        AttachmentConverter.Conversion c = converter.convert(
            "<html><body><h1>Title</h1><p>Body text</p></body></html>".getBytes(StandardCharsets.UTF_8),
            "page.html", "text/html", null);

        assertThat(c.ok()).isTrue();
        assertThat(c.text()).contains("Title").contains("Body text").doesNotContain("<h1>");
    }

    @Test
    void formatHintOverridesTheDetectedKind() {
        // A .bin file with a text hint is decoded as text.
        AttachmentConverter.Conversion c = converter.convert(
            "plain".getBytes(StandardCharsets.UTF_8), "a.bin", "application/octet-stream", "text");

        assertThat(c.ok()).isTrue();
        assertThat(c.text()).isEqualTo("plain");
    }

    @Test
    void unknownKindsReportTheSupportedFormats() {
        AttachmentConverter.Conversion c = converter.convert(
            new byte[] {1, 2, 3}, "a.bin", "application/octet-stream", null);

        assertThat(c.ok()).isFalse();
        assertThat(c.error()).contains("No converter").contains("pdf");
    }

    @Test
    void normalizeKindMapsMimeTypesAndExtensions() {
        assertThat(AttachmentConverter.normalizeKind(null, "a.pdf", "application/pdf")).isEqualTo("pdf");
        assertThat(AttachmentConverter.normalizeKind(null, "a.png", "image/png")).isEqualTo("image");
        assertThat(AttachmentConverter.normalizeKind(null, "a.docx",
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document"))
            .isEqualTo("office");
        assertThat(AttachmentConverter.normalizeKind(null, "a.epub", "application/epub+zip"))
            .isEqualTo("document");
        assertThat(AttachmentConverter.normalizeKind(null, "a.md", "text/markdown")).isEqualTo("text");
        assertThat(AttachmentConverter.normalizeKind("pdf", "a.bin", "application/octet-stream"))
            .isEqualTo("pdf");
    }

    @Test
    void canConvertReflectsTheInstalledTools() {
        // Text and HTML never need an external tool.
        assertThat(converter.canConvert("a.txt", "text/plain")).isTrue();
        assertThat(converter.canConvert("a.html", "text/html")).isTrue();
        // The result for PDFs depends on the machine; it must not throw.
        converter.canConvert("a.pdf", "application/pdf");
    }
}
