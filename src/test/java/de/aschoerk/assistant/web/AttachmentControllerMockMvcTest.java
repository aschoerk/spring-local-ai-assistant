package de.aschoerk.assistant.web;

import de.aschoerk.assistant.history.AttachmentService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** MockMvc slice tests for {@link AttachmentController}. */
@WebMvcTest(AttachmentController.class)
class AttachmentControllerMockMvcTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private AttachmentService attachments;

    @Test
    void uploadReturnsTheStoredMetadata() throws Exception {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", "abc");
        view.put("filename", "notes.md");
        view.put("mimeType", "text/markdown");
        view.put("sizeBytes", 12L);
        view.put("url", "/api/attachments/abc");
        when(attachments.store(any())).thenReturn(view);

        MockMultipartFile file = new MockMultipartFile("file", "notes.md",
            "text/markdown", "# hi".getBytes(StandardCharsets.UTF_8));

        mockMvc.perform(multipart("/api/attachments").file(file))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.id").value("abc"))
            .andExpect(jsonPath("$.filename").value("notes.md"))
            .andExpect(jsonPath("$.mimeType").value("text/markdown"));
    }

    @Test
    void uploadRejectsAnEmptyFile() throws Exception {
        when(attachments.store(any())).thenThrow(new IllegalArgumentException("The uploaded file is empty."));

        MockMultipartFile file = new MockMultipartFile("file", "empty.txt", "text/plain", new byte[0]);

        mockMvc.perform(multipart("/api/attachments").file(file))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.error").value("The uploaded file is empty."));
    }

    @Test
    void downloadReturnsTheBytesWithTheStoredType() throws Exception {
        when(attachments.read("abc")).thenReturn(new AttachmentService.StoredFile(
            "notes.md", "text/markdown", "# hi".getBytes(StandardCharsets.UTF_8)));

        mockMvc.perform(get("/api/attachments/abc"))
            .andExpect(status().isOk())
            .andExpect(header().string("Content-Disposition",
                org.hamcrest.Matchers.containsString("notes.md")))
            .andExpect(content().bytes("# hi".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void downloadOfAnUnknownIdIsNotFound() throws Exception {
        when(attachments.read("nope")).thenReturn(null);

        mockMvc.perform(get("/api/attachments/nope"))
            .andExpect(status().isNotFound());
    }

    @Test
    void listsTheAttachmentsOfAConversation() throws Exception {
        when(attachments.forConversation("conv-1"))
            .thenReturn(List.of(Map.of("id", "a", "filename", "a.txt")));

        mockMvc.perform(get("/api/attachments").param("conversationId", "conv-1"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$[0].filename").value("a.txt"));
    }

    @Test
    void deleteRemovesTheAttachment() throws Exception {
        when(attachments.delete("abc")).thenReturn(true);

        mockMvc.perform(delete("/api/attachments/abc"))
            .andExpect(status().isNoContent());
    }

    @Test
    void deleteOfAnUnknownIdIsNotFound() throws Exception {
        when(attachments.delete("nope")).thenReturn(false);

        mockMvc.perform(delete("/api/attachments/nope"))
            .andExpect(status().isNotFound());
    }
}
