package de.aschoerk.assistant.history;

import de.aschoerk.assistant.config.AppProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Stores files attached to chat messages: the bytes on disk, the metadata in the
 * chat database.
 *
 * <p>An upload is first stored unlinked (no conversation yet) so the browser can
 * upload while the user is still typing. When the message is sent, the ids are
 * passed to {@code /api/chat} and {@link #linkToMessage} ties them to the stored
 * message. Text-like files are decoded once and kept as {@code extractedText}, which
 * is what the model receives.</p>
 */
@Service
@SuppressWarnings("null")
public class AttachmentService {

    private static final Logger LOG = LoggerFactory.getLogger(AttachmentService.class);

    /** Extensions treated as text even when the browser sends no useful content type. */
    private static final Map<String, String> TEXT_TYPES = Map.ofEntries(
        Map.entry("txt", "text/plain"), Map.entry("md", "text/markdown"),
        Map.entry("markdown", "text/markdown"), Map.entry("csv", "text/csv"),
        Map.entry("tsv", "text/tab-separated-values"), Map.entry("json", "application/json"),
        Map.entry("yaml", "application/yaml"), Map.entry("yml", "application/yaml"),
        Map.entry("xml", "application/xml"), Map.entry("html", "text/html"),
        Map.entry("htm", "text/html"), Map.entry("css", "text/css"),
        Map.entry("js", "text/javascript"), Map.entry("ts", "text/typescript"),
        Map.entry("java", "text/x-java-source"), Map.entry("kt", "text/x-kotlin"),
        Map.entry("py", "text/x-python"), Map.entry("sh", "text/x-shellscript"),
        Map.entry("sql", "application/sql"), Map.entry("log", "text/plain"),
        Map.entry("properties", "text/plain"), Map.entry("ini", "text/plain"),
        Map.entry("toml", "text/plain"), Map.entry("svg", "image/svg+xml"));

    private final AttachmentRepository attachments;
    private final AppProperties props;

    public AttachmentService(AttachmentRepository attachments, AppProperties props) {
        this.attachments = attachments;
        this.props = props;
    }

    // ------------------------------------------------------------------ upload

    /**
     * Stores one uploaded file and returns its metadata view. The attachment is not
     * linked to a conversation yet; pass its id to {@code /api/chat} to attach it.
     */
    @Transactional
    public Map<String, Object> store(MultipartFile file) throws IOException {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("The uploaded file is empty.");
        }
        long max = props.getAttachments().getMaxFileBytes();
        if (file.getSize() > max) {
            throw new IllegalArgumentException("File is larger than the " + max + " byte limit.");
        }

        String filename = sanitizeFilename(file.getOriginalFilename());
        String mimeType = detectMimeType(filename, file.getContentType());
        byte[] bytes = file.getBytes();
        AttachmentEntity saved = storeBytes(filename, mimeType, bytes, null, null);
        LOG.info("Stored attachment {} ({} bytes, {})", filename, bytes.length, mimeType);
        return view(saved);
    }

    /**
     * Stores bytes the model produced (a generated image, an audio clip or a video) and
     * links them to the answer, so the UI can show or play them like any other
     * attachment. The size limit is the upload limit; oversized artifacts are skipped
     * with a log line instead of failing the whole answer.
     *
     * @return the stored attachment view, or {@code null} when it was too large
     */
    @Transactional
    public Map<String, Object> storeGenerated(String filename, String mimeType, byte[] bytes,
                                              String conversationId, Long messageId)
            throws IOException {
        if (bytes == null || bytes.length == 0) {
            return null;
        }
        long max = props.getAttachments().getMaxFileBytes();
        if (max > 0 && bytes.length > max) {
            LOG.warn("Skipping generated {} ({} bytes > {} byte limit)", mimeType, bytes.length, max);
            return null;
        }
        String name = sanitizeFilename(filename);
        AttachmentEntity saved = storeBytes(name, mimeType, bytes, conversationId, messageId);
        LOG.info("Stored generated {} ({} bytes, {})", name, bytes.length, mimeType);
        return view(saved);
    }

    /** Writes the bytes to disk and the metadata to the database. */
    private AttachmentEntity storeBytes(String filename, String mimeType, byte[] bytes,
                                        String conversationId, Long messageId) throws IOException {
        String sha256 = sha256(bytes);
        String id = UUID.randomUUID().toString();
        String storedPath = id + extensionSuffix(filename);
        Path dir = props.getAttachments().directory();
        Files.createDirectories(dir);
        Path target = dir.resolve(storedPath).normalize();
        if (!target.startsWith(dir)) {
            throw new IllegalArgumentException("Invalid file name.");
        }
        Files.write(target, bytes);

        String text = isTextual(mimeType) ? decodeText(bytes) : null;
        AttachmentEntity entity = new AttachmentEntity(
            id, conversationId, filename, mimeType, bytes.length, sha256, storedPath, text,
            Instant.now());
        entity.setMessageId(messageId);
        return attachments.save(entity);
    }

    // ------------------------------------------------------------------ linking

    /**
     * Ties the given attachment ids to a conversation and (when known) a message.
     * Unknown ids are ignored. Returns the number of attachments linked.
     */
    @Transactional
    public int linkToMessage(List<String> ids, String conversationId, Long messageId) {
        if (ids == null || ids.isEmpty()) {
            return 0;
        }
        int linked = 0;
        for (AttachmentEntity a : attachments.findByIdIn(ids)) {
            a.setConversationId(conversationId);
            a.setMessageId(messageId);
            attachments.save(a);
            linked++;
        }
        return linked;
    }

    /** Ties the given attachment ids to a conversation only (used before the message id exists). */
    @Transactional
    public int linkToConversation(List<String> ids, String conversationId) {
        return linkToMessage(ids, conversationId, null);
    }

    // ------------------------------------------------------------------ queries

    @Transactional(readOnly = true)
    public List<Map<String, Object>> forConversation(String conversationId) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (AttachmentEntity a : attachments.findByConversationIdOrderByCreatedAtAsc(conversationId)) {
            result.add(view(a));
        }
        return result;
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> forMessage(Long messageId) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (AttachmentEntity a : attachments.findByMessageIdOrderByCreatedAtAsc(messageId)) {
            result.add(view(a));
        }
        return result;
    }

    /** Attachments of a message reduced to what the model needs. */
    @Transactional(readOnly = true)
    public List<AttachmentText> textsForMessage(Long messageId) {
        List<AttachmentText> result = new ArrayList<>();
        for (AttachmentEntity a : attachments.findByMessageIdOrderByCreatedAtAsc(messageId)) {
            result.add(new AttachmentText(a.getFilename(), a.getMimeType(), a.getExtractedText()));
        }
        return result;
    }

    /**
     * Image attachments of a message, base64-encoded so they can be sent to a
     * multimodal model as {@code input_image} parts. Images larger than
     * {@code app.attachments.max-image-bytes} are skipped (the model is told so).
     */
    @Transactional(readOnly = true)
    public List<AttachmentImage> imagesForMessage(Long messageId) {
        List<AttachmentImage> result = new ArrayList<>();
        if (messageId == null) {
            return result;
        }
        long max = props.getAttachments().getMaxImageBytes();
        Path dir = props.getAttachments().directory();
        for (AttachmentEntity a : attachments.findByMessageIdOrderByCreatedAtAsc(messageId)) {
            if (!isImage(a.getMimeType())) {
                continue;
            }
            if (max > 0 && a.getSizeBytes() > max) {
                LOG.info("Skipping image attachment {} ({} bytes > {} byte limit)",
                    a.getFilename(), a.getSizeBytes(), max);
                continue;
            }
            Path file = dir.resolve(a.getStoredPath()).normalize();
            if (!file.startsWith(dir) || !Files.isRegularFile(file)) {
                continue;
            }
            try {
                result.add(new AttachmentImage(a.getFilename(), a.getMimeType(),
                    Base64.getEncoder().encodeToString(Files.readAllBytes(file))));
            } catch (IOException e) {
                LOG.warn("Could not read image attachment {}: {}", a.getFilename(), e.getMessage());
            }
        }
        return result;
    }

    /** True for MIME types a multimodal model can accept as an image. */
    public static boolean isImage(String mimeType) {
        if (mimeType == null) {
            return false;
        }
        String m = mimeType.toLowerCase(Locale.ROOT);
        return m.equals("image/png") || m.equals("image/jpeg") || m.equals("image/jpg")
            || m.equals("image/gif") || m.equals("image/webp");
    }

    /** The stored bytes of an attachment, or {@code null} when the id is unknown. */
    @Transactional(readOnly = true)
    public StoredFile read(String id) throws IOException {
        Optional<AttachmentEntity> found = attachments.findById(id);
        if (found.isEmpty()) {
            return null;
        }
        AttachmentEntity a = found.get();
        Path dir = props.getAttachments().directory();
        Path file = dir.resolve(a.getStoredPath()).normalize();
        if (!file.startsWith(dir) || !Files.isRegularFile(file)) {
            return null;
        }
        return new StoredFile(a.getFilename(), a.getMimeType(), Files.readAllBytes(file));
    }

    @Transactional(readOnly = true)
    public Optional<AttachmentEntity> find(String id) {
        return attachments.findById(id);
    }

    /** Removes the metadata and the bytes of every attachment of one message. */
    @Transactional
    public void deleteForMessage(Long messageId) {
        if (messageId == null) {
            return;
        }
        List<AttachmentEntity> stored = attachments.findByMessageIdOrderByCreatedAtAsc(messageId);
        Path dir = props.getAttachments().directory();
        for (AttachmentEntity a : stored) {
            deleteFile(dir, a);
        }
        attachments.deleteByMessageId(messageId);
    }

    /** Removes the metadata and the bytes of every attachment of a conversation. */
    @Transactional
    public void deleteForConversation(String conversationId) {
        List<AttachmentEntity> stored = attachments.findByConversationIdOrderByCreatedAtAsc(conversationId);
        Path dir = props.getAttachments().directory();
        for (AttachmentEntity a : stored) {
            deleteFile(dir, a);
        }
        attachments.deleteByConversationId(conversationId);
    }

    /** Removes one attachment (metadata and bytes). Returns false when the id is unknown. */
    @Transactional
    public boolean delete(String id) {
        Optional<AttachmentEntity> found = attachments.findById(id);
        if (found.isEmpty()) {
            return false;
        }
        deleteFile(props.getAttachments().directory(), found.get());
        attachments.delete(found.get());
        return true;
    }

    private static void deleteFile(Path dir, AttachmentEntity a) {
        try {
            Files.deleteIfExists(dir.resolve(a.getStoredPath()).normalize());
        } catch (IOException e) {
            LOG.warn("Could not delete attachment file {}: {}", a.getStoredPath(), e.getMessage());
        }
    }

    // ------------------------------------------------------------------ helpers

    /** One attachment as the UI sees it. */
    public static Map<String, Object> view(AttachmentEntity a) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", a.getId());
        view.put("filename", a.getFilename());
        view.put("mimeType", a.getMimeType());
        view.put("sizeBytes", a.getSizeBytes());
        view.put("messageId", a.getMessageId());
        view.put("createdAt", a.getCreatedAt());
        view.put("hasText", a.getExtractedText() != null && !a.getExtractedText().isBlank());
        view.put("url", "/api/attachments/" + a.getId());
        return view;
    }

    /** Text of one attachment, as handed to the model. */
    public record AttachmentText(String filename, String mimeType, String text) {
    }

    /** One image attachment, base64-encoded for a multimodal model. */
    public record AttachmentImage(String filename, String mimeType, String base64) {
    }

    /** Bytes of one attachment, for the download endpoint. */
    public record StoredFile(String filename, String mimeType, byte[] bytes) {
    }

    /** Keeps only the base name and strips characters that are unsafe in a path. */
    static String sanitizeFilename(String raw) {
        String name = raw == null ? "" : raw.strip();
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        name = name.replaceAll("[\\p{Cntrl}]", "").strip();
        if (name.isEmpty()) {
            name = "attachment";
        }
        return name.length() <= 400 ? name : name.substring(name.length() - 400);
    }

    /** Lower-case extension including the dot, or an empty string. */
    static String extensionSuffix(String filename) {
        int dot = filename.lastIndexOf('.');
        if (dot < 0 || dot == filename.length() - 1) {
            return "";
        }
        String ext = filename.substring(dot).toLowerCase(Locale.ROOT);
        return ext.matches("\\.[a-z0-9]{1,10}") ? ext : "";
    }

    /**
     * The declared content type when it is specific, otherwise one derived from the
     * extension, otherwise {@code application/octet-stream}.
     */
    static String detectMimeType(String filename, String declared) {
        if (declared != null && !declared.isBlank()
                && !"application/octet-stream".equalsIgnoreCase(declared.trim())) {
            return declared.trim().toLowerCase(Locale.ROOT);
        }
        String ext = extensionSuffix(filename);
        if (!ext.isEmpty()) {
            String byExt = TEXT_TYPES.get(ext.substring(1));
            if (byExt != null) {
                return byExt;
            }
        }
        return "application/octet-stream";
    }

    /** True for MIME types whose bytes can be decoded as UTF-8 text. */
    static boolean isTextual(String mimeType) {
        if (mimeType == null) {
            return false;
        }
        String m = mimeType.toLowerCase(Locale.ROOT);
        return m.startsWith("text/")
            || m.contains("json") || m.contains("xml") || m.contains("yaml")
            || m.contains("javascript") || m.contains("sql") || m.contains("csv")
            || m.contains("x-sh") || m.contains("x-java") || m.contains("x-python")
            || m.contains("x-kotlin") || m.contains("toml") || m.contains("properties");
    }

    /** Decodes bytes as UTF-8, capped at {@code app.attachments.max-text-chars}. */
    private String decodeText(byte[] bytes) {
        String text = new String(bytes, StandardCharsets.UTF_8);
        int max = props.getAttachments().getMaxTextChars();
        if (max > 0 && text.length() > max) {
            return text.substring(0, max) + "\n… (truncated)";
        }
        return text;
    }

    static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            return null;
        }
    }
}
