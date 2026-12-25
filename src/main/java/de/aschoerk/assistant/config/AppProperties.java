package de.aschoerk.assistant.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

@Component
@ConfigurationProperties(prefix = "app")
public class AppProperties {
    private String allowedBasePath = "/home/llmuser/shared";

    /** Master switch for the shell tool. Keep this off on machines you do not fully trust. */
    private boolean shellEnabled = true;
    /** Maximum runtime of a single shell command before it is killed. */
    private int shellTimeoutSeconds = 60;
    /** Maximum characters of stdout/stderr returned to the LLM. */
    private int shellMaxOutputChars = 20_000;

    /**
     * Maximum runtime of a single {@code runMaven} build. A Maven build is far slower
     * than a shell command, so it gets its own limit instead of the shell timeout.
     */
    private int mavenTimeoutSeconds = 600;

    /**
     * Maximum runtime of a single {@code runPlaywright} run. A browser test suite is
     * slower than a shell command, so it gets its own limit like Maven does.
     */
    private int playwrightTimeoutSeconds = 300;

    /**
     * Maximum runtime of a single {@code runAngular} action. An Angular install or build
     * is slower than a shell command, and {@code serve} runs until it is killed.
     */
    private int angularTimeoutSeconds = 600;

    /**
     * Command prefixes that may run <em>without</em> the timeout, e.g. {@code mvn test}.
     * Entries are single command prefixes (command name plus optional parameters), never
     * complete command lines and never carrying a shell operator. They are edited on the
     * settings page and persisted to {@code tool-settings.json}; the session-only
     * allowlist lives in {@code ShellApprovalService} and is not persisted.
     */
    private List<String> shellAllowlist = new ArrayList<>();

    /**
     * Command prefixes that must <em>always</em> be asked about, even when an allowlist
     * entry would otherwise let them run without the timeout. Checked before the
     * allowlists, so a broad entry such as {@code git} does not silently cover
     * {@code git push} when {@code git push} is listed here. Edited on the settings page
     * and persisted to {@code tool-settings.json}.
     */
    private List<String> shellAlwaysAsk = new ArrayList<>();

    /**
     * How long a shell command waits for the user to answer the "run without timeout?"
     * question. Without an answer the command runs with the normal timeout.
     */
    private int shellApprovalTimeoutSeconds = 120;

    /**
     * Maximum number of model rounds (tool calls included) per answer. When the limit is
     * reached the tools are withheld and the model is asked once more to summarize what
     * it found. Editable on the settings page.
     */
    private int maxToolRounds = 12;

    /**
     * How many extra rounds are offered when the round limit is reached and the chat UI
     * asks whether the model may keep calling tools. {@code 0} (the default) offers the
     * configured {@link #maxToolRounds} instead, so the dialog follows the setting on the
     * settings page; a positive value overrides it.
     */
    private int roundLimitExtraRounds = 0;

    /**
     * How long the round-limit question waits for an answer. Without an answer the tools
     * are withheld and the model is asked for a summary.
     */
    private int roundLimitTimeoutSeconds = 120;

    /**
     * How long the loop-notice question waits for an answer. Without an answer the model
     * is not told that its reasoning repeated itself.
     */
    private int loopNoticeTimeoutSeconds = 120;

    /**
     * Directory that holds the settings files (and usually the chat database and the
     * logs). The file and shell tools can neither read nor write it, so the API key in
     * {@code ai-settings.json} never reaches the model.
     *
     * <p>Empty protects only the settings files themselves, which is enough for a
     * checkout where they sit next to the sources. Set it to the run directory
     * ({@code just run-as}, Docker) to hide the whole directory. The literal value
     * {@code off} disables the protection.</p>
     */
    private String configDir = "";

    /**
     * Run shell commands inside a bubblewrap sandbox that masks the protected paths.
     * Only effective when {@code bwrap} is installed and usable.
     */
    private boolean shellSandbox = true;

    /**
     * Let sandboxed processes reach the network. Off means the sandbox gets its own
     * network namespace, so a tool call cannot fetch or upload anything. Turn it on when
     * the model needs to reach a package registry or a local service.
     */
    private boolean sandboxNetwork = true;

