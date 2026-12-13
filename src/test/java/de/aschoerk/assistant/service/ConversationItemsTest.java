package de.aschoerk.assistant.service;

import de.aschoerk.assistant.history.AttachmentService;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Multimodal input items: images become {@code input_image} parts, text stays text. */
class ConversationItemsTest {

    @Test
    void aUserMessageWithoutImagesKeepsPlainTextContent() {
        Map<String, Object> item = ConversationItems.userMessageItem("hello", List.of());

        assertThat(item.get("role")).isEqualTo("user");
        assertThat(item.get("content")).isEqualTo("hello");
    }

    @Test
    void aUserMessageWithImagesBecomesAPartList() {
        AttachmentService.AttachmentImage image = new AttachmentService.AttachmentImage(
            "shot.png", "image/png", "QUJD");

        Map<String, Object> item = ConversationItems.userMessageItem("what is this?", List.of(image));

        assertThat(item.get("role")).isEqualTo("user");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> parts = (List<Map<String, Object>>) item.get("content");
        assertThat(parts).hasSize(2);
        assertThat(parts.get(0)).containsEntry("type", "input_text")
            .containsEntry("text", "what is this?");
        assertThat(parts.get(1)).containsEntry("type", "input_image")
            .containsEntry("image_url", "data:image/png;base64,QUJD");
    }

    @Test
    void aBlankTextWithImagesProducesOnlyTheImageParts() {
        AttachmentService.AttachmentImage image = new AttachmentService.AttachmentImage(
            "shot.jpg", "image/jpeg", "QUJD");

        Map<String, Object> item = ConversationItems.userMessageItem("  ", List.of(image));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> parts = (List<Map<String, Object>>) item.get("content");
        assertThat(parts).hasSize(1);
        assertThat(parts.get(0)).containsEntry("type", "input_image");
    }
}
