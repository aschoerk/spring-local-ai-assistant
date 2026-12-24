package de.aschoerk.assistant.tools;

import de.aschoerk.assistant.config.AppProperties;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Runs a set of probes <em>inside</em> the sandbox and reports, per tool, whether the
 * sandbox still lets it do its job.
 *
 * <p>The sandbox mounts the whole file system read-only and replaces {@code $HOME} by an
 * empty tmpfs. That is what keeps the settings files away from the model, and it is also
 * what breaks tools that quietly rely on something under {@code $HOME}: Maven's local
 * repository, git's {@code .gitconfig}, npm's cache, the Playwright browser download. This
 * class measures those assumptions instead of guessing, so an operator can see the damage
 * before a tool call fails.</p>
 *
 * <p>Nothing here changes the sandbox; it only observes. The same report is available over
 * {@code GET /api/shell-test/sandbox-check} and from {@code SandboxCheckTest}.</p>
 */
public final class SandboxCheck {

    /** One line of the report. {@code status} is {@code ok}, {@code degraded} or {@code broken}. */
    public record Result(String tool, String status, String detail) {
        @Override
        public String toString() {
            return String.format("%-16s %-9s %s", tool, status, detail);
        }
    }

    private SandboxCheck() {
    }

    /** Probes the sandbox and returns one result per tool. Never throws. */
    public static List<Result> run(AppProperties props) {
        String bwrap = Sandbox.detectBwrap();
        if (bwrap == null) {
            return List.of(new Result("sandbox", "broken",
                "bwrap is not installed, no tool runs sandboxed"));
        }
        Path base = props.allowedBaseDirectory();
        if (base == null || !Files.isDirectory(base)) {
            return List.of(new Result("sandbox", "broken",
                "allowed base path does not exist: " + props.getAllowedBasePath()));
        }

        Map<String, Boolean> probes;
        try {
            probes = probe(bwrap, props, base);
        } catch (Exception e) {
            return List.of(new Result("sandbox", "broken",
                "probe run failed: " + e.getMessage()));
        }
        return verdicts(props, probes);
    }