    /**
     * Size limit in megabytes for each tmpfs the sandbox mounts ({@code /tmp},
     * {@code /dev/shm}, {@code $HOME}). Zero means no limit. The tmpfs lives in RAM, so
     * an unbounded one lets a single tool call fill the machine's memory.
     */
    private int sandboxTmpfsMb = 512;

    /**
     * Bearer token that clients must send as {@code Authorization: Bearer <token>} on
     * every {@code /api/*} request. Empty or blank disables the check, so existing
     * setups keep working unchanged.
     */
    private String apiToken = "";

    /** File the settings page writes the tool/search settings to. */
    private String toolsSettingsFile = "tool-settings.json";

    /**
     * Name of the machine this server runs on, used to pick the per-host settings file.
     * Empty means "use the host name". Set it explicitly where the host name is not
     * stable or not meaningful — inside a container it is the random container id, so
     * {@code docker-compose.yml} sets {@code HOST_ID=docker}.
     */
    private String hostId = "";

    /**
     * File the machine-dependent settings are written to. Empty derives
     * {@code host-settings.<hostId>.json} next to {@link #toolsSettingsFile}; a
     * {@code {host}} placeholder in a configured name is replaced by the host id.
     */
    private String hostSettingsFile = "";

    /**
     * Optional Markdown file whose contents are appended to the system prompt. It is
     * resolved against {@link #configDirectory()} when that is set, otherwise against
     * the working directory. A missing file is ignored.
     */
    private String personaFile = "persona.md";

    /** Character cap for the persona file; longer files are truncated. */
    private int personaMaxChars = 2000;

    /**
     * File that holds the generated API token. It is resolved against
     * {@link #configDirectory()} when that is set, otherwise against the working
     * directory. When {@link #apiToken} is blank and the file does not exist yet, a
     * random token is generated and written here once.
     */
    private String apiTokenFile = "api-token";

    private final Ai ai = new Ai();
    private final Search search = new Search();
    private final Fetch fetch = new Fetch();
    private final ChatHistory chatHistory = new ChatHistory();
    private final Attachments attachments = new Attachments();
    private final Changes changes = new Changes();

    public String getAllowedBasePath() { return allowedBasePath; }
    public void setAllowedBasePath(String allowedBasePath) { this.allowedBasePath = allowedBasePath; }
    public boolean isShellEnabled() { return shellEnabled; }
    public void setShellEnabled(boolean shellEnabled) { this.shellEnabled = shellEnabled; }
    public int getShellTimeoutSeconds() { return shellTimeoutSeconds; }
    public void setShellTimeoutSeconds(int shellTimeoutSeconds) { this.shellTimeoutSeconds = shellTimeoutSeconds; }
    public int getShellMaxOutputChars() { return shellMaxOutputChars; }
    public void setShellMaxOutputChars(int shellMaxOutputChars) { this.shellMaxOutputChars = shellMaxOutputChars; }
    public int getMavenTimeoutSeconds() { return mavenTimeoutSeconds; }
    public void setMavenTimeoutSeconds(int mavenTimeoutSeconds) { this.mavenTimeoutSeconds = mavenTimeoutSeconds; }
    public int getPlaywrightTimeoutSeconds() { return playwrightTimeoutSeconds; }
    public void setPlaywrightTimeoutSeconds(int playwrightTimeoutSeconds) { this.playwrightTimeoutSeconds = playwrightTimeoutSeconds; }
    public int getAngularTimeoutSeconds() { return angularTimeoutSeconds; }
    public void setAngularTimeoutSeconds(int angularTimeoutSeconds) { this.angularTimeoutSeconds = angularTimeoutSeconds; }
    public List<String> getShellAllowlist() { return shellAllowlist; }
    public void setShellAllowlist(List<String> shellAllowlist) {
        this.shellAllowlist = shellAllowlist == null ? new ArrayList<>() : new ArrayList<>(shellAllowlist);
    }
    public List<String> getShellAlwaysAsk() { return shellAlwaysAsk; }
    public void setShellAlwaysAsk(List<String> shellAlwaysAsk) {
        this.shellAlwaysAsk = shellAlwaysAsk == null ? new ArrayList<>() : new ArrayList<>(shellAlwaysAsk);
    }
    public int getMaxToolRounds() { return maxToolRounds; }
    public void setMaxToolRounds(int maxToolRounds) { this.maxToolRounds = maxToolRounds; }
    public int getRoundLimitExtraRounds() { return roundLimitExtraRounds; }
    public void setRoundLimitExtraRounds(int roundLimitExtraRounds) {
        this.roundLimitExtraRounds = roundLimitExtraRounds;
    }
    public int getLoopNoticeTimeoutSeconds() { return loopNoticeTimeoutSeconds; }
    public void setLoopNoticeTimeoutSeconds(int loopNoticeTimeoutSeconds) {
        this.loopNoticeTimeoutSeconds = loopNoticeTimeoutSeconds;
    }

