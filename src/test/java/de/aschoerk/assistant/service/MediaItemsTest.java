package de.aschoerk.assistant.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Generated media arrives in several shapes. OpenRouter's image models return a full
 * {@code data:} URL in {@code image_generation_call.result}, OpenAI returns raw base64;
 * both must end up as one stored image with the right MIME type.
 */
class MediaItemsTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void collectsAnOpenRouterDataUrlImage() throws Exception {
        StreamRound round = new StreamRound();
        MediaItems.fromOutputItem(mapper.readTree("""
            { "type": "image_generation_call", "id": "ig_1", "status": "completed",
              "result": "data:image/png;base64,QUJD" }
            """), round);

        assertThat(round.media).hasSize(1);
        GeneratedMedia media = round.media.get(0);
        assertThat(media.kind()).isEqualTo("image");
        assertThat(media.mimeType()).isEqualTo("image/png");
        assertThat(media.base64()).isEqualTo("QUJD");
        assertThat(media.extension()).isEqualTo(".png");
    }

    @Test
    void collectsAPlainBase64Image() throws Exception {
        StreamRound round = new StreamRound();
        MediaItems.fromOutputItem(mapper.readTree("""
            { "type": "image_generation_call", "id": "ig_2", "status": "completed",
              "result": "QUJD", "output_format": "jpeg" }
            """), round);

        assertThat(round.media).hasSize(1);
        assertThat(round.media.get(0).mimeType()).isEqualTo("image/jpeg");
        assertThat(round.media.get(0).base64()).isEqualTo("QUJD");
    }

    @Test
    void collectsTheOpenRouterServerToolItem() throws Exception {
        StreamRound round = new StreamRound();
        MediaItems.fromOutputItem(mapper.readTree("""
            { "type": "openrouter:image_generation", "id": "st_1", "status": "completed",
              "result": "data:image/webp;base64,QUJD" }
            """), round);

        assertThat(round.media).hasSize(1);
        assertThat(round.media.get(0).mimeType()).isEqualTo("image/webp");
    }

    @Test
    void dataUrlHelpersHandleBothShapes() {
        assertThat(MediaItems.dataUrlMime("data:image/png;base64,QUJD")).isEqualTo("image/png");
        assertThat(MediaItems.dataUrlMime("QUJD")).isNull();
        assertThat(MediaItems.stripDataUrl("data:image/png;base64,QUJD")).isEqualTo("QUJD");
        assertThat(MediaItems.stripDataUrl("QUJD")).isEqualTo("QUJD");
    }
}
