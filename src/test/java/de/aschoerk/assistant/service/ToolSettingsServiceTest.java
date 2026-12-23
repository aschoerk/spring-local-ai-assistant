package de.aschoerk.assistant.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.aschoerk.assistant.config.AppProperties;
import de.aschoerk.assistant.config.ToolSettings;
import de.aschoerk.assistant.web.ToolSettingsRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Tests for the persisted tool settings, notably the allowlist migration. */
class ToolSettingsServiceTest {

    private static AppProperties props(Path dir) {
        AppProperties props = new AppProperties();
        props.setAllowedBasePath(dir.toString());
        props.setToolsSettingsFile(dir.resolve("tool-settings.json").toString());
        return props;
    }

    /** A request that changes nothing (all fields null). */
    private static ToolSettingsRequest empty() {
        return new ToolSettingsRequest(null, null, null, null, null, null, null, null, null,
            null, null, null, null, null, null, null, null, null);
    }

    /** A request that only sets the given shell fields. */
    private static ToolSettingsRequest shell(Boolean enabled, Integer timeout, Integer maxOutput,
                                             List<String> allowlist, List<String> alwaysAsk) {
        return new ToolSettingsRequest(null, enabled, timeout, maxOutput, null, allowlist, alwaysAsk,
            null, null, null, null, null, null, null, null, null, null, null);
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

    // ------------------------------------------------------------- reading

    @Test
    void currentReflectsTheProperties(@TempDir Path dir) {
        AppProperties props = props(dir);
        props.setShellEnabled(false);
        props.setShellTimeoutSeconds(30);
        props.getSearch().setBaseUrl("http://searx.local:8888");
        props.getFetch().setEnabled(false);

        ToolSettings current = new ToolSettingsService(props).current();

        assertThat(current.allowedBasePath()).isEqualTo(dir.toString());
        assertThat(current.shellEnabled()).isFalse();
        assertThat(current.shellTimeoutSeconds()).isEqualTo(30);
        assertThat(current.searchBaseUrl()).isEqualTo("http://searx.local:8888");
        assertThat(current.searchEnabled()).isTrue();
        assertThat(current.fetchEnabled()).isFalse();
    }

    @Test
    void currentViewAddsTheReadOnlyProtectionInfo(@TempDir Path dir) {
        AppProperties props = props(dir);
        props.setConfigDir(dir.toString());

        Map<String, Object> view = new ToolSettingsService(props).currentView();

        assertThat(view).containsKeys("allowedBasePath", "shellEnabled", "searchEnabled",
            "fetchEnabled", "configDir", "configProtectionDisabled", "protectedFiles", "shellSandbox");
        assertThat(view.get("configDir")).isEqualTo(dir.toString());
        assertThat(view.get("configProtectionDisabled")).isEqualTo(false);
        assertThat((List<?>) view.get("protectedFiles")).isNotEmpty();
    }

    @Test
    void currentViewReportsAnEmptyConfigDirWhenUnset(@TempDir Path dir) {
        Map<String, Object> view = new ToolSettingsService(props(dir)).currentView();

        assertThat(view.get("configDir")).isEqualTo("");
    }

    // ------------------------------------------------------------- writing

    @Test
    void updateAppliesAndPersistsTheSettings(@TempDir Path dir) throws Exception {
        AppProperties props = props(dir);
        ToolSettingsService service = new ToolSettingsService(props);

        Map<String, Object> view = service.update(shell(false, 45, 5000,
            List.of("git status"), List.of("git push")));

        assertThat(view.get("shellEnabled")).isEqualTo(false);
        assertThat(props.isShellEnabled()).isFalse();
        assertThat(props.getShellTimeoutSeconds()).isEqualTo(45);
        assertThat(props.getShellMaxOutputChars()).isEqualTo(5000);
        assertThat(props.getShellAllowlist()).containsExactly("git status");
        assertThat(props.getShellAlwaysAsk()).containsExactly("git push");

        // A fresh service reads the values back from the file.
        AppProperties reloaded = props(dir);
        new ToolSettingsService(reloaded);
        assertThat(reloaded.isShellEnabled()).isFalse();
        assertThat(reloaded.getShellTimeoutSeconds()).isEqualTo(45);
        assertThat(reloaded.getShellAllowlist()).containsExactly("git status");
        assertThat(reloaded.getShellAlwaysAsk()).containsExactly("git push");
    }

    @Test
    void updateNormalisesAndDeduplicatesAllowlistEntries(@TempDir Path dir) {
        AppProperties props = props(dir);
        ToolSettingsService service = new ToolSettingsService(props);

        service.update(shell(null, null, null,
            List.of("  git   status  ", "git status", "cat foo |"), null));

        assertThat(props.getShellAllowlist()).containsExactly("git status", "cat foo");
    }

    @Test
    void updateKeepsUnspecifiedFields(@TempDir Path dir) {
        AppProperties props = props(dir);
        props.setShellTimeoutSeconds(33);
        props.setShellMaxOutputChars(4321);
        ToolSettingsService service = new ToolSettingsService(props);

        service.update(empty());

        assertThat(props.getShellTimeoutSeconds()).isEqualTo(33);
        assertThat(props.getShellMaxOutputChars()).isEqualTo(4321);
    }

    @Test
    void updateAppliesTheSearchAndFetchSettings(@TempDir Path dir) {
        AppProperties props = props(dir);
        ToolSettingsService service = new ToolSettingsService(props);

        service.update(new ToolSettingsRequest(null, null, null, null, null, null, null,
            "http://searx.local:8888", 7, "de", "general,news", 20, 8000,
            false, 30, 12000, "wikipedia.org", "evil.example"));

        assertThat(props.getSearch().getBaseUrl()).isEqualTo("http://searx.local:8888");
        assertThat(props.getSearch().getMaxResults()).isEqualTo(7);
        assertThat(props.getSearch().getLanguage()).isEqualTo("de");
        assertThat(props.getSearch().getCategories()).isEqualTo("general,news");
        assertThat(props.getSearch().getTimeoutSeconds()).isEqualTo(20);
        assertThat(props.getSearch().getMaxOutputChars()).isEqualTo(8000);
        assertThat(props.getFetch().isEnabled()).isFalse();
        assertThat(props.getFetch().getTimeoutSeconds()).isEqualTo(30);
        assertThat(props.getFetch().getMaxChars()).isEqualTo(12000);
        assertThat(props.getFetch().getAllowlist()).isEqualTo("wikipedia.org");
        assertThat(props.getFetch().getDenylist()).isEqualTo("evil.example");
    }

    @Test
    void anEmptySearchBaseUrlDisablesSearch(@TempDir Path dir) {
        AppProperties props = props(dir);
        ToolSettingsService service = new ToolSettingsService(props);

        service.update(new ToolSettingsRequest(null, null, null, null, null, null, null,
            "", null, null, null, null, null, null, null, null, null, null));

        assertThat(props.getSearch().getBaseUrl()).isEmpty();
        assertThat(service.current().searchEnabled()).isFalse();
    }

    // ------------------------------------------------------------- validation

    @Test
    void aBlankBasePathKeepsTheCurrentOne(@TempDir Path dir) {
        AppProperties props = props(dir);
        ToolSettingsService service = new ToolSettingsService(props);

        service.update(new ToolSettingsRequest("  ", null, null, null, null,
            null, null, null, null, null, null, null, null, null, null, null, null, null));

        assertThat(props.getAllowedBasePath()).isEqualTo(dir.toString());
    }

    @Test
    void rejectsOutOfRangeShellLimits(@TempDir Path dir) {
        ToolSettingsService service = new ToolSettingsService(props(dir));

        assertThatThrownBy(() -> service.update(shell(null, 0, null, null, null)))
            .hasMessageContaining("Shell timeout");
        assertThatThrownBy(() -> service.update(shell(null, 3601, null, null, null)))
            .hasMessageContaining("Shell timeout");
        assertThatThrownBy(() -> service.update(shell(null, null, 99, null, null)))
            .hasMessageContaining("Shell max output");
        assertThatThrownBy(() -> service.update(shell(null, null, 200_001, null, null)))
            .hasMessageContaining("Shell max output");
    }

    @Test
    void invalidAllowlistEntriesAreDroppedOnMerge(@TempDir Path dir) {
        AppProperties props = props(dir);
        ToolSettingsService service = new ToolSettingsService(props);

        // A chained command is not a single part, so it is dropped instead of stored.
        service.update(shell(null, null, null, List.of("a && b", "git status"), null));

        assertThat(props.getShellAllowlist()).containsExactly("git status");
    }

    @Test
    void rejectsAnInvalidSearchBaseUrl(@TempDir Path dir) {
        ToolSettingsService service = new ToolSettingsService(props(dir));

        assertThatThrownBy(() -> service.update(new ToolSettingsRequest(null, null, null, null, null,
            null, null, "ftp://searx", null, null, null, null, null, null, null, null, null, null)))
            .hasMessageContaining("SearXNG base URL");
    }

    @Test
    void rejectsOutOfRangeSearchAndFetchLimits(@TempDir Path dir) {
        ToolSettingsService service = new ToolSettingsService(props(dir));

        assertThatThrownBy(() -> service.update(new ToolSettingsRequest(null, null, null, null, null,
            null, null, null, 0, null, null, null, null, null, null, null, null, null)))
            .hasMessageContaining("Search results");
        assertThatThrownBy(() -> service.update(new ToolSettingsRequest(null, null, null, null, null,
            null, null, null, null, null, null, 121, null, null, null, null, null, null)))
            .hasMessageContaining("Search timeout");
        assertThatThrownBy(() -> service.update(new ToolSettingsRequest(null, null, null, null, null,
            null, null, null, null, null, null, null, 199, null, null, null, null, null)))
            .hasMessageContaining("Search max output");
        assertThatThrownBy(() -> service.update(new ToolSettingsRequest(null, null, null, null, null,
            null, null, null, null, null, null, null, null, null, 0, null, null, null)))
            .hasMessageContaining("Fetch timeout");
        assertThatThrownBy(() -> service.update(new ToolSettingsRequest(null, null, null, null, null,
            null, null, null, null, null, null, null, null, null, null, 499, null, null)))
            .hasMessageContaining("Fetch max characters");
    }

    @Test
    void aRejectedUpdateLeavesThePropertiesUntouched(@TempDir Path dir) {
        AppProperties props = props(dir);
        props.setShellTimeoutSeconds(60);
        ToolSettingsService service = new ToolSettingsService(props);

        assertThatThrownBy(() -> service.update(shell(null, 0, null, null, null)))
            .isInstanceOf(IllegalArgumentException.class);

        assertThat(props.getShellTimeoutSeconds()).isEqualTo(60);
    }

    // ------------------------------------------------------------- allowlist edits

    @Test
    void addPersistentAllowlistNormalisesAndIgnoresDuplicates(@TempDir Path dir) {
        AppProperties props = props(dir);
        ToolSettingsService service = new ToolSettingsService(props);

        assertThat(service.addPersistentAllowlist("  git   status  ")).isEqualTo("git status");
        assertThat(service.addPersistentAllowlist("git status")).isEqualTo("git status");
        assertThat(props.getShellAllowlist()).containsExactly("git status");
    }

    @Test
    void addPersistentAllowlistRejectsAChainedCommand(@TempDir Path dir) {
        ToolSettingsService service = new ToolSettingsService(props(dir));

        assertThat(service.addPersistentAllowlist("a && b")).isNull();
        assertThat(service.addPersistentAllowlist(null)).isNull();
    }

    @Test
    void removePersistentAllowlistReportsWhetherSomethingWasRemoved(@TempDir Path dir) {
        AppProperties props = props(dir);
        props.setShellAllowlist(List.of("git status", "mvn test"));
        ToolSettingsService service = new ToolSettingsService(props);

        assertThat(service.removePersistentAllowlist("git status")).isTrue();
        assertThat(props.getShellAllowlist()).containsExactly("mvn test");
        assertThat(service.removePersistentAllowlist("git status")).isFalse();
        assertThat(service.removePersistentAllowlist("a && b")).isFalse();
    }

    @Test
    void removePersistentAlwaysAskReportsWhetherSomethingWasRemoved(@TempDir Path dir) {
        AppProperties props = props(dir);
        props.setShellAlwaysAsk(List.of("git push"));
        ToolSettingsService service = new ToolSettingsService(props);

        assertThat(service.removePersistentAlwaysAsk("git push")).isTrue();
        assertThat(props.getShellAlwaysAsk()).isEmpty();
        assertThat(service.removePersistentAlwaysAsk("git push")).isFalse();
        assertThat(service.removePersistentAlwaysAsk("a && b")).isFalse();
    }

    @Test
    void addPersistentAlwaysAskRejectsAChainedCommand(@TempDir Path dir) {
        ToolSettingsService service = new ToolSettingsService(props(dir));

        assertThat(service.addPersistentAlwaysAsk("a && b")).isNull();
    }

    // ------------------------------------------------------------- candidates

    @Test
    void candidateSearchMergesTheRequestWithoutApplyingIt(@TempDir Path dir) {
        AppProperties props = props(dir);
        props.getSearch().setBaseUrl("http://old:8888");
        ToolSettingsService service = new ToolSettingsService(props);

        AppProperties.Search candidate = service.candidateSearch(new ToolSettingsRequest(null,
            null, null, null, null, null, null, "http://new:8888", 9, "fr", "news", 25, 9000,
            null, null, null, null, null));

        assertThat(candidate.getBaseUrl()).isEqualTo("http://new:8888");
        assertThat(candidate.getMaxResults()).isEqualTo(9);
        assertThat(candidate.getLanguage()).isEqualTo("fr");
        assertThat(candidate.getCategories()).isEqualTo("news");
        assertThat(candidate.getTimeoutSeconds()).isEqualTo(25);
        assertThat(candidate.getMaxOutputChars()).isEqualTo(9000);
        // The live properties are untouched.
        assertThat(props.getSearch().getBaseUrl()).isEqualTo("http://old:8888");
    }

    @Test
    void candidateSearchWithoutARequestUsesTheCurrentSettings(@TempDir Path dir) {
        AppProperties props = props(dir);
        props.getSearch().setBaseUrl("http://current:8888");
        ToolSettingsService service = new ToolSettingsService(props);

        assertThat(service.candidateSearch(null).getBaseUrl()).isEqualTo("http://current:8888");
    }

    // ------------------------------------------------------------- persistence edge cases

    @Test
    void aCorruptSettingsFileIsIgnored(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("tool-settings.json"), "{ not json");
        AppProperties props = props(dir);
        props.setShellTimeoutSeconds(77);

        // Must not throw; the defaults stay in effect.
        ToolSettingsService service = new ToolSettingsService(props);

        assertThat(service.current().shellTimeoutSeconds()).isEqualTo(77);
    }