    public int getRoundLimitTimeoutSeconds() { return roundLimitTimeoutSeconds; }
    public void setRoundLimitTimeoutSeconds(int roundLimitTimeoutSeconds) {
        this.roundLimitTimeoutSeconds = roundLimitTimeoutSeconds;
    }
    public int getShellApprovalTimeoutSeconds() { return shellApprovalTimeoutSeconds; }
    public void setShellApprovalTimeoutSeconds(int shellApprovalTimeoutSeconds) {
        this.shellApprovalTimeoutSeconds = shellApprovalTimeoutSeconds;
    }
    public String getConfigDir() { return configDir; }
    public void setConfigDir(String configDir) { this.configDir = configDir; }
    public boolean isShellSandbox() { return shellSandbox; }
    public void setShellSandbox(boolean shellSandbox) { this.shellSandbox = shellSandbox; }
    public boolean isSandboxNetwork() { return sandboxNetwork; }
    public void setSandboxNetwork(boolean sandboxNetwork) { this.sandboxNetwork = sandboxNetwork; }
    public int getSandboxTmpfsMb() { return sandboxTmpfsMb; }
    public void setSandboxTmpfsMb(int sandboxTmpfsMb) { this.sandboxTmpfsMb = sandboxTmpfsMb; }
    public String getApiToken() { return apiToken; }
    public void setApiToken(String apiToken) { this.apiToken = apiToken; }
    public String getToolsSettingsFile() { return toolsSettingsFile; }
    public void setToolsSettingsFile(String toolsSettingsFile) { this.toolsSettingsFile = toolsSettingsFile; }
    public String getHostId() { return hostId; }
    public void setHostId(String hostId) { this.hostId = hostId == null ? "" : hostId.trim(); }
    public String getHostSettingsFile() { return hostSettingsFile; }
    public void setHostSettingsFile(String hostSettingsFile) {
        this.hostSettingsFile = hostSettingsFile == null ? "" : hostSettingsFile.trim();
    }
    public String getPersonaFile() { return personaFile; }
    public void setPersonaFile(String personaFile) { this.personaFile = personaFile; }
    public int getPersonaMaxChars() { return personaMaxChars; }
    public void setPersonaMaxChars(int personaMaxChars) { this.personaMaxChars = personaMaxChars; }
    public String getApiTokenFile() { return apiTokenFile; }
    public void setApiTokenFile(String apiTokenFile) { this.apiTokenFile = apiTokenFile; }

    /**
     * The explicitly configured configuration directory, or {@code null} when only the
     * settings files themselves are protected (the default) or the protection is off.
     */
    public Path configDirectory() {
        if (configDir == null || configDir.isBlank() || "off".equalsIgnoreCase(configDir.trim())) {
            return null;
        }
        return Paths.get(configDir.trim()).toAbsolutePath().normalize();
    }

    /** True when the protection is switched off entirely ({@code CONFIG_DIR=off}). */
    public boolean isConfigProtectionDisabled() {
        return configDir != null && "off".equalsIgnoreCase(configDir.trim());
    }

    /**
     * The files that must stay hidden from the tools: the settings files, which contain
     * the API key, and the generated API token. They are masked individually, so a
     * checkout that keeps them next to the sources does not lose access to the rest of
     * the directory.
     */
    public List<Path> protectedFiles() {
        if (isConfigProtectionDisabled()) {
            return List.of();
        }
        Set<Path> files = new LinkedHashSet<>();
        for (String file : List.of(toolsSettingsFile, ai.getSettingsFile())) {
            if (file == null || file.isBlank()) {
                continue;
            }
            files.add(Paths.get(file.trim()).toAbsolutePath().normalize());
        }
        files.add(apiTokenPath());
        Path host = hostSettingsPath();
        if (host != null) {
            files.add(host);
        }
        return new ArrayList<>(files);
    }

