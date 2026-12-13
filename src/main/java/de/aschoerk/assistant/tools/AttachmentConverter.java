package de.aschoerk.assistant.tools;

import de.aschoerk.assistant.config.AppProperties;
import org.jsoup.Jsoup;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * Converts an attachment's bytes into readable text so the model can "view" files it
 * cannot read directly (PDF, Office documents, images, …).
 *
 * <p>Conversion uses the command-line tools that are installed on the machine
 * ({@code pdftotext}, {@code pandoc}, {@code libreoffice}, {@code tesseract}). Each tool
 * is invoked directly with an argument array — never through a shell — inside a private
 * temporary directory, with a timeout. When no suitable tool is installed the converter
 * reports what is missing instead of failing silently.</p>
 */
@Component
public class AttachmentConverter {

    private static final Logger LOG = LoggerFactory.getLogger(AttachmentConverter.class);

    /** Upper bound for one conversion; office suites can be slow on first start. */
    private static final int CONVERT_TIMEOUT_SECONDS = 120;

    private final AppProperties props;

    public AttachmentConverter(AppProperties props) {
        this.props = props;
    }

    /** The text of a converted attachment, or an error message explaining why it failed. */
    public record Conversion(String text, String tool, String error) {
        public boolean ok() {
            return error == null;
        }
    }

    /**
     * Converts {@code bytes} to text. {@code format} is an optional hint
     * ({@code text}, {@code pdf}, {@code docx}, {@code image}, …); when blank it is
     * derived from the MIME type and file name.
     */
    public Conversion convert(byte[] bytes, String filename, String mimeType, String format) {
        String kind = normalizeKind(format, filename, mimeType);
        try {
            return switch (kind) {
                case "text" -> new Conversion(decode(bytes), "builtin", null);
                case "html" -> new Conversion(htmlToText(bytes), "jsoup", null);
                case "pdf" -> runPdfToText(bytes, filename);
                case "image" -> runOcr(bytes, filename);
                case "office" -> runLibreOffice(bytes, filename);
                case "document" -> runPandoc(bytes, filename);
                default -> new Conversion(null, null,
                    "No converter for '" + kind + "'. Supported: text, html, pdf, image (OCR), "
                        + "office (docx/xlsx/pptx/odt), document (epub/rtf/doc).");
            };
        } catch (IOException e) {
            return new Conversion(null, null, "Conversion failed: " + e.getMessage());
        }
    }

    /** True when a converter for this kind is available on the machine. */
    public boolean canConvert(String filename, String mimeType) {
        String kind = normalizeKind(null, filename, mimeType);
        return switch (kind) {
            case "text", "html" -> true;
            case "pdf" -> hasCommand("pdftotext");
            case "image" -> hasCommand("tesseract");
            case "office" -> hasCommand("libreoffice") || hasCommand("soffice");
            case "document" -> hasCommand("pandoc");
            default -> false;
        };
    }

    // ------------------------------------------------------------------ kinds

    /** Maps a format hint, MIME type and file name to one of the converter kinds. */
    static String normalizeKind(String format, String filename, String mimeType) {
        String hint = format == null ? "" : format.trim().toLowerCase(Locale.ROOT);
        if (!hint.isEmpty()) {
            return switch (hint) {
                case "txt", "text", "md", "markdown", "csv", "json", "xml", "yaml", "yml", "log" -> "text";
                case "html", "htm" -> "html";
                case "pdf" -> "pdf";
                case "png", "jpg", "jpeg", "gif", "bmp", "tiff", "tif", "webp", "image" -> "image";
                case "docx", "xlsx", "pptx", "odt", "ods", "odp", "office" -> "office";
                case "doc", "rtf", "epub", "document" -> "document";
                default -> hint;
            };
        }
        String mime = mimeType == null ? "" : mimeType.toLowerCase(Locale.ROOT);
        String ext = extension(filename);
        if (mime.startsWith("image/")) {
            return "image";
        }
        if (mime.contains("pdf") || "pdf".equals(ext)) {
            return "pdf";
        }
        if (mime.contains("html") || "html".equals(ext) || "htm".equals(ext)) {
            return "html";
        }
        if (mime.contains("wordprocessingml") || mime.contains("spreadsheetml")
                || mime.contains("presentationml") || mime.contains("opendocument")
                || List.of("docx", "xlsx", "pptx", "odt", "ods", "odp").contains(ext)) {
            return "office";
        }
        if (List.of("doc", "rtf", "epub").contains(ext)) {
            return "document";
        }
        if (mime.startsWith("text/") || mime.contains("json") || mime.contains("xml")
                || mime.contains("yaml") || mime.contains("javascript") || mime.contains("sql")) {
            return "text";
        }
        return "unknown";
    }

