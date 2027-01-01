# syntax=docker/dockerfile:1

ARG WEB_STAGE=web-build
ARG BACKEND_STAGE=build

# Build the SvelteKit static PWA bundle natively on the build host
FROM --platform=$BUILDPLATFORM oven/bun:1.5.0-alpine@sha256:7e147893b5d516a55e86dddb9e2613c9ff255533f43d88ae870f5fc86e897645 AS web-build
WORKDIR /web

COPY web/package.json web/bun.lock ./
RUN bun install --frozen-lockfile

COPY web/ ./
RUN bun run build

# Bytecode is platform-independent: build natively, even for a cross-platform image
FROM --platform=$BUILDPLATFORM eclipse-temurin:25.0.5.1_2-jdk-noble@sha256:4b8048a40721206a8880e8cd3a6a699fb3d94be4afb5c8ff587bbd8b303149a1 AS build
WORKDIR /src

# Copy only the build scripts and version catalog, then download every jar the build needs. This layer changes only
# with the build scripts, so a source-only change reuses it from the layer cache and builds without downloading
# anything (Maven Central rate-limits CI runners that download on every build).
COPY gradlew settings.gradle.kts build.gradle.kts gradle.properties .java-version ./
COPY gradle/ gradle/
COPY build-logic/ build-logic/
COPY miru-core/build.gradle.kts miru-core/
COPY miru-runtime/build.gradle.kts miru-runtime/
COPY miru-services/build.gradle.kts miru-services/
COPY miru-auth/build.gradle.kts miru-auth/
COPY miru-analytics/build.gradle.kts miru-analytics/
COPY miru-persistence/build.gradle.kts miru-persistence/
COPY miru-adapters/build.gradle.kts miru-adapters/
COPY miru-importers/build.gradle.kts miru-importers/
COPY miru-api/build.gradle.kts miru-api/
COPY miru-app/build.gradle.kts miru-app/
RUN ./gradlew --no-daemon --quiet downloadDependencies

# Only main sources: test and detekt config changes keep this layer and the build cached
COPY miru-core/src/main/ miru-core/src/main/
COPY miru-runtime/src/main/ miru-runtime/src/main/
COPY miru-services/src/main/ miru-services/src/main/
COPY miru-auth/src/main/ miru-auth/src/main/
COPY miru-analytics/src/main/ miru-analytics/src/main/
COPY miru-persistence/src/main/ miru-persistence/src/main/
COPY miru-adapters/src/main/ miru-adapters/src/main/
COPY miru-importers/src/main/ miru-importers/src/main/
COPY miru-api/src/main/ miru-api/src/main/
COPY miru-app/src/main/ miru-app/src/main/
# Keep only the jar: deleting the build output and the Gradle caches it filled in the same RUN keeps them out of the
# layer, which the GitHub Actions layer cache exports on every source change
RUN ./gradlew --no-daemon :miru-app:shadowJar \
    && mv miru-app/build/libs/miru-all.jar /miru-all.jar \
    && rm -rf build miru-*/build build-logic/build /root/.gradle

# Optional CI fast path: when CI has already built the platform-independent fat JAR and static PWA
# once in an upstream job, it places them under .ci-prebuilt/ and passes WEB_STAGE=prebuilt-web
# and BACKEND_STAGE=prebuilt-backend so multi-arch image builds skip recompiling per architecture.
# Local `docker build .` defaults to web-build / build and ignores these stages completely.
FROM scratch AS prebuilt-web
COPY .ci-prebuilt/web-build /web/build

FROM scratch AS prebuilt-backend
COPY .ci-prebuilt/miru-all.jar /miru-all.jar

# hadolint ignore=DL3006
FROM ${WEB_STAGE} AS web-artifacts
# hadolint ignore=DL3006
FROM ${BACKEND_STAGE} AS backend-artifacts

