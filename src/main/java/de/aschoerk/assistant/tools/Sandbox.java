package de.aschoerk.assistant.tools;

import de.aschoerk.assistant.config.AppProperties;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The bubblewrap setup shared by every tool that starts a process: the shell tool, the
 * Maven tool, the Playwright tool and the Angular tool.
 *
 * <p>The whole file system is mounted read-only. The writable set is exactly: the allowed
 * base path (bound read-write), plus a size-capped tmpfs on {@code /tmp}, {@code /dev/shm},
 * {@code $HOME} and the cache directories. Everything else — the configuration directory
 * and the settings files with the API key — is masked, and the environment is scrubbed
 * down to a small allowlist.</p>
 */
final class Sandbox {

    /**
     * Environment variables passed into the sandbox. Everything else — notably
     * {@code AI_API_KEY} / {@code OPENROUTER_API_KEY} — is dropped.
     */
    static final List<String> PASSTHROUGH_ENV =
        List.of("PATH", "HOME", "LANG", "LC_ALL", "LC_CTYPE", "TERM", "TZ", "USER", "LOGNAME", "SHELL");

    private Sandbox() {
    }

    static String detectBwrap() {
        for (String candidate : List.of("/usr/bin/bwrap", "/bin/bwrap", "/usr/local/bin/bwrap")) {
            if (new File(candidate).canExecute()) {
                return candidate;
            }
        }
        return null;
    }

    /**
     * {@code setpriv --no-new-privs} makes setuid binaries (sudo, su, pkexec) unable to gain
     * privileges for the command and everything it starts.
     */
    static String detectSetpriv() {
        for (String candidate : List.of("/usr/bin/setpriv", "/bin/setpriv")) {
            if (new File(candidate).canExecute()) {
                return candidate;
            }
        }
        return null;
    }

    /**
     * The directories replaced by an empty tmpfs inside the sandbox. The allowed base path
     * is excluded: it is bound back afterwards, so a sandbox directory nested in the
     * configuration directory stays usable.
     */
    static List<Path> maskedDirectories(AppProperties props) {
        List<Path> masked = new ArrayList<>();
        Path base = props.allowedBaseDirectory();
        for (Path dir : props.protectedDirectories()) {
            if (dir.getParent() == null) {
                continue; // never mask "/" — that would wipe /dev, /proc and the base bind
            }
            if (base != null && dir.equals(base)) {
                continue; // the user explicitly shared the configuration directory
            }
            if (!Files.isDirectory(dir)) {
                continue;
            }
            masked.add(dir);
        }
        return masked;
    }

    /**
     * The settings files replaced by {@code /dev/null} inside the sandbox. Files inside a
     * masked directory are skipped — the directory mask already hides them.
     */
    static List<Path> maskedFiles(AppProperties props, List<Path> maskedDirs) {
        List<Path> masked = new ArrayList<>();
        for (Path file : props.protectedFiles()) {
            if (!Files.isRegularFile(file)) {
                continue;
            }
            boolean insideMaskedDir = false;
            for (Path dir : maskedDirs) {
                if (file.startsWith(dir)) {
                    insideMaskedDir = true;
                    break;
                }
            }
            if (!insideMaskedDir) {
                masked.add(file);
            }
        }
        return masked;
    }

    /** The host's {@code $HOME}, or null when it is unset or blank. */
    private static Path homeDirectory() {
        String home = System.getenv("HOME");
        if (home == null || home.isBlank()) {
            return null;
        }
        return Path.of(home).toAbsolutePath().normalize();
    }

    /**
     * The cache directories that get a fresh, empty tmpfs: {@code $HOME/.cache} and
     * {@code $XDG_CACHE_HOME} when set. Tools that insist on a cache (npm, Maven, pip) keep
     * working, and nothing they cache survives the call.
     */
    static List<Path> cacheDirectories() {
        List<Path> dirs = new ArrayList<>();
        String xdg = System.getenv("XDG_CACHE_HOME");
        if (xdg != null && !xdg.isBlank()) {
            dirs.add(Path.of(xdg).toAbsolutePath().normalize());
        }
        Path home = homeDirectory();
        if (home != null) {
            Path defaultCache = home.resolve(".cache");
            if (!dirs.contains(defaultCache)) {
                dirs.add(defaultCache);
            }
        }
        return dirs;
    }

