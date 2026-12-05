# syntax=docker/dockerfile:1.7

FROM docker.io/library/node:26.13.1-bookworm-slim AS frontend-build
WORKDIR /workspace/frontend
COPY frontend/package.json frontend/package-lock.json ./
RUN npm ci
COPY frontend/ ./
RUN npm run build

FROM docker.io/library/eclipse-temurin:25-jdk-noble AS app-build
ENV GRADLE_USER_HOME=/root/.gradle \
    GRADLE_OPTS="-Xmx1200m -XX:ActiveProcessorCount=2 -Dorg.gradle.parallel=false"
WORKDIR /workspace
RUN apt-get update \
    && apt-get install -y --no-install-recommends ca-certificates cmake g++ ninja-build \
    && rm -rf /var/lib/apt/lists/*
COPY . ./
COPY --from=frontend-build /workspace/frontend/dist ./frontend/dist
RUN cmake -S core/ort-ops/src/main/cpp -B /tmp/ljq4 -G Ninja -DCMAKE_BUILD_TYPE=Release \
    && cmake --build /tmp/ljq4 --parallel 2 \
    && bash gradlew -p backend test installDist --no-daemon --no-configuration-cache

FROM docker.io/library/eclipse-temurin:25-jre-noble AS runtime
ENV APP_PORT=8080 \
    MUSIC_ROOT=/music \
    WEB_ROOT=/opt/latentjam/www \
    LATENTJAM_MODEL_DIR=/opt/latentjam/models \
    LATENTJAM_ORT_OPERATORS=/opt/latentjam/lib/libljq4.so \
    ANALYSIS_BATCH_SIZE=4 \
    JAVA_TOOL_OPTIONS="-Xms128m -Xmx768m -XX:MaxDirectMemorySize=256m -XX:ActiveProcessorCount=2 -XX:+ExitOnOutOfMemoryError --enable-native-access=ALL-UNNAMED"
RUN apt-get update \
    && apt-get install -y --no-install-recommends ca-certificates curl ffmpeg libchromaprint-tools libstdc++6 \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --system --gid 10001 latentjam \
    && useradd --system --uid 10001 --gid latentjam --home-dir /opt/latentjam --create-home latentjam \
    && install -d -o latentjam -g latentjam /music /data/metadata/artwork /opt/latentjam/lib /opt/latentjam/models /opt/latentjam/www /opt/latentjam/licenses
COPY --from=app-build --chown=latentjam:latentjam /workspace/backend/build/install/latentjam-web-backend /opt/latentjam/app
COPY --from=app-build --chown=latentjam:latentjam /tmp/ljq4/libljq4.so /opt/latentjam/lib/libljq4.so
COPY --from=app-build --chown=latentjam:latentjam /workspace/androidApp/src/main/assets/ml/ /opt/latentjam/models/
COPY --from=app-build --chown=latentjam:latentjam /workspace/frontend/dist/ /opt/latentjam/www/
COPY --from=app-build --chown=latentjam:latentjam /workspace/LICENSE /opt/latentjam/licenses/LICENSE
COPY --from=app-build --chown=latentjam:latentjam /workspace/NOTICE /opt/latentjam/licenses/NOTICE
EXPOSE 8080
USER 10001:10001
HEALTHCHECK --interval=30s --timeout=5s --start-period=60s --retries=5 \
  CMD curl --fail --silent http://127.0.0.1:${APP_PORT}/health || exit 1
ENTRYPOINT ["/opt/latentjam/app/bin/latentjam-web-backend"]
