package de.aschoerk.assistant.tools;

import de.aschoerk.assistant.config.AppProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Unit tests for {@link PlaywrightTools}: the path checks, the spec and grep validation
 * and the refusal when bubblewrap is missing. The smoke run is skipped unless node,
 * bubblewrap and the e2e node_modules are all present.
 */
class PlaywrightToolsTest {

    private static AppProperties props(Path base) {
        AppProperties props = new AppProperties();
        props.setAllowedBasePath(base.toString());
        return props;
    }

    /** A project directory with a config and a fake node_modules cli, no real Playwright. */
    private static Path fakeProject(Path base) throws Exception {
        Path dir = Files.createDirectories(base.resolve("e2e"));
        Files.writeString(dir.resolve("playwright.config.js"), "export default {};\n");
        Path cli = dir.resolve("node_modules/@playwright/test/cli.js");
        Files.createDirectories(cli.getParent());
        Files.writeString(cli, "// fake\n");
        return dir;
    }

    @Test
    void refusesWhenBubblewrapIsMissing(@TempDir Path base) {
        PlaywrightTools tools = new PlaywrightTools(props(base), "/usr/bin/node", null, null);

        assertThat(tools.runPlaywright(null, null, null))
            .startsWith("Error: the JS test tool requires bubblewrap");
    }

    @Test
    void refusesWhenNodeIsMissing(@TempDir Path base) {
        PlaywrightTools tools = new PlaywrightTools(props(base), null, "/usr/bin/bwrap", null);

        assertThat(tools.runPlaywright(null, null, null))
            .isEqualTo("Error: node was not found on this machine.");
    }

    @Test
    void refusesPathsThatEscapeTheAllowedBase(@TempDir Path base) {
        PlaywrightTools tools = new PlaywrightTools(props(base), "/usr/bin/node", "/usr/bin/bwrap", null);

        assertThat(tools.runPlaywright(null, null, "../elsewhere"))
            .isEqualTo("Error: Path traversal attempt blocked: ../elsewhere");
    }

    @Test
    void refusesTheSettingsFiles(@TempDir Path base) throws Exception {
        Path settings = base.resolve("ai-settings.json");
        Files.writeString(settings, "{}");

        AppProperties props = props(base);
        props.getAi().setSettingsFile(settings.toString());
        props.setToolsSettingsFile(base.resolve("tool-settings.json").toString());
        PlaywrightTools tools = new PlaywrightTools(props, "/usr/bin/node", "/usr/bin/bwrap", null);

        assertThat(tools.runPlaywright(null, null, "ai-settings.json"))
            .isEqualTo("Error: Path is protected (settings files and the configuration "
                + "directory are off limits): ai-settings.json");
    }

    @Test
    void reportsADirectoryWithoutPlaywright(@TempDir Path base) throws Exception {
        Files.createDirectories(base.resolve("plain"));
        PlaywrightTools tools = new PlaywrightTools(props(base), "/usr/bin/node", "/usr/bin/bwrap", null);

        assertThat(tools.runPlaywright(null, null, "plain"))
            .startsWith("No node_modules/@playwright/test/cli.js in");
    }

    @Test
    void reportsADirectoryWithoutAConfig(@TempDir Path base) throws Exception {
        Path dir = Files.createDirectories(base.resolve("e2e"));
        Path cli = dir.resolve("node_modules/@playwright/test/cli.js");
        Files.createDirectories(cli.getParent());
        Files.writeString(cli, "// fake\n");
        PlaywrightTools tools = new PlaywrightTools(props(base), "/usr/bin/node", "/usr/bin/bwrap", null);

        assertThat(tools.runPlaywright(null, null, "e2e"))
            .startsWith("No playwright.config.js in");
    }

    @Test
    void refusesASpecThatIsNotAPath(@TempDir Path base) throws Exception {
        fakeProject(base);
        PlaywrightTools tools = new PlaywrightTools(props(base), "/usr/bin/node", "/usr/bin/bwrap", null);

        assertThat(tools.runPlaywright("tests/a.spec.js; rm -rf /", null, "e2e"))
            .startsWith("Error: spec must be a test file path relative to the project");
        assertThat(tools.runPlaywright("../outside.spec.js", null, "e2e"))
            .startsWith("Error: spec must be a test file path relative to the project");
    }

    @Test
    void reportsAMissingSpecFile(@TempDir Path base) throws Exception {
        fakeProject(base);
        PlaywrightTools tools = new PlaywrightTools(props(base), "/usr/bin/node", "/usr/bin/bwrap", null);

        assertThat(tools.runPlaywright("tests/nope.spec.js", null, "e2e"))
            .isEqualTo("Error: test file not found: tests/nope.spec.js");
    }

    @Test
    void refusesAGrepThatIsNotOnePrintableLine(@TempDir Path base) throws Exception {
        fakeProject(base);
        PlaywrightTools tools = new PlaywrightTools(props(base), "/usr/bin/node", "/usr/bin/bwrap", null);

        assertThat(tools.runPlaywright(null, "a\nb", "e2e"))
            .isEqualTo("Error: grep must be one line of at most 200 printable characters.");
        assertThat(tools.runPlaywright(null, "x".repeat(201), "e2e"))
            .isEqualTo("Error: grep must be one line of at most 200 printable characters.");
    }

    @Test
    void runsATrivialSuiteInsideTheSandbox(@TempDir Path base) throws Exception {
        // The smoke run needs the real e2e node_modules, node and bubblewrap. It uses a
        // test without the page fixture, so no browser has to be installed.
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/bwrap")), "bubblewrap is not installed");
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/node")), "node is not installed");
        Path e2e = Path.of("").toAbsolutePath().resolve("e2e");
        assumeTrue(Files.isRegularFile(e2e.resolve("node_modules/@playwright/test/cli.js")),
            "e2e/node_modules is not installed");

        // Run the real project, narrowed to a trivial test in a temp spec.
        Path dir = Files.createDirectories(base.resolve("e2e"));
        Files.writeString(dir.resolve("playwright.config.js"),
            "export default { testDir: './tests' };\n");
        Files.createDirectories(dir.resolve("tests"));
        Files.writeString(dir.resolve("tests/trivial.spec.js"),
            "import { test, expect } from '@playwright/test';\n"
            + "test('trivial', async () => { expect(1).toBe(1); });\n");
        // Symlink the installed node_modules so the fake project can run the real runner.
        Files.createSymbolicLink(dir.resolve("node_modules"), e2e.resolve("node_modules"));

        String result = new PlaywrightTools(props(base)).runPlaywright("tests/trivial.spec.js", null, "e2e");

        assertThat(result).contains("exitCode: 0").contains("1 passed");
    }
}
