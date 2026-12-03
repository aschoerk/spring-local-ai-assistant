# Spring Local AI Assistant

A Spring Boot example application that provides an AI chat assistant (via OpenAI-compatible providers like OpenRouter) with tool calling support for:

- Internet search via a local [SearXNG](https://docs.searxng.org/) instance (default `http://localhost:8888`)
- System information (CPU, memory, disks, processes via OSHI)
- Restricted file operations on directories shared with the running user (e.g. `llmuser`)

Includes a simple Single Page Application (SPA) chat UI + dashboards.

Designed to run as a non-privileged user (`llmuser`) on Linux (tested concepts for CachyOS/Arch).

## Features

- Configurable model and API key via environment variables
- Web UI with a settings page for the LLM connection, web search and tool limits
- Tool calling so the LLM can search the web, inspect the system, or work with files when needed
- Secure-ish file operations limited to a configurable base path (prevents path traversal)
- Modern-ish SPA served from Spring Boot static resources
- Open source (Apache 2.0)

## Prerequisites

- Java 21+
- Maven 3.8+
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

## Run

```bash
./mvnw spring-boot:run
```

Then open http://localhost:8080

As `llmuser` you can run it directly (no sudo needed).

## Settings page

Open http://localhost:8080/settings.html (also reachable via **⚙ Settings** in the chat header).
It changes and persists the following without restarting the application:

- **LLM connection** – provider, base URL, API key, model (searchable picker) and temperature,
  with *Test provider* and *Test model* buttons.
- **Web search (SearXNG)** – base URL, language, categories, result count, timeout and output
  limit, plus a *Test search* box. An empty base URL disables web search.
- **Shell and file tools** – allowed base path, whether the shell tool is enabled, its timeout
  and output limit.

Values are written to `ai-settings.json` / `tool-settings.json` (configurable via
`AI_SETTINGS_FILE` / `TOOLS_SETTINGS_FILE`). The environment variables above only provide
defaults for a fresh installation.

> The `/api/settings` endpoints have no authentication. Bind the app to localhost
> (`--server.address=127.0.0.1`) if other users share the machine.

## Better Alternatives

If you do not specifically need a Spring Boot learning example:

- **ClawRunr** (pure Java / Spring Boot + Spring AI agent runtime with file, shell, web tools)
- **nanobot** (lightweight Python personal agent with excellent WebUI)
- **Jarvis AI Platform** (local-first Spring Boot + Ollama)

This project is intentionally a focused, educational, self-contained Spring Boot service.

## License

Apache License 2.0