    /**
     * The sanitised id of the machine this server runs on: {@code app.host-id} when set,
     * otherwise the host name. Empty when neither is usable — or when the host file is
     * switched off with {@code app.host-id=off} — in which case no per-host settings file
     * is read or written and every value stays in the shared file.
     */
    public String hostId() {
        String raw = hostId;
        if (raw != null && "off".equalsIgnoreCase(raw.trim())) {
            return "";
        }
        if (raw == null || raw.isBlank()) {
            try {
                raw = java.net.InetAddress.getLocalHost().getHostName();
            } catch (Exception e) {
                raw = "";
            }
        }
        String slug = raw == null ? "" : raw.trim().toLowerCase(java.util.Locale.ROOT)
            .replaceAll("[^a-z0-9._-]+", "-")
            .replaceAll("^-+|-+$", "");
        return slug;
    }

    /**
     * The per-host settings file, or {@code null} when no host id can be resolved. An
     * empty {@code app.host-settings-file} derives {@code host-settings.<id>.json} in the
     * directory of {@link #toolsSettingsFile}; a configured name may carry a
     * {@code {host}} placeholder, otherwise the id is inserted before the extension.
     */
    public Path hostSettingsPath() {
        String id = hostId();
        if (id.isEmpty()) {
            return null;
        }
        String configured = hostSettingsFile;
        if (configured == null || configured.isBlank()) {
            Path tools = Paths.get(toolsSettingsFile == null || toolsSettingsFile.isBlank()
                ? "tool-settings.json" : toolsSettingsFile.trim()).toAbsolutePath().normalize();
            Path parent = tools.getParent();
            String name = "host-settings." + id + ".json";
            return (parent == null ? Paths.get(name) : parent.resolve(name))
                .toAbsolutePath().normalize();
        }
        Path path = Paths.get(configured.trim());
        String name = path.getFileName().toString();
        if (name.contains("{host}")) {
            name = name.replace("{host}", id);
        } else {
            int dot = name.lastIndexOf('.');
            name = dot > 0
                ? name.substring(0, dot) + "." + id + name.substring(dot)
                : name + "." + id;
        }
        Path parent = path.getParent();
        return (parent == null ? Paths.get(name) : parent.resolve(name))
            .toAbsolutePath().normalize();
    }

    /**
     * The API token file, resolved against {@link #configDirectory()} when one is
     * configured, otherwise against the working directory. This is the single place
     * that decides where the token lives, so {@code ApiTokenProvider} (which writes it)
     * and {@link #protectedFiles()} (which masks it) can never disagree.
     */
    public Path apiTokenPath() {
        String name = apiTokenFile;
        if (name == null || name.isBlank()) {
            name = "api-token";
        }
        Path dir = configDirectory();
        Path file = dir != null ? dir.resolve(name) : Paths.get(name);
        return file.toAbsolutePath().normalize();
    }

    /**
     * The directories that must stay hidden from the tools: only the explicitly
     * configured {@link #configDir}. Empty by default, so the rest of the working
     * directory stays usable.
     *
     * <p>The allowed base path is <em>not</em> removed here — {@link #isProtected(Path)}
     * does that, because the base path may legitimately live inside the config directory
     * (the {@code just run-as} layout puts {@code shared/} next to the settings files).</p>
     */
    public List<Path> protectedDirectories() {
        Path config = configDirectory();
        return config == null ? List.of() : List.of(config);
    }

