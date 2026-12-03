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
ENV ALLOWED_BASE_PATH=/data/shared \
    AI_SETTINGS_FILE=/data/ai-settings.json \
    TOOLS_SETTINGS_FILE=/data/tool-settings.json \
    SEARXNG_BASE_URL=http://searxng:8080

RUN mkdir -p /data/shared \
    && chown -R llmuser:llmuser /app /data

USER llmuser

EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
