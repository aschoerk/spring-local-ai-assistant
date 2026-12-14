package de.aschoerk.assistant.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Reading the image capability from the provider's model list. */
class ModelCapabilityServiceTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void readsOpenRouterArchitectureModalities() throws Exception {
        var item = mapper.readTree("""
            { "id": "vision-model",
              "architecture": { "input_modalities": ["text", "image"] } }
            """);

        assertThat(ModelCapabilityService.readsImages(item)).isTrue();
    }

    @Test
    void readsTopLevelInputModalities() throws Exception {
        var item = mapper.readTree("""
            { "id": "m", "input_modalities": ["text", "image"] }
            """);

        assertThat(ModelCapabilityService.readsImages(item)).isTrue();
    }

    @Test
    void readsTheModalityString() throws Exception {
        var item = mapper.readTree("""
            { "id": "m", "architecture": { "modality": "text+image->text" } }
            """);

        assertThat(ModelCapabilityService.readsImages(item)).isTrue();
    }

    @Test
    void aTextOnlyModelDoesNotReadImages() throws Exception {
        var item = mapper.readTree("""
            { "id": "text-model",
              "architecture": { "input_modalities": ["text"] } }
            """);

        assertThat(ModelCapabilityService.readsImages(item)).isFalse();
    }

    @Test
    void aModelWithoutModalityInformationIsTreatedAsTextOnly() throws Exception {
        var item = mapper.readTree("{ \"id\": \"unknown\" }");

        assertThat(ModelCapabilityService.readsImages(item)).isFalse();
    }

    /**
     * OpenRouter's image models advertise {@code output_modalities: ["image","text"]};
     * they must be recognised so the answer's generated image is collected.
     */
    @Test
    void readsOpenRouterImageOutputModalities() throws Exception {
        var item = mapper.readTree("""
            { "id": "google/gemini-2.5-flash-image",
              "architecture": { "modality": "text+image->text+image",
                                "input_modalities": ["image", "text"],
                                "output_modalities": ["image", "text"] } }
            """);

        assertThat(ModelCapabilityService.writesImages(item)).isTrue();
        assertThat(ModelCapabilityService.readsImages(item)).isTrue();
    }
}
