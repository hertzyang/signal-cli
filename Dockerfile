# syntax=docker/dockerfile:1
#
# Drop-in replacement image for signal-cli 0.14.11 with automatic domain-fronting front selection.
# Build context: repository root, after the distribution has been built:
#   ./gradlew installDist -Plibsignal_client_path=<path-to-libsignal-client-0.108.8.jar>
#   docker build -t signal-cli-df .
# The GitHub Actions workflow does exactly this on every push.
#
# linux/amd64 only: the bundled libsignal-client 0.108.8 jar ships Linux native code for x86_64 only.

FROM eclipse-temurin:25-jre

ARG VERSION=0.14.11
ARG REVISION=unknown

LABEL org.opencontainers.image.title="signal-cli (domain-fronting)" \
      org.opencontainers.image.description="signal-cli with automatic Signal domain-fronting front selection (priority, backoff, failover, latency probing). Drop-in replacement for Hermes Agent." \
      org.opencontainers.image.version="${VERSION}" \
      org.opencontainers.image.revision="${REVISION}" \
      org.opencontainers.image.source="https://github.com/hertzyang/signal-cli" \
      org.opencontainers.image.licenses="GPL-3.0-only" \
      org.opencontainers.image.base.name="docker.io/library/eclipse-temurin:25-jre"

RUN apt-get update \
 && apt-get install -y --no-install-recommends curl passwd \
 && rm -rf /var/lib/apt/lists/* \
 && useradd --system --uid 10001 --home-dir /home/signal --create-home --shell /usr/sbin/nologin signal \
 && install -d -o signal -g signal -m 0700 /data

COPY --chown=signal:signal build/install/signal-cli/ /opt/signal-cli/
COPY --chown=signal:signal docker/entrypoint.sh /usr/local/bin/entrypoint.sh

RUN chmod 0755 /usr/local/bin/entrypoint.sh /opt/signal-cli/bin/signal-cli

ENV HOME=/home/signal \
    SIGNAL_DATA_DIR=/data

VOLUME ["/data"]
EXPOSE 8080
USER signal

HEALTHCHECK --interval=30s --timeout=5s --start-period=30s --retries=3 \
  CMD curl -fsS http://127.0.0.1:8080/api/v1/check >/dev/null || exit 1

ENTRYPOINT ["/usr/local/bin/entrypoint.sh"]
