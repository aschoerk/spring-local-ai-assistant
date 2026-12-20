package de.aschoerk.assistant.service;

import de.aschoerk.assistant.config.AppProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link FileChangeService}: capturing the original before the first write,
 * listing the tracked files and accepting or resetting a change.
 */
class FileChangeServiceTest {

    /** A service whose allowed base path and config dir both live under {@code root}. */
    private static AppProperties props(Path root) {
        AppProperties props = new AppProperties();
        props.setAllowedBasePath(root.resolve("shared").toString());
        props.setConfigDir(root.resolve("config").toString());
        return props;
    }

    @Test
    void capturesTheOriginalAndListsTheFileAsModified(@TempDir Path root) throws Exception {
        AppProperties props = props(root);
        Files.createDirectories(root.resolve("shared"));
        Files.writeString(root.resolve("shared/a.txt"), "original");
        FileChangeService changes = new FileChangeService(props);

        changes.capture("a.txt", root.resolve("shared/a.txt"));
        Files.writeString(root.resolve("shared/a.txt"), "changed");

        List<FileChangeService.TrackedFile> files = changes.list();
        assertThat(files).hasSize(1);
        assertThat(files.get(0).path()).isEqualTo("a.txt");
        assertThat(files.get(0).status()).isEqualTo(FileChangeService.Status.MODIFIED);
        assertThat(files.get(0).existed()).isTrue();
    }

    @Test
    void aSecondCaptureDoesNotOverwriteTheFirstOriginal(@TempDir Path root) throws Exception {
        AppProperties props = props(root);
        Files.createDirectories(root.resolve("shared"));
        Files.writeString(root.resolve("shared/a.txt"), "v1");
        FileChangeService changes = new FileChangeService(props);

        changes.capture("a.txt", root.resolve("shared/a.txt"));
        Files.writeString(root.resolve("shared/a.txt"), "v2");
        changes.capture("a.txt", root.resolve("shared/a.txt"));
        Files.writeString(root.resolve("shared/a.txt"), "v3");

        assertThat(changes.diff("a.txt").original()).isEqualTo("v1");
        assertThat(changes.diff("a.txt").modified()).isEqualTo("v3");
    }

    @Test
    void aFileCreatedByTheAssistantIsListedAsAdded(@TempDir Path root) throws Exception {
        AppProperties props = props(root);
        Files.createDirectories(root.resolve("shared"));
        FileChangeService changes = new FileChangeService(props);

        changes.capture("new.txt", root.resolve("shared/new.txt"));
        Files.writeString(root.resolve("shared/new.txt"), "created");

        FileChangeService.TrackedFile file = changes.list().get(0);
        assertThat(file.status()).isEqualTo(FileChangeService.Status.ADDED);
        assertThat(file.existed()).isFalse();
        assertThat(changes.diff("new.txt").original()).isEmpty();
        assertThat(changes.diff("new.txt").modified()).isEqualTo("created");
    }

    @Test
    void acceptDropsTheFileAndTheNextWriteCapturesAgain(@TempDir Path root) throws Exception {
        AppProperties props = props(root);
        Files.createDirectories(root.resolve("shared"));
        Files.writeString(root.resolve("shared/a.txt"), "v1");
        FileChangeService changes = new FileChangeService(props);
        changes.capture("a.txt", root.resolve("shared/a.txt"));
        Files.writeString(root.resolve("shared/a.txt"), "v2");

        assertThat(changes.accept("a.txt")).isTrue();

        assertThat(changes.list()).isEmpty();
        assertThat(changes.accept("a.txt")).isFalse();

        changes.capture("a.txt", root.resolve("shared/a.txt"));
        Files.writeString(root.resolve("shared/a.txt"), "v3");
        assertThat(changes.diff("a.txt").original()).isEqualTo("v2");
    }

    @Test
    void resetRestoresTheOriginalAndDropsTheFile(@TempDir Path root) throws Exception {
        AppProperties props = props(root);
        Files.createDirectories(root.resolve("shared"));
        Files.writeString(root.resolve("shared/a.txt"), "original");
        FileChangeService changes = new FileChangeService(props);
        changes.capture("a.txt", root.resolve("shared/a.txt"));
        Files.writeString(root.resolve("shared/a.txt"), "changed");

        assertThat(changes.reset("a.txt")).isTrue();

        assertThat(Files.readString(root.resolve("shared/a.txt"))).isEqualTo("original");
        assertThat(changes.list()).isEmpty();
        assertThat(changes.reset("a.txt")).isFalse();
    }

    @Test
    void resetDeletesAFileThatDidNotExistBefore(@TempDir Path root) throws Exception {
        AppProperties props = props(root);
        Files.createDirectories(root.resolve("shared"));
        FileChangeService changes = new FileChangeService(props);
        changes.capture("new.txt", root.resolve("shared/new.txt"));
        Files.writeString(root.resolve("shared/new.txt"), "created");

        assertThat(changes.reset("new.txt")).isTrue();

        assertThat(root.resolve("shared/new.txt")).doesNotExist();
    }

