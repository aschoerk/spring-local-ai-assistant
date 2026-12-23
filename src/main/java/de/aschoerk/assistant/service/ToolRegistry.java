package de.aschoerk.assistant.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import de.aschoerk.assistant.config.AppProperties;
import de.aschoerk.assistant.config.ModelSettings;
import de.aschoerk.assistant.tools.AngularTools;
import de.aschoerk.assistant.tools.AttachmentTools;
import de.aschoerk.assistant.tools.FileTools;
import de.aschoerk.assistant.tools.GitTools;
import de.aschoerk.assistant.tools.LoggingToolCallback;
import de.aschoerk.assistant.tools.MavenTools;
import de.aschoerk.assistant.tools.PlaywrightTools;
import de.aschoerk.assistant.tools.SearchTools;
import de.aschoerk.assistant.tools.ShellTools;
import de.aschoerk.assistant.tools.SystemTools;
import de.aschoerk.assistant.tools.WebFetchTools;
import de.aschoerk.assistant.tools.WebSearchTools;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The tools offered to the model: which ones are enabled, their JSON schemas in the
 * Responses API's flat {@code tools[]} format, and how to invoke one by name.
 */
@Component
public class ToolRegistry {

    private static final Logger LOG = LoggerFactory.getLogger(ToolRegistry.class);

    private final ObjectMapper mapper = new ObjectMapper();
    private final @NonNull ToolCallback[] toolCallbacks;
    /** Live tool settings; read on every request so a settings change applies immediately. */
    private final AppProperties props;

    public ToolRegistry(AppProperties props,
                        WebSearchTools webSearchTools,
                        WebFetchTools webFetchTools,
                        SystemTools systemTools,
                        FileTools fileTools,
                        SearchTools searchTools,
                        GitTools gitTools,
                        MavenTools mavenTools,
                        PlaywrightTools playwrightTools,
                        AngularTools angularTools,
                        ShellTools shellTools,
                        AttachmentTools attachmentTools) {
        ToolCallback[] found = MethodToolCallbackProvider.builder()
            .toolObjects(webSearchTools, webFetchTools, systemTools, fileTools, searchTools,
                gitTools, mavenTools, playwrightTools, angularTools, shellTools, attachmentTools)
            .build()
            .getToolCallbacks();
        this.toolCallbacks = new ToolCallback[found.length];
        for (int i = 0; i < found.length; i++) {
            this.toolCallbacks[i] = new LoggingToolCallback(found[i]);
        }
        this.props = props;
    }

    /** Tool definitions in the Responses API's flat {@code tools[]} format. */
    public List<Map<String, Object>> schemas() {
        return schemas(ModelSettings.EMPTY);
    }

    /**
     * Tool definitions for one model: the globally enabled tools minus the ones this model
     * has switched off.
     */
    public List<Map<String, Object>> schemas(ModelSettings settings) {
        List<Map<String, Object>> tools = new ArrayList<>();
        for (ToolCallback callback : toolCallbacks) {
            var definition = callback.getToolDefinition();
            if (!isEnabled(definition.name(), settings)) {
                continue;
            }
            Map<String, Object> tool = new LinkedHashMap<>();
            tool.put("type", "function");
            tool.put("name", definition.name());
            tool.put("description", definition.description() == null ? "" : definition.description());
            tool.put("parameters", schemaNode(definition.inputSchema()));
            tools.add(tool);
        }
        return tools;
    }

    /**
     * Whether a tool is offered to the model at all. A disabled tool is not just refused
     * when called — it is left out of {@code tools[]}, so the model does not see it and
     * cannot waste a round trying to use it.
     */
    public boolean isEnabled(String name) {
        return switch (name) {
            case "runShellCommand" -> props.isShellEnabled();
            case "webSearch" -> {
                String baseUrl = props.getSearch().getBaseUrl();
                yield baseUrl != null && !baseUrl.isBlank();
            }
            case "fetchUrl" -> props.getFetch().isEnabled();
            default -> true;
        };
    }

    /**
     * Whether a tool is offered to the model with the given per-model settings. A model
     * entry can only switch a tool off: a tool the machine-level settings disable stays
     * off, so a model entry never overrides {@code SHELL_ENABLED=false}.
     */
    public boolean isEnabled(String name, ModelSettings settings) {
        if (!isEnabled(name)) {
            return false;
        }
        if (settings == null) {
            return true;
        }
        return !Boolean.FALSE.equals(settings.toolEnabled(name));
    }

    /** All tool names, in registration order. */
    public List<String> toolNames() {
        List<String> names = new ArrayList<>();
        for (ToolCallback callback : toolCallbacks) {
            names.add(callback.getToolDefinition().name());
        }
        return names;
    }

    /**
     * Every registered tool with its description and whether the machine-level settings
     * enable it, so the settings page can offer a switch per model.
     */
    public List<Map<String, Object>> toolCatalog() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (ToolCallback callback : toolCallbacks) {
            var definition = callback.getToolDefinition();
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("name", definition.name());
            entry.put("description", definition.description() == null
                ? "" : Texts.abbreviate(definition.description(), 200));
            entry.put("enabledGlobally", isEnabled(definition.name()));
            out.add(entry);
        }
        return out;
    }

    /** Invokes one tool by name; returns the tool's text result. */
    @SuppressWarnings("null")
    public String execute(String name, String arguments) {
        for (ToolCallback callback : toolCallbacks) {
            if (callback.getToolDefinition().name().equals(name)) {
                return callback.call(arguments);
            }
        }
        List<String> known = new ArrayList<>();
        for (ToolCallback callback : toolCallbacks) {
            known.add(callback.getToolDefinition().name());
        }
        return "Unknown tool '" + name + "'. Available tools: " + String.join(", ", known);
    }

    private Object schemaNode(String schema) {
        if (schema == null || schema.isBlank()) {
            return Map.of("type", "object", "properties", Map.of());
        }
        try {
            return mapper.readTree(schema);
        } catch (Exception e) {
            LOG.debug("Tool schema is not valid JSON, falling back to an empty object: {}",
                Texts.abbreviate(schema));
            return Map.of("type", "object", "properties", Map.of());
        }
    }
}
