package de.aschoerk.assistant.tools;

import de.aschoerk.assistant.config.AppProperties;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.stereotype.Component;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Fetches a single web page and returns its readable text, so the model can verify a
 * search snippet instead of guessing from it.
 *
 * <p>The URL is chosen by the model, which makes this an SSRF surface. Every hop
 * (including redirects) is checked: only {@code http}/{@code https} is allowed, the
 * host is resolved and private / loopback / link-local / unique-local addresses are
 * refused, and the optional allow/deny lists narrow the reachable hosts further.
 * Redirects are followed manually so each target is validated again.</p>
 */
@Component
public class WebFetchTools {

    private static final Logger LOG = LoggerFactory.getLogger(WebFetchTools.class);

    private static final String USER_AGENT = "spring-local-ai-assistant/0.1 (+fetch tool)";
    private static final int MAX_REDIRECTS = 3;

    private final AppProperties props;

    public WebFetchTools(AppProperties props) {
        this.props = props;
    }

    @Tool(description = """
        Fetch a web page and return its readable text (HTML is converted to plain text). \
        Use this to verify facts from a search result instead of trusting the snippet: \
        pass a URL that came from webSearch or from the user. Only http/https pages are \
        supported; PDFs and binary files are refused. The text is truncated to a size \
        limit, so ask for a specific page rather than a whole site.""")
    public String fetchUrl(String url) {
        AppProperties.Fetch settings = props.getFetch();
        if (!settings.isEnabled()) {
            return "Fetch is disabled on the settings page.";
        }
        if (url == null || url.isBlank()) {
            return "Error: url must not be empty.";
        }

        URI current;
        try {
            current = new URI(url.trim());
        } catch (Exception e) {
            return "Error: not a valid URL: " + url;
        }

        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            Target target = resolve(current, settings);
            if (target.error() != null) {
                return target.error();
            }
            LOG.info("FETCH {} -> {}", current, target.ip().getHostAddress());
            try {
                FetchResponse response = send(current, target.ip(), settings);
                int status = response.status();

                if (status >= 300 && status < 400) {
                    String location = response.firstHeader("location");
                    if (location == null || location.isBlank()) {
                        return "Fetch failed: HTTP " + status + " without a Location header.";
                    }
                    current = current.resolve(location.trim());
                    continue;
                }
                if (status < 200 || status >= 300) {
                    return "Fetch failed: HTTP " + status + " for " + current;
                }

                String contentType = response.firstHeader("content-type");
                return extract(current, contentType == null ? "" : contentType, response.body(), settings);
            } catch (java.net.SocketTimeoutException e) {
                return "Fetch failed: " + current + " timed out after "
                    + settings.getTimeoutSeconds() + "s.";
            } catch (Exception e) {
                LOG.warn("Fetch of {} failed: {}", current, rootMessage(e));
                return "Fetch failed: " + current + " (" + rootMessage(e) + ").";
            }
        }
        return "Fetch failed: too many redirects (more than " + MAX_REDIRECTS + ").";
    }

    // ------------------------------------------------------------------ security

    /** Result of resolving and validating a URL: either a pinned IP or an error message. */
    record Target(InetAddress ip, String error) {
    }

    /** Returns an error message when the URL must not be fetched, else {@code null}. */
    String validateTarget(URI uri, AppProperties.Fetch settings) {
        return resolve(uri, settings).error();
    }

    /**
     * Resolves the host once and validates every address. The returned IP is the one the
     * connection must use, so the DNS answer cannot change between check and connect
     * (no TOCTOU / DNS-rebinding window).
     */
    Target resolve(URI uri, AppProperties.Fetch settings) {
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            return new Target(null, "Fetch refused: only http and https URLs are allowed.");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            return new Target(null, "Fetch refused: the URL has no host.");
        }
        String lowerHost = host.toLowerCase(Locale.ROOT);

        if (matchesList(lowerHost, settings.getDenylist())) {
            return new Target(null, "Fetch refused: " + host + " is on the deny list.");
        }
        if (!settings.getAllowlist().isBlank() && !matchesList(lowerHost, settings.getAllowlist())) {
            return new Target(null, "Fetch refused: " + host + " is not on the allow list.");
        }

        InetAddress[] addresses;
        try {
            addresses = InetAddress.getAllByName(host);
        } catch (Exception e) {
            return new Target(null, "Fetch failed: could not resolve host " + host + ".");
        }
        InetAddress chosen = null;
        for (InetAddress address : addresses) {
            if (isBlockedAddress(address)) {
                return new Target(null, "Fetch refused: " + host + " resolves to a private or local address ("
                    + address.getHostAddress() + ").");
            }
            if (chosen == null) {
                chosen = address;
            }
        }
        if (chosen == null) {
            return new Target(null, "Fetch failed: could not resolve host " + host + ".");
        }
        return new Target(chosen, null);
    }

    private static boolean isBlockedAddress(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress()
            || address.isLinkLocalAddress() || address.isSiteLocalAddress()
            || address.isMulticastAddress()) {
            return true;
        }
        byte[] raw = address.getAddress();
        if (raw.length == 16) {
            // fc00::/7 — IPv6 unique local addresses.
            if ((raw[0] & 0xFE) == 0xFC) {
                return true;
            }
            // 64:ff9b::/96 — NAT64 well-known prefix.
            if (raw[0] == 0x00 && raw[1] == 0x64 && raw[2] == (byte) 0xFF && raw[3] == (byte) 0x9B) {
                return true;
            }
            // ::ffff:0:0/96 — IPv4-mapped (Java usually returns an Inet4Address, but be safe).
            boolean mapped = true;
            for (int i = 0; i < 10; i++) {
                if (raw[i] != 0) {
                    mapped = false;
                    break;
                }
            }
            if (mapped && raw[10] == (byte) 0xFF && raw[11] == (byte) 0xFF) {
                return true;
            }
        }
        if (raw.length == 4) {
            int first = raw[0] & 0xFF;
            int second = raw[1] & 0xFF;
            // 0.0.0.0/8 — "this network".
            if (first == 0) {
                return true;
            }
            // 100.64.0.0/10 — carrier-grade NAT.
            if (first == 100 && second >= 64 && second <= 127) {
                return true;
            }
            // 198.18.0.0/15 — benchmarking.
            if (first == 198 && (second == 18 || second == 19)) {
                return true;
            }
        }
        return false;
    }

    /** True when the host equals a listed suffix or is a subdomain of it. */
    private static boolean matchesList(String host, String list) {
        if (list == null || list.isBlank()) {
            return false;
        }
        for (String entry : list.split(",")) {
            String suffix = entry.trim().toLowerCase(Locale.ROOT);
            if (suffix.startsWith(".")) {
                suffix = suffix.substring(1);
            }
            if (suffix.isEmpty()) {
                continue;
            }
            if (host.equals(suffix) || host.endsWith("." + suffix)) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------ transport

    /** A minimal HTTP response: status, headers and a size-limited body. */
    record FetchResponse(int status, Map<String, List<String>> headers, byte[] body) {
        String firstHeader(String name) {
            List<String> values = headers.get(name.toLowerCase(Locale.ROOT));
            return values == null || values.isEmpty() ? null : values.get(0);
        }
    }

    /**
     * Connects to the already-validated IP (never re-resolves the host) and speaks HTTP/1.1
     * directly, so the {@code Host} header and TLS SNI carry the original hostname while the
     * socket goes to the checked address. This closes the DNS-rebinding window.
     *
     * <p>Package-private so tests can stub the transport and exercise the redirect loop
     * without touching the network.</p>
     */
    FetchResponse send(URI uri, InetAddress ip, AppProperties.Fetch settings) throws IOException {
        boolean https = "https".equalsIgnoreCase(uri.getScheme());
        String host = uri.getHost();
        int port = uri.getPort() != -1 ? uri.getPort() : (https ? 443 : 80);
        String path = uri.getRawPath();
        if (path == null || path.isEmpty()) {
            path = "/";
        }
        if (uri.getRawQuery() != null) {
            path += "?" + uri.getRawQuery();
        }

        int timeoutMs = settings.getTimeoutSeconds() * 1000;
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(ip, port), timeoutMs);
            socket.setSoTimeout(timeoutMs);

            Socket channel = socket;
            if (https) {
                SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
                SSLSocket ssl = (SSLSocket) factory.createSocket(socket, host, port, true);
                SSLParameters params = ssl.getSSLParameters();
                params.setServerNames(List.of(new SNIHostName(host)));
                params.setEndpointIdentificationAlgorithm("HTTPS");
                ssl.setSSLParameters(params);
                ssl.startHandshake();
                channel = ssl;
            }

            String hostHeader = host + (port != (https ? 443 : 80) ? ":" + port : "");
            String request = "GET " + path + " HTTP/1.1\r\n"
                + "Host: " + hostHeader + "\r\n"
                + "User-Agent: " + USER_AGENT + "\r\n"
                + "Accept: text/html,application/xhtml+xml,text/plain,application/json;q=0.9,*/*;q=0.5\r\n"
                + "Accept-Encoding: identity\r\n"
                + "Connection: close\r\n\r\n";
            OutputStream out = channel.getOutputStream();
            out.write(request.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();

            InputStream in = new BufferedInputStream(channel.getInputStream());
            return readResponse(in, settings.getMaxBytes());
        } finally {
            socket.close();
        }
    }

    /** Package-private for tests: parses a raw HTTP/1.1 response (headers, chunked, gzip). */
    static FetchResponse readResponse(InputStream in, int maxBytes) throws IOException {
        String statusLine = readLine(in);
        if (statusLine == null || statusLine.isBlank()) {
            throw new IOException("empty response");
        }
        String[] parts = statusLine.split(" ", 3);
        int status;
        try {
            status = Integer.parseInt(parts[1].trim());
        } catch (Exception e) {
            throw new IOException("malformed status line: " + statusLine);
        }

        Map<String, List<String>> headers = new LinkedHashMap<>();
        String line;
        while ((line = readLine(in)) != null && !line.isEmpty()) {
            int colon = line.indexOf(':');
            if (colon > 0) {
                String name = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
                String value = line.substring(colon + 1).trim();
                headers.computeIfAbsent(name, k -> new ArrayList<>()).add(value);
            }
        }

        byte[] body;
        String transferEncoding = first(headers, "transfer-encoding");
        if (transferEncoding != null && transferEncoding.toLowerCase(Locale.ROOT).contains("chunked")) {
            body = readChunked(in, maxBytes);
        } else {
            String contentLength = first(headers, "content-length");
            if (contentLength != null) {
                long length;
                try {
                    length = Long.parseLong(contentLength.trim());
                } catch (NumberFormatException e) {
                    length = maxBytes;
                }
                body = readN(in, (int) Math.min(length, maxBytes));
            } else {
                body = readAll(in, maxBytes);
            }
        }

        String contentEncoding = first(headers, "content-encoding");
        if (contentEncoding != null && contentEncoding.toLowerCase(Locale.ROOT).contains("gzip")) {
            body = gunzip(body, maxBytes);
        }
        return new FetchResponse(status, headers, body);
    }

    private static String first(Map<String, List<String>> headers, String name) {
        List<String> values = headers.get(name);
        return values == null || values.isEmpty() ? null : values.get(0);
    }

    /** Reads one CRLF-terminated line as ISO-8859-1 (HTTP header encoding). */
    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') {
                break;
            }
            if (b != '\r') {
                line.write(b);
            }
        }
        if (b == -1 && line.size() == 0) {
            return null;
        }
        return line.toString(StandardCharsets.ISO_8859_1);
    }

    private static byte[] readChunked(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        while (out.size() < maxBytes) {
            String sizeLine = readLine(in);
            if (sizeLine == null) {
                break;
            }
            int semicolon = sizeLine.indexOf(';');
            String hex = (semicolon >= 0 ? sizeLine.substring(0, semicolon) : sizeLine).trim();
            int size;
            try {
                size = Integer.parseInt(hex, 16);
            } catch (NumberFormatException e) {
                break;
            }
            if (size == 0) {
                break;
            }
            byte[] chunk = readN(in, Math.min(size, maxBytes - out.size()));
            out.write(chunk);
            readLine(in); // trailing CRLF after the chunk
        }
        return out.toByteArray();
    }

    private static byte[] readN(InputStream in, int length) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int remaining = length;
        while (remaining > 0) {
            int read = in.read(buffer, 0, Math.min(buffer.length, remaining));
            if (read == -1) {
                break;
            }
            out.write(buffer, 0, read);
            remaining -= read;
        }
        return out.toByteArray();
    }

    private static byte[] readAll(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int read;
        while (out.size() < maxBytes && (read = in.read(buffer)) != -1) {
            out.write(buffer, 0, Math.min(read, maxBytes - out.size()));
        }
        return out.toByteArray();
    }

    private static byte[] gunzip(byte[] data, int maxBytes) throws IOException {
        try (GZIPInputStream gz = new GZIPInputStream(new ByteArrayInputStream(data))) {
            return readAll(gz, maxBytes);
        }
    }

    // ------------------------------------------------------------------ extraction

    String extract(URI uri, String contentType, byte[] body, AppProperties.Fetch settings) {
        String type = contentType == null ? "" : contentType.toLowerCase(Locale.ROOT);
        Charset charset = charsetOf(contentType);
        String text;

        if (type.contains("text/html") || type.contains("application/xhtml")) {
            Document doc = Jsoup.parse(new String(body, charset), uri.toString());
            doc.select("script, style, noscript, nav, footer, header, aside, form, svg").remove();
            Element main = doc.selectFirst("main, article");
            text = (main != null ? main : doc.body() != null ? doc.body() : doc).text();
        } else if (type.contains("text/plain") || type.contains("application/json")
            || type.contains("application/xml") || type.contains("text/xml")
            || type.contains("text/csv") || type.contains("text/markdown")) {
            text = new String(body, charset);
        } else if (type.isBlank()) {
            // No content type: assume text, but do not try to parse binary.
            text = new String(body, charset);
        } else {
            return "Fetch refused: unsupported content type '" + contentType
                + "' (only HTML and text pages are supported).";
        }

        String cleaned = text.replaceAll("[ \\t\\x0B\\f\\r]+", " ")
            .replaceAll("\\n{3,}", "\n\n")
            .trim();
        if (cleaned.isEmpty()) {
            return "Fetched " + uri + " but the page contained no readable text.";
        }
        int max = settings.getMaxChars();
        String truncated = cleaned.length() <= max ? cleaned : cleaned.substring(0, max) + "\n…[truncated]";
        return "Content of " + uri + " (" + cleaned.length() + " chars):\n\n" + truncated;
    }

    private static Charset charsetOf(String contentType) {
        if (contentType != null) {
            for (String part : contentType.split(";")) {
                String trimmed = part.trim();
                if (trimmed.toLowerCase(Locale.ROOT).startsWith("charset=")) {
                    String name = trimmed.substring("charset=".length()).replace("\"", "").trim();
                    try {
                        return Charset.forName(name);
                    } catch (Exception ignored) {
                        // fall through to UTF-8
                    }
                }
            }
        }
        return StandardCharsets.UTF_8;
    }

    private static String rootMessage(Throwable t) {
        Throwable root = t;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        String message = root.getMessage();
        return root.getClass().getSimpleName() + (message == null ? "" : ": " + message);
    }
}
