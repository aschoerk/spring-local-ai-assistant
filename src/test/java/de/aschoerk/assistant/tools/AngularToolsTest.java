package de.aschoerk.assistant.tools;

import de.aschoerk.assistant.config.AppProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Unit tests for {@link AngularTools}. The action whitelist and the path checks need no
 * node installation; the real run is skipped when node or the npm CLI is missing.
 */
class AngularToolsTest {

    private static AngularTools tools(Path base) {
        AppProperties props = new AppProperties();
        props.setAllowedBasePath(base.toString());
        return new AngularTools(props);
    }

    /** A project directory with an angular.json and a fake CLI, no real Angular. */
    private static Path fakeProject(Path base) throws Exception {
        Path dir = Files.createDirectories(base.resolve("ui"));
        Files.writeString(dir.resolve("angular.json"), "{}\n");
        Path ng = dir.resolve("node_modules/@angular/cli/bin/ng.js");
        Files.createDirectories(ng.getParent());
        Files.writeString(ng, "// fake\n");
        return dir;
    }

    @BeforeEach
    void requireNode() {
        assumeTrue(tools(Path.of(".")).nodeAvailable(), "node is not installed");
    }

    @Test
    void refusesActionsThatAreNotOnTheWhitelist(@TempDir Path base) {
        AngularTools tools = tools(base);

        assertThat(tools.runAngular("run", null, null, null))
            .startsWith("Error: action must be one of install, build, serve, test");
        assertThat(tools.runAngular("--version", null, null, null))
            .startsWith("Error: action must be one of");
        assertThat(tools.runAngular("", null, null, null))
            .startsWith("Error: action must be one of");
        assertThat(tools.runAngular(null, null, null, null))
            .startsWith("Error: action must be one of");
    }

    @Test
    void refusesWhenNodeIsMissing(@TempDir Path base) {
        AngularTools tools = new AngularTools(props(base), null, null, null, null);

        assertThat(tools.runAngular("build", null, null, null))
            .isEqualTo("Error: node was not found on this machine.");
    }

    @Test
    void refusesTestFileForAnotherAction(@TempDir Path base) {
        assertThat(tools(base).runAngular("build", "src/a.spec.ts", null, null))
            .isEqualTo("Error: testFile only applies to the 'test' action.");
        assertThat(tools(base).runAngular("build", null, "some title", null))
            .isEqualTo("Error: testGrep only applies to the 'test' action.");
    }

    @Test
    void refusesATestFileThatIsNotAPath(@TempDir Path base) {
        assertThat(tools(base).runAngular("test", "src/a.spec.ts; rm -rf /", null, null))
            .startsWith("Error: testFile must be a spec file path");
        assertThat(tools(base).runAngular("test", "../outside.spec.ts", null, null))
            .startsWith("Error: testFile must be a spec file path");
    }

    @Test
    void refusesPathsThatEscapeTheAllowedBase(@TempDir Path base) {
        assertThat(tools(base).runAngular("build", null, null, "../elsewhere"))
            .isEqualTo("Error: Path traversal attempt blocked: ../elsewhere");
    }

    @Test
    void refusesTheSettingsFiles(@TempDir Path base) throws Exception {
        Path settings = base.resolve("ai-settings.json");
        Files.writeString(settings, "{}");

        AppProperties props = new AppProperties();
        props.setAllowedBasePath(base.toString());
        props.getAi().setSettingsFile(settings.toString());
        props.setToolsSettingsFile(base.resolve("tool-settings.json").toString());
        AngularTools tools = new AngularTools(props);

        assertThat(tools.runAngular("build", null, null, "ai-settings.json"))
            .isEqualTo("Error: Path is protected (settings files and the configuration "
                + "directory are off limits): ai-settings.json");
    }

    @Test
    void reportsADirectoryWithoutAnAngularJson(@TempDir Path base) throws Exception {
        Files.createDirectories(base.resolve("plain"));

        assertThat(tools(base).runAngular("build", null, null, "plain"))
            .startsWith("No angular.json in plain");
    }

    @Test
    void reportsAMissingCliBeforeAnInstall(@TempDir Path base) throws Exception {
        Path dir = Files.createDirectories(base.resolve("ui"));
        Files.writeString(dir.resolve("angular.json"), "{}\n");

        assertThat(tools(base).runAngular("build", null, null, "ui"))
            .startsWith("No node_modules/@angular/cli/bin/ng.js in ");
    }

    @Test
    void reportsAMissingTestFile(@TempDir Path base) throws Exception {
        fakeProject(base);

        assertThat(tools(base).runAngular("test", "src/missing.spec.ts", null, "ui"))
            .isEqualTo("Error: test file not found: src/missing.spec.ts");
    }

    @Test
    void runsAFakeCliAndReportsTheExitCode(@TempDir Path base) throws Exception {
        Path dir = fakeProject(base);
        Files.writeString(dir.resolve("node_modules/@angular/cli/bin/ng.js"),
            "console.log('ng ' + process.argv.slice(2).join(' '));\n");

        String result = tools(base).runAngular("build", null, null, "ui");

        assertThat(result).contains("exitCode: 0").contains("workingDirectory: " + dir);
        assertThat(result).contains("command: ng build").contains("ng build");
    }

    @Test
    void reportsAFailingCli(@TempDir Path base) throws Exception {
        Path dir = fakeProject(base);
        Files.writeString(dir.resolve("node_modules/@angular/cli/bin/ng.js"),
            "console.error('boom'); process.exit(2);\n");

        String result = tools(base).runAngular("build", null, null, "ui");

        assertThat(result).startsWith("exitCode: 2").contains("boom");
    }

    @Test
    void passesTheTestFilterAndGrepToTheCli(@TempDir Path base) throws Exception {
        Path dir = fakeProject(base);
        Files.writeString(dir.resolve("node_modules/@angular/cli/bin/ng.js"),
            "console.log('ng ' + process.argv.slice(2).join(' '));\n");
        Path spec = dir.resolve("src/app/a.spec.ts");
        Files.createDirectories(spec.getParent());
        Files.writeString(spec, "// spec\n");

        String result = tools(base).runAngular("test", "src/app/a.spec.ts", "loads the settings", "ui");

        assertThat(result).contains("command: ng test --watch=false --include src/app/a.spec.ts "
            + "--grep loads the settings");
    }

    @Test
    void givesNpmATmpHomeAndCacheNotTheRealOne(@TempDir Path base) {
        AngularTools tools = tools(base);

        assertThat(tools.sanitisedEnv())
            .containsEntry("HOME", "/tmp")
            .containsEntry("npm_config_cache", "/tmp/npm-cache");
    }

    private static AppProperties props(Path base) {
        AppProperties props = new AppProperties();
        props.setAllowedBasePath(base.toString());
        return props;
    }
}
