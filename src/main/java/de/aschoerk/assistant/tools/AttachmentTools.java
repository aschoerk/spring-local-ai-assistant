package de.aschoerk.assistant.tools;

import de.aschoerk.assistant.config.AppProperties;
import de.aschoerk.assistant.history.AttachmentEntity;
import de.aschoerk.assistant.history.AttachmentService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.List;
import java.util.Optional;

/**
 * Tools that let the model work with the files the user attached to the chat.
 *
 * <p>The model can list the attachments of the current conversation, read the text of
 * one, and convert a file it cannot read directly (PDF, Office document, image) to text
 * with the local converters in {@link AttachmentConverter}. The conversation is taken
 * from {@link ToolInvocationContext}, so the model never has to know its id.</p>
 */
@Component
public class AttachmentTools {

    private static final Logger LOG = LoggerFactory.getLogger(AttachmentTools.class);

    /** Characters of converted text returned to the model per call. */
    private static final int MAX_TEXT_CHARS = 100_000;

    private final AttachmentService attachments;
    private final AttachmentConverter converter;
    private final AppProperties props;

    public AttachmentTools(AttachmentService attachments, AttachmentConverter converter,
                           AppProperties props) {
        this.attachments = attachments;
        this.converter = converter;
        this.props = props;
    }

    @Tool(description = """
        List the files the user attached to this conversation. Returns one line per \
        attachment with its id, file name, MIME type and size. Use the id with \
        readAttachment or convertAttachment to look at the contents.""")
    public String listAttachments() {
        String conversationId = ToolInvocationContext.conversationId();
        if (conversationId == null || conversationId.isBlank()) {
            return "No conversation is active, so there are no attachments to list.";
        }
        List<java.util.Map<String, Object>> found = attachments.forConversation(conversationId);
        if (found.isEmpty()) {
            return "This conversation has no attachments.";
        }
        StringBuilder out = new StringBuilder("Attachments in this conversation:\n");
        for (java.util.Map<String, Object> a : found) {
            out.append("- id=").append(a.get("id"))
                .append(" | ").append(a.get("filename"))
                .append(" | ").append(a.get("mimeType"))
                .append(" | ").append(a.get("sizeBytes")).append(" bytes")
                .append(Boolean.TRUE.equals(a.get("hasText")) ? " | text available" : "")
                .append('\n');
        }
        return out.toString();
    }

    @Tool(description = """
        Read the text of an attachment by its id. Text-like files (txt, md, csv, json, \
        source code, …) are returned directly. For PDFs, Office documents and images use \
        convertAttachment instead, which extracts their text.""")
    public String readAttachment(String id) {
        Optional<AttachmentEntity> found = attachments.find(id);
        if (found.isEmpty()) {
            return "No attachment with id '" + id + "'.";
        }
        AttachmentEntity a = found.get();
        if (a.getExtractedText() != null && !a.getExtractedText().isBlank()) {
            return header(a) + truncate(a.getExtractedText());
        }
        return header(a) + "This file has no stored text (it is binary). "
            + "Use convertAttachment with this id to extract its text.";
    }

    @Tool(description = """
        Convert an attachment to text so you can read it. Works for PDFs (pdftotext), \
        images (OCR via tesseract), Office documents (libreoffice) and other documents \
        (pandoc). Pass the attachment id; optionally pass a format hint such as pdf, \
        image, office or document. Returns the extracted text, or an explanation when no \
        converter is installed.""")
    public String convertAttachment(String id, String format) {
        Optional<AttachmentEntity> found = attachments.find(id);
        if (found.isEmpty()) {
            return "No attachment with id '" + id + "'.";
        }
        AttachmentEntity a = found.get();
        AttachmentService.StoredFile file;
        try {
            file = attachments.read(id);
        } catch (IOException e) {
            return "Could not read attachment '" + a.getFilename() + "': " + e.getMessage();
        }
        if (file == null) {
            return "The stored bytes of attachment '" + a.getFilename() + "' are missing.";
        }

        AttachmentConverter.Conversion conversion =
            converter.convert(file.bytes(), a.getFilename(), a.getMimeType(), format);
        if (!conversion.ok()) {
            return "Could not convert '" + a.getFilename() + "': " + conversion.error();
        }
        LOG.info("Converted attachment {} with {}", a.getFilename(), conversion.tool());
        return header(a) + "Converted with " + conversion.tool() + ":\n\n"
            + truncate(conversion.text());
    }

    private static String header(AttachmentEntity a) {
        return "Attachment: " + a.getFilename() + " (" + a.getMimeType() + ", "
            + a.getSizeBytes() + " bytes)\n\n";
    }

    private String truncate(String text) {
        int max = Math.min(MAX_TEXT_CHARS, Math.max(1, props.getAttachments().getMaxTextChars()));
        if (text == null) {
            return "";
        }
        if (text.length() <= max) {
            return text;
        }
        return text.substring(0, max) + "\n… (truncated at " + max + " characters)";
    }
}
