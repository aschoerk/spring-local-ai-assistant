package de.aschoerk.assistant.config;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Set;

/**
 * Resolves the API token used by {@code ApiTokenFilter}.
 *
 * <p>Resolution order:</p>
 * <ol>
 *   <li>the {@code app.api-token} property, when non-blank;</li>
 *   <li>the contents of {@code app.api-token-file} (resolved against the config
 *       directory when set), trimmed;</li>
 *   <li>otherwise 32 random bytes from {@link SecureRandom}, Base64-encoded, written
 *       to the token file with POSIX mode {@code 0600} and logged once at INFO.</li>
 * </ol>
 *
 * <p>The token is resolved lazily and cached, so the file is written at most once per
 * process. The token is never exposed through a controller.</p>
 */
@Component
public class ApiTokenProvider {

    private static final Logger LOG = LoggerFactory.getLogger(ApiTokenProvider.class);

    private static final int TOKEN_BYTES = 32;
    private static final Set<PosixFilePermission> OWNER_ONLY =
        PosixFilePermissions.fromString("rw-------");

    private final AppProperties props;
    private final SecureRandom random = new SecureRandom();

    private volatile String token;

    public ApiTokenProvider(AppProperties props) {
        this.props = props;
    }

    /** Resolves the token at startup, so a generated one is logged once during boot. */
    @PostConstruct
    void init() {
        token();
    }

    /** The resolved token; never {@code null} or blank. */
    public String token() {
        String cached = token;
        if (cached != null) {
            return cached;
        }
        synchronized (this) {
            if (token == null) {
                token = resolve();
            }
            return token;
        }
    }

    private String resolve() {
        String configured = props.getApiToken();
        if (configured != null && !configured.isBlank()) {
            return configured.trim();
        }
        Path file = tokenFile();
        String fromFile = readToken(file);
        if (fromFile != null) {
            return fromFile;
        }
        return generateAndWrite(file);
    }

    /** The token file, resolved against the config directory when one is configured. */
    Path tokenFile() {
        String name = props.getApiTokenFile();
        if (name == null || name.isBlank()) {
            name = "api-token";
        }
        Path dir = props.configDirectory();
        Path file = dir != null ? dir.resolve(name) : Paths.get(name);
        return file.toAbsolutePath().normalize();
    }

    private static String readToken(Path file) {
        try {
            if (!Files.isRegularFile(file)) {
                return null;
            }
            String text = Files.readString(file, StandardCharsets.UTF_8).trim();
            return text.isEmpty() ? null : text;
        } catch (IOException e) {
            LOG.warn("Could not read API token file {}: {}", file, e.toString());
            return null;
        }
    }

    private String generateAndWrite(Path file) {
        byte[] bytes = new byte[TOKEN_BYTES];
        random.nextBytes(bytes);
        String generated = Base64.getEncoder().encodeToString(bytes);

        try {
            Path parent = file.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            try {
                Files.writeString(file, generated + System.lineSeparator(), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            } catch (FileAlreadyExistsException e) {
                // Another process won the race: reuse its token instead of overwriting.
                String existing = readToken(file);
                if (existing != null) {
                    return existing;
                }
                Files.writeString(file, generated + System.lineSeparator(), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                    StandardOpenOption.WRITE);
            }
            restrictPermissions(file);
            LOG.info("Generated API token (shown only in this log): {}", generated);
        } catch (IOException e) {
            LOG.warn("Could not write API token file {}: {}", file, e.toString());
        }
        return generated;
    }

    private static void restrictPermissions(Path file) {
        try {
            Files.setPosixFilePermissions(file, OWNER_ONLY);
        } catch (UnsupportedOperationException | IOException e) {
            LOG.debug("Could not set 0600 on {}: {}", file, e.toString());
        }
    }
}
