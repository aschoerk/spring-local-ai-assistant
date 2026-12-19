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
 * Unit tests for {@link MavenTools}. The whitelist and path checks need no Maven
 * installation; the build tests are skipped when {@code mvn} is not on the machine.
 */
class MavenToolsTest {

    private static MavenTools tools(Path base) {
        AppProperties props = new AppProperties();
        props.setAllowedBasePath(base.toString());
        return new MavenTools(props);
    }

    @BeforeEach
    void requireMaven() {
        assumeTrue(tools(Path.of(".")).mvnAvailable(), "mvn is not installed");
    }

    @Test
    void refusesGoalsThatAreNotOnTheWhitelist(@TempDir Path base) {
        MavenTools tools = tools(base);

        assertThat(tools.runMaven("exec:java", null, null))
            .startsWith("Error: goals must be one or more of");
        assertThat(tools.runMaven("dependency:get", null, null))
            .startsWith("Error: goals must be one or more of");
        assertThat(tools.runMaven("test -DskipTests", null, null))
            .startsWith("Error: goals must be one or more of");
        assertThat(tools.runMaven("", null, null))
            .startsWith("Error: goals must be one or more of");
    }

    @Test
    void refusesATestFilterThatIsNotAClassName(@TempDir Path base) {
        assertThat(tools(base).runMaven("test", "Foo; rm -rf /", null))
            .startsWith("Error: testFilter must be a test class name or pattern");
    }

    @Test
    void refusesATestFilterWithoutTheTestGoal(@TempDir Path base) {
        assertThat(tools(base).runMaven("compile", "FooTest", null))
            .isEqualTo("Error: testFilter only applies to the 'test' goal.");
    }

    @Test
    void reportsADirectoryWithoutAPom(@TempDir Path base) throws Exception {
        Files.createDirectories(base.resolve("plain"));

        assertThat(tools(base).runMaven("test", null, "plain"))
            .startsWith("No pom.xml in plain");
    }

    @Test
    void refusesPathsThatEscapeTheAllowedBase(@TempDir Path base) {
        assertThat(tools(base).runMaven("test", null, "../elsewhere"))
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
        MavenTools tools = new MavenTools(props);

        assertThat(tools.runMaven("test", null, "ai-settings.json"))
            .isEqualTo("Error: Path is protected (settings files and the configuration "
                + "directory are off limits): ai-settings.json");
    }

    @Test
    void runsARealBuildAndReportsTheExitCode(@TempDir Path base) throws Exception {
        Files.writeString(base.resolve("pom.xml"), """
            <project xmlns="http://maven.apache.org/POM/4.0.0">
              <modelVersion>4.0.0</modelVersion>
              <groupId>de.aschoerk.test</groupId>
              <artifactId>tiny</artifactId>
              <version>1.0</version>
              <packaging>pom</packaging>
            </project>
            """);

        String result = tools(base).runMaven("validate", null, null);

        assertThat(result).contains("exitCode: 0").contains("workingDirectory: " + base);
        assertThat(result).contains("command: mvn validate");
    }

    @Test
    void reportsAFailingBuild(@TempDir Path base) throws Exception {
        // A malformed pom fails immediately, without going to the network for plugins.
        Files.writeString(base.resolve("pom.xml"), "<project><broken");

        String result = tools(base).runMaven("validate", null, null);

        assertThat(result).startsWith("exitCode: ").doesNotContain("exitCode: 0");
    }
}