    /**
     * Paths under {@code $HOME} that every sandboxed process sees read-only: the git
     * configuration, so a commit does not need an explicit {@code user.name} /
     * {@code user.email}, and the Playwright browser cache, so a shell command does not
     * download the browsers again. Both are only mounted when they exist on the host.
     */
    static List<Path> homeReadOnlyBinds() {
        Path home = homeDirectory();
        if (home == null) {
            return List.of();
        }
        List<Path> keep = new ArrayList<>();
        keep.add(home.resolve(".gitconfig"));
        Path browsers = playwrightBrowsersPath();
        if (browsers != null) {
            keep.add(browsers);
        }
        return keep;
    }

    /**
     * Where the Playwright browsers live on the host: {@code PLAYWRIGHT_BROWSERS_PATH} when
     * it is set, {@code $HOME/.cache/ms-playwright} otherwise. Null when neither is known.
     */
    static Path playwrightBrowsersPath() {
        String browsers = System.getenv("PLAYWRIGHT_BROWSERS_PATH");
        if (browsers != null && !browsers.isBlank()) {
            try {
                return Path.of(browsers).toAbsolutePath().normalize();
            } catch (RuntimeException e) {
                // An unusable value in the environment must not stop the sandbox from starting.
                return null;
            }
        }
        Path home = homeDirectory();
        return home == null ? null : home.resolve(".cache").resolve("ms-playwright");
    }

    /**
     * The local Maven repository inside the allowed base path. {@code $HOME} is an empty
     * tmpfs inside the sandbox, so the host's {@code ~/.m2/repository} is unreachable and
     * unwritable; the copy under the base path is the one every {@code mvn} call uses.
     * Returns null when there is no base path.
     */
    static Path mavenRepository(AppProperties props) {
        Path base = props.allowedBaseDirectory();
        if (base == null) {
            return null;
        }
        return base.resolve(".m2").resolve("repository");
    }

    /**
     * The {@code settings.xml} kept next to the repository under the base path, or null
     * when there is none. It is bound read-only to {@code ~/.m2/settings.xml} so mirrors,
     * proxies and profiles configured for the host's Maven apply inside the sandbox too.
     */
    static Path mavenSettings(AppProperties props) {
        Path base = props.allowedBaseDirectory();
        if (base == null) {
            return null;
        }
        Path settings = base.resolve(".m2").resolve("settings.xml");
        return Files.isRegularFile(settings) ? settings : null;
    }

    /**
     * The value for {@code MAVEN_OPTS}: it points every {@code mvn} started by a tool at the
     * repository under the base path. {@code MAVEN_OPTS} is read by the {@code mvn} launcher
     * script, so this also covers {@code mvn} calls typed into a shell command. A value the
     * host already set is kept and extended, so its JVM settings stay in effect.
     */
    static String mavenOpts(AppProperties props) {
        Path repo = mavenRepository(props);
        if (repo == null) {
            return null;
        }
        String property = "-Dmaven.repo.local=" + repo;
        String existing = System.getenv("MAVEN_OPTS");
        if (existing == null || existing.isBlank()) {
            return property;
        }
        return existing.strip() + " " + property;
    }

    /** The size-capped tmpfs mount. {@code --size} applies to the {@code --tmpfs} that follows. */
    private static void addTmpfs(List<String> args, AppProperties props, String dest) {
        int megabytes = props.getSandboxTmpfsMb();
        if (megabytes > 0) {
            args.add("--size");
            args.add(Long.toString(megabytes * 1024L * 1024L));
        }
        args.add("--tmpfs");
        args.add(dest);
    }

