package de.aschoerk.assistant.web;

import de.aschoerk.assistant.history.AttachmentService;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * Upload, download and listing of chat attachments.
 *
 * <ul>
 *   <li>{@code POST   /api/attachments}            – upload one file (multipart {@code file}); returns its metadata</li>
 *   <li>{@code GET    /api/attachments/{id}}       – download the stored bytes</li>
 *   <li>{@code GET    /api/attachments?conversationId=…} – attachments of a conversation</li>
 *   <li>{@code DELETE /api/attachments/{id}}       – remove an attachment</li>
 * </ul>
 *
 * <p>Uploads are stored unlinked; the ids are passed to {@code /api/chat} with the
 * message so the attachment is tied to the stored turn.</p>
 */
@RestController
@RequestMapping("/api/attachments")
public class AttachmentController {

    private final AttachmentService attachments;

    public AttachmentController(AttachmentService attachments) {
        this.attachments = attachments;
    }

    @PostMapping
    public ResponseEntity<?> upload(@RequestParam("file") MultipartFile file) {
        try {
            return ResponseEntity.ok(attachments.store(file));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        } catch (IOException e) {
            return ResponseEntity.internalServerError()
                .body(Map.of("error", "Could not store the file: " + e.getMessage()));
        }
    }

    @GetMapping("/{id}")
    public ResponseEntity<?> download(@PathVariable String id) {
        try {
            AttachmentService.StoredFile file = attachments.read(id);
            if (file == null) {
                return ResponseEntity.notFound().build();
            }
            MediaType type;
            try {
                type = MediaType.parseMediaType(file.mimeType());
            } catch (RuntimeException e) {
                type = MediaType.APPLICATION_OCTET_STREAM;
            }
            return ResponseEntity.ok()
                .contentType(type)
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                    .filename(file.filename(), StandardCharsets.UTF_8).build().toString())
                .body(file.bytes());
        } catch (IOException e) {
            return ResponseEntity.internalServerError()
                .body(Map.of("error", "Could not read the file: " + e.getMessage()));
        }
    }

    @GetMapping
    public List<Map<String, Object>> list(@RequestParam("conversationId") String conversationId) {
        return attachments.forConversation(conversationId);
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<?> delete(@PathVariable String id) {
        if (!attachments.delete(id)) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.noContent().build();
    }
}
