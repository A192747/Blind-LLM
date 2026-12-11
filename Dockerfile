# syntax=docker/dockerfile:1

# ---------- build stage ----------
FROM eclipse-temurin:25-jdk-noble AS build

WORKDIR /workspace

# Copy only the files needed to resolve the Gradle wrapper and dependencies first,
# so that Docker can reuse this layer when source code changes.
COPY gradle gradle
COPY gradlew settings.gradle.kts build.gradle.kts ./

# Maven Central sometimes answers shared CI runner IPs with HTTP 429. Retry the
# download instead of failing the whole image build, and keep the Gradle cache
# in a BuildKit mount so retries and repeated builds do not start from zero.
RUN --mount=type=cache,target=/root/.gradle \
    chmod +x gradlew \
    && for attempt in 1 2 3 4 5; do \
         echo "Resolving Gradle dependencies (attempt $attempt)"; \
         if ./gradlew --no-daemon dependencies > /dev/null; then exit 0; fi; \
         sleep $((attempt * 15)); \
       done; \
       exit 1

COPY src src

# Tests are executed by CI (see .github/workflows/ci.yml); the image only needs the runnable jar.
RUN --mount=type=cache,target=/root/.gradle \
    for attempt in 1 2 3 4 5; do \
      echo "Building boot jar (attempt $attempt)"; \
      if ./gradlew --no-daemon bootJar -x test \
          && find build/libs -maxdepth 1 -name '*.jar' ! -name '*-plain.jar' \
               -exec cp {} /workspace/app.jar \; \
          && test -f /workspace/app.jar; then \
        exit 0; \
      fi; \
      sleep $((attempt * 15)); \
    done; \
    exit 1

# ---------- runtime stage ----------
FROM eclipse-temurin:25-jre-noble AS runtime

WORKDIR /app

RUN groupadd --system app \
    && useradd --system --gid app --uid 10001 --home-dir /app --shell /usr/sbin/nologin app \
    && chown -R app:app /app

COPY --from=build --chown=app:app /workspace/app.jar /app/app.jar

# Mount a rules file here (for example: -v "$PWD/rules.txt:/app/rules.txt:ro").
# The application refuses to start when the file is missing, so PII cannot leak
# simply because the rules were not configured.
# Optionally mount a denied-paths file and set
# DENIED_PATHS_FILE_PATH=/app/denied-paths.txt to block file-system paths.
ENV RULES_FILE_PATH=/app/rules.txt \
    SERVER_PORT=8080

USER app

EXPOSE 8080

HEALTHCHECK --interval=30s --timeout=5s --start-period=20s --retries=3 \
    CMD bash -c 'exec 3<>/dev/tcp/127.0.0.1/8080' || exit 1

ENTRYPOINT ["sh", "-c", "exec java ${JAVA_OPTS:-} -jar /app/app.jar"]
