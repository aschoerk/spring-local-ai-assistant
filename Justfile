# Local development tasks for spring-local-ai-assistant.
#
#   just                 # list the recipes
#   just docker-up       # start app + SearXNG + WireMock (debug port included)
#   just run-as          # start the jar as llmuser from $HOME/slai
#
set shell := ["bash", "-uc"]

compose := "docker compose"
jar := "target/spring-local-ai-assistant-0.1.0-SNAPSHOT.jar"

# Defaults for `just run-as`; override per call:
#   just run-as llmuser /tmp/llmuser-run
app_user := "llmuser"
# Empty = $HOME/slai of the target user (e.g. /home/llmuser-sub/slai).
run_dir := ""
debug_port := "5005"

# Show the available recipes.
default:
    @just --list

# ---------------------------------------------------------------- docker stack

# Start the local test stack in the background, including the JDWP debug port.
# Rebuilds the app image and prints the reachable URLs.
docker-up:
    DEBUG_PORT={{debug_port}} {{compose}} up --build --detach
    @echo
    @echo "chat       http://localhost:4300"
    @echo "settings   http://localhost:4300/angular/settings"
    @echo "searxng    http://localhost:8888"
    @echo "wiremock   http://localhost:9100/v1/models"
    @echo "debug      localhost:{{debug_port}} (agentlib:jdwp, suspend=n)"

# Follow the stack logs, optionally for a single service.
docker-logs service="":
    @if [[ -n "{{service}}" ]]; then \
        {{compose}} logs --follow --tail=100 "{{service}}"; \
    else \
        {{compose}} logs --follow --tail=100; \
    fi

# Show the state of the stack.
docker-ps:
    {{compose}} ps

# Stop the stack, keeping the app-data volume.
docker-down:
    {{compose}} down

# Stop the stack and delete its data volume (persisted settings, sandbox).
docker-clean:
    {{compose}} down --volumes

# --------------------------------------------------------- start as llmuser

# Build the jar and start it as an unprivileged user.
run-as user=app_user directory=run_dir port=debug_port: build
    #!/usr/bin/env bash
    # Examples:
    #   just run-as                                   # llmuser in $HOME/slai
    #   just run-as llmuser /tmp/llmuser-run          # other working directory
    #   just run-as llmuser "" 5006                   # $HOME/slai, other debug port
    #   just run-as llmuser "" ""                     # $HOME/slai, no debug agent
    #
    # The target user normally cannot read the checkout (home directories are
    # 0700), so the jar is installed into the run directory first. Settings files
    # and the file/shell sandbox are created below that directory. `sudo` may
    # prompt for your password — run this from your own terminal.
    set -euo pipefail

    # Parameters are not exported to script recipes, so bind them here.
    user="{{user}}"
    directory="{{directory}}"
    port="{{port}}"

    # The `build` dependency ran as the invoking user, which is usually not the
    # owner of the checkout. That leaves target/ owned by the invoking user, and
    # the next `mvn` run of the checkout owner fails with "Operation not permitted"
    # when it tries to rewrite a file it does not own. Hand the build output
    # back to the owner of the checkout so the two can be used side by side.
    checkout_owner="$(stat -c %U .)"
    if [[ -d target && "$(id -un)" != "$checkout_owner" ]]; then
        echo "==> returning target/ to $checkout_owner"
        if [[ "$(id -u)" == "0" ]]; then
            chown -R "$checkout_owner" target
        else
            sudo chown -R "$checkout_owner" target
        fi
    fi

    if ! command -v java >/dev/null 2>&1; then
        echo "error: java not found on PATH" >&2
        exit 1
    fi
    if ! id -u "$user" >/dev/null 2>&1; then
        echo "error: unknown user '$user'" >&2
        exit 1
    fi

    # Default run directory: $HOME/slai of the target user.
    if [[ -z "$directory" ]]; then
        directory="$(getent passwd "$user" | cut -d: -f6)/slai"
    fi

    # The settings file and the file/shell sandbox default to the run directory.
    if [[ ! -d "$directory" ]]; then
        echo "==> creating $directory"
        sudo install -d -o "$user" -g "$user" -m 0755 "$directory"
    fi
    sudo install -d -o "$user" -g "$user" -m 0755 "$directory/shared"

    echo "==> installing {{jar}} as $directory/app.jar"
    sudo install -o "$user" -g "$user" -m 0644 "{{jar}}" "$directory/app.jar"

    jdwp=""
    if [[ -n "$port" ]]; then
        jdwp="-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=127.0.0.1:$port"
        echo "==> remote debugging on port $port"
    fi

    echo "==> starting as $user in $directory"
    # No `sudo -i` here: it rebuilds the command by joining arguments with spaces,
    # which strips the quotes inside `bash -c "…"`. `sudo -u` passes argv through
    # unchanged, and `env` supplies exactly the environment the app needs.
    exec sudo -u "$user" -- env \
        HOME="$directory" \
        PATH="/usr/local/bin:/usr/bin:/bin" \
        ALLOWED_BASE_PATH="$directory/shared" \
        CONFIG_DIR="$directory" \
        AI_SETTINGS_FILE="$directory/ai-settings.json" \
        TOOLS_SETTINGS_FILE="$directory/tool-settings.json" \
        CHAT_DB_FILE="$directory/chat-history" \
        SEARXNG_BASE_URL="${SEARXNG_BASE_URL:-http://localhost:8888}" \
        AI_PROVIDER="${AI_PROVIDER:-openrouter}" \
        AI_BASE_URL="${AI_BASE_URL:-}" \
        AI_API_KEY="${AI_API_KEY:-${OPENROUTER_API_KEY-}}" \
        AI_MODEL="${AI_MODEL:-anthropic/claude-3.5-sonnet}" \
        AI_TEMPERATURE="${AI_TEMPERATURE:-0.7}" \
        SHELL_ENABLED="${SHELL_ENABLED:-true}" \
        SERVER_PORT="${SERVER_PORT:-4300}" \
        bash -c "cd '$directory' && exec java $jdwp -jar app.jar"

# Stop the java process running as the given user (for `just run-as`).
stop-as user=app_user:
    sudo pkill -u {{user}} -f "java .*-jar app.jar" || echo "no java process for {{user}}"

# ------------------------------------------------------------------ build/test

# Compile and package the application (tests skipped).
build:
    mvn -B -q -DskipTests package

# Run the unit tests.
test:
    mvn -B test

# Run the tests with JaCoCo coverage, enforce the minimum and open the report.
coverage:
    mvn -B verify
    @echo
    @echo "report: target/site/jacoco/index.html"
    @command -v xdg-open >/dev/null 2>&1 && xdg-open target/site/jacoco/index.html || true

# Compile the application without packaging.
compile:
    mvn -B -q compile

# ---------------------------------------------------------------- UI tests

# Install the Playwright test dependencies (once).
ui-install:
    cd e2e && npm install --no-audit --no-fund

# Build the Angular UI into src/main/resources/static/angular.
ui-build:
    cd ui && npm install --no-audit --no-fund && npm run build

# Run the Playwright UI tests against the static pages (no Java app needed).
# The tests serve the built Angular bundle, so it is rebuilt first.
ui-test: ui-build
    cd e2e && npx playwright test

# Run the UI tests headed and open the HTML report afterwards.
ui-test-headed:
    cd e2e && npx playwright test --headed
    cd e2e && npx playwright show-report
