# Nibras video worker — the SAME Spring Boot jar as the API, started with nibras.role=video-worker (spec §2: the API process
# never runs FFmpeg). Build context is the repository root:  docker build -f services/video-worker/Dockerfile -t nibras/video-worker .
#
# NOT BUILT in the environment this was written in (no docker build was run). Things to confirm on first build:
#   * FFMPEG_URL / FFMPEG_SHA256 — pin a static build that has libx264, libsvtav1, libvmaf and aac. The worker REFUSES TO START
#     if libx264 / aac / libvmaf are missing (VideoEngine.requireCapabilities), so a wrong build fails loudly, not silently.
#   * the JDK/JRE tags below.

ARG JDK_IMAGE=eclipse-temurin:21-jdk
ARG JRE_IMAGE=eclipse-temurin:21-jre

FROM ${JDK_IMAGE} AS build
WORKDIR /src
COPY .mvn .mvn
COPY mvnw pom.xml ./
RUN ./mvnw -q -B -DskipTests dependency:go-offline
COPY src src
RUN ./mvnw -q -B -DskipTests package && cp target/*.jar /app.jar

FROM ${JRE_IMAGE}
# TO-PIN: a static ffmpeg build (x264 + SVT-AV1 + libvmaf + aac). Verify the sha256 of whatever is downloaded.
ARG FFMPEG_URL=""
ARG FFMPEG_SHA256=""
RUN apt-get update && apt-get install -y --no-install-recommends curl xz-utils ca-certificates \
 && if [ -n "$FFMPEG_URL" ]; then \
      curl -fsSL "$FFMPEG_URL" -o /tmp/ffmpeg.txz \
      && echo "$FFMPEG_SHA256  /tmp/ffmpeg.txz" | sha256sum -c - \
      && mkdir /tmp/ff && tar -xJf /tmp/ffmpeg.txz -C /tmp/ff --strip-components=1 \
      && install -m 0755 /tmp/ff/ffmpeg /tmp/ff/ffprobe /usr/local/bin/ && rm -rf /tmp/ff /tmp/ffmpeg.txz ; \
    else apt-get install -y --no-install-recommends ffmpeg ; fi \
 && rm -rf /var/lib/apt/lists/*
RUN useradd --system --uid 10001 --no-create-home nibras
COPY --from=build /app.jar /app/app.jar
USER 10001
ENV NIBRAS_ROLE=video-worker \
    VIDEO_WORKER_ENABLED=true \
    VIDEO_TMP_DIR=/tmp/video-worker \
    SPRING_RABBITMQ_LISTENER_SIMPLE_AUTO_STARTUP=false \
    JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=60 -XX:+ExitOnOutOfMemoryError"
# Run with:  --read-only --tmpfs /tmp:rw,size=2g --cap-drop ALL --security-opt no-new-privileges  (see docker-compose.yml)
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
