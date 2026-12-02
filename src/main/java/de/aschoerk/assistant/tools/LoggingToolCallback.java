package de.aschoerk.assistant.tools;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;
import org.springframework.lang.NonNull;
import org.springframework.lang.Nullable;

/**
 * Decorates a {@link ToolCallback} so that every invocation is logged with its
 * name, arguments, duration and (abbreviated) result.
 *
 * <p>Logs go to the dedicated {@code TOOLCALLS} logger, which is routed both to the
 * console and to a rolling file (see {@code logback-spring.xml}).</p>
 */
public class LoggingToolCallback implements ToolCallback {

    static final String LOGGER_NAME = "TOOLCALLS";

    private static final Logger LOG = LoggerFactory.getLogger(LOGGER_NAME);

    /** Arguments/results longer than this are abbreviated in the log. */
    private static final int MAX_LOGGED_CHARS = 2000;

    private final ToolCallback delegate;

    public LoggingToolCallback(ToolCallback delegate) {
        this.delegate = delegate;
    }

    @Override
    public @NonNull ToolDefinition getToolDefinition() {
        return delegate.getToolDefinition();
    }

    @Override
    public @NonNull ToolMetadata getToolMetadata() {
        return delegate.getToolMetadata();
    }

    @Override
    public @NonNull String call(@NonNull String toolInput) {
        return call(toolInput, null);
    }

    @Override
    public @NonNull String call(@NonNull String toolInput, @Nullable ToolContext toolContext) {
        String name = delegate.getToolDefinition().name();
        long startNanos = System.nanoTime();

        LOG.info("TOOL CALL {} args={}", name, abbreviate(toolInput));
        try {
            String result = delegate.call(toolInput, toolContext);
            LOG.info("TOOL RESULT {} ({} ms) -> {}",
                name, elapsedMillis(startNanos), abbreviate(result));
            return result;
        } catch (RuntimeException e) {
            LOG.error("TOOL ERROR {} ({} ms): {}", name, elapsedMillis(startNanos), e.toString(), e);
            throw e;
        } catch (Error e) {
            LOG.error("TOOL FATAL {} ({} ms): {}", name, elapsedMillis(startNanos), e.toString(), e);
            throw e;
        }
    }

    private static long elapsedMillis(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }

    private static String abbreviate(String text) {
        if (text == null) {
            return "null";
        }
        String singleLine = text.replace("\r", "").replace("\n", "\\n");
        if (singleLine.length() <= MAX_LOGGED_CHARS) {
            return singleLine;
        }
        return singleLine.substring(0, MAX_LOGGED_CHARS)
            + "...(truncated, " + singleLine.length() + " chars total)";
    }
}
