package de.aschoerk.assistant.web;

import de.aschoerk.assistant.config.ApiTokenProvider;
import de.aschoerk.assistant.config.AppProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.lang.NonNull;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.function.Supplier;

/**
 * Requires {@code Authorization: Bearer <token>} on every {@code /api/*} request when
 * {@code app.api-token} is configured.
 *
 * <p>The token is compared with {@link MessageDigest#isEqual(byte[], byte[])} so the
 * comparison does not leak the position of the first differing byte through timing.
 * A blank configured token disables the check entirely, so existing setups keep
 * working unchanged.</p>
 *
 * <p>Registered for {@code /api/*} only (see {@code ApiTokenFilterConfig}); the
 * {@link #shouldNotFilter(HttpServletRequest)} guard keeps the static pages and
 * {@code GET /} reachable even if the filter is ever mapped more broadly.</p>
 */
public class ApiTokenFilter extends OncePerRequestFilter {

    static final String ERROR_BODY = "{\"error\":\"Missing or invalid API token.\"}";

    private static final String BEARER_PREFIX = "Bearer ";

    private final Supplier<String> tokenSource;

    /** Uses the token resolved by {@link ApiTokenProvider} (property, file or generated). */
    public ApiTokenFilter(ApiTokenProvider provider) {
        this(provider::token);
    }

    /** Uses the {@code app.api-token} property directly; blank disables the check. */
    public ApiTokenFilter(AppProperties props) {
        this(props::getApiToken);
    }

    private ApiTokenFilter(Supplier<String> tokenSource) {
        this.tokenSource = tokenSource;
    }

    @Override
    protected boolean shouldNotFilter(@NonNull HttpServletRequest request) {
        String path = request.getRequestURI();
        return path == null || !path.startsWith("/api/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        String expected = tokenSource.get();
        if (expected == null || expected.isBlank()) {
            chain.doFilter(request, response);
            return;
        }

        String presented = bearerToken(request.getHeader(HttpHeaders.AUTHORIZATION));
        if (presented == null || !matches(expected, presented)) {
            reject(response);
            return;
        }
        chain.doFilter(request, response);
    }

    /** The token part of a {@code Bearer <token>} header, or {@code null} when absent. */
    private static String bearerToken(String header) {
        if (header == null || header.length() <= BEARER_PREFIX.length()
                || !header.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())) {
            return null;
        }
        String token = header.substring(BEARER_PREFIX.length()).trim();
        return token.isEmpty() ? null : token;
    }

    private static boolean matches(String expected, String presented) {
        return MessageDigest.isEqual(
            expected.getBytes(StandardCharsets.UTF_8),
            presented.getBytes(StandardCharsets.UTF_8));
    }

    private static void reject(HttpServletResponse response) throws IOException {
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write(ERROR_BODY);
        response.getWriter().flush();
    }
}
