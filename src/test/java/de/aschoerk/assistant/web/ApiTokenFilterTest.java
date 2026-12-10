package de.aschoerk.assistant.web;

import de.aschoerk.assistant.config.AppProperties;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Tests for {@link ApiTokenFilter}: the blank-token pass-through, the 401 on a wrong
 * or missing token, the pass-through on a correct token and the exclusion of {@code /}.
 */
class ApiTokenFilterTest {

    private static final String TOKEN = "s3cr3t-token";

    @RestController
    static class ProbeController {
        @GetMapping("/api/probe")
        String api() {
            return "api-ok";
        }

        @GetMapping("/")
        String root() {
            return "root-ok";
        }
    }

    private MockMvc mockMvc(String configuredToken) {
        AppProperties props = new AppProperties();
        props.setApiToken(configuredToken);
        return MockMvcBuilders.standaloneSetup(new ProbeController())
            .addFilters(new ApiTokenFilter(props))
            .build();
    }

    @Test
    void blankTokenLetsTheRequestThrough() throws Exception {
        mockMvc("").perform(get("/api/probe"))
            .andExpect(status().isOk())
            .andExpect(content().string("api-ok"));
    }

    @Test
    void nullTokenLetsTheRequestThrough() throws Exception {
        mockMvc(null).perform(get("/api/probe"))
            .andExpect(status().isOk())
            .andExpect(content().string("api-ok"));
    }

    @SuppressWarnings("null")
    @Test
    void wrongTokenIsRejectedWithUnauthorized() throws Exception {
        mockMvc(TOKEN).perform(get("/api/probe")
                .header(HttpHeaders.AUTHORIZATION, "Bearer wrong-token"))
            .andExpect(status().isUnauthorized())
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
            .andExpect(content().json("{\"error\":\"Missing or invalid API token.\"}"));
    }

    @Test
    void missingTokenIsRejectedWithUnauthorized() throws Exception {
        mockMvc(TOKEN).perform(get("/api/probe"))
            .andExpect(status().isUnauthorized())
            .andExpect(content().json("{\"error\":\"Missing or invalid API token.\"}"));
    }

    @Test
    void correctTokenInvokesTheChain() throws Exception {
        mockMvc(TOKEN).perform(get("/api/probe")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + TOKEN))
            .andExpect(status().isOk())
            .andExpect(content().string("api-ok"));
    }

    @Test
    void rootIsNotFiltered() throws Exception {
        mockMvc(TOKEN).perform(get("/"))
            .andExpect(status().isOk())
            .andExpect(content().string("root-ok"));
    }
}