# Pre-extract the target architecture's SQLite native library into a read-only directory and strip
# unused cross-platform native libraries (other OS/arches) from the container JAR.
# This lets runtime containers mount /tmp with noexec,nosuid,nodev while shrinking the image.
FROM --platform=$BUILDPLATFORM eclipse-temurin:25.0.5.1_2-jdk-noble@sha256:4b8048a40721206a8880e8cd3a6a699fb3d94be4afb5c8ff587bbd8b303149a1 AS app-prepare
ARG TARGETARCH
WORKDIR /work
COPY --from=backend-artifacts /miru-all.jar /in/miru-all.jar
RUN set -eu; \
    case "${TARGETARCH}" in \
        amd64) sqlite_arch="x86_64" ;; \
        arm64) sqlite_arch="aarch64" ;; \
        *) echo "Unsupported TARGETARCH: ${TARGETARCH}" >&2; exit 1 ;; \
    esac; \
    mkdir -p /out/native; \
    jar xf /in/miru-all.jar; \
    grep -q "^Main-Class: app.hononeko.miru.ApplicationKt" META-INF/MANIFEST.MF; \
    cp "org/sqlite/native/Linux/${sqlite_arch}/libsqlitejdbc.so" /out/native/libsqlitejdbc.so; \
    chmod 0555 /out/native/libsqlitejdbc.so; \
    rm -rf org/sqlite/native; \
    mv META-INF/MANIFEST.MF /tmp/MANIFEST.MF; \
    jar cfm /out/miru-all.jar /tmp/MANIFEST.MF .; \
    chmod 0444 /out/miru-all.jar; \
    rm -rf /work/* /in /tmp/MANIFEST.MF

FROM eclipse-temurin:25.0.5.1_2-jdk-noble@sha256:4b8048a40721206a8880e8cd3a6a699fb3d94be4afb5c8ff587bbd8b303149a1 AS jre-build
RUN jlink \
    --add-modules java.base,java.logging,java.management,java.naming,java.net.http,java.security.jgss,java.security.sasl,java.sql,java.xml,jdk.charsets,jdk.crypto.ec,jdk.management,jdk.unsupported,jdk.zipfs \
    --strip-debug \
    --no-man-pages \
    --no-header-files \
    --compress=zip-6 \
    --output /opt/jre \
    && mkdir -p /data \
    && chmod 0750 /data

# Compile Miru's native image downscaler / WebP-JPEG encoder natively for TARGETARCH.
# Bundles libgcc_s.so.1 with RPATH=$ORIGIN so base-nossl-debian13 stays OpenSSL-free and minimal.
FROM rust:1.101.0-trixie@sha256:5acc77a1b13f4770295cabb9bec92ad15fea1f773af2e468a26af954b2fb31be AS native-img-build
SHELL ["/bin/bash", "-euo", "pipefail", "-c"]
WORKDIR /native
COPY native/miru-img/Cargo.toml native/miru-img/Cargo.lock ./
COPY native/miru-img/src/ src/
RUN RUSTFLAGS="-C link-arg=-Wl,-rpath,\$ORIGIN" cargo build --locked --release \
    && mkdir -p /out/native \
    && cp target/release/libmiru_img.so /out/native/libmiru_img.so \
    && cp "$(ldd target/release/libmiru_img.so | awk '/libgcc_s\.so\.1/{print $3}')" /out/native/libgcc_s.so.1 \
    && chmod 0555 /out/native/* \
    && rm -rf target /usr/local/cargo/registry /usr/local/cargo/git

# Hardened shell-less, package-manager-less, OpenSSL-less Distroless glibc base (7 Debian 13 packages).
# Pinned by multi-arch OCI index digest (amd64 + arm64).
FROM gcr.io/distroless/base-nossl-debian13:nonroot@sha256:a6d287ece9070d33e24682f426e24c95f3ee30ca5a5ffc0826d6be87aba0441b
ARG VERSION=dev
LABEL org.opencontainers.image.title="miru" \
      org.opencontainers.image.description="Lightweight media server telemetry, live stream monitor, playback history tracker, and library stats engine" \
      org.opencontainers.image.source="https://github.com/hononeko/miru" \
      org.opencontainers.image.licenses="Apache-2.0" \
      org.opencontainers.image.version="${VERSION}"

# G1PeriodicGCSystemLoadThreshold=0.0 disables the host-wide getloadavg() gate so idle Miru containers
# still uncommit heap after 30s of GC inactivity even when other workloads are active on the host.
# InitialHeapSize=32m + ErgoHeapSizeLimit=512m keep hosts without a --memory limit (e.g. Unraid) at a
# 32 MiB initial heap, 1 MiB G1 regions, and a 512 MiB ergonomic max heap while still honoring smaller
# cgroup limits via MaxRAMPercentage=50.0 (e.g. 256 MiB max heap under --memory=512m).
ENV JAVA_HOME=/opt/java/openjdk \
    PATH="/opt/java/openjdk/bin:${PATH}" \
    MALLOC_ARENA_MAX=2 \
    MALLOC_TRIM_THRESHOLD_=65536 \
    JDK_JAVA_OPTIONS="-XX:+UseCompactObjectHeaders -XX:+UseG1GC -XX:InitialHeapSize=32m -XX:MaxRAMPercentage=50.0 -XX:ErgoHeapSizeLimit=512m -XX:MinHeapFreeRatio=10 -XX:MaxHeapFreeRatio=25 -XX:G1PeriodicGCInterval=30000 -XX:-G1PeriodicGCInvokesConcurrent -XX:G1PeriodicGCSystemLoadThreshold=0.0 -XX:ReservedCodeCacheSize=48m -XX:MaxDirectMemorySize=48m -XX:+ExitOnOutOfMemoryError" \
    SQLITE_PATH="/data/miru.db" \
    STATIC_WEB_DIR="/opt/miru/static" \
    MIRU_BUILD_VERSION="${VERSION}"

# App code, JRE, static assets, and native library are owned by root (read-only to UID 10001).
# Only /data is owned by UID/GID 10001 so named volumes keep existing ownership compatibility.
COPY --from=jre-build --chown=0:0 /opt/jre /opt/java/openjdk
COPY --from=jre-build --chown=10001:10001 /data /data
COPY --from=app-prepare --chown=0:0 /out/miru-all.jar /opt/miru/miru-all.jar
COPY --from=app-prepare --chown=0:0 /out/native /opt/miru/native
COPY --from=native-img-build --chown=0:0 /out/native /opt/miru/native
COPY --from=web-artifacts --chown=0:0 /web/build /opt/miru/static

USER 10001:10001
WORKDIR /data
EXPOSE 8080

ENTRYPOINT ["/opt/java/openjdk/bin/java", "--enable-native-access=ALL-UNNAMED", "-Dorg.sqlite.lib.path=/opt/miru/native", "-Dorg.sqlite.lib.name=libsqlitejdbc.so", "-Dmiru.image.lib.path=/opt/miru/native/libmiru_img.so", "-jar", "/opt/miru/miru-all.jar"]
