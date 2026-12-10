package de.aschoerk.assistant.tools;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Looks up the help text for a single command name, so the approval dialog can show what
 * a command does before the user allows it.
 *
 * <p>This is deliberately <em>not</em> the shell tool: it never runs the pending command
 * line, never goes through {@code sh -c}, never asks for an approval of its own and never
 * touches the allowlists. Only a bare command name is accepted — anything that looks like
 * a command line is rejected — and the name is executed as an argv element, so no shell
 * metacharacter can take effect.</p>
 *
 * <p>The lookup walks a ladder and stops at the first attempt that produces text:</p>
 * <ol>
 *   <li>{@code man -P cat <name>} — the real manual page, but absent from slim images</li>
 *   <li>{@code <name> --help}</li>
 *   <li>{@code <name> -h}</li>
 *   <li>{@code bash -c "help <name>"} — shell builtins such as {@code cd} have no binary</li>
 * </ol>
 *
 * <p>stderr is merged into stdout because some programs print their usage there and exit
 * non-zero. The {@code man} and {@code bash help} rungs require a zero exit code, so
 * "No manual entry for x" and "no help topics match" are not mistaken for help.</p>
 */
@Service
public class CommandHelpService {

    private static final Logger LOG = LoggerFactory.getLogger(CommandHelpService.class);

    /** A bare command name: no spaces, quotes, slashes or shell metacharacters. */
    private static final Pattern COMMAND_NAME = Pattern.compile("[A-Za-z0-9._+-]{1,64}");

    /** Per attempt; a help lookup must never hold the approval dialog hostage. */
    private static final int TIMEOUT_SECONDS = 5;

    /** Output cap: a manual page is long, the dialog is not. */
    static final int MAX_CHARS = 8192;

    /**
     * Formatter diagnostics that {@code man} writes to stderr. Because stderr is merged
     * into stdout, a page that selects a font the ascii device lacks (for example
     * {@code zip.1} and {@code unzip.1}, which use {@code \fC}) produces one
     * {@code troff: ... cannot select font 'C'} line per selection. Those lines would
     * otherwise be prepended to the page and eat the whole {@link #MAX_CHARS} budget.
     */
    private static final Pattern FORMATTER_NOISE =
        Pattern.compile("^(?:troff|groff|eqn|tbl|pic):.*$", Pattern.MULTILINE);

    private final String setprivExecutable;
    private final String bashExecutable;

    public CommandHelpService() {
        this(detect("/usr/bin/setpriv", "/bin/setpriv"), detect("/bin/bash", "/usr/bin/bash"));
    }

    CommandHelpService(String setprivExecutable, String bashExecutable) {
        this.setprivExecutable = setprivExecutable;
        this.bashExecutable = bashExecutable;
    }

    /**
     * Returns the help text for {@code name}.
     *
     * @return a map with {@code name}, {@code via} (the attempt that produced the text, or
     *     {@code none}), {@code text} and {@code truncated}; or a map with {@code error}
     *     when {@code name} is not a bare command name
     */
    public Map<String, Object> help(String name) {
        String command = name == null ? "" : name.trim();
        if (!COMMAND_NAME.matcher(command).matches()) {
            return Map.of("error", "A command name is required, not a command line.");
        }
        for (Attempt attempt : ladder(command)) {
            Result result = run(attempt.argv());
            if (result == null) {
                continue;
            }
            if (attempt.requireSuccess() && result.exitCode() != 0) {
                continue;
            }
            String text = clean(result.text());
            if (text.isBlank()) {
                continue;
            }
            boolean truncated = text.length() > MAX_CHARS;
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("name", command);
            view.put("via", String.join(" ", attempt.argv()));
            view.put("text", truncate(text));
            view.put("truncated", truncated);
            return view;
        }
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("name", command);
        view.put("via", "none");
        view.put("text", "No help available for '" + command + "'.");
        view.put("truncated", false);
        return view;
    }

    private List<Attempt> ladder(String command) {
        List<Attempt> attempts = new ArrayList<>();
        attempts.add(new Attempt(List.of("man", "-P", "cat", command), true));
        attempts.add(new Attempt(List.of(command, "--help"), false));
        attempts.add(new Attempt(List.of(command, "-h"), false));
        if (bashExecutable != null) {
            // `help` is a bash builtin; it exits non-zero when no topic matches.
            attempts.add(new Attempt(List.of(bashExecutable, "-c", "help " + command), true));
        }
        return attempts;
    }

    /**
     * Runs one attempt with stdin closed and a short timeout. Returns {@code null} when the
     * program does not exist, cannot be started or does not finish in time.
     */
    Result run(List<String> argv) {
        List<String> full = new ArrayList<>();
        if (setprivExecutable != null) {
            // Kernel backstop: no setuid binary may gain privileges from a help lookup.
            full.add(setprivExecutable);
            full.add("--no-new-privs");
        }
        full.addAll(argv);
        Process process = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(full);
            pb.redirectErrorStream(true);
            process = pb.start();
            // No interactive input: give the program an immediate EOF on stdin.
            process.getOutputStream().close();

            ByteArrayOutputStream sink = new ByteArrayOutputStream();
            Process started = process;
            Thread reader = Thread.ofVirtual().start(() -> drain(started.getInputStream(), sink));

            boolean finished = process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!finished) {
                process.destroy();
                if (!process.waitFor(2, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                }
            }
            reader.join(1000);
            if (!finished) {
                LOG.debug("Help lookup timed out: {}", full);
                return null;
            }
            return new Result(process.exitValue(), sink.toString(StandardCharsets.UTF_8));
        } catch (IOException e) {
            LOG.debug("Help lookup failed for {}: {}", full, e.toString());
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } finally {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    private static void drain(InputStream in, ByteArrayOutputStream sink) {
        byte[] buffer = new byte[8192];
        int limit = MAX_CHARS * 4;
        try (in) {
            int read;
            while ((read = in.read(buffer)) != -1) {
                if (sink.size() < limit) {
                    sink.write(buffer, 0, Math.min(read, limit - sink.size()));
                }
                // keep draining so the program never blocks on a full pipe
            }
        } catch (IOException ignored) {
            // stream closed because the process was killed
        }
    }

    /**
     * Drops formatter diagnostics and surrounding whitespace, so the cap is spent on real
     * content. Applied to every rung: the noise is harmless to remove and the other rungs
     * can produce the same class of line.
     */
    static String clean(String text) {
        if (text == null) {
            return "";
        }
        return FORMATTER_NOISE.matcher(text).replaceAll("").strip();
    }

    /** Caps the help text at {@link #MAX_CHARS}. */
    static String truncate(String text) {
        if (text == null) {
            return "";
        }
        return text.length() <= MAX_CHARS ? text : text.substring(0, MAX_CHARS);
    }

    private static String detect(String... candidates) {
        for (String candidate : candidates) {
            if (new File(candidate).canExecute()) {
                return candidate;
            }
        }
        return null;
    }

    /** The outcome of one attempt: exit code plus merged stdout/stderr. */
    record Result(int exitCode, String text) {
    }

    private record Attempt(List<String> argv, boolean requireSuccess) {
    }
}