    /**
     * True when {@code path} is a protected settings file or lies inside a protected
     * directory.
     *
     * <p>The allowed base path wins only when it is <em>nested inside</em> the protected
     * directory (the {@code just run-as} layout puts {@code shared/} next to the settings
     * files): then the shared subtree stays usable while the settings files beside it stay
     * hidden. A configuration directory that itself lies inside the base path is still
     * protected.</p>
     */
    public boolean isProtected(Path path) {
        if (path == null || isConfigProtectionDisabled()) {
            return false;
        }
        Path normalized = path.toAbsolutePath().normalize();
        Path base = allowedBaseDirectory();
        for (Path file : protectedFiles()) {
            if (normalized.equals(file)) {
                return true;
            }
        }
        for (Path dir : protectedDirectories()) {
            if (!normalized.startsWith(dir)) {
                continue;
            }
            boolean baseNestedInDir = base != null && base.startsWith(dir);
            if (baseNestedInDir && normalized.startsWith(base)) {
                continue; // the explicitly shared subtree
            }
            return true;
        }
        return false;
    }

    /** Absolute, normalized allowed base path, or {@code null} when it is not configured. */
    public Path allowedBaseDirectory() {
        if (allowedBasePath == null || allowedBasePath.isBlank()) {
            return null;
        }
        return Paths.get(allowedBasePath.trim()).toAbsolutePath().normalize();
    }

    public Ai getAi() { return ai; }
    public Search getSearch() { return search; }
    public Fetch getFetch() { return fetch; }
    public ChatHistory getChatHistory() { return chatHistory; }
    public Attachments getAttachments() { return attachments; }
    public Changes getChanges() { return changes; }

    /**
     * Files the user attaches to a chat message. The bytes are stored on disk, the
     * metadata (name, MIME type, size, checksum) in the chat database, so an attachment
     * stays findable after a restart.
     */
    public static class Attachments {
        /** Directory the attachment bytes are written to. */
        private String dir = "attachments";
        /** Largest accepted upload. */
        private long maxFileBytes = 20L * 1024 * 1024;
        /** Characters of extracted text handed to the model per attachment. */
        private int maxTextChars = 100_000;
        /** Attachments allowed on a single message. */
        private int maxPerMessage = 10;
        /**
         * Largest image sent to a multimodal model as {@code input_image}. Larger images
         * are skipped (the model is told so) to keep the request size sane.
         */
        private long maxImageBytes = 5L * 1024 * 1024;

        public String getDir() { return dir; }
        public void setDir(String dir) { this.dir = dir; }
        public long getMaxFileBytes() { return maxFileBytes; }
        public void setMaxFileBytes(long maxFileBytes) { this.maxFileBytes = maxFileBytes; }
        public int getMaxTextChars() { return maxTextChars; }
        public void setMaxTextChars(int maxTextChars) { this.maxTextChars = maxTextChars; }
        public int getMaxPerMessage() { return maxPerMessage; }
        public void setMaxPerMessage(int maxPerMessage) { this.maxPerMessage = maxPerMessage; }
        public long getMaxImageBytes() { return maxImageBytes; }
        public void setMaxImageBytes(long maxImageBytes) { this.maxImageBytes = maxImageBytes; }

        /** Absolute, normalized storage directory. */
        public Path directory() {
            String value = dir == null || dir.isBlank() ? "attachments" : dir.trim();
            return Paths.get(value).toAbsolutePath().normalize();
        }
    }

    /**
     * Baseline copies of the files the assistant overwrites, so the changes can be shown
     * as a diff and accepted or reset. The original of a file is captured the first time
     * {@code writeFile} or {@code editFile} touches it and is kept until the user accepts
     * the change; resetting restores it.
     *
     * <p>The store lives in the configuration directory when one is set, so the model
     * cannot read or alter the baselines through the file tools. Without a configuration
     * directory it sits in {@code changesDir} below the working directory.</p>
     */
    public static class Changes {
        /** Directory name below the configuration directory (or the working directory). */
        private String dir = "changes";
        /**
         * Largest file captured as a baseline. Larger files are still written by the
         * assistant, but no baseline is kept, so they cannot be shown as a diff.
         */
        private long maxFileBytes = 2L * 1024 * 1024;

        public String getDir() { return dir; }
        public void setDir(String dir) { this.dir = dir; }
        public long getMaxFileBytes() { return maxFileBytes; }
        public void setMaxFileBytes(long maxFileBytes) { this.maxFileBytes = maxFileBytes; }