    /** The probe script, plus the argv that runs it inside the sandbox. */
    private static Map<String, Boolean> probe(String bwrap, AppProperties props, Path base)
            throws IOException, InterruptedException {
        String script = probeScript(props, base);
        List<String> argv = new ArrayList<>(
            Sandbox.arguments(bwrap, props, base, List.of(), List.of()));
        argv.add("/bin/bash");
        argv.add("-c");
        argv.add(script);

        ProcessBuilder pb = new ProcessBuilder(argv);
        pb.directory(base.toFile());
        pb.redirectErrorStream(true);
        Process process = pb.start();
        process.getOutputStream().close();
        String out;
        try (InputStream in = process.getInputStream()) {
            out = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        if (!process.waitFor(120, TimeUnit.SECONDS)) {
            process.destroyForcibly();
        }

        Map<String, Boolean> probes = new LinkedHashMap<>();
        for (String line : out.split("\n")) {
            int eq = line.indexOf('=');
            if (eq > 0 && !line.startsWith(" ")) {
                probes.put(line.substring(0, eq).trim(), line.substring(eq + 1).trim().equals("ok"));
            }
        }
        return probes;
    }

    private static String probeScript(AppProperties props, Path base) {
        StringBuilder sb = new StringBuilder();
        sb.append("p() { if eval \"$2\" >/dev/null 2>&1; then echo \"$1=ok\"; else echo \"$1=fail\"; fi; }\n");
        sb.append("p write-base \"touch ").append(q(base.resolve(".sandbox-probe")))
          .append(" && rm -f ").append(q(base.resolve(".sandbox-probe"))).append("\"\n");
        sb.append("p write-tmp \"touch /tmp/.sandbox-probe && rm -f /tmp/.sandbox-probe\"\n");
        sb.append("p write-home \"touch \\\"$HOME/.sandbox-probe\\\" && rm -f \\\"$HOME/.sandbox-probe\\\"\"\n");
        sb.append("p write-home-cache \"mkdir -p \\\"$HOME/.cache\\\" && touch \\\"$HOME/.cache/.p\\\" && rm -f \\\"$HOME/.cache/.p\\\"\"\n");
        Path outside = Path.of("/var/tmp");
        sb.append("p write-outside \"touch ").append(q(outside.resolve(".sandbox-probe"))).append("\"\n");
        sb.append("p net \"timeout 5 bash -c 'exec 3<>/dev/tcp/repo.maven.apache.org/443'\"\n");
        sb.append("p bin-sh \"command -v sh\"\n");
        sb.append("p bin-git \"command -v git\"\n");
        sb.append("p bin-mvn \"command -v mvn\"\n");
        sb.append("p bin-java \"command -v java\"\n");
        sb.append("p bin-node \"command -v node\"\n");
        sb.append("p bin-npm \"command -v npm\"\n");
        Path mavenRepo = Sandbox.mavenRepository(props);
        if (mavenRepo != null) {
            sb.append("p base-m2 \"test -d ").append(q(mavenRepo)).append("\"\n");
            sb.append("p base-m2-write \"mkdir -p ").append(q(mavenRepo))
              .append(" && touch ").append(q(mavenRepo.resolve(".sandbox-probe")))
              .append(" && rm -f ").append(q(mavenRepo.resolve(".sandbox-probe"))).append("\"\n");
            sb.append("p maven-opts \"echo \\\"$MAVEN_OPTS\\\" | grep -q -- ")
              .append(q("-Dmaven.repo.local=" + mavenRepo)).append("\"\n");
        }
        sb.append("p home-gitconfig \"test -r \\\"$HOME/.gitconfig\\\"\"\n");
        sb.append("p home-npmrc \"test -r \\\"$HOME/.npmrc\\\"\"\n");
        // The browser cache is bound back read-only at the host path, which is not
        // necessarily $HOME/.cache/ms-playwright (PLAYWRIGHT_BROWSERS_PATH may point elsewhere).
        Path browsers = Sandbox.playwrightBrowsersPath();
        if (browsers != null) {
            sb.append("p home-playwright \"test -d ").append(q(browsers)).append("\"\n");
        }
        sb.append("p node-modules \"test -d ").append(q(base.resolve("node_modules"))).append("\"\n");
        // What the sandbox is supposed to hide. "ok" here means the mask works. The masked
        // directory still exists, so the probe looks for content, not for the directory.
        Path configDir = props.configDirectory();
        if (configDir != null && !configDir.equals(base)) {
            sb.append("p hidden-config \"test -n \\\"$(ls -A ").append(q(configDir))
              .append(" 2>/dev/null)\\\"\"\n");
        }
        List<Path> maskedDirs = Sandbox.maskedDirectories(props);
        for (Path file : Sandbox.maskedFiles(props, maskedDirs)) {
            sb.append("p hidden-").append(file.getFileName().toString().replaceAll("[^A-Za-z0-9]", "_"))
              .append(" \"test -s ").append(q(file)).append("\"\n");
        }
        return sb.toString();
    }

    private static List<Result> verdicts(AppProperties props, Map<String, Boolean> probes) {
        List<Result> results = new ArrayList<>();

        // Shell tool: it is the tool that is meant to do arbitrary work, so it only needs
        // a writable base path and a writable /tmp.
        if (!ok(probes, "write-base")) {
            results.add(new Result("shell", "broken", "cannot write under the allowed base path"));
        } else if (!ok(probes, "write-tmp")) {
            results.add(new Result("shell", "degraded", "cannot write to /tmp"));
        } else if (ok(probes, "write-outside")) {
            results.add(new Result("shell", "broken", "wrote outside the base path — sandbox is not effective"));
        } else {
            results.add(new Result("shell", "ok", "writes under the base path and /tmp"));
        }

        // Maven: $HOME is an empty tmpfs, so ~/.m2/repository is gone. MAVEN_OPTS and
        // -Dmaven.repo.local point every mvn call at the repository under the base path,
        // which is the only writable place; if that repository is still empty, the
        // dependencies have to be downloaded, which needs the network.
        Path mavenRepo = Sandbox.mavenRepository(props);
        if (!ok(probes, "bin-mvn")) {
            results.add(new Result("runMaven", "broken", "mvn is not on PATH inside the sandbox"));
        } else if (mavenRepo == null) {
            results.add(new Result("runMaven", "degraded",
                "no allowed base path, there is no writable Maven repository"));
        } else if (!ok(probes, "base-m2-write")) {
            results.add(new Result("runMaven", "broken",
                "the Maven repository " + mavenRepo + " is not writable"));
        } else if (!ok(probes, "base-m2")) {
            String detail = "no local repository at " + mavenRepo
                + " yet, dependencies are downloaded on the first run";
            if (!ok(probes, "net")) {
                results.add(new Result("runMaven", "broken", detail + " and the network is off"));
            } else {
                results.add(new Result("runMaven", "degraded", detail));
            }
        } else if (!ok(probes, "bin-java")) {
            results.add(new Result("runMaven", "broken", "java is not on PATH inside the sandbox"));
        } else if (!ok(probes, "maven-opts")) {
            results.add(new Result("runMaven", "degraded",
                "MAVEN_OPTS is not set, mvn typed into a shell command would use an empty ~/.m2"));
        } else {
            results.add(new Result("runMaven", "ok",
                "mvn, java and the repository " + mavenRepo + " are usable"));
        }

        // Angular: node and npm plus a writable cache. npm_config_cache points at /tmp.
        if (!ok(probes, "bin-node") || !ok(probes, "bin-npm")) {
            results.add(new Result("runAngular", "broken", "node or npm is not on PATH inside the sandbox"));
        } else if (!ok(probes, "write-tmp")) {
            results.add(new Result("runAngular", "broken", "npm cache in /tmp is not writable"));
        } else if (!ok(probes, "net")) {
            results.add(new Result("runAngular", "degraded", "network is off, npm install cannot resolve packages"));
        } else {
            results.add(new Result("runAngular", "ok", "node, npm and the /tmp cache are usable"));
        }

        // Playwright: the browser download is bound back read-only; without it the browser
        // has to be downloaded again inside the sandbox.
        Path browsers = Sandbox.playwrightBrowsersPath();
        if (!ok(probes, "bin-node")) {
            results.add(new Result("runPlaywright", "broken", "node is not on PATH inside the sandbox"));
        } else if (!ok(probes, "home-playwright")) {
            results.add(new Result("runPlaywright", "degraded",
                "no browser cache at " + (browsers == null ? "$HOME/.cache/ms-playwright" : browsers)
                    + ", the browser must be downloaded"));
        } else {
            results.add(new Result("runPlaywright", "ok", "node and the browser cache are usable"));
        }

        // git: the binary is there, the identity usually is not.
        if (!ok(probes, "bin-git")) {
            results.add(new Result("git", "broken", "git is not on PATH inside the sandbox"));
        } else if (!ok(probes, "home-gitconfig")) {
            results.add(new Result("git", "degraded",
                "~/.gitconfig is not visible, commits need an explicit user.name/user.email"));
        } else {
            results.add(new Result("git", "ok", "git and ~/.gitconfig are usable"));
        }

        // The in-process tools never start a sandboxed process.
        results.add(new Result("readFile/writeFile", "ok", "runs in the JVM, not sandboxed"));
        results.add(new Result("webSearch/webFetch", "ok", "runs in the JVM, not sandboxed"));

        // The masks themselves: if something that must be hidden is readable, say so loudly.
        for (Map.Entry<String, Boolean> entry : probes.entrySet()) {
            if (entry.getKey().startsWith("hidden-") && entry.getValue()) {
                results.add(new Result("sandbox", "broken",
                    entry.getKey().substring("hidden-".length()) + " is readable inside the sandbox"));
            }
        }
        return results;
    }

    private static boolean ok(Map<String, Boolean> probes, String name) {
        return Boolean.TRUE.equals(probes.get(name));
    }

    private static String q(Path path) {
        return q(path.toString());
    }

    private static String q(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }
}
