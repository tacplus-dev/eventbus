# EventBus Release Image
# Distroless Java 21 base with no shell.
# The launcher binary reads LAUNCH_CMD and supervises the java process.

# Every FROM is pinned by digest (#31), so the image builds from the same bases until a
# commit moves a digest: refresh a base by moving its digest when it publishes fixes.
# security-baseline.json names the base images by these digests: regenerate it
# (looper-scan baseline) in the commit that moves it.

# The launcher is a pinned tacplus-dev/launcher release, verified by its sha256
# (the release's checksums.txt) before it goes into the image (#14).
ARG LAUNCHER_VERSION=v0.1.1
ARG LAUNCHER_SHA256_AMD64=f1c6685461b798eb5fc438e87db1012afccef77256d40bd8879078881a6c1a88
ARG LAUNCHER_SHA256_ARM64=34a6a263673fd53f7c55a0520068b0f218a6b8c35bcb6d18fa949808e01c3119

FROM alpine:3.24@sha256:f59abe656b692d901e184be3445e084786602108599d2a51d229c0f5a48c71bf AS launcher
ARG TARGETARCH
ARG LAUNCHER_VERSION
ARG LAUNCHER_SHA256_AMD64
ARG LAUNCHER_SHA256_ARM64
RUN case "${TARGETARCH}" in \
      amd64) sum="${LAUNCHER_SHA256_AMD64}" ;; \
      arm64) sum="${LAUNCHER_SHA256_ARM64}" ;; \
      *) echo "no launcher pinned for ${TARGETARCH}" >&2; exit 1 ;; \
    esac \
 && wget -q -O /launcher "https://github.com/tacplus-dev/launcher/releases/download/${LAUNCHER_VERSION}/launcher-linux-${TARGETARCH}" \
 && echo "${sum}  /launcher" | sha256sum -c - \
 && chmod 0755 /launcher

# Pre-create /var/lib/eventbus with correct ownership for nonroot (65532).
FROM busybox:1.38.0@sha256:a46257e06c82ad85242d0d38077d0a52d9896389ca60a1a59d3463db586e5fa4 AS setup
RUN mkdir -p /var/lib/eventbus/data

# gcr.io/distroless/java21-debian13:latest, moved 2026-12-10 to the build carrying glibc 2.41-12+deb13u6 (CVE-2026-136270).
FROM gcr.io/distroless/java21-debian13@sha256:29750d2a367acdc928604e0e188e7ca8025ee29b0e6d19eae15a72e4e43dc8fe

ARG BUILD_DATE
ARG VCS_REF
ARG VERSION

LABEL org.opencontainers.image.created="${BUILD_DATE}" \
      org.opencontainers.image.authors="Jody Scott <jody@thescottsweb.com>" \
      org.opencontainers.image.version="${VERSION}" \
      org.opencontainers.image.revision="${VCS_REF}" \
      org.opencontainers.image.vendor="tacplus.dev" \
      org.opencontainers.image.title="EventBus" \
      org.opencontainers.image.description="Event bus service with embedded Kafka broker"

COPY --from=setup --chown=65532:65532 /var/lib/eventbus /var/lib/eventbus
COPY server/target/event-bus.jar /app/event-bus.jar

COPY --from=launcher /launcher /usr/local/bin/launcher

USER nonroot

ENV LAUNCH_CMD="java -XX:+UseG1GC -XX:MaxGCPauseMillis=20 -XX:InitiatingHeapOccupancyPercent=35 -Djava.awt.headless=true -jar /app/event-bus.jar"
# The launcher's probe is plaintext without HEALTH_CA, so it probes the chassis's
# plaintext grpc.health.v1 listener (health_probe_port, 8444), as the kubelet does,
# never TLS 8443 (#46).
ENV HEALTH_PORT=8444

VOLUME /var/lib/eventbus/data

ENTRYPOINT ["launcher"]