        /** Absolute, normalized store directory: below the config dir when one is set. */
        public Path directory(AppProperties props) {
            String value = dir == null || dir.isBlank() ? "changes" : dir.trim();
            Path configured = props.configDirectory();
            Path base = configured != null ? configured : Paths.get("").toAbsolutePath();
            return base.resolve(value).toAbsolutePath().normalize();
        }
    }

    /**
     * Chat history is kept in a local H2 database (see {@code spring.datasource}). How much
     * of an old conversation goes into a request is decided per answer by the context
     * budget, which knows the model's window; these are the fallbacks for a model that
     * carries no window of its own.
     */
    public static class ChatHistory {
        /**
         * Context window assumed for a model that has no {@code maxContextWindow} of its
         * own. 32K is the smallest window the models in use have, so the budget errs on
         * the safe side instead of sending a request the provider rejects.
         */
        private int defaultContextWindow = 32_000;
        /**
         * Output tokens reserved out of the window for a model that has no
         * {@code maxOutputTokens} of its own. The answer has to fit beside the request.
         */
        private int defaultReserveTokens = 4_000;
        /**
         * Characters per token assumed for the first estimate of an answer. The estimate is
         * corrected against the {@code promptTokens} the provider reports, so this is only
         * the starting point.
         */
        private double charsPerToken = 4.0;

        public int getDefaultContextWindow() { return defaultContextWindow; }
        public void setDefaultContextWindow(int defaultContextWindow) {
            this.defaultContextWindow = defaultContextWindow;
        }

        public int getDefaultReserveTokens() { return defaultReserveTokens; }
        public void setDefaultReserveTokens(int defaultReserveTokens) {
            this.defaultReserveTokens = defaultReserveTokens;
        }

        public double getCharsPerToken() { return charsPerToken; }
        public void setCharsPerToken(double charsPerToken) { this.charsPerToken = charsPerToken; }
    }

    /**
     * Local SearXNG instance used by the web search tool. The instance must expose the
     * JSON API: add {@code json} to {@code search.formats} in its settings.yml.
     */
    public static class Search {
        private String baseUrl = "http://localhost:8888";
        /** Number of results handed to the LLM. */
        private int maxResults = 5;
        /** SearXNG language code, e.g. {@code en}, {@code de} or {@code all}. */
        private String language = "en";
        /** Comma separated SearXNG categories, e.g. {@code general} or {@code general,news}. */
        private String categories = "general";
        private int timeoutSeconds = 15;
        /** Maximum characters of the formatted result returned to the LLM. */
        private int maxOutputChars = 6_000;

        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
        public int getMaxResults() { return maxResults; }
        public void setMaxResults(int maxResults) { this.maxResults = maxResults; }
        public String getLanguage() { return language; }
        public void setLanguage(String language) { this.language = language; }
        public String getCategories() { return categories; }
        public void setCategories(String categories) { this.categories = categories; }
        public int getTimeoutSeconds() { return timeoutSeconds; }
        public void setTimeoutSeconds(int timeoutSeconds) { this.timeoutSeconds = timeoutSeconds; }
        public int getMaxOutputChars() { return maxOutputChars; }
        public void setMaxOutputChars(int maxOutputChars) { this.maxOutputChars = maxOutputChars; }
    }

    /**
     * The {@code fetchUrl} tool: downloads a page and returns its readable text so the
     * model can verify search snippets instead of guessing from them.
     *
     * <p>Because the model chooses the URL, this is an SSRF surface: private, loopback
     * and link-local addresses are always refused, and the allow/deny lists narrow the
     * reachable hosts further.</p>
     */
    public static class Fetch {
        private boolean enabled = true;
        private int timeoutSeconds = 20;
        /** Characters of extracted text handed to the model. */
        private int maxChars = 30_000;
        /** Raw response bytes read before giving up (protects memory and tokens). */
        private int maxBytes = 2_000_000;
        /**
         * Comma separated host suffixes that may be fetched, e.g. {@code wikipedia.org,github.com}.
         * Empty means "any public host". A leading dot is optional.
         */
        private String allowlist = "";
        /** Comma separated host suffixes that are always refused. */
        private String denylist = "";

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public int getTimeoutSeconds() { return timeoutSeconds; }
        public void setTimeoutSeconds(int timeoutSeconds) { this.timeoutSeconds = timeoutSeconds; }
        public int getMaxChars() { return maxChars; }
        public void setMaxChars(int maxChars) { this.maxChars = maxChars; }
        public int getMaxBytes() { return maxBytes; }
        public void setMaxBytes(int maxBytes) { this.maxBytes = maxBytes; }
        public String getAllowlist() { return allowlist; }
        public void setAllowlist(String allowlist) { this.allowlist = allowlist; }
        public String getDenylist() { return denylist; }
        public void setDenylist(String denylist) { this.denylist = denylist; }
    }