    @Test
    void aMissingSettingsFileKeepsTheDefaults(@TempDir Path dir) {
        AppProperties props = props(dir);
        props.setShellTimeoutSeconds(55);

        ToolSettingsService service = new ToolSettingsService(props);

        assertThat(service.current().shellTimeoutSeconds()).isEqualTo(55);
        assertThat(Files.exists(dir.resolve("tool-settings.json"))).isFalse();
    }

    @Test
    void thePersistedFileIsOwnerReadWriteOnly(@TempDir Path dir) throws Exception {
        ToolSettingsService service = new ToolSettingsService(props(dir));

        service.update(shell(null, 30, null, null, null));

        Path file = dir.resolve("tool-settings.json");
        assertThat(Files.getPosixFilePermissions(file))
            .containsExactlyInAnyOrder(java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                java.nio.file.attribute.PosixFilePermission.OWNER_WRITE);
    }

    // ------------------------------------------------------------- host file

    private static AppProperties hostProps(Path dir, String hostId) {
        AppProperties props = props(dir);
        props.setHostId(hostId);
        return props;
    }

    @Test
    void theMachineFileWinsOverTheSharedValues(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("tool-settings.json"), """
            { "allowedBasePath": "/shared/base", "searchBaseUrl": "http://shared:8888",
              "shellEnabled": true, "shellTimeoutSeconds": 30 }
            """);
        Files.writeString(dir.resolve("host-settings.laptop.json"), """
            { "allowedBasePath": "/laptop/base", "shellTimeoutSeconds": 90 }
            """);

