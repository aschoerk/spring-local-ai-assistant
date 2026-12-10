package de.aschoerk.assistant.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link ApiTokenProvider}: property precedence, reuse of an existing file,
 * generation with {@code 0600} and stability across restarts.
 */
class ApiTokenProviderTest {

    @TempDir
    Path tempDir;

    private AppProperties props() {
        AppProperties props = new AppProperties();
        props.setConfigDir(tempDir.toString());
        props.setApiTokenFile("api-token");
        return props;
    }

    private Path tokenFile() {
        return tempDir.resolve("api-token");
    }

    @Test
    void propertyWinsOverTheFile() throws IOException {
        Files.writeString(tokenFile(), "from-file\n", StandardCharsets.UTF_8);
        AppProperties props = props();
        props.setApiToken("from-property");

        assertEquals("from-property", new ApiTokenProvider(props).token());
        // The file is untouched.
        assertEquals("from-file", Files.readString(tokenFile(), StandardCharsets.UTF_8).trim());
    }

    @Test
    void existingFileIsReusedAndNotRegenerated() throws IOException {
        Files.writeString(tokenFile(), "  existing-token  \n", StandardCharsets.UTF_8);

        String token = new ApiTokenProvider(props()).token();

        assertEquals("existing-token", token);
        assertEquals("existing-token", Files.readString(tokenFile(), StandardCharsets.UTF_8).trim());
    }

    @Test
    void missingFileIsCreatedWithOwnerOnlyPermissions() throws IOException {
        assertFalse(Files.exists(tokenFile()));

        String token = new ApiTokenProvider(props()).token();

        assertTrue(Files.isRegularFile(tokenFile()));
        assertFalse(token.isBlank());
        assertEquals(token, Files.readString(tokenFile(), StandardCharsets.UTF_8).trim());
        assertEquals(Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            Files.getPosixFilePermissions(tokenFile()));
    }

    @Test
    void twoStartsWithTheSameFileYieldTheSameToken() {
        String first = new ApiTokenProvider(props()).token();
        String second = new ApiTokenProvider(props()).token();

        assertEquals(first, second);
    }

    @Test
    void generatedTokensDifferBetweenFreshFiles() throws IOException {
        String first = new ApiTokenProvider(props()).token();
        Files.delete(tokenFile());
        String second = new ApiTokenProvider(props()).token();

        assertNotEquals(first, second);
    }
}