    /**
     * Initial LLM settings. These are only the defaults: values changed through the
     * settings API are persisted to {@code ai.settings-file} and win on restart.
     */
    public static class Ai {
        private String provider = "openrouter";
        private String baseUrl = "";
        private String apiKey = "";
        private String model = "";
        private double temperature = 0.7;
        private String settingsFile = "ai-settings.json";
        /** Seconds to wait for provider/model test calls. */
        private int testTimeoutSeconds = 60;
        /**
         * Seconds the chat stream may stay silent before it is aborted. Reasoning models
         * can think for a long time before the first answer token, so this is generous.
         */
        private int streamIdleTimeoutSeconds = 180;
        /**
         * Largest single stream payload accepted. WebClient's default is 256 KB, which a
         * generated image (base64 in one SSE event) exceeds by far, so the stream failed
         * with {@code DataBufferLimitException}. 32 MB covers a few full-size images.
         */
        private int streamMaxBufferBytes = 32 * 1024 * 1024;
        /**
         * Seconds to wait for one image-generation request. Image models take far longer
         * than a text answer: OpenRouter's Image API answers when the picture is finished
         * (a high-quality 1536×864 image took 94 s there).
         */
        private int imageTimeoutSeconds = 300;
        /**
         * Name of this app in OpenRouter's activity list and rankings
         * ({@code X-OpenRouter-Title}).
         */
        private String attributionTitle = "localassi";
        /**
         * App identity for OpenRouter ({@code HTTP-Referer}). OpenRouter keys the app by
         * this URL and fixes its metadata when the first request creates it, so a URL
         * that was already used without a title stays an app named after the URL. Thus
         * the default follows the server port: a new port is a new, clean app identity.
         */
        private String attributionReferer = "http://localhost:4300";

        public String getProvider() { return provider; }
        public void setProvider(String provider) { this.provider = provider; }
        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
        public String getApiKey() { return apiKey; }
        public void setApiKey(String apiKey) { this.apiKey = apiKey; }
        public String getModel() { return model; }
        public void setModel(String model) { this.model = model; }
        public double getTemperature() { return temperature; }
        public void setTemperature(double temperature) { this.temperature = temperature; }
        public String getSettingsFile() { return settingsFile; }
        public void setSettingsFile(String settingsFile) { this.settingsFile = settingsFile; }
        public int getTestTimeoutSeconds() { return testTimeoutSeconds; }
        public void setTestTimeoutSeconds(int testTimeoutSeconds) { this.testTimeoutSeconds = testTimeoutSeconds; }
        public int getStreamIdleTimeoutSeconds() { return streamIdleTimeoutSeconds; }
        public void setStreamIdleTimeoutSeconds(int streamIdleTimeoutSeconds) {
            this.streamIdleTimeoutSeconds = streamIdleTimeoutSeconds;
        }
        public int getStreamMaxBufferBytes() { return streamMaxBufferBytes; }
        public void setStreamMaxBufferBytes(int streamMaxBufferBytes) {
            this.streamMaxBufferBytes = streamMaxBufferBytes;
        }
        public int getImageTimeoutSeconds() { return imageTimeoutSeconds; }
        public void setImageTimeoutSeconds(int imageTimeoutSeconds) {
            this.imageTimeoutSeconds = imageTimeoutSeconds;
        }
        public String getAttributionTitle() { return attributionTitle; }
        public void setAttributionTitle(String attributionTitle) { this.attributionTitle = attributionTitle; }
        public String getAttributionReferer() { return attributionReferer; }
        public void setAttributionReferer(String attributionReferer) { this.attributionReferer = attributionReferer; }
    }
}
