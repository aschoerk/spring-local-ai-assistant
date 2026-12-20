package de.aschoerk.assistant.web;

import de.aschoerk.assistant.service.FileChangeService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;

import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** MockMvc slice tests for {@link ChangesController}. */
@WebMvcTest(ChangesController.class)
class ChangesControllerMockMvcTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private FileChangeService changes;

    @Test
    void listsTheTrackedFiles() throws Exception {
        when(changes.list()).thenReturn(List.of(
            new FileChangeService.TrackedFile("a.txt", FileChangeService.Status.MODIFIED,
                true, "2026-01-01T10:00:00Z"),
            new FileChangeService.TrackedFile("b.txt", FileChangeService.Status.ADDED,
                false, "2026-01-01T10:05:00Z")));

        mockMvc.perform(get("/api/changes"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$[0].path").value("a.txt"))
            .andExpect(jsonPath("$[0].status").value("modified"))
            .andExpect(jsonPath("$[1].status").value("added"));
    }

    @Test
    void returnsBothTextsForTheDiffEditor() throws Exception {
        when(changes.diff("a.txt")).thenReturn(new FileChangeService.FileDiff(
            "a.txt", FileChangeService.Status.MODIFIED, "old", "new", "java"));

        mockMvc.perform(get("/api/changes/diff").param("path", "a.txt"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.original").value("old"))
            .andExpect(jsonPath("$.modified").value("new"))
            .andExpect(jsonPath("$.language").value("java"))
            .andExpect(jsonPath("$.status").value("modified"));
    }

    @Test
    void diffOfAnUntrackedPathIsNotFound() throws Exception {
        when(changes.diff("nope.txt")).thenReturn(null);

        mockMvc.perform(get("/api/changes/diff").param("path", "nope.txt"))
            .andExpect(status().isNotFound())
            .andExpect(jsonPath("$.error").exists());
    }

    @Test
    void acceptReturnsOkAndNotFound() throws Exception {
        when(changes.accept("a.txt")).thenReturn(true);
        when(changes.accept("nope.txt")).thenReturn(false);

        mockMvc.perform(post("/api/changes/accept").param("path", "a.txt"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.ok").value(true));
        mockMvc.perform(post("/api/changes/accept").param("path", "nope.txt"))
            .andExpect(status().isNotFound());
    }

    @Test
    void resetReturnsOkAndNotFound() throws Exception {
        when(changes.reset("a.txt")).thenReturn(true);
        when(changes.reset("nope.txt")).thenReturn(false);

        mockMvc.perform(post("/api/changes/reset").param("path", "a.txt"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.ok").value(true));
        mockMvc.perform(post("/api/changes/reset").param("path", "nope.txt"))
            .andExpect(status().isNotFound());
    }
}
