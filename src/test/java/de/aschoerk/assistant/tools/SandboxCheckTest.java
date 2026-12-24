package de.aschoerk.assistant.tools;

import de.aschoerk.assistant.config.AppProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Runs {@link SandboxCheck} against the real sandbox and prints the report, so a change to
 * the sandbox shows up as a readable list of what it broke.
 */
class SandboxCheckTest {

    @Test
    void printsWhichToolsSurviveTheSandbox(@TempDir Path root) throws Exception {
        Path base = Files.createDirectories(root.resolve("shared"));
        Path config = Files.createDirectories(root.resolve("config"));
        Files.writeString(config.resolve("ai-settings.json"), "{\"apiKey\":\"secret\"}");

        AppProperties props = new AppProperties();
        props.setAllowedBasePath(base.toString());
        props.setConfigDir(config.toString());
        props.setShellSandbox(true);

        List<SandboxCheck.Result> results = SandboxCheck.run(props);
        System.out.println("sandbox check:");
        results.forEach(result -> System.out.println("  " + result));

        assertThat(results).isNotEmpty();
        assertThat(results).allSatisfy(result ->
            assertThat(result.status()).isIn("ok", "degraded", "broken"));
    }

    @Test
    void pointsEveryMavenCallAtTheRepositoryUnderTheBasePath(@TempDir Path root) throws Exception {
        Path base = Files.createDirectories(root.resolve("shared"));
        Path config = Files.createDirectories(root.resolve("config"));
        Path repository = Files.createDirectories(base.resolve(".m2").resolve("repository"));
        Path settings = base.resolve(".m2").resolve("settings.xml");
        Files.writeString(settings, "<settings/>");

        AppProperties props = new AppProperties();
        props.setAllowedBasePath(base.toString());
        props.setConfigDir(config.toString());
        props.setShellSandbox(true);

        assertThat(Sandbox.mavenRepository(props)).isEqualTo(repository);
        assertThat(Sandbox.mavenSettings(props)).isEqualTo(settings);
        assertThat(Sandbox.mavenOpts(props)).endsWith("-Dmaven.repo.local=" + repository);

        String bwrap = Sandbox.detectBwrap();
        if (bwrap == null) {
            return; // bubblewrap is not installed, the report says so itself
        }
        List<String> argv = Sandbox.arguments(bwrap, props, base, List.of(), List.of());
        assertThat(argv).containsSubsequence("--setenv", "MAVEN_OPTS",
            Sandbox.mavenOpts(props));
        assertThat(argv).containsSubsequence("--ro-bind", settings.toString(),
            Path.of(System.getenv("HOME"), ".m2", "settings.xml").toString());

        // What the sandbox actually sees: the variable the mvn launcher reads, the settings
        // file in $HOME/.m2, and the repository the property names.
        List<String> command = new java.util.ArrayList<>(argv);
        command.addAll(List.of("/bin/sh", "-c",
            "echo \"$MAVEN_OPTS\"; test -r \"$HOME/.m2/settings.xml\" && echo settings-readable;"
                + " test -d \"$HOME/.m2/repository\" && echo home-repo-present || echo home-repo-absent;"
                + " test -d '" + repository + "' && echo base-repo-present"));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes());
        assertThat(process.waitFor()).isZero();
        assertThat(output).contains("-Dmaven.repo.local=" + repository);
        assertThat(output).contains("settings-readable");
        assertThat(output).contains("home-repo-absent");
        assertThat(output).contains("base-repo-present");
    }

    @Test
    void reportsMavenAsOkWhenTheRepositoryUnderTheBasePathExists(@TempDir Path root) throws Exception {
        if (!Files.isExecutable(Path.of("/usr/bin/bwrap"))) {
            return; // bubblewrap is not installed; the report says so itself
        }
        Path base = Files.createDirectories(root.resolve("shared"));
        Path config = Files.createDirectories(root.resolve("config"));
        Path repository = Files.createDirectories(base.resolve(".m2").resolve("repository"));

        AppProperties props = new AppProperties();
        props.setAllowedBasePath(base.toString());
        props.setConfigDir(config.toString());
        props.setShellSandbox(true);

        List<SandboxCheck.Result> results = SandboxCheck.run(props);

        assertThat(results).anySatisfy(result -> {
            assertThat(result.tool()).isEqualTo("runMaven");
            assertThat(result.detail()).contains(repository.toString());
        });
        assertThat(results).noneMatch(result ->
            result.tool().equals("runMaven") && result.status().equals("broken"));
    }

    @Test
    void reportsTheMaskedSettingsFileAsUnreadable(@TempDir Path root) throws Exception {
        if (!Files.isExecutable(Path.of("/usr/bin/bwrap"))) {
            return; // bubblewrap is not installed; the report says so itself
        }
        Path base = Files.createDirectories(root.resolve("shared"));
        Path config = Files.createDirectories(root.resolve("config"));
        Files.writeString(config.resolve("ai-settings.json"), "{\"apiKey\":\"secret\"}");

        AppProperties props = new AppProperties();
        props.setAllowedBasePath(base.toString());
        props.setConfigDir(config.toString());

        List<SandboxCheck.Result> results = SandboxCheck.run(props);

        assertThat(results).noneMatch(result ->
            result.status().equals("broken") && result.detail().contains("readable inside the sandbox"));
    }

    @Test
    void bindsGitConfigAndBrowserCacheReadOnly(@TempDir Path root) throws Exception {
        Path base = Files.createDirectories(root.resolve("shared"));
        AppProperties props = new AppProperties();
        props.setAllowedBasePath(base.toString());
        String bwrap = Sandbox.detectBwrap();
        if (bwrap == null) {
            return; // bubblewrap is not installed, the report says so itself
        }

        List<String> argv = Sandbox.arguments(bwrap, props, base, List.of(), List.of());

        for (Path keep : Sandbox.homeReadOnlyBinds()) {
            if (!Files.exists(keep)) {
                continue;
            }
            int at = argv.indexOf(keep.toString());
            assertThat(at).as("read-only bind of %s", keep).isGreaterThan(0);
            assertThat(argv.get(at - 1)).isEqualTo("--ro-bind");
            assertThat(argv.get(at + 1)).isEqualTo(keep.toString());
        }
    }
}