    private static String extension(String filename) {
        if (filename == null) {
            return "";
        }
        int dot = filename.lastIndexOf('.');
        return dot < 0 ? "" : filename.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    // ------------------------------------------------------------------ converters

    private static String decode(byte[] bytes) {
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static String htmlToText(byte[] bytes) {
        return Jsoup.parse(new String(bytes, StandardCharsets.UTF_8)).text();
    }

    private Conversion runPdfToText(byte[] bytes, String filename) throws IOException {
        if (!hasCommand("pdftotext")) {
            return new Conversion(null, null,
                "pdftotext is not installed (package poppler-utils), so PDFs cannot be read.");
        }
        return runInTempDir(bytes, filename, "pdf", dir -> {
            Path in = dir.resolve("input.pdf");
            Path out = dir.resolve("output.txt");
            List<String> cmd = List.of("pdftotext", "-layout", in.toString(), out.toString());
            ProcessResult r = run(cmd, dir);
            if (r.exitCode() != 0) {
                return new Conversion(null, "pdftotext", "pdftotext failed: " + r.output());
            }
            return new Conversion(Files.readString(out), "pdftotext", null);
        });
    }

    private Conversion runOcr(byte[] bytes, String filename) throws IOException {
        if (!hasCommand("tesseract")) {
            return new Conversion(null, null,
                "tesseract is not installed, so images cannot be OCR'd.");
        }
        return runInTempDir(bytes, filename, "img", dir -> {
            Path in = dir.resolve("input" + suffix(filename));
            Path out = dir.resolve("output");
            List<String> cmd = List.of("tesseract", in.toString(), out.toString());
            ProcessResult r = run(cmd, dir);
            if (r.exitCode() != 0) {
                return new Conversion(null, "tesseract", "tesseract failed: " + r.output());
            }
            Path txt = dir.resolve("output.txt");
            return new Conversion(Files.readString(txt), "tesseract", null);
        });
    }

    private Conversion runLibreOffice(byte[] bytes, String filename) throws IOException {
        String binary = hasCommand("libreoffice") ? "libreoffice"
            : hasCommand("soffice") ? "soffice" : null;
        if (binary == null) {
            return new Conversion(null, null,
                "libreoffice is not installed, so Office documents cannot be converted.");
        }
        return runInTempDir(bytes, filename, "office", dir -> {
            Path in = dir.resolve("input" + suffix(filename));
            List<String> cmd = List.of(binary, "--headless", "--convert-to", "txt:Text",
                "--outdir", dir.toString(), in.toString());
            ProcessResult r = run(cmd, dir);
            Path txt = dir.resolve("input.txt");
            if (!Files.isRegularFile(txt)) {
                return new Conversion(null, binary,
                    "libreoffice produced no text (" + r.output() + ")");
            }
            return new Conversion(Files.readString(txt), binary, null);
        });
    }

    private Conversion runPandoc(byte[] bytes, String filename) throws IOException {
        if (!hasCommand("pandoc")) {
            return new Conversion(null, null,
                "pandoc is not installed, so this document type cannot be converted.");
        }
        return runInTempDir(bytes, filename, "doc", dir -> {
            Path in = dir.resolve("input" + suffix(filename));
            List<String> cmd = List.of("pandoc", in.toString(), "-t", "plain");
            ProcessResult r = run(cmd, dir);
            if (r.exitCode() != 0) {
                return new Conversion(null, "pandoc", "pandoc failed: " + r.output());
            }
            return new Conversion(r.output(), "pandoc", null);
        });
    }

    // ------------------------------------------------------------------ process helpers

    private interface TempDirAction {
        Conversion run(Path dir) throws IOException;
    }

    /** Writes the bytes into a fresh temp dir, runs the action, then deletes the dir. */
    private Conversion runInTempDir(byte[] bytes, String filename, String prefix,
                                    TempDirAction action) throws IOException {
        Path dir = Files.createTempDirectory("attachment-" + prefix + "-");
        try {
            Path in = dir.resolve("input" + suffix(filename));
            Files.write(in, bytes);
            return action.run(dir);
        } finally {
            deleteRecursively(dir);
        }
    }

    private record ProcessResult(int exitCode, String output) {
    }

    /** Runs a command without a shell, capturing stdout+stderr, with a timeout. */
    private ProcessResult run(List<String> command, Path workDir) throws IOException {
        ProcessBuilder pb = new ProcessBuilder(command).directory(workDir.toFile());
        pb.redirectErrorStream(true);
        Process process = pb.start();
        String output;
        try (var in = process.getInputStream()) {
            output = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        try {
            if (!process.waitFor(CONVERT_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return new ProcessResult(-1, "timed out after " + CONVERT_TIMEOUT_SECONDS + "s");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            return new ProcessResult(-1, "interrupted");
        }
        return new ProcessResult(process.exitValue(), output.strip());
    }

    /** True when {@code command} is on the PATH. */
    static boolean hasCommand(String command) {
        String path = System.getenv("PATH");
        if (path == null) {
            return false;
        }
        for (String dir : path.split(java.io.File.pathSeparator)) {
            if (dir.isBlank()) {
                continue;
            }
            Path candidate = Path.of(dir, command);
            if (Files.isExecutable(candidate)) {
                return true;
            }
        }
        return false;
    }

    private static String suffix(String filename) {
        String ext = extension(filename);
        return ext.isEmpty() ? "" : "." + ext;
    }

    private static void deleteRecursively(Path dir) {
        try (var walk = Files.walk(dir)) {
            List<Path> paths = new ArrayList<>(walk.toList());
            for (int i = paths.size() - 1; i >= 0; i--) {
                try {
                    Files.deleteIfExists(paths.get(i));
                } catch (IOException e) {
                    LOG.debug("Could not delete temp file {}: {}", paths.get(i), e.getMessage());
                }
            }
        } catch (IOException e) {
            LOG.debug("Could not clean up temp dir {}: {}", dir, e.getMessage());
        }
    }
}
