# Spring Local AI Assistant

A Spring Boot example application that provides an AI chat assistant (via OpenAI-compatible providers like OpenRouter) with tool calling support for:

- Internet search (optional Tavily)
- System information (CPU, memory, disks, processes via OSHI)
- Restricted file operations on directories shared with the running user (e.g. `llmuser`)

Includes a simple Single Page Application (SPA) chat UI + dashboards.

Designed to run as a non-privileged user (`llmuser`) on Linux (tested concepts for CachyOS/Arch).

## Features

- Configurable model and API key via environment variables
- Tool calling so the LLM can search the web, inspect the system, or work with files when needed
- Secure-ish file operations limited to a configurable base path (prevents path traversal)
- Modern-ish SPA served from Spring Boot static resources
- Open source (Apache 2.0)

## Prerequisites

- Java 21+
- Maven 3.8+
- OpenRouter (or other OpenAI-compatible) API key
- Optional: Tavily API key for better web search (free tier available)

## Configuration

Set environment variables before starting:

```bash
export OPENROUTER_API_KEY=sk-or-v1-...
export AI_MODEL=anthropic/claude-3.5-sonnet   # or any OpenRouter model id
export ALLOWED_BASE_PATH=/home/llmuser/shared   # directories you share with llmuser
export TAVILY_API_KEY=tvly-...   # optional
```

Or put them in `application.yml` / a local profile (do not commit secrets).

## Run

```bash
./mvnw spring-boot:run
```

Then open http://localhost:8080

As `llmuser` you can run it directly (no sudo needed).

## Better Alternatives

If you do not specifically need a Spring Boot learning example:

- **ClawRunr** (pure Java / Spring Boot + Spring AI agent runtime with file, shell, web tools)
- **nanobot** (lightweight Python personal agent with excellent WebUI)
- **Jarvis AI Platform** (local-first Spring Boot + Ollama)

This project is intentionally a focused, educational, self-contained Spring Boot service.

## License

Apache License 2.0
