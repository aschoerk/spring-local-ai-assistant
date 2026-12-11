package de.aschoerk.assistant.service;

import java.util.UUID;

/** A tool call whose name/arguments may arrive split over several chunks. */
final class ToolCallDraft {

    String id = "";
    String name = "";
    final StringBuilder arguments = new StringBuilder();

    /** Replaces the accumulated fragments with the complete argument string. */
    void setArguments(String complete) {
        arguments.setLength(0);
        arguments.append(complete);
    }

    String resolvedId() {
        if (id.isBlank()) {
            id = "call_" + UUID.randomUUID();
        }
        return id;
    }
}
