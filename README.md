# Spring Local AI Assistant

A Spring Boot example application that provides an AI chat assistant (via OpenAI-compatible providers like OpenRouter) with tool calling support for:

- Internet search via a local [SearXNG](https://docs.searxng.org/) instance (default `http://localhost:8888`)
- Page fetch: the model can download a URL and read its text (HTML → plain text) to verify search snippets
- System information (CPU, memory, disks, processes via OSHI)
- Restricted file operations on directories shared with the running user (e.g. `llmuser`)

Includes a simple Single Page Application (SPA) chat UI + dashboards.

Designed to run as a non-privileged user (`llmuser`) on Linux (tested concepts for CachyOS/Arch).

## Features

- Configurable model and API key via environment variables
- Web UI with a settings page for the LLM connection, web search and tool limits
- Persistent chat history in a local H2 database, so old chats can be resumed after a restart
- File attachments (drag & drop or file picker) with MIME type, stored on disk and referenced in the history
- Tools that let the model list, read and convert attachments (PDF, Office, images via OCR)
- Token usage and estimated cost per answer and per chat
- Tool calling so the LLM can search the web, inspect the system, or work with files when needed
- Secure-ish file operations limited to a configurable base path (prevents path traversal)
- Modern-ish SPA served from Spring Boot static resources
- Open source (Apache 2.0)

## Prerequisites

- Java 21+
- Maven 3.8+ (or Docker, see [Docker](#docker-local-manual-tests))
- OpenRouter (or other OpenAI-compatible) API key
- Optional: a running SearXNG instance with the JSON API enabled (see below)

## Configuration

Set environment variables before starting:

```bash
export OPENROUTER_API_KEY=sk-or-v1-...
export AI_MODEL=anthropic/claude-3.5-sonnet   # or any OpenRouter model id
export ALLOWED_BASE_PATH=/home/llmuser/shared   # directories you share with llmuser
export SEARXNG_BASE_URL=http://localhost:8888   # optional, this is the default
```

Or put them in `application.yml` / a local profile (do not commit secrets).

### Keeping the settings files away from the tools

The settings files hold the provider connections (base URL, models) — the API keys live
in the browser — and the model controls the file and shell tools. Both therefore refuse
the settings files:

- `readFile` / `writeFile` / `editFile` / `deleteFile` / `listFiles` / `grepFiles` and the git tools
  (`gitStatus`, `gitDiff`, `gitLog`) reject `ai-settings.json` and `tool-settings.json`
  (and everything inside `CONFIG_DIR`, when set) with
  `Path is in the protected configuration directory`. `grepFiles` additionally skips
  protected paths while walking a directory, so a search for a key finds nothing.
- Shell commands run inside a [bubblewrap](https://github.com/containers/bubblewrap)
  sandbox: the settings files are replaced by an empty `/dev/null`, `CONFIG_DIR` by an
  empty read-only tmpfs, and only a small set of environment variables (`PATH`, `HOME`,
  `LANG`, …) is passed through — so `env` does not reveal `AI_API_KEY` either.
  The root file system is read-only; the allowed base path is the only place that is
  writable. `$HOME` is replaced by an empty tmpfs capped at `SANDBOX_TMPFS_MB` (default
  512), so `~/.m2`, `~/.cache` and `~/.npmrc` are not visible and nothing
  can be written next to the configuration directory. A few directories under `$HOME`
  (the caches the tools need) are mounted back as tmpfs. Two paths the tools only read
  are bound back read-only for every sandboxed process: `~/.gitconfig`, so a commit does
  not need an explicit `user.name` / `user.email`, and the Playwright browser cache
  (`$PLAYWRIGHT_BROWSERS_PATH`, or `~/.cache/ms-playwright`), so a shell command does not
  download the browsers again. `runAngular` and `runPlaywright` additionally bind back the
  directory tree that holds `node` when it lives under `$HOME`.

  Maven therefore uses the repository under the base path: `MAVEN_OPTS` carries
  `-Dmaven.repo.local=<base>/.m2/repository` for every `mvn` call — from `runMaven` as
  well as from a shell command — and `runMaven` passes the same property on the command
  line. If `<base>/.m2/settings.xml` exists it is bound read-only to `~/.m2/settings.xml`
  and passed with `-s`, so mirrors and profiles configured there apply. Copy the host's
  `~/.m2` there once to avoid downloading every dependency again:

  ```bash
  mkdir -p ~/shared/.m2 && cp -a ~/.m2/repository ~/shared/.m2/
  ```

| Variable        | Default | Meaning                                                                    |
|-----------------|---------|----------------------------------------------------------------------------|
| `CONFIG_DIR`    | *(empty)* | Empty protects only the settings files. Set it to the run directory (`just run-as`, Docker) to hide the whole directory. `off` disables the protection. |
| `SHELL_SANDBOX` | `true`  | Run shell commands in the bubblewrap sandbox. Without `bwrap` installed the shell tool refuses to run while the settings files are protected. |
| `SANDBOX_TMPFS_MB` | `512` | Size cap in MB for the tmpfs that replaces `$HOME` and for the cache tmpfs mounts inside the sandbox. |

The allowed base path always wins: a `shared/` directory nested inside `CONFIG_DIR`
(the `just run-as` layout) stays readable and writable, while the settings files next to
it stay hidden.

> The sandbox is a strong obstacle, not a proof: it relies on bubblewrap being installed
> and on the kernel refusing `/proc/<pid>/root` access across the sandbox boundary.
> `--unshare-pid` is passed, so the sandboxed process gets its own `/proc` and cannot
> reach a host process's `/proc/<pid>/root`; the remaining protection against that path is
> the kernel's permission check on the symlink, which refuses a process that is neither
> the target's parent nor privileged. Keep the app running as an unprivileged user
> (see `PrivilegeGuard`) and do not share the configuration directory with the tools.

### API token

Every `/api/*` request needs `Authorization: Bearer <token>`. The token is resolved in
this order:

1. `API_TOKEN`, when set;
2. the contents of `API_TOKEN_FILE` (default `api-token`, resolved against `CONFIG_DIR`
   when set);
3. otherwise 32 random bytes, written to that file with mode `0600`.

The token file is in the same protected list as the settings files, so the file and shell
tools cannot read it. The log line is masked (`Generated API token KgMTh4…13E=`).

**First browser.** When this process *generated* the token, the first `GET /` that asks
for HTML receives it and stores it in `localStorage`; the claim is then consumed. A token
read from an existing file (a restart) or set via `API_TOKEN` is never handed out. Another
browser copies the token from the first browser's settings page (Show/Hide) or from the
token file on the server.

**Rotating the token requires a restart.** The token is cached after the first resolve, so
deleting `api-token` on a running server changes nothing: stop, delete the file, start.

#### Assumption: no tool call can steal the token before the first browser call

The design assumes that **until the first browser has claimed the token, no tool call can
obtain it**. This is what makes the automatic hand-out safe, and it rests on three
properties:

- the token is never served by an endpoint — `GET /` injects it only into the response of
  the one request that wins the claim, and only when that request asks for HTML;
- the token file is masked from the file and shell tools (bubblewrap `/dev/null` bind,
  `FileTools` refusal), so `cat api-token` yields nothing;
- the log line is masked, so reading the log does not reveal it.

The claim is a single boolean consumed under a lock, so two concurrent first requests
cannot both receive the token.

**What this assumption does not cover.** The shell tool has network access (bubblewrap
does not unshare the network) and runs as the same user. It can therefore reach the HTTP
port and *race* the browser: if a tool call happens to be the first HTML request after
startup, it wins the claim. The window is startup → the first browser load, and it is
accepted deliberately: the alternative (a nonce, a captcha, or an OAuth login) either
leaks through the same channels or breaks the offline, single-user premise of the app.
If that window matters for your deployment, set `API_TOKEN` explicitly — an
operator-configured token is never claimed and must be entered by hand.

### Enabling the SearXNG JSON API

SearXNG only serves `format=json` when it is listed in `search.formats`. Add it to
`settings.yml` (e.g. `/etc/searxng/settings.yml`) and restart the service:

```yaml
search:
  formats:
    - html
    - json
```

If the API is not enabled, the tool reports `HTTP 403` and explains this. Other
search settings (`max-results`, `language`, `categories`, `timeout-seconds`) can be
tuned under `app.search` in `application.yml`.

Search results include the publication date and engine when the engine provides them,
and the model can pass a `timeRange` (`day`, `week`, `month`, `year`) to restrict
results to recent pages.

### Fetch tool

The `fetchUrl` tool downloads a single page and returns its readable text, so the model
can verify a snippet instead of guessing from it. Because the model chooses the URL,
this is an SSRF surface: only `http`/`https` is allowed, every redirect is re-checked,
and private, loopback, link-local and carrier-grade-NAT addresses are always refused.
An optional allow/deny list of host suffixes narrows the reachable hosts further.
Configure it under `app.fetch` (`FETCH_ENABLED`, `FETCH_TIMEOUT_SECONDS`,
`FETCH_MAX_CHARS`, `FETCH_ALLOWLIST`, `FETCH_DENYLIST`) or on the settings page.

### Searching and inspecting the repository

Two tools answer questions about the code without going through the shell, so they work
with `SHELL_ENABLED=false` and never raise an approval dialog:

- `grepFiles` (`pattern`, optional `relativePath`, optional `glob`) searches the text
  files under the allowed base path and returns `path:line: text` lines. It uses the same
  path confinement as the file tools, skips protected paths, binary files and files over
  5 MB, and caps the output at 200 matching lines with a trailer saying how many were
  left out. `pattern` is a regular expression, `glob` filters by file name (`*.java`).
- `gitStatus` / `gitDiff` / `gitLog` run `git -C <dir> --no-pager status --short --branch`,
  `diff --stat` (or `diff -- <path>`) and `log -n <count> --oneline`. They refuse paths
  outside the allowed base path and protected files, report `Not a git repository: <path>`
  when there is no `.git`, and run with a cleared environment plus the shell's
  `PASSTHROUGH_ENV`, `GIT_TERMINAL_PROMPT=0`, the shell timeout and the shell output cap.

Both are read-only. Commands that change the repository (`commit`, `push`, `checkout`)
stay on the shell tool, where the approval dialog applies.

### Building a Maven project

`runMaven` (`goals`, optional `testFilter`, optional `relativePath`) runs a Maven build on
a project with a `pom.xml` under the allowed base path. It calls `mvn` directly as an
argument list — no shell, no approval question, no allowlist entry — so a build works with
`SHELL_ENABLED=false`. `goals` is one or more of `validate`, `compile`, `test`, `package`,
`verify`, `clean`; plugin goals (`exec:java`, `dependency:get`) and `-D` properties are
refused, so the tool cannot be used to get around a switched-off shell. `testFilter`
narrows the `test` goal to one class or pattern (`ToolSettingsServiceTest`, `*Settings*Test`)
and is only accepted together with that goal. The build runs with a cleared environment
plus the shell's `PASSTHROUGH_ENV` and `JAVA_HOME`, is killed after
`MAVEN_TIMEOUT_SECONDS` (default 600), and its output is capped at the shell's
`SHELL_MAX_OUTPUT_CHARS`. The result reports `exitCode`, the working directory, the command
and the console output.

### Building, serving and testing an Angular project

`runAngular` (`action`, optional `testFile`, optional `testGrep`, optional `relativePath`)
drives an Angular project under the allowed base path. `relativePath` is the directory
holding `angular.json` (e.g. `ui`). Like `runMaven`, the command is an argument list run
directly — no shell, no approval question, no allowlist entry — so Angular development
works with `SHELL_ENABLED=false`. `action` is one of:

| Action    | What runs                                             |
|-----------|-------------------------------------------------------|
| `install` | `npm install --no-audit --no-fund`                     |
| `build`   | `ng build`                                             |
| `serve`   | `ng serve --no-open` (runs until the timeout kills it) |
| `test`    | `ng test --watch=false` (plus `--include`/`--grep`)    |

The CLI is started as `node node_modules/@angular/cli/bin/ng.js`, so no npm script name
and no `.bin` shim is involved; `npm` is only used for `install`. `testFile` is one spec
file relative to the project directory and `testGrep` narrows the run to matching test
titles; both are only accepted with the `test` action. Anything else — an npm script, a
package name, an extra argument — is refused, so the tool cannot be used to get around a
switched-off shell. The run happens inside the bubblewrap sandbox when `bwrap` is
available, with `HOME` and the npm cache pointed at `/tmp` rather than the real home
directory (the configuration directory lives there), and is killed after
`ANGULAR_TIMEOUT_SECONDS` (default 600). The result reports `exitCode`, the working
directory, the command and the console output.

### Running shell commands without a timeout

A shell command is killed after `SHELL_TIMEOUT_SECONDS` (default 60). That is too short
for a build or a test run, so the shell tool asks before it runs a command unbounded:
the chat UI shows the command and up to ten allowlist prefixes it could add for the part
being approved (from the bare command name up to the whole part; the suggested one
preselected), and offers

- **Allow once** – this command runs without a timeout, nothing is remembered,
- **Allow for this session** – the selected prefix is remembered until the app restarts,
- **Always allow** – the selected prefix is written to `tool-settings.json` and can be
  edited on the settings page,
- **Always ask** – the selected prefix is written to the always-ask list in
  `tool-settings.json`; the command runs with the normal timeout and the question is
  asked again next time, even when an allowlist entry would otherwise match. This is
  how a broad entry such as `git` can be narrowed so that `git push` is still asked
  about,
- **Deny** – the command is not run at all.

If nobody answers within `SHELL_APPROVAL_TIMEOUT_SECONDS` (default 120), the command runs
with the normal timeout, so an unattended assistant never blocks forever. A blocking
`POST /api/chat` call has no UI to ask, so it always uses the normal timeout.

Allowlist entries are **single command parts** — a command name plus optional
parameters such as `mvn test` or `git status`. A pipeline or chain is approved **part by
part**: every part that is not allowlisted is asked about separately, and the command
runs unbounded only when all parts are allowed. Matching is token based, so `git status`
allows `git status --short` but not `git statusx`. Because each part is matched on its
own, an entry never carries the operator that follows its part: `git status` covers the
first part of `git status && rm -rf /`, and the `rm -rf /` part is still asked about
separately.

The command line is split with a real bash parser (an ANTLR grammar in
`src/main/antlr4`, pure Java, no native libraries), so quoting, command substitution,
redirections and compound commands are understood and a part is never split at an
operator inside a quoted string or a substitution. A part that runs a command
substitution (`$(...)`, backticks) or a process substitution (`<(...)`, `>(...)`) can
only be allowlisted as the **whole part**: a broad prefix such as `echo` does not cover
`echo $(rm -rf /)`, so the substitution is always shown and approved explicitly.

| Variable                          | Default | Meaning                                                        |
|-----------------------------------|---------|----------------------------------------------------------------|
| `SHELL_ALLOWLIST`                 | *(empty)* | Comma separated prefixes that may run without the timeout.   |
| `SHELL_APPROVAL_TIMEOUT_SECONDS`  | `120`   | How long the approval question waits for an answer.            |
| `MAVEN_TIMEOUT_SECONDS`           | `600`   | Runtime limit for one `runMaven` build.                        |
| `ANGULAR_TIMEOUT_SECONDS`         | `600`   | Runtime limit for one `runAngular` action.                     |

The allowlists are also available over HTTP: `GET /api/shell/allowlist`,
`POST /api/shell/allowlist` (`{"prefix":"mvn test","scope":"session|forever"}`),
`DELETE /api/shell/allowlist?prefix=…&scope=…`, and pending questions are answered with
`POST /api/shell/approvals/{id}` (`{"decision":"ALLOW_ONCE|ALLOW_SESSION|ALLOW_FOREVER|DENY",
"prefix":"…"}`; the optional `prefix` picks one of the prefixes offered in the question).

The approval dialog has a **Show help** button that explains the command before you
decide. It calls `GET /api/shell/help?name=git&sub=commit`, which looks up the help for
one bare command name only — never the pending command line, never through a shell, and
without touching the allowlists. When the command line has a second component and the
command treats `help` as a subcommand (`git`, `docker`, `npm`, `cargo`, `kubectl`, …), the
ladder starts with `<command> help <sub>` so `git commit` shows the commit page rather
than the general git page. That rung is restricted to a known set of subcommand-style
tools, because for other commands `help` is an ordinary operand (`rm help foo` would
delete files). The rest of the ladder is `man -P cat <name>`, then `<name> --help`, then
`<name> -h`, then the bash builtin `help <name>`, stopping at the first attempt that
prints something (stderr included, 5 s per attempt, 8 KB cap). In a slim container image
without man pages the `--help` rung is what answers.

### Tool round limit

One answer runs at most `MAX_TOOL_ROUNDS` model rounds (default 12), counting the rounds
in which the model asks for tools. The limit is editable on the settings page.

When the limit is reached and the model still wants to call tools, the chat UI asks
whether it may continue: the `round-limit` SSE event carries `id`, `roundsUsed`, `limit`,
`offeredRounds` and `timeoutSeconds`, and the dialog offers **Continue** (for
`ROUND_LIMIT_EXTRA_ROUNDS` more rounds, or the current `MAX_TOOL_ROUNDS` when that is
unset) or **Stop and summarize**. The question is asked once per answer, so a granted
extension cannot lead to another question.

Without an answer within `ROUND_LIMIT_TIMEOUT_SECONDS` (default 120), or for a blocking
`POST /api/chat` call that has no UI to ask, the tools are withheld and the model is asked
once more to summarize what it found — the answer never fails because of the limit.

| Variable                     | Default | Meaning                                              |
|------------------------------|---------|-------------------------------------------------------|
| `MAX_TOOL_ROUNDS`            | `12`    | Model rounds per answer before the question is asked  |
| `ROUND_LIMIT_EXTRA_ROUNDS`   | *(unset)* | Rounds offered when the limit is reached; unset offers `MAX_TOOL_ROUNDS` |
| `ROUND_LIMIT_TIMEOUT_SECONDS`| `120`   | How long the question waits for an answer             |

Pending questions are listed by `GET /api/rounds` and answered with
`POST /api/rounds/{id}` (`{"decision":"CONTINUE|STOP","rounds":12}`; the optional `rounds`
overrides the offered count for `CONTINUE`).

## Run

```bash
mvn spring-boot:run
```

Then open http://localhost:4300

The server binds to `127.0.0.1` by default — it can run shell commands and receives the
API keys the browser sends with each request, so it should not be reachable from the
network. Set `SERVER_ADDRESS=0.0.0.0` only if remote access is genuinely needed.

As `llmuser` you can run it directly (no sudo needed).

## Settings page

Open http://localhost:4300/angular/settings (also reachable via **⚙ Settings** in the chat header).
It changes and persists the following without restarting the application:

- **LLM connections** – any number of endpoints, each with a label, provider, base URL and
  the list of **available models** (searchable picker; add as many as you like, remove with
  ×, pick the active one with the radio button), with *Test provider* and *Test model*
  buttons. One connection is the active one; the chat page's model list offers the models
  of all of them as `Label / model`, and picking one switches the connection too.
- **API keys** – kept in the browser's `localStorage`, one per connection, and sent with
  the request that needs them (`X-Provider-Key` on the chat calls, the request body on the
  settings and probe calls). The server stores no key: `ai-settings.json` holds the
  connections only, and `app.ai.api-key` remains as an optional server-side fallback. A key
  from an `ai-settings.json` written by an older version is handed to the first browser
  that asks for it (`POST /api/settings/keys/takeover`) and then removed from the file.
  Another browser has to enter its own keys.
- **Web search (SearXNG)** – base URL, language, categories, result count, timeout and output
  limit, plus a *Test search* box. An empty base URL disables web search.
- **Fetch tool** – enable/disable, timeout, output limit and allow/deny lists of host suffixes.
- **Shell and file tools** – allowed base path, whether the shell tool is enabled, its timeout
  and output limit, the maximum number of tool rounds per answer, and the allowlist of
  command prefixes that run without the timeout (forever and session-only). The page also
  shows which settings files are protected from the tools.

Values are written to `ai-settings.json` / `tool-settings.json` (configurable via
`AI_SETTINGS_FILE` / `TOOLS_SETTINGS_FILE`). The environment variables above only provide
defaults for a fresh installation.

> The `/api/settings` endpoints have no authentication. Bind the app to localhost
> (`--server.address=127.0.0.1`) if other users share the machine.

## Chat history

Every request and answer is stored in a local, file-based H2 database. The sidebar of
http://localhost:4300 lists the saved chats; opening one replays its messages, and the
next message is sent together with that history so an old conversation can be
continued after a restart.

| Variable                    | Default          | Purpose                                                           |
|-----------------------------|------------------|-------------------------------------------------------------------|
| `CHAT_DB_FILE`              | `./chat-history` | H2 file prefix (creates `chat-history.mv.db`)                     |
| `CHAT_DB_USER`              | `sa`             | database user                                                     |
| `CHAT_DB_PASSWORD`          | *(empty)*        | database password                                                 |
| `CHAT_HISTORY_MAX_MESSAGES` | `40`             | past turns replayed to the model when continuing a chat           |

Endpoints used by the UI:

| Method & path                    | Purpose                                                        |
|----------------------------------|----------------------------------------------------------------|
| `POST /api/chat`                 | `{"message":"…","conversationId":"…"}`; without an id a new chat is created and its id returned |
| `POST /api/chat/stream`          | same request, answered as Server-Sent Events (see below)       |
| `GET /api/conversations`         | saved chats, newest activity first (with tokens and cost)      |
| `GET /api/conversations/{id}`    | one chat with all of its messages                              |
| `PUT /api/conversations/{id}`    | rename a chat (`{"title":"…"}`)                               |
| `DELETE /api/conversations/{id}` | delete a chat and its messages                                 |

The Docker stack stores the database in the `app-data` volume (`/data/chat-history`),
and `just run-as` creates it in the run directory next to the settings files.

### Attachments

Files can be attached to a message by dragging them onto the input box or with the
"📎 Attach files" picker. Each attachment is stored on disk (the bytes) and in the chat
database (name, MIME type, size, SHA-256), so it stays findable in the history and can be
downloaded again from the message bubble.

| Variable                       | Default       | Purpose                                        |
|--------------------------------|---------------|------------------------------------------------|
| `ATTACHMENTS_DIR`              | `attachments` | directory the attachment bytes are written to  |
| `ATTACHMENTS_MAX_FILE_BYTES`   | `20971520`    | largest accepted upload (20 MB)                |
| `ATTACHMENTS_MAX_TEXT_CHARS`   | `100000`      | characters of extracted text handed to the model |
| `ATTACHMENTS_MAX_PER_MESSAGE`  | `10`          | attachments allowed on one message             |
| `ATTACHMENTS_MAX_IMAGE_BYTES`  | `5242880`     | largest image sent to a multimodal model (5 MB) |

Text-like files are decoded once and their text is added to the model input. **Images**
(png, jpeg, gif, webp) are sent to the model as real multimodal `input_image` parts, so a
vision-capable model sees the picture itself. This only happens when the provider's
`/models` list reports image input for the active model (`architecture.input_modalities`
or `input_modalities` containing `image`); a text-only model never receives images, and
the file is still available through the tools below. For files the model cannot read
directly it can call the attachment tools:

| Tool                | Purpose                                                              |
|---------------------|----------------------------------------------------------------------|
| `listAttachments`   | list the files of the current conversation (id, name, MIME, size)    |
| `readAttachment`    | read the stored text of an attachment by id                          |
| `convertAttachment` | extract text from PDF (`pdftotext`), images (OCR via `tesseract`), Office documents (`libreoffice`) or other documents (`pandoc`) |

The converters are the command-line tools installed on the machine; when one is missing
the tool says so instead of failing. Endpoints:

| Method & path                          | Purpose                                        |
|----------------------------------------|------------------------------------------------|
| `POST /api/attachments`                | upload one file (multipart `file`)             |
| `GET /api/attachments/{id}`            | download the stored bytes                      |
| `GET /api/attachments?conversationId=…`| attachments of a conversation                  |
| `DELETE /api/attachments/{id}`         | remove an attachment                           |

### Image generation

A model whose `/models` entry reports image output (`architecture.output_modalities`
containing `image`, or the per-model *image output* switch on the settings page) is used
as an image-generation model: the message text is the prompt and the picture comes back
as an attachment of the answer.

OpenRouter serves image models only on its Image API (`POST /api/v1/images`); its
Responses endpoint answers such a model with HTTP 404 ("…is an image generation model and
cannot be used with the chat/completions endpoint. Use the /api/v1/images endpoint
instead."). For an OpenRouter connection the chat request is therefore replaced by one
Image-API call (`OpenRouterImageClient`): attached images are sent as `input_references`,
the picture is read from `data[].b64_json` (or downloaded from `data[].url`), and
`usage.cost` is reported as the provider charge. Other providers keep the hosted
`image_generation` tool of the Responses API.

The model list the settings page reads on OpenRouter asks for `output_modalities=all` and
additionally reads `GET /api/v1/images/models`, because the default list holds text-output
models only. The picker shows each model's modalities and price (`$3/M in, $15/M out`,
`$0.04 / image`) and filters on them, and adding a model the catalog reports as an image
generator sets its per-model *image output* switch to *yes*.

| Variable                   | Default | Meaning                                            |
|----------------------------|---------|----------------------------------------------------|
| `AI_IMAGE_TIMEOUT_SECONDS` | `300`   | how long one image-generation request may take     |

### Live progress while the assistant works

The chat page uses `POST /api/chat/stream` and shows what is happening instead of a
blank wait:

- **thinking** – for reasoning models the chain of thought streams into a separate
  collapsible block (providers that send `reasoning_content` / `reasoning` deltas),
- **tool calls** – every tool call appears with its name, a one-line argument summary,
  a running/total duration and a collapsible result preview,
- **answer deltas** – the answer is rendered as Markdown while it arrives,
- **Stop** – aborts the browser-side stream; the part received so far is kept.

Server-Sent events emitted by the endpoint:

| Event         | Payload                                                              |
|---------------|----------------------------------------------------------------------|
| `meta`        | `conversationId`, `title`, `model`                                   |
| `thinking`    | `text` (reasoning delta)                                             |
| `delta`       | `text` (answer delta)                                                |
| `tool-call`   | `id`, `name`, `arguments`                                            |
| `tool-result` | `id`, `name`, `ok`, `durationMs`, `chars`, `result` (preview), `truncated` |
| `done`        | the same JSON object `POST /api/chat` returns                        |
| `error`       | `message`                                                            |

The final answer is persisted like before; thinking and tool activity are live only,
they are not stored in the chat history.

### Cost per query and per chat

Every answer stores the token usage reported by the provider plus its price in USD.
Two sources are used, in this order:

1. **The provider's own charge.** If the provider reports the actual amount
   (`usage.cost`), it is used verbatim — the UI shows it without the `~` prefix.
   OpenRouter returns it when the request sets `usage: {"include": true}`; that flag is
   only sent to `openrouter.ai` endpoints because other APIs reject unknown parameters.

### OpenRouter app attribution

Requests to `openrouter.ai` carry `HTTP-Referer` and `X-OpenRouter-Title` (plus the legacy
`X-Title`) so usage is attributed to the app instead of an anonymous client.

OpenRouter treats the referer URL as the app's **identity** and creates the app entry on
the first request, fixing its metadata at that moment — an app first seen as
`http://localhost:8080` therefore stays an app *named after that URL* even after the title
header is added. The default referer follows the server port, so moving the app to a new
port (here `4300`) yields a fresh identity that is named from the title on creation. Use a
real page as the referer if you want a publicly listed app:

| Variable                 | Default                            | Meaning                                    |
|--------------------------|------------------------------------|--------------------------------------------|
| `AI_ATTRIBUTION_TITLE`   | `localassi`                        | App name in the activity list / rankings   |
| `AI_ATTRIBUTION_REFERER` | `http://localhost:$SERVER_PORT`    | App identity (creates the app entry)       |

The app page is `openrouter.ai/apps?url=<referer>`; renaming an app that already exists
is only possible through OpenRouter support.
2. **The published price list**, with prompt caching taken into account:

```
(uncached_prompt × pricing.prompt)
  + (cache_read     × pricing.input_cache_read)
  + (cache_write    × pricing.input_cache_write)
  + (completion     × pricing.completion)
```

`uncached_prompt` is `input_tokens` minus the cache hits. Hits are read from
`usage.input_tokens_details.cached_tokens` (OpenAI, OpenRouter) or
`usage.prompt_cache_hit_tokens` (DeepSeek); cache writes from
`input_tokens_details.cache_write_tokens`. If the provider publishes no cache price
(`input_cache_read` / `input_cache_write`), hits and writes fall back to the normal
prompt price — an unknown discount never makes an answer look cheaper than it is.

Caching matters: a long conversation that hits the cache can cost a tenth of the
uncached price, and a context-heavy tool round is mostly re-sent prompt.

The chat UI shows the cost

- under each assistant answer: tokens in (with the cached part), tokens out and the
  price of that single answer — `~$…` for an estimate, `$…` when the provider
  reported the exact charge,
- above the message list: the running total of the open chat,
- in the sidebar: cost per chat and an overall total.

With tool calling an answer needs several model calls; both `/api/chat` and
`/api/chat/stream` share one implementation that sums the usage of every round, so
tool rounds are included. Providers that publish no pricing at all (Ollama, LM Studio)
show nothing unless they report a cost. The amount remains an estimate — routing
discounts or BYOK pricing can differ from the published list price.

## Docker (local manual tests)

`docker-compose.yml` brings up a complete, credential-free stack:

| Service    | URL                                  | Purpose                                     |
|------------|--------------------------------------|---------------------------------------------|
| `app`      | http://localhost:4300                | The assistant (chat + settings page)        |
| `searxng`  | http://localhost:8888                | SearXNG with the JSON API enabled           |
| `wiremock` | http://localhost:9100/v1/responses   | Mock OpenAI-compatible provider             |

```bash
docker compose up --build
```

### Justfile

The `Justfile` wraps the common tasks (run `just` to list them):

| Recipe          | What it does                                                                 |
|-----------------|------------------------------------------------------------------------------|
| `just docker-up` | Builds and starts the stack in the background **including the JDWP debug port** |
| `just docker-logs [service]` | Follows the stack logs (optionally for one service)                |
| `just docker-down` / `just docker-clean` | Stops the stack, keeping / deleting the data volume  |
| `just run-as [user] [dir] [port]` | Builds the jar and starts it as `llmuser` in `$HOME/slai` (default) |
| `just stop-as [user]` | Stops the process started by `run-as`                                   |
| `just build` / `just test` / `just compile` | Maven build, tests, compile-only                    |
| `just coverage` | Runs the tests with JaCoCo, enforces the minimum and opens the report |
| `just ui-install` / `just ui-test` | Installs / runs the Playwright UI tests for the static pages |

#### UI tests (Playwright)

The whole UI is Angular (`ui/`, built into `src/main/resources/static/angular`): the
chat page at `/`, the settings, LLM-log, changes and shell-test pages under
`/angular/`. Build the bundle before running the app or the UI tests:

```bash
cd ui && npm install && npm run build
```

The Playwright suite under `e2e/` guards the behaviour of the pages:

```bash
just ui-install   # once: npm install in e2e/
just ui-test      # runs the suite (headless Chromium)
```

The tests serve the real static files from `src/main/resources/static` with a tiny
Node server (`e2e/static-server.mjs`), replace the CDN scripts with the local npm
copies (so they run offline) and mock every `/api/*` endpoint in memory. No Java
process, database or real model is needed. Covered: page load, streaming chat and
Markdown rendering, Enter/Shift+Enter, model switching, API token handling, 401
handling, Stop, thinking/tool-call rendering, attachments, the Markdown editor,
the manage-chats dialog, shell approval, and the settings page.

#### Code coverage

JaCoCo instruments the tests and writes an HTML/XML report to `target/site/jacoco/`
(`mvn verify`). The `verify` phase fails when overall **line coverage drops below 70%**
(the generated ANTLR bash parser is excluded). Current baseline is ~74% lines.

#### Debug port

The test stack always starts the JVM with
`-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=*:5005` and publishes
the port (override with `DEBUG_PORT`):

```bash
just docker-up                 # debug listener on localhost:5005
```

#### Starting as `llmuser`

```bash
just run-as                                   # llmuser in $HOME/slai, debug on 5005
just run-as llmuser /tmp/llmuser-run          # other working directory
just run-as llmuser "" 5006                   # $HOME/slai, other debug port
just run-as llmuser "" ""                     # $HOME/slai, no debug agent
```

The `build` dependency runs `mvn package` as the user who invoked the recipe, which is
usually not the owner of the checkout. The recipe therefore hands `target/` back to the
owner of the checkout before it starts the jar; without that, the next `mvn` run of the
owner fails in the resources plugin with `Operation not permitted`, because the kernel
refuses to set timestamps on a file the user does not own.

The target user normally cannot read the checkout (home directories are `0700`),
so the recipe installs the jar into the run directory. `ai-settings.json`,
`tool-settings.json`, the `chat-history.mv.db` database and the `shared/` sandbox
are created there too, and the process runs with `ALLOWED_BASE_PATH=<dir>/shared` and
`CONFIG_DIR=<dir>`, so the tools cannot read the settings files next to the sandbox.
`sudo` may prompt for your password, so run the recipe from your own terminal.

The `app` container is built from the multi-stage `Dockerfile` (Maven build →
`eclipse-temurin:21-jre` with `bubblewrap` installed, running as the non-privileged
`llmuser`). It is pointed at both mocks via environment variables, so the chat, model
picker, *Test provider*, *Test model* and web-search buttons all work without a real API
key.

Persisted settings and the file/shell sandbox live in the `app-data` volume
(`/data`), together with the H2 chat history (`CHAT_DB_FILE=/data/chat-history`).
Only the mocks are needed when you run the app from your IDE:

```bash
docker compose up searxng wiremock
# then: ./mvnw spring-boot:run with
#   SEARXNG_BASE_URL=http://localhost:8888
#   AI_BASE_URL=http://localhost:9100/v1  AI_MODEL=mock-model  AI_PROVIDER=custom
```

Mock definitions live in `docker/searxng/settings.yml` and
`docker/wiremock/mappings/`. Enable the limiter/autocomplete features in
`docker/searxng/settings.yml` only together with a Valkey/Redis service.

## Better Alternatives

If you do not specifically need a Spring Boot learning example:

- **ClawRunr** (pure Java / Spring Boot + Spring AI agent runtime with file, shell, web tools)
- **nanobot** (lightweight Python personal agent with excellent WebUI)
- **Jarvis AI Platform** (local-first Spring Boot + Ollama)

This project is intentionally a focused, educational, self-contained Spring Boot service.

## License

Apache License 2.0
