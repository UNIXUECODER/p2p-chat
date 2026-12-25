# Multi-stage build for the standalone P2P-Chat Relay & Discovery Server
FROM eclipse-temurin:21-jdk-jammy AS builder
WORKDIR /workspace

COPY gradlew settings.gradle.kts build.gradle.kts ./
COPY gradle ./gradle
COPY core-model ./core-model
COPY core-identity ./core-identity
COPY core-discovery ./core-discovery
COPY core-network ./core-network
COPY core-storage ./core-storage
COPY relay-server ./relay-server

ENV GRADLE_OPTS="-Xmx512m -Dorg.gradle.daemon=false"

# Trim settings.gradle.kts to only the modules relay-server depends on so Docker builds stay fast
# and don't need native libsignal-client or unused daemon modules.
RUN printf 'rootProject.name = "p2p-chat"\ninclude("core-identity","core-model","core-discovery","core-network","core-storage","relay-server")\n' > settings.gradle.kts \
    && chmod +x gradlew \
    && ./gradlew :relay-server:installDist --no-daemon

FROM eclipse-temurin:21-jre-jammy
RUN groupadd --system p2prelay && useradd --system --gid p2prelay --create-home p2prelay

WORKDIR /app
COPY --from=builder /workspace/relay-server/build/install/relay-server /app/relay-server

RUN mkdir -p /data && chown -R p2prelay:p2prelay /data /app
USER p2prelay

ENV P2PCHAT_RELAY_PORT=9100 \
    P2PCHAT_RELAY_DATA_DIR=/data \
    P2PCHAT_RELAY_PUBLIC_HOST="" \
    P2PCHAT_RELAY_PUBLIC_PORT=""

VOLUME ["/data"]
EXPOSE 9100/tcp

ENTRYPOINT ["/app/relay-server/bin/relay-server"]
