package de.aschoerk.assistant.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.aschoerk.assistant.config.AppProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Tests for the persisted tool settings, notably the allowlist migration. */
class ToolSettingsServiceTest {

    private static AppProperties props(Path dir) {
        AppProperties props = new AppProperties();
        props.setAllowedBasePath(dir.toString());
        props.setToolsSettingsFile(dir.resolve("tool-settings.json").toString());
        return props;
    }

    /**
     * Older versions stored the operator that follows a command part in the allowlist
     * entry ("git status &&"). The file must be rewritten once with operator-free
     * prefixes so the settings page and the persisted list agree.
     */
    @Test
    void migratesLegacyOperatorSuffixedAllowlistEntries(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("tool-settings.json");
        Files.writeString(file, """
            {
              "allowedBasePath": "%s",
              "shellAllowlist": ["git status &&", "cat foo |", "mvn test", "git show ;"]
            }
            """.formatted(dir));

        AppProperties props = props(dir);
        new ToolSettingsService(props);

        assertThat(props.getShellAllowlist())
            .containsExactly("git status", "cat foo", "mvn test", "git show");

        JsonNode persisted = new ObjectMapper().readTree(Files.readString(file));
        List<String> entries = new ArrayList<>();
        persisted.path("shellAllowlist").forEach(node -> entries.add(node.asText()));
        assertThat(entries)
            .as("the file is rewritten without the operators")
            .containsExactly("git status", "cat foo", "mvn test", "git show");
    }

    @Test
    void leavesAnAlreadyCleanAllowlistUntouched(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("tool-settings.json");
        Files.writeString(file, """
            {
              "allowedBasePath": "%s",
              "shellAllowlist": ["git status", "mvn test"]
            }
            """.formatted(dir));
        String before = Files.readString(file);

        AppProperties props = props(dir);
        new ToolSettingsService(props);

        assertThat(props.getShellAllowlist()).containsExactly("git status", "mvn test");
        assertThat(Files.readString(file)).isEqualTo(before);
    }

    @Test
    void persistsTheAlwaysAskList(@TempDir Path dir) throws Exception {
        AppProperties props = props(dir);
        ToolSettingsService service = new ToolSettingsService(props);

        assertThat(service.addPersistentAlwaysAsk("git push")).isEqualTo("git push");
        assertThat(props.getShellAlwaysAsk()).containsExactly("git push");

        // A fresh service reads the list back from the file.
        AppProperties reloaded = props(dir);
        new ToolSettingsService(reloaded);
        assertThat(reloaded.getShellAlwaysAsk()).containsExactly("git push");

        assertThat(service.removePersistentAlwaysAsk("git push")).isTrue();
        assertThat(props.getShellAlwaysAsk()).isEmpty();
    }
}
