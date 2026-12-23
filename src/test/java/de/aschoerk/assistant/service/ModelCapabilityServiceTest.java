package de.aschoerk.assistant.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import de.aschoerk.assistant.config.AiProvider;
import de.aschoerk.assistant.config.AiSettings;
import de.aschoerk.assistant.config.LlmConnection;
import de.aschoerk.assistant.config.ModelSettings;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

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

    // ------------------------------------------------- per-model overrides

    private static AiSettings settingsWith(ModelSettings layer) {
        LlmConnection connection = new LlmConnection("c", "C", AiProvider.CUSTOM,
            "http://x/v1", "vision-model", List.of("vision-model"), ModelSettings.EMPTY,
            Map.of("vision-model", layer));
        return new AiSettings(List.of(connection), "c", 0.7, "");
    }

    /** The provider list says text-only; an explicit "yes" still sends images. */
    @Test
    void anExplicitImageInputYesOverridesTheProbe() throws Exception {
        ProviderProbeService probe = mock(ProviderProbeService.class);
        when(probe.fetchModelEntries(any())).thenReturn(List.of(
            mapper.readTree("{ \"id\": \"vision-model\", \"architecture\": { \"input_modalities\": [\"text\"] } }")));
        ModelCapabilityService service = new ModelCapabilityService(probe);

        AiSettings auto = settingsWith(ModelSettings.EMPTY);
        AiSettings yes = settingsWith(ModelSettings.EMPTY.withImageInput("yes"));
        AiSettings no = settingsWith(ModelSettings.EMPTY.withImageInput("no"));

        assertThat(service.supportsImages(auto, "vision-model")).isFalse();
        assertThat(service.supportsImages(yes, "vision-model")).isTrue();
        // "no" wins over the probe as well, even when the probe would say yes.
        assertThat(service.supportsImages(no, "vision-model")).isFalse();
    }

    @Test
    void anExplicitImageOutputNoOverridesTheProbe() throws Exception {
        ProviderProbeService probe = mock(ProviderProbeService.class);
        when(probe.fetchModelEntries(any())).thenReturn(List.of(
            mapper.readTree("{ \"id\": \"vision-model\", \"architecture\": { \"output_modalities\": [\"image\", \"text\"] } }")));
        ModelCapabilityService service = new ModelCapabilityService(probe);

        AiSettings auto = settingsWith(ModelSettings.EMPTY);
        AiSettings no = settingsWith(ModelSettings.EMPTY.withImageOutput("no"));
        AiSettings yes = settingsWith(ModelSettings.EMPTY.withImageOutput("yes"));

        assertThat(service.producesImages(auto, "vision-model")).isTrue();
        assertThat(service.producesImages(no, "vision-model")).isFalse();
        assertThat(service.producesImages(yes, "vision-model")).isTrue();
    }

    /** A text-only model that the user marked as image-generating produces images. */
    @Test
    void anExplicitImageOutputYesWinsOverATextOnlyModel() throws Exception {
        ProviderProbeService probe = mock(ProviderProbeService.class);
        when(probe.fetchModelEntries(any())).thenReturn(List.of(
            mapper.readTree("{ \"id\": \"vision-model\", \"architecture\": { \"output_modalities\": [\"text\"] } }")));
        ModelCapabilityService service = new ModelCapabilityService(probe);

        assertThat(service.producesImages(settingsWith(ModelSettings.EMPTY), "vision-model")).isFalse();
        assertThat(service.producesImages(
            settingsWith(ModelSettings.EMPTY.withImageOutput("yes")), "vision-model")).isTrue();
    }
}
