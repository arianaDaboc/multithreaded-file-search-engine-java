# syntax=docker/dockerfile:1
# Live demo image: the web UI in demo mode, searching a bundled slice of the Linux kernel source.
#   docker build -t file-search-demo .
#   docker run --rm -p 8080:8080 file-search-demo    ->  http://localhost:8080

# ---- 1. build the application jar ----
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml .
RUN mvn -B -ntp -q dependency:go-offline
COPY src src
RUN mvn -B -ntp -q -DskipTests package && cp target/multithreaded-file-search-*.jar /app.jar

# ---- 2. fetch the demo corpus (only the listed folders are extracted) ----
FROM debian:bookworm-slim AS corpus
ARG LINUX_VERSION=6.8
ARG CORPUS_DIRS="kernel mm fs/ext4 net/ipv4 include/linux lib ipc init block crypto"
RUN apt-get update && apt-get install -y --no-install-recommends ca-certificates curl xz-utils \
    && rm -rf /var/lib/apt/lists/*
RUN set -eux; \
    paths="linux-${LINUX_VERSION}/COPYING"; \
    for d in ${CORPUS_DIRS}; do paths="$paths linux-${LINUX_VERSION}/$d"; done; \
    curl -fsSL "https://cdn.kernel.org/pub/linux/kernel/v6.x/linux-${LINUX_VERSION}.tar.xz" \
      | tar -xJ -C /tmp $paths; \
    mv "/tmp/linux-${LINUX_VERSION}" /corpus

# ---- 3. runtime ----
FROM eclipse-temurin:21-jre
RUN groupadd --system app && useradd --system --gid app --home /app app
WORKDIR /app
COPY --from=corpus --chown=root:root /corpus /app/corpus
COPY --from=build /app.jar /app/app.jar
# The corpus is read-only for the app user; nothing in the image can be changed by a visitor.
RUN chmod -R a-w /app/corpus
USER app
ENV SPRING_PROFILES_ACTIVE=demo \
    PORT=8080 \
    JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=70 -XX:+UseSerialGC -Xss512k"
EXPOSE 8080
HEALTHCHECK --interval=30s --timeout=5s --start-period=40s \
  CMD curl -fsS "http://localhost:${PORT}/api/defaults" > /dev/null || exit 1
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
