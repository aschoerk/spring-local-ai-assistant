package de.aschoerk.assistant.service;

import de.aschoerk.assistant.config.AppProperties;
import de.aschoerk.assistant.config.ModelSettings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Builds the system prompt from the capabilities that are actually enabled, and loads
 * the optional persona file.
 */
@Component
public class SystemPromptBuilder {

    private static final Logger LOG = LoggerFactory.getLogger(SystemPromptBuilder.class);

    private static final String SYSTEM_PROMPT_BASE =
        "You are a helpful local assistant running on the user's machine as a non-privileged user. " +
        "You can inspect the system and work with files under the allowed base directory. " +
        "Be concise and practical. When using tools, summarize the results clearly. " +
        "The chat UI renders GitHub-flavoured Markdown: use fenced code blocks for commands and, " +
        "if you show tabular data, emit a real GFM table with one row per line and a |---|---| separator row.";

    private static final String SYSTEM_PROMPT_SEARCH =
        " You can search the web when needed; cite the URLs you used.";

    private static final String SYSTEM_PROMPT_FETCH =
        " You can fetch a web page and read its full text with the fetchUrl tool. Prefer fetching " +
        "a page over guessing from a search snippet, and only fetch URLs that came from a search " +
        "result or from the user.";

    private static final String SYSTEM_PROMPT_MAVEN =
        " You can build a Maven project under the allowed base path with the runMaven tool " +
        "(goals validate, compile, test, package, verify, clean). It needs no approval " +
        "question and no command execution, so prefer it for Maven builds and tests.";

    private static final String SYSTEM_PROMPT_PLAYWRIGHT =
        " You can run the Playwright UI tests of a project under the allowed base path with the " +
        "runPlaywright tool (optionally one spec file and a --grep pattern). It needs no approval " +
        "question and no command execution, and runs in a sandbox with a read-only root, so prefer " +
        "it over the shell for the e2e suite.";

    private static final String SYSTEM_PROMPT_ANGULAR =
        " You can build, serve and test an Angular project under the allowed base path with " +
        "the runAngular tool (actions: install, build, serve, test; the test action accepts " +
        "one spec file and a title filter). It needs no approval question and no command " +
        "execution, so use it instead of the shell for anything in an Angular project " +
        "(npm install, ng build, ng serve, ng test).";

    private static final String SYSTEM_PROMPT_SHELL =
        " You can run shell commands with the shell tool; prefer the dedicated file/system tools for " +
        "simple operations and use the shell only when it is the right tool (git, process inspection, " +
        "scripts, text processing). Shell commands run non-interactively and are killed after a timeout, " +
        "so pass flags like -y or --no-pager and avoid commands that wait for input. Privileged commands " +
        "(sudo, su, doas, pkexec) are not allowed; if a task needs root, explain what the user should run.";

    private static final String SYSTEM_PROMPT_ATTACHMENTS =
        " The user can attach files to a message. Use listAttachments to see them, readAttachment " +
        "to read text files, and convertAttachment to extract text from PDFs, Office documents and " +
        "images (OCR) before answering questions about them. When the active model can read images, " +
        "attached pictures are sent to you directly as image input — describe and reason about them " +
        "from what you see rather than from their file names.";

    /**
     * Prompt for an image-generation model. No tools are offered to such a model (they
     * reject tool use), so the capability blocks above would only mislead it.
     */
    private static final String SYSTEM_PROMPT_IMAGE_GENERATION =
        "You are an image-generation model. Turn the user's request into the image they " +
        "describe and return it. Keep any accompanying text short; the image is the answer.";

    private final AppProperties props;
    private final ToolRegistry tools;

    public SystemPromptBuilder(AppProperties props, ToolRegistry tools) {
        this.props = props;
        this.tools = tools;
    }

    /**
     * The system prompt only mentions the capabilities that are actually available, so a
     * disabled shell or web search is not advertised to the model. The optional persona
     * text is appended last, after the static capability blocks, so the static prefix
     * stays byte-stable for prompt caching.
     */
    public String build(String persona) {
        return build(persona, ModelSettings.EMPTY);
    }

    /**
     * The prompt for one model: a tool the model has switched off is not advertised
     * either, so the instructions match the {@code tools[]} the model actually receives.
     */
    public String build(String persona, ModelSettings settings) {
        StringBuilder prompt = new StringBuilder(SYSTEM_PROMPT_BASE);
        if (tools.isEnabled("webSearch", settings)) {
            prompt.append(SYSTEM_PROMPT_SEARCH);
        }
        if (tools.isEnabled("fetchUrl", settings)) {
            prompt.append(SYSTEM_PROMPT_FETCH);
        }
        if (tools.isEnabled("runMaven", settings)) {
            prompt.append(SYSTEM_PROMPT_MAVEN);
        }
        if (tools.isEnabled("runPlaywright", settings)) {
            prompt.append(SYSTEM_PROMPT_PLAYWRIGHT);
        }
        if (tools.isEnabled("runAngular", settings)) {
            prompt.append(SYSTEM_PROMPT_ANGULAR);
        }
        if (tools.isEnabled("runShellCommand", settings)) {
            prompt.append(SYSTEM_PROMPT_SHELL);
        }
        if (tools.isEnabled("listAttachments", settings)) {
            prompt.append(SYSTEM_PROMPT_ATTACHMENTS);
        }
        if (persona != null && !persona.isBlank()) {
            prompt.append("\n\n").append(persona);
        }
        return prompt.toString();
    }

    /**
     * Prompt for an image-generation model: no tool capabilities are advertised, because
     * none are offered to it.
     */
    public String buildForImageGeneration(String persona) {
        StringBuilder prompt = new StringBuilder(SYSTEM_PROMPT_IMAGE_GENERATION);
        if (persona != null && !persona.isBlank()) {
            prompt.append("\n\n").append(persona);
        }
        return prompt.toString();
    }

    /**
     * Reads the optional persona file once per answer. A missing or unreadable file is
     * not an error: the assistant simply runs without extra instructions. The text is
     * hard-capped so a runaway file cannot blow up the prompt.
     */
    public String loadPersona() {
        String configured = props.getPersonaFile();
        if (configured == null || configured.isBlank()) {
            return null;
        }
        Path dir = props.configDirectory();
        Path file = dir != null ? dir.resolve(configured) : Paths.get(configured);
        try {
            if (!Files.isRegularFile(file)) {
                LOG.debug("Persona file {} not found, continuing without it", file);
                return null;
            }
            String text = Files.readString(file);
            int max = props.getPersonaMaxChars();
            if (text.length() > max) {
                LOG.warn("Persona file {} is {} chars, truncating to {}",
                    file, text.length(), max);
                text = text.substring(0, max);
            }
            return text.isBlank() ? null : text;
        } catch (IOException e) {
            LOG.debug("Could not read persona file {}, continuing without it: {}", file, e.toString());
            return null;
        }
    }
}
