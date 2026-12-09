package de.aschoerk.assistant;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Refuses to start the assistant when the JVM runs with root privileges.
 *
 * <p>The assistant exposes shell and file tools to a language model. Running it as root
 * would turn any prompt-injection or tool misuse into full control of the machine, so a
 * privileged start is treated as a configuration error and aborts before Spring starts.</p>
 *
 * <p>All four uids from {@code /proc/self/status} are checked (real, effective, saved and
 * filesystem), so a setuid binary or {@code sudo} that only changes the effective uid is
 * caught as well. On systems without {@code /proc} the check falls back to
 * {@code com.sun.security.auth.module.UnixSystem} and finally to the user name.</p>
 */
public final class PrivilegeGuard {

    private PrivilegeGuard() {
    }

    /** True when any uid of the current process is 0 (root). */
    public static boolean isPrivileged() {
        long[] uids = readProcUids();
        if (uids != null) {
            for (long uid : uids) {
                if (uid == 0) {
                    return true;
                }
            }
            return false;
        }
        Long unixUid = readUnixSystemUid();
        if (unixUid != null) {
            return unixUid == 0;
        }
        return "root".equals(System.getProperty("user.name"));
    }

    /** The message printed before the process exits. */
    public static String refusalMessage() {
        return """
            Refusing to start: the assistant is running with root privileges.

            The shell and file tools would then run as root, so a single bad tool call or a
            prompt injection could take over the whole machine. Start the assistant as an
            unprivileged user instead, for example:

                sudo -u llmuser java -jar target/spring-local-ai-assistant-*.jar

            or run it from a normal login shell. The Docker image already runs as 'llmuser'.
            """;
    }

    /**
     * True when the kernel flag {@code PR_SET_NO_NEW_PRIVS} is set for this process. With it,
     * setuid binaries such as {@code sudo} cannot gain privileges, so a shell command cannot
     * escalate even if the command filter is bypassed.
     */
    public static boolean noNewPrivilegesActive() {
        try {
            Path status = Path.of("/proc/self/status");
            if (!Files.isReadable(status)) {
                return false;
            }
            for (String line : Files.readAllLines(status)) {
                if (line.startsWith("NoNewPrivs:")) {
                    return parseNoNewPrivs(line);
                }
            }
        } catch (Exception ignored) {
            // treat as not active
        }
        return false;
    }

    /** Parses a {@code NoNewPrivs:} line; true only for the value {@code 1}. */
    static boolean parseNoNewPrivs(String line) {
        return "1".equals(line.substring("NoNewPrivs:".length()).trim());
    }

    /**
     * Parses the {@code Uid:} line of {@code /proc/self/status}, which lists the real,
     * effective, saved-set and filesystem uids. Returns {@code null} when unavailable.
     */
    static long[] readProcUids() {
        try {
            Path status = Path.of("/proc/self/status");
            if (!Files.isReadable(status)) {
                return null;
            }
            for (String line : Files.readAllLines(status)) {
                if (line.startsWith("Uid:")) {
                    return parseUids(line);
                }
            }
        } catch (Exception ignored) {
            // fall through to the other detection methods
        }
        return null;
    }

    /** Extracts the numeric uids from a {@code Uid:} line; {@code null} if none parse. */
    static long[] parseUids(String line) {
        List<Long> uids = new ArrayList<>();
        for (String token : line.substring("Uid:".length()).trim().split("\\s+")) {
            if (token.isEmpty()) {
                continue;
            }
            try {
                uids.add(Long.parseLong(token));
            } catch (NumberFormatException ignored) {
                // skip non-numeric tokens
            }
        }
        if (uids.isEmpty()) {
            return null;
        }
        long[] result = new long[uids.size()];
        for (int i = 0; i < uids.size(); i++) {
            result[i] = uids.get(i);
        }
        return result;
    }

    /** Fallback for non-Linux systems: the uid reported by the JDK's UnixSystem module. */
    private static Long readUnixSystemUid() {
        try {
            var unix = new com.sun.security.auth.module.UnixSystem();
            return unix.getUid();
        } catch (Throwable ignored) {
            return null;
        }
    }
}