        AppProperties props = hostProps(dir, "laptop");
        ToolSettingsService service = new ToolSettingsService(props);

        assertThat(service.current().allowedBasePath()).isEqualTo("/laptop/base");
        assertThat(service.current().shellTimeoutSeconds()).isEqualTo(90);
        // Not in the machine file: the shared value still applies.
        assertThat(service.current().searchBaseUrl()).isEqualTo("http://shared:8888");
        assertThat(service.currentView().get("host")).asInstanceOf(
                org.assertj.core.api.InstanceOfAssertFactories.MAP)
            .containsEntry("id", "laptop")
            .containsEntry("exists", true);
    }

    @Test
    void anotherMachineStartsWithTheSharedValues(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("host-settings.laptop.json"),
            "{ \"allowedBasePath\": \"/laptop/base\" }");

        ToolSettingsService service = new ToolSettingsService(hostProps(dir, "desktop"));

        assertThat(service.current().allowedBasePath()).isEqualTo(dir.toString());
    }

    @Test
    void machineClassKeysGoToTheHostFileAndTheRestStaysShared(@TempDir Path dir) throws Exception {
        ToolSettingsService service = new ToolSettingsService(hostProps(dir, "laptop"));

        service.update(new ToolSettingsRequest(null, null, 45, null, null, null, null, null,
            null, null, null, null, null, null, null, null, null, null, 900, null, null));

        JsonNode host = new ObjectMapper()
            .readTree(Files.readString(dir.resolve("host-settings.laptop.json")));
        JsonNode shared = new ObjectMapper()
            .readTree(Files.readString(dir.resolve("tool-settings.json")));

        // Machine-class: base path, shell timeout, maven timeout go into the host file.
        assertThat(host.path("allowedBasePath").asText()).isEqualTo(dir.toString());
        assertThat(host.path("shellTimeoutSeconds").asInt()).isEqualTo(45);
        assertThat(host.path("mavenTimeoutSeconds").asInt()).isEqualTo(900);
        // The shared file keeps every key, but its machine-class values are the shared
        // defaults, not this machine's new ones.
        assertThat(shared.path("shellTimeoutSeconds").asInt()).isEqualTo(60);
        assertThat(shared.path("mavenTimeoutSeconds").asInt()).isEqualTo(600);
        assertThat(shared.path("allowedBasePath").asText()).isEqualTo(dir.toString());
        // Global-class: the shared file takes the new values.
        assertThat(shared.path("maxToolRounds").asInt()).isEqualTo(service.current().maxToolRounds());
        assertThat(shared.path("fetchEnabled").asBoolean()).isTrue();
    }

    @Test
    void withoutAHostIdEverythingStaysInTheSharedFile(@TempDir Path dir) throws Exception {
        AppProperties props = props(dir);
        // HOST_ID=off switches the host file off: nothing is read from or written to one.
        props.setHostId("off");
        ToolSettingsService service = new ToolSettingsService(props);

        service.update(shell(null, 45, null, null, null));

        JsonNode shared = new ObjectMapper()
            .readTree(Files.readString(dir.resolve("tool-settings.json")));
        assertThat(shared.path("shellTimeoutSeconds").asInt()).isEqualTo(45);
        assertThat(shared.path("allowedBasePath").asText()).isEqualTo(dir.toString());
        try (var files = Files.list(dir)) {
            assertThat(files.map(p -> p.getFileName().toString()))
                .noneMatch(name -> name.startsWith("host-settings."));
        }
    }

    @Test
    void resettingTheHostOverridesFallsBackToTheSharedValues(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("tool-settings.json"),
            "{ \"allowedBasePath\": \"/shared/base\", \"shellTimeoutSeconds\": 30 }");
        ToolSettingsService service = new ToolSettingsService(hostProps(dir, "laptop"));
        service.update(shell(null, 90, null, null, null));
        assertThat(service.current().shellTimeoutSeconds()).isEqualTo(90);

        service.resetHostOverrides();

        assertThat(service.current().shellTimeoutSeconds()).isEqualTo(30);
        assertThat(service.current().allowedBasePath()).isEqualTo("/shared/base");
        assertThat(Files.exists(dir.resolve("host-settings.laptop.json"))).isFalse();
    }

    @Test
    void theBuildTimeoutsAreEditableAndValidated(@TempDir Path dir) {
        ToolSettingsService service = new ToolSettingsService(hostProps(dir, "laptop"));

        service.update(new ToolSettingsRequest(null, null, null, null, null, null, null, null,
            null, null, null, null, null, null, null, null, null, null, 600, 700, 800));

        assertThat(service.current().mavenTimeoutSeconds()).isEqualTo(600);
        assertThat(service.current().playwrightTimeoutSeconds()).isEqualTo(700);
        assertThat(service.current().angularTimeoutSeconds()).isEqualTo(800);
        assertThatThrownBy(() -> service.update(new ToolSettingsRequest(null, null, null, null,
            null, null, null, null, null, null, null, null, null, null, null, null, null, null,
            1, null, null)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Maven timeout");
    }
}
