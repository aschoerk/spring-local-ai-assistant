package de.aschoerk.assistant.config;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Settings that can differ per model: the temperature, whether the parameter is sent at
 * all, the tool-round budget, the image capabilities, the output and context limits and
 * which tools the model may use.
 *
 * <p>Every field is nullable, and {@code null} means "inherit from the layer below": a
 * model entry inherits from the connection's {@code defaults}, which inherits from the
 * installation-wide value. {@link #merge(ModelSettings)} overlays the more specific layer
 * on the less specific one.</p>
 *
 * <p>{@code tools} maps a tool name to {@code false} (do not offer it to this model) or
 * {@code true} (offer it). A per-model entry can only switch a tool <em>off</em>: a tool
 * that the machine-level settings disable stays off, so a model entry never overrides
 * {@code SHELL_ENABLED=false}.</p>
 */
public record ModelSettings(
        Double temperature,
        Boolean sendTemperature,
        Integer maxToolRounds,
        String imageInput,
        String imageOutput,
        Integer maxOutputTokens,
        Integer maxContextWindow,
        Map<String, Boolean> tools) {

    /** The empty layer: everything inherits. */
    public static final ModelSettings EMPTY =
        new ModelSettings(null, null, null, null, null, null, null, Map.of());

    public ModelSettings {
        imageInput = normalizeFlag(imageInput);
        imageOutput = normalizeFlag(imageOutput);
        tools = normalizeTools(tools);
    }

    /** "yes" and "no" are kept; everything else means "decide from the provider's list". */
    private static String normalizeFlag(String raw) {
        if (raw == null) {
            return null;
        }
        String value = raw.trim().toLowerCase(Locale.ROOT);
        return switch (value) {
            case "yes", "true", "on" -> "yes";
            case "no", "false", "off" -> "no";
            default -> null;
        };
    }

    private static Map<String, Boolean> normalizeTools(Map<String, Boolean> raw) {
        if (raw == null || raw.isEmpty()) {
            return Map.of();
        }
        Map<String, Boolean> out = new LinkedHashMap<>();
        for (Map.Entry<String, Boolean> e : raw.entrySet()) {
            if (e.getKey() != null && !e.getKey().isBlank() && e.getValue() != null) {
                out.put(e.getKey().trim(), e.getValue());
            }
        }
        return Map.copyOf(out);
    }

    // ------------------------------------------------------------------ layering

    /**
     * Overlays {@code over} on this layer: every non-null field of {@code over} wins, the
     * rest is kept. Tool entries are merged per tool name.
     */
    public ModelSettings merge(ModelSettings over) {
        if (over == null) {
            return this;
        }
        Map<String, Boolean> mergedTools = new LinkedHashMap<>(tools);
        mergedTools.putAll(over.tools);
        return new ModelSettings(
            over.temperature != null ? over.temperature : temperature,
            over.sendTemperature != null ? over.sendTemperature : sendTemperature,
            over.maxToolRounds != null ? over.maxToolRounds : maxToolRounds,
            over.imageInput != null ? over.imageInput : imageInput,
            over.imageOutput != null ? over.imageOutput : imageOutput,
            over.maxOutputTokens != null ? over.maxOutputTokens : maxOutputTokens,
            over.maxContextWindow != null ? over.maxContextWindow : maxContextWindow,
            mergedTools);
    }

    public boolean isEmpty() {
        return temperature == null && sendTemperature == null && maxToolRounds == null
            && imageInput == null && imageOutput == null && maxOutputTokens == null
            && maxContextWindow == null && tools.isEmpty();
    }

    /** The explicit setting for one tool, or {@code null} when this layer does not decide. */
    public Boolean toolEnabled(String name) {
        return name == null ? null : tools.get(name);
    }

    // ------------------------------------------------------------------ copies

    public ModelSettings withTemperature(Double value) {
        return new ModelSettings(value, sendTemperature, maxToolRounds, imageInput,
            imageOutput, maxOutputTokens, maxContextWindow, tools);
    }

    public ModelSettings withSendTemperature(Boolean value) {
        return new ModelSettings(temperature, value, maxToolRounds, imageInput,
            imageOutput, maxOutputTokens, maxContextWindow, tools);
    }

    public ModelSettings withMaxToolRounds(Integer value) {
        return new ModelSettings(temperature, sendTemperature, value, imageInput,
            imageOutput, maxOutputTokens, maxContextWindow, tools);
    }

    public ModelSettings withImageInput(String value) {
        return new ModelSettings(temperature, sendTemperature, maxToolRounds, value,
            imageOutput, maxOutputTokens, maxContextWindow, tools);
    }

    public ModelSettings withImageOutput(String value) {
        return new ModelSettings(temperature, sendTemperature, maxToolRounds, imageInput,
            value, maxOutputTokens, maxContextWindow, tools);
    }

    public ModelSettings withMaxOutputTokens(Integer value) {
        return new ModelSettings(temperature, sendTemperature, maxToolRounds, imageInput,
            imageOutput, value, maxContextWindow, tools);
    }

    public ModelSettings withMaxContextWindow(Integer value) {
        return new ModelSettings(temperature, sendTemperature, maxToolRounds, imageInput,
            imageOutput, maxOutputTokens, value, tools);
    }

    /** Sets or clears the entry for one tool; {@code enabled == null} removes it. */
    public ModelSettings withTool(String name, Boolean enabled) {
        if (name == null || name.isBlank()) {
            return this;
        }
        Map<String, Boolean> copy = new LinkedHashMap<>(tools);
        if (enabled == null) {
            copy.remove(name.trim());
        } else {
            copy.put(name.trim(), enabled);
        }
        return new ModelSettings(temperature, sendTemperature, maxToolRounds, imageInput,
            imageOutput, maxOutputTokens, maxContextWindow, copy);
    }

    // ------------------------------------------------------------------ json

    /** View for the settings page; "auto" stands for "inherit / decide from the provider". */
    public Map<String, Object> toView() {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("temperature", temperature);
        view.put("sendTemperature", sendTemperature);
        view.put("maxToolRounds", maxToolRounds);
        view.put("imageInput", imageInput == null ? "auto" : imageInput);
        view.put("imageOutput", imageOutput == null ? "auto" : imageOutput);
        view.put("maxOutputTokens", maxOutputTokens);
        view.put("maxContextWindow", maxContextWindow);
        view.put("tools", new LinkedHashMap<>(tools));
        return view;
    }

    /** Reads one layer from a settings file; unknown or invalid entries are ignored. */
    public static ModelSettings fromJson(JsonNode node) {
        if (node == null || !node.isObject()) {
            return EMPTY;
        }
        Double temperature = node.hasNonNull("temperature")
            ? node.path("temperature").asDouble() : null;
        Boolean sendTemperature = node.hasNonNull("sendTemperature")
            ? node.path("sendTemperature").asBoolean() : null;
        Integer maxToolRounds = node.hasNonNull("maxToolRounds")
            ? node.path("maxToolRounds").asInt() : null;
        String imageInput = node.hasNonNull("imageInput")
            ? node.path("imageInput").asText("") : null;
        String imageOutput = node.hasNonNull("imageOutput")
            ? node.path("imageOutput").asText("") : null;
        Integer maxOutputTokens = node.hasNonNull("maxOutputTokens")
            ? node.path("maxOutputTokens").asInt() : null;
        Integer maxContextWindow = node.hasNonNull("maxContextWindow")
            ? node.path("maxContextWindow").asInt() : null;
        Map<String, Boolean> tools = new LinkedHashMap<>();
        JsonNode toolsNode = node.path("tools");
        if (toolsNode.isObject()) {
            for (Map.Entry<String, JsonNode> e : toolsNode.properties()) {
                if (e.getValue().isBoolean()) {
                    tools.put(e.getKey(), e.getValue().asBoolean());
                }
            }
        }
        return new ModelSettings(temperature, sendTemperature, maxToolRounds, imageInput,
            imageOutput, maxOutputTokens, maxContextWindow, tools);
    }

    /** Writes one layer; an empty layer is written as an empty object. */
    public Map<String, Object> toJson() {
        Map<String, Object> out = new LinkedHashMap<>();
        if (temperature != null) {
            out.put("temperature", temperature);
        }
        if (sendTemperature != null) {
            out.put("sendTemperature", sendTemperature);
        }
        if (maxToolRounds != null) {
            out.put("maxToolRounds", maxToolRounds);
        }
        if (imageInput != null) {
            out.put("imageInput", imageInput);
        }
        if (imageOutput != null) {
            out.put("imageOutput", imageOutput);
        }
        if (maxOutputTokens != null) {
            out.put("maxOutputTokens", maxOutputTokens);
        }
        if (maxContextWindow != null) {
            out.put("maxContextWindow", maxContextWindow);
        }
        if (!tools.isEmpty()) {
            out.put("tools", new LinkedHashMap<>(tools));
        }
        return out;
    }
}
