package de.aschoerk.assistant.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import de.aschoerk.assistant.config.ApiTokenProvider;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * Serves the chat page and hands the freshly generated API token to the first browser.
 *
 * <p>The page is the Angular bundle's index file, the same one {@code /angular/} serves.
 * Its {@code <base href="/angular/">} makes the bundle's asset URLs resolve under
 * {@code /angular/} and the router see an empty path, which is the chat route.</p>
 *
 * <p>When this process generated the token (no {@code API_TOKEN}, no existing token file),
 * the first {@code GET /} injects a script that stores it in {@code localStorage}. The claim
 * is consumed by that request, so only one browser gets it automatically. A token read from
 * an existing file is never injected: the browser that set it up already has it, and any
 * other browser copies it from that browser's settings page.</p>
 *
 * <p>This mapping takes precedence over Spring Boot's welcome-page handler, so {@code GET /}
 * returns the (possibly injected) page instead of the raw static file.</p>
 */
@RestController
public class IndexController {

    private static final String RESOURCE = "static/angular/index.html";
    private static final String HEAD_END = "</head>";

    private final ApiTokenProvider tokens;
    private final ObjectMapper mapper;

    public IndexController(ApiTokenProvider tokens, ObjectMapper mapper) {
        this.tokens = tokens;
        this.mapper = mapper;
    }

    @GetMapping(value = {"/", "/index.html"}, produces = MediaType.TEXT_HTML_VALUE)
    public ResponseEntity<String> index(
            @RequestHeader(name = HttpHeaders.ACCEPT, required = false) String accept)
            throws IOException {
        String html = readIndex();
        // Only a browser navigation may claim the token: a health check or a prefetch
        // (curl, monitoring) does not ask for HTML and must not consume the claim.
        if (accept != null && accept.contains(MediaType.TEXT_HTML_VALUE)) {
            String token = tokens.claimForFirstBrowser();
            if (token != null) {
                html = injectToken(html, token);
            }
        }
        return ResponseEntity.ok()
            .cacheControl(CacheControl.noStore())
            .contentType(new MediaType(MediaType.TEXT_HTML, StandardCharsets.UTF_8))
            .body(html);
    }

    private static String readIndex() throws IOException {
        try (InputStream in = new ClassPathResource(RESOURCE).getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /**
     * Inserts a script before {@code </head>} that stores the token in
     * {@code localStorage}. The token is JSON-encoded, so quotes and backslashes in it
     * cannot break out of the string literal.
     */
    private String injectToken(String html, String token) throws IOException {
        String script = "<script>try{localStorage.setItem('apiToken',"
            + mapper.writeValueAsString(token) + ");}catch(e){}</script>";
        int at = html.indexOf(HEAD_END);
        if (at < 0) {
            return script + html;
        }
        return html.substring(0, at) + script + html.substring(at);
    }
}