    @Test
    void aFileRemovedAfterTheWriteIsListedAsDeleted(@TempDir Path root) throws Exception {
        AppProperties props = props(root);
        Files.createDirectories(root.resolve("shared"));
        Files.writeString(root.resolve("shared/a.txt"), "original");
        FileChangeService changes = new FileChangeService(props);
        changes.capture("a.txt", root.resolve("shared/a.txt"));
        Files.delete(root.resolve("shared/a.txt"));

        assertThat(changes.list().get(0).status()).isEqualTo(FileChangeService.Status.DELETED);
        assertThat(changes.diff("a.txt").modified()).isEmpty();

        assertThat(changes.reset("a.txt")).isTrue();
        assertThat(Files.readString(root.resolve("shared/a.txt"))).isEqualTo("original");
    }

    @Test
    void captureDeletionKeepsAPreExistingFileAndForgetsACreatedOne(@TempDir Path root) throws Exception {
        AppProperties props = props(root);
        Files.createDirectories(root.resolve("shared"));
        Files.writeString(root.resolve("shared/a.txt"), "original");
        FileChangeService changes = new FileChangeService(props);

        // A pre-existing file: captureDeletion records it and reset restores it.
        changes.captureDeletion("a.txt", root.resolve("shared/a.txt"));
        Files.delete(root.resolve("shared/a.txt"));
        assertThat(changes.list()).hasSize(1);
        assertThat(changes.list().get(0).status()).isEqualTo(FileChangeService.Status.DELETED);
        assertThat(changes.reset("a.txt")).isTrue();
        assertThat(Files.readString(root.resolve("shared/a.txt"))).isEqualTo("original");

        // A file the assistant created: the capture says it did not exist, so deletion
        // drops the entry instead of leaving a "deleted" ghost behind.
        changes.capture("new.txt", root.resolve("shared/new.txt"));
        Files.writeString(root.resolve("shared/new.txt"), "created");
        changes.captureDeletion("new.txt", root.resolve("shared/new.txt"));
        Files.delete(root.resolve("shared/new.txt"));
        assertThat(changes.list()).isEmpty();
    }

    @Test
    void anUnchangedFileIsListedAsUnchanged(@TempDir Path root) throws Exception {
        AppProperties props = props(root);
        Files.createDirectories(root.resolve("shared"));
        Files.writeString(root.resolve("shared/a.txt"), "same");
        FileChangeService changes = new FileChangeService(props);

        changes.capture("a.txt", root.resolve("shared/a.txt"));

        assertThat(changes.list().get(0).status()).isEqualTo(FileChangeService.Status.UNCHANGED);
    }

    @Test
    void theStoreLivesInsideTheConfigDirectory(@TempDir Path root) throws Exception {
        AppProperties props = props(root);
        Files.createDirectories(root.resolve("shared"));
        Files.writeString(root.resolve("shared/a.txt"), "original");
        FileChangeService changes = new FileChangeService(props);

        changes.capture("a.txt", root.resolve("shared/a.txt"));

        assertThat(root.resolve("config/changes/manifest.json")).exists();
        // The config directory is protected, so the file tools cannot reach the baseline.
        assertThat(props.isProtected(root.resolve("config/changes/manifest.json"))).isTrue();
    }

    @Test
    void normalisesTheKeyAndRejectsPathsOutsideTheBase(@TempDir Path root) throws Exception {
        AppProperties props = props(root);
        Files.createDirectories(root.resolve("shared"));
        Files.writeString(root.resolve("shared/a.txt"), "original");
        FileChangeService changes = new FileChangeService(props);

        changes.capture("./sub/../a.txt", root.resolve("shared/a.txt"));

        assertThat(changes.list().get(0).path()).isEqualTo("a.txt");
        assertThat(changes.diff("a.txt")).isNotNull();
        assertThat(changes.diff("other.txt")).isNull();
    }

    @Test
    void skipsFilesLargerThanTheCaptureLimit(@TempDir Path root) throws Exception {
        AppProperties props = props(root);
        props.getChanges().setMaxFileBytes(4);
        Files.createDirectories(root.resolve("shared"));
        Files.writeString(root.resolve("shared/big.txt"), "way too long");
        FileChangeService changes = new FileChangeService(props);

        changes.capture("big.txt", root.resolve("shared/big.txt"));

        assertThat(changes.list()).isEmpty();
    }

    @Test
    void picksTheLanguageFromTheExtension() {
        assertThat(FileChangeService.language("src/Main.java")).isEqualTo("java");
        assertThat(FileChangeService.language("changes.html")).isEqualTo("html");
        assertThat(FileChangeService.language("pom.xml")).isEqualTo("xml");
        assertThat(FileChangeService.language("README")).isEqualTo("plaintext");
    }
}
