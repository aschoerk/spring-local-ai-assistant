package de.aschoerk.assistant.history;

import de.aschoerk.assistant.config.AppProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.mock.web.MockMultipartFile;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Stores, links, reads and deletes chat attachments. {@link DataJpaTest} provides the
 * in-memory database; the bytes go to a temporary directory.
 */
@DataJpaTest
class AttachmentServiceTest {

    @Autowired
    private AttachmentRepository repository;

    @TempDir
    Path tempDir;

    private AppProperties props;
    private AttachmentService service;

    @BeforeEach
    void setUp() {
        props = new AppProperties();
        props.getAttachments().setDir(tempDir.toString());
        service = new AttachmentService(repository, props);
    }

    @Test
    void storesATextFileAndExtractsItsText() throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", "notes.md",
            "text/markdown", "# Title\nbody".getBytes(StandardCharsets.UTF_8));

        Map<String, Object> view = service.store(file);

        assertThat(view.get("filename")).isEqualTo("notes.md");
        assertThat(view.get("mimeType")).isEqualTo("text/markdown");
        assertThat(view.get("sizeBytes")).isEqualTo(12L);
        assertThat(view.get("hasText")).isEqualTo(true);
        assertThat(view.get("url")).isEqualTo("/api/attachments/" + view.get("id"));
        assertThat(tempDir.toFile().listFiles()).hasSize(1);
    }

    @Test
    void detectsTheMimeTypeFromTheExtensionWhenTheBrowserSendsNone() throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", "data.json",
            "application/octet-stream", "{}".getBytes(StandardCharsets.UTF_8));

        Map<String, Object> view = service.store(file);

        assertThat(view.get("mimeType")).isEqualTo("application/json");
    }

    @Test
    void binaryFilesHaveNoExtractedText() throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", "image.png",
            "image/png", new byte[] {(byte) 0x89, 'P', 'N', 'G'});

        Map<String, Object> view = service.store(file);

        assertThat(view.get("hasText")).isEqualTo(false);
    }

    @Test
    void rejectsAnEmptyFile() {
        MockMultipartFile file = new MockMultipartFile("file", "empty.txt", "text/plain", new byte[0]);

        assertThatThrownBy(() -> service.store(file))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("empty");
    }

    @Test
    void rejectsAFileLargerThanTheLimit() {
        props.getAttachments().setMaxFileBytes(4);
        MockMultipartFile file = new MockMultipartFile("file", "big.txt", "text/plain",
            "too large".getBytes(StandardCharsets.UTF_8));

        assertThatThrownBy(() -> service.store(file))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("larger");
    }

    @Test
    void linksAnUploadToAMessageAndReadsItBack() throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", "a.txt", "text/plain",
            "hello".getBytes(StandardCharsets.UTF_8));
        String id = (String) service.store(file).get("id");

        int linked = service.linkToMessage(List.of(id), "conv-1", 42L);

        assertThat(linked).isEqualTo(1);
        List<Map<String, Object>> forMessage = service.forMessage(42L);
        assertThat(forMessage).hasSize(1);
        assertThat(forMessage.get(0).get("messageId")).isEqualTo(42L);
        assertThat(service.textsForMessage(42L)).extracting(AttachmentService.AttachmentText::text)
            .containsExactly("hello");

        AttachmentService.StoredFile stored = service.read(id);
        assertThat(stored).isNotNull();
        assertThat(stored.filename()).isEqualTo("a.txt");
        assertThat(new String(stored.bytes(), StandardCharsets.UTF_8)).isEqualTo("hello");
    }

    @Test
    void deletingAConversationRemovesItsAttachmentsAndFiles() throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", "a.txt", "text/plain",
            "hello".getBytes(StandardCharsets.UTF_8));
        String id = (String) service.store(file).get("id");
        service.linkToMessage(List.of(id), "conv-1", 1L);

        service.deleteForConversation("conv-1");

        assertThat(service.forConversation("conv-1")).isEmpty();
        assertThat(tempDir.toFile().listFiles()).isEmpty();
    }

    @Test
    void deletingOneAttachmentRemovesItsFile() throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", "a.txt", "text/plain",
            "hello".getBytes(StandardCharsets.UTF_8));
        String id = (String) service.store(file).get("id");

        assertThat(service.delete(id)).isTrue();
        assertThat(service.delete(id)).isFalse();
        assertThat(tempDir.toFile().listFiles()).isEmpty();
    }

    @Test
    void sanitizesPathTraversalInTheFileName() {
        assertThat(AttachmentService.sanitizeFilename("../../etc/passwd")).isEqualTo("passwd");
        assertThat(AttachmentService.sanitizeFilename("C:\\temp\\x.txt")).isEqualTo("x.txt");
        assertThat(AttachmentService.sanitizeFilename("   ")).isEqualTo("attachment");
    }

    @Test
    void unknownAttachmentReadsAsNull() throws Exception {
        assertThat(service.read("does-not-exist")).isNull();
    }

    @Test
    void imagesForMessageReturnsBase64EncodedImagesOnly() throws Exception {
        String png = (String) service.store(new MockMultipartFile("file", "shot.png",
            "image/png", new byte[] {(byte) 0x89, 'P', 'N', 'G'})).get("id");
        String txt = (String) service.store(new MockMultipartFile("file", "notes.txt",
            "text/plain", "hello".getBytes(StandardCharsets.UTF_8))).get("id");
        service.linkToMessage(List.of(png, txt), "conv-1", 5L);

        List<AttachmentService.AttachmentImage> images = service.imagesForMessage(5L);

        assertThat(images).hasSize(1);
        assertThat(images.get(0).filename()).isEqualTo("shot.png");
        assertThat(images.get(0).mimeType()).isEqualTo("image/png");
        assertThat(images.get(0).base64()).isEqualTo(
            java.util.Base64.getEncoder().encodeToString(new byte[] {(byte) 0x89, 'P', 'N', 'G'}));
    }

    @Test
    void imagesLargerThanTheLimitAreSkipped() throws Exception {
        props.getAttachments().setMaxImageBytes(2);
        String png = (String) service.store(new MockMultipartFile("file", "big.png",
            "image/png", new byte[] {(byte) 0x89, 'P', 'N', 'G'})).get("id");
        service.linkToMessage(List.of(png), "conv-1", 6L);

        assertThat(service.imagesForMessage(6L)).isEmpty();
    }

    @Test
    void isImageRecognizesTheSupportedTypes() {
        assertThat(AttachmentService.isImage("image/png")).isTrue();
        assertThat(AttachmentService.isImage("image/jpeg")).isTrue();
        assertThat(AttachmentService.isImage("image/webp")).isTrue();
        assertThat(AttachmentService.isImage("text/plain")).isFalse();
        assertThat(AttachmentService.isImage(null)).isFalse();
    }
}