    /**
     * The bubblewrap argument list up to and including the {@code --} that ends its own
     * options.
     *
     * @param extraEnv   additional environment variables to pass through when set
     * @param roBindBack paths to bind back read-only after {@code $HOME} was replaced by
     *                   the tmpfs (an nvm install, the Playwright browser cache)
     */
    static List<String> arguments(String bwrap, AppProperties props, Path cwd,
                                  List<String> extraEnv, List<Path> roBindBack) {
        List<String> args = new ArrayList<>();
        args.add(bwrap);

        // The whole file system is read-only; the writable set is added below.
        args.add("--ro-bind");
        args.add("/");
        args.add("/");
        args.add("--dev");
        args.add("/dev");
        args.add("--proc");
        args.add("/proc");

        addTmpfs(args, props, "/tmp");
        addTmpfs(args, props, "/dev/shm");

        // A PID namespace keeps the host's /proc/<pid>/root out of reach. Without it a
        // same-uid process could walk in through /proc and ignore the read-only bind.
        args.add("--unshare-pid");
        args.add("--unshare-ipc");
        args.add("--unshare-uts");
        args.add("--unshare-cgroup-try");
        if (!props.isSandboxNetwork()) {
            args.add("--unshare-net");
        }
        args.add("--die-with-parent");
        args.add("--new-session");

        // Environment: only a small allowlist, so AI_API_KEY and friends never show up in `env`.
        args.add("--clearenv");
        Map<String, String> env = new LinkedHashMap<>();
        for (String name : PASSTHROUGH_ENV) {
            String value = System.getenv(name);
            if (value != null && !value.isBlank()) {
                env.put(name, value);
            }
        }
        env.putIfAbsent("PATH", "/usr/local/bin:/usr/bin:/bin");
        env.put("TMPDIR", "/tmp");
        for (String name : extraEnv) {
            String value = System.getenv(name);
            if (value != null && !value.isBlank()) {
                env.put(name, value);
            }
        }
        // Every mvn call — from runMaven or typed into a shell command — resolves its
        // dependencies from the repository under the base path, the only writable place.
        String mavenOpts = mavenOpts(props);
        if (mavenOpts != null) {
            env.put("MAVEN_OPTS", mavenOpts);
        }
        for (Map.Entry<String, String> entry : env.entrySet()) {
            args.add("--setenv");
            args.add(entry.getKey());
            args.add(entry.getValue());
        }

        // $HOME is replaced by an empty tmpfs, so nothing can be written next to the
        // configuration directory. Mounts are applied in order: everything that lives
        // under $HOME and must stay visible comes after this one.
        Path homePath = homeDirectory();
        if (homePath != null && Files.isDirectory(homePath)) {
            addTmpfs(args, props, homePath.toString());
            // A cache tmpfs goes in before the read-only binds, so a cache that is bound
            // back (the Playwright browsers) is not shadowed by it.
            for (Path cache : cacheDirectories()) {
                if (cache.startsWith(homePath)) {
                    addTmpfs(args, props, cache.toString());
                }
            }
            // The git configuration and the Playwright browser cache stay visible read-only,
            // so a commit does not need an explicit identity and a shell command does not
            // download the browsers again. Callers add their own paths (the node binary).
            List<Path> keepVisible = new ArrayList<>(homeReadOnlyBinds());
            keepVisible.addAll(roBindBack);
            Set<Path> bound = new LinkedHashSet<>();
            for (Path keep : keepVisible) {
                if (bound.add(keep.normalize()) && Files.exists(keep)) {
                    args.add("--ro-bind");
                    args.add(keep.toString());
                    args.add(keep.toString());
                }
            }
            // The Maven settings kept under the base path, read-only: mirrors and profiles
            // configured for the host's Maven apply inside the sandbox, but a build cannot
            // rewrite them. bwrap creates the ~/.m2 mount point in the tmpfs itself.
            Path settings = mavenSettings(props);
            if (settings != null) {
                args.add("--ro-bind");
                args.add(settings.toString());
                args.add(homePath.resolve(".m2").resolve("settings.xml").toString());
            }
        }

        // A cache directory outside $HOME (XDG_CACHE_HOME pointing elsewhere) is mounted
        // writable on its own, but only when it exists: bwrap cannot create a tmpfs mount
        // point in a read-only parent.
        for (Path cache : cacheDirectories()) {
            if (homePath != null && cache.startsWith(homePath)) {
                continue;
            }
            if (Files.isDirectory(cache)) {
                addTmpfs(args, props, cache.toString());
            }
        }

        List<Path> maskedDirs = maskedDirectories(props);
        for (Path dir : maskedDirs) {
            addTmpfs(args, props, dir.toString());
        }

        Path base = props.allowedBaseDirectory();
        if (base != null && Files.isDirectory(base)) {
            args.add("--bind");
            args.add(base.toString());
            args.add(base.toString());
        }

        // Read-only only after the base path was bound back: bwrap cannot create a mount
        // point inside a read-only tmpfs, and a bind mount stays writable when its parent
        // is remounted read-only.
        for (Path dir : maskedDirs) {
            args.add("--remount-ro");
            args.add(dir.toString());
        }

        // Individual settings files: an empty, read-only /dev/null in their place.
        for (Path file : maskedFiles(props, maskedDirs)) {
            args.add("--ro-bind");
            args.add("/dev/null");
            args.add(file.toString());
        }

        args.add("--chdir");
        args.add(cwd.toString());
        args.add("--");
        return args;
    }
}
