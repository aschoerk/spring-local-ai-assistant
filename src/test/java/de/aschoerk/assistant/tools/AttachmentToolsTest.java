package de.aschoerk.assistant.tools;

import de.aschoerk.assistant.config.AppProperties;
import de.aschoerk.assistant.history.AttachmentEntity;
import de.aschoerk.assistant.history.AttachmentRepository;
import de.aschoerk.assistant.history.AttachmentService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The attachment tools the model can call: list, read and convert. */
class AttachmentToolsTest {

    @TempDir
    Path tempDir;

    private AppProperties props;
    private AttachmentRepository repository;
    private AttachmentService service;
    private AttachmentTools tools;

    @BeforeEach
    void setUp() {
        props = new AppProperties();
        props.getAttachments().setDir(tempDir.toString());
        repository = mock(AttachmentRepository.class);
        when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));
        when(repository.findByIdIn(any())).thenReturn(List.of());
        service = new AttachmentService(repository, props);
        tools = new AttachmentTools(service, new AttachmentConverter(props), props);
    }

    @Test
    void listWithoutAConversationSaysSo() {
        assertThat(tools.listAttachments()).contains("No conversation");
    }

    @Test
    void listReportsTheAttachmentsOfTheConversation() throws Exception {
        String id = (String) service.store(new MockMultipartFile("file", "notes.md",
            "text/markdown", "# hi".getBytes(StandardCharsets.UTF_8))).get("id");
        service.linkToMessage(List.of(id), "conv-1", 1L);
        AttachmentEntity entity = entity(id);
        when(repository.findByConversationIdOrderByCreatedAtAsc("conv-1"))
            .thenReturn(List.of(entity));

        String result = ToolInvocationContext.withConversation("conv-1", tools::listAttachments);

        assertThat(result).contains("notes.md").contains("text/markdown").contains(id);
    }

    @Test
    void readReturnsTheStoredText() throws Exception {
        String id = (String) service.store(new MockMultipartFile("file", "notes.md",
            "text/markdown", "# Title".getBytes(StandardCharsets.UTF_8))).get("id");
        AttachmentEntity entity = entity(id, "notes.md", "text/markdown", "# Title");
        when(repository.findById(id)).thenReturn(Optional.of(entity));

        String result = tools.readAttachment(id);

        assertThat(result).contains("notes.md").contains("# Title");
    }

    @Test
    void readOfAnUnknownIdIsReported() {
        when(repository.findById("nope")).thenReturn(Optional.empty());

        assertThat(tools.readAttachment("nope")).contains("No attachment");
    }

    @Test
    void convertExtractsTextFromATextFile() throws Exception {
        String id = (String) service.store(new MockMultipartFile("file", "data.csv",
            "text/csv", "a,b\n1,2".getBytes(StandardCharsets.UTF_8))).get("id");
        AttachmentEntity entity = entity(id, "data.csv", "text/csv", "a,b\n1,2");
        when(repository.findById(id)).thenReturn(Optional.of(entity));

        String result = tools.convertAttachment(id, null);

        assertThat(result).contains("data.csv").contains("a,b");
    }

    @Test
    void convertOfAnUnknownIdIsReported() {
        when(repository.findById("nope")).thenReturn(Optional.empty());

        assertThat(tools.convertAttachment("nope", null)).contains("No attachment");
    }

    /** A minimal entity matching the stored file, for the mocked repository. */
    private AttachmentEntity entity(String id) {
        return entity(id, "notes.md", "text/markdown", "# hi");
    }

    private AttachmentEntity entity(String id, String filename, String mimeType, String text) {
        AttachmentEntity e = mock(AttachmentEntity.class);
        when(e.getId()).thenReturn(id);
        when(e.getFilename()).thenReturn(filename);
        when(e.getMimeType()).thenReturn(mimeType);
        when(e.getSizeBytes()).thenReturn((long) text.length());
        when(e.getStoredPath()).thenReturn(id + filename.substring(filename.lastIndexOf('.')));
        when(e.getExtractedText()).thenReturn(text);
        return e;
    }
}
