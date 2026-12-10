# ---------- build stage ----------
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /workspace

# Dependency layer first, so source changes do not re-download the world.
COPY pom.xml .
RUN mvn -B -q dependency:go-offline

COPY src ./src
RUN mvn -B -q -DskipTests package

# ---------- runtime stage ----------
FROM eclipse-temurin:21-jre

# Run as a non-privileged user, mirroring the production setup described in the README.
RUN groupadd --system llmuser \
    && useradd --system --gid llmuser --home-dir /home/llmuser --create-home llmuser

WORKDIR /app
COPY --from=build /workspace/target/*.jar /app/app.jar

# Everything the app is allowed to touch lives under /data (mounted volume in compose).
# CONFIG_DIR is masked from the file and shell tools, so the API key in
# /data/ai-settings.json never reaches the model.
# The app binds to loopback by default; in a container it must listen on all
# interfaces for the published port to work.
ENV ALLOWED_BASE_PATH=/data/shared \
    CONFIG_DIR=/data \
    AI_SETTINGS_FILE=/data/ai-settings.json \
    TOOLS_SETTINGS_FILE=/data/tool-settings.json \
    SEARXNG_BASE_URL=http://searxng:8080 \
    SERVER_ADDRESS=0.0.0.0

# bubblewrap lets the shell tool mask CONFIG_DIR (and scrub the environment).
RUN apt-get update \
    && apt-get install -y --no-install-recommends bubblewrap \
    && rm -rf /var/lib/apt/lists/*

RUN mkdir -p /data/shared \
    && chown -R llmuser:llmuser /app /data

USER llmuser

EXPOSE 4300
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
