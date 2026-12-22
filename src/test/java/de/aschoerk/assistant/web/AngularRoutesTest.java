package de.aschoerk.assistant.web;

import de.aschoerk.assistant.config.ApiTokenProvider;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.forwardedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The Angular bundle is served under {@code /angular/} and its router owns the paths
 * below that prefix. A browser refresh on any of them has to return the bundle's index
 * page again instead of a 404 or a directory listing.
 */
@WebMvcTest(IndexController.class)
class AngularRoutesTest {

    private static final String INDEX = "/angular/index.html";
    private static final String BASE_HREF = "<base href=\"/angular/\">";

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private ApiTokenProvider tokens;

    @Test
    void theBundleRootWithTrailingSlashForwardsToTheIndexPage() throws Exception {
        mockMvc.perform(get("/angular/"))
            .andExpect(status().isOk())
            .andExpect(forwardedUrl(INDEX));
    }

    @Test
    void theBundleRootWithoutTrailingSlashForwardsToTheIndexPage() throws Exception {
        mockMvc.perform(get("/angular"))
            .andExpect(status().isOk())
            .andExpect(forwardedUrl(INDEX));
    }

    @Test
    void theClientRoutesForwardToTheIndexPage() throws Exception {
        for (String route : new String[] {"settings", "llm-log", "changes", "shell-test"}) {
            mockMvc.perform(get("/angular/" + route))
                .andExpect(status().isOk())
                .andExpect(forwardedUrl(INDEX));
        }
    }

    @Test
    void theIndexPageItselfIsStillServedAsAStaticResource() throws Exception {
        mockMvc.perform(get(INDEX))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString(BASE_HREF)));
    }

    @Test
    void bundleAssetsAreStillServed() throws Exception {
        mockMvc.perform(get("/angular/favicon.ico"))
            .andExpect(status().isOk());
    }
}
