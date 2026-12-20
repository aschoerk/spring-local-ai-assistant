package de.aschoerk.assistant.tools;

import de.aschoerk.assistant.config.AppProperties;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The bubblewrap setup shared by the tools that start a process: the shell tool and the
 * Playwright tool.
 *
 * <p>Both mask the configuration directory and the settings files and pass only a small
 * set of environment variables through. The shell tool binds the host read-write (it is
 * meant to do arbitrary work); the Playwright tool binds it read-only, so a test run can
 * write only under the allowed base path and {@code /tmp}.</p>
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

    /**
     * The bubblewrap argument list up to and including the {@code --} that ends its own
     * options.
     *
     * @param readOnlyRoot bind {@code /} read-only and replace {@code $HOME} by an empty
     *                     tmpfs, so the process can write only under the allowed base path
     *                     and {@code /tmp}
     * @param extraEnv     additional environment variables to pass through when set
     * @param roBindBack   paths to bind back read-only after {@code $HOME} was replaced by
     *                     the tmpfs (an nvm install, the Playwright browser cache)
     */
    static List<String> arguments(String bwrap, AppProperties props, Path cwd,
                                  boolean readOnlyRoot, List<String> extraEnv,
                                  List<Path> roBindBack) {
        List<String> args = new ArrayList<>();
        args.add(bwrap);
        args.add(readOnlyRoot ? "--ro-bind" : "--bind");
        args.add("/");
        args.add("/");
        args.add("--dev");
        args.add("/dev");
        args.add("--proc");
        args.add("/proc");
        if (readOnlyRoot) {
            args.add("--tmpfs");
            args.add("/tmp");
            args.add("--tmpfs");
            args.add("/dev/shm");
        }
        args.add("--unshare-ipc");
        args.add("--unshare-uts");
        args.add("--unshare-cgroup-try");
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
        for (Map.Entry<String, String> entry : env.entrySet()) {
            args.add("--setenv");
            args.add(entry.getKey());
            args.add(entry.getValue());
        }

        if (readOnlyRoot) {
            String home = System.getenv("HOME");
            if (home != null && !home.isBlank()) {
                Path homePath = Path.of(home).toAbsolutePath().normalize();
                args.add("--tmpfs");
                args.add(homePath.toString());
                for (Path keep : roBindBack) {
                    if (Files.exists(keep)) {
                        args.add("--ro-bind");
                        args.add(keep.toString());
                        args.add(keep.toString());
                    }
                }
            }
        }

        List<Path> maskedDirs = maskedDirectories(props);
        for (Path dir : maskedDirs) {
            args.add("--tmpfs");
            args.add(dir.toString());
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
