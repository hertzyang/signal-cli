# signal-cli (domain-fronting)

A minimal, drop-in replacement for [AsamK/signal-cli](https://github.com/AsamK/signal-cli) `0.14.11`
with **automatic Signal domain-fronting** ("censorship circumvention", ported from the official Signal Android app)
and a small self-managing front selector.

The daemon API is unchanged (`/api/v1/rpc`, `/api/v1/events`, `/api/v1/check`), so clients such as
[Hermes Agent](https://github.com/NousResearch/hermes-agent) work without modification — just point their
Signal gateway at this container.

> Unofficial, community build. Not affiliated with or endorsed by Signal Messenger LLC or the Hermes Agent project.
> Licensed under GPL-3.0 (same as upstream).

## What is different from upstream

- New global flag `--censorship-circumvention` (or config key `censorshipCircumvention: true`).
  No other options: front selection is **automatic only**.
- Front pool (Fastly group from Signal-Android's `SignalServiceNetworkAccess.kt`):
  `githubassets` → `redditstatic` → `pinterest` (priority order).
- `FrontManager` (OkHttp path: REST / CDN / storage / CDSI / SVR2):
  - priority + latency score (`EWMA + rank * 20 ms`);
  - exponential backoff on failures/5xx/429 (`5s → … → 120s`), reset on success;
  - automatic failover on failure, in-request retarget when the body is replayable (up to 3 fronts);
  - background probing every 30 s (parallel; `GET https://<front>/api/v1/check` with Signal's Fastly `Host`),
    switches to a clearly faster front (15 ms hysteresis).
- `libsignal`'s chat WebSocket fronting is enabled via the official
  `LibSignalNetworkExtensions.applyConfiguration(...)` call (its internal route list lives in libsignal).
- `--tls-proxy` still wins over `--censorship-circumvention` when both are given.

The patch is intentionally small: 10 files, +671 / −12 lines relative to upstream `v0.14.11`
(most of it is the new `FrontManager.java` and `CensorshipCircumventionConfig.java`).

## Image

Built and pushed on every commit by GitHub Actions:

- `ghcr.io/hertzyang/signal-cli:latest`
- `ghcr.io/hertzyang/signal-cli:v0.14.11` (upstream version)
- `ghcr.io/hertzyang/signal-cli:sha-<short-sha>`

`linux/amd64` only: the bundled `libsignal-client` jar contains Linux native code for x86_64 only.

The package may be private by default on GHCR; either make it public in the package settings or
`docker login ghcr.io` on the host.

## Quick start (Hermes Agent)

1. Link the bot number once (QR / `sgnl://` link is printed; if not in a TTY, use
   `docker run ...` with `-it` or run the `link` command on a host with signal-cli and reuse the data dir):

   ```bash
   docker run --rm -it -v signal-data:/data \
     ghcr.io/hertzyang/signal-cli:latest link -n HermesAgent
   ```

   Scan it in Signal → Settings → Linked devices. (`link` is called without `-a` automatically.)

2. Add it next to Hermes:

   ```yaml
   services:
     signal-cli:
       image: ghcr.io/hertzyang/signal-cli:latest
       restart: unless-stopped
       volumes:
         - signal-data:/data
       environment:
         SIGNAL_ACCOUNT: "+14248359212"   # optional if only one account is in the data dir
       # Do NOT publish 8080 publicly: the daemon has no authentication.
       # healthcheck is built into the image: curl http://127.0.0.1:8080/api/v1/check

     hermes:
       # ... your existing hermes-agent service
       depends_on:
         - signal-cli
       # In Hermes set the Signal gateway URL to: http://signal-cli:8080
   ```

   In Hermes: `hermes gateway setup` → Signal → HTTP URL `http://signal-cli:8080` → account number →
   allowed users.

3. If Hermes runs directly on the host instead of Docker, publish only to loopback:
   `-p 127.0.0.1:8080:8080` and point Hermes at `http://127.0.0.1:8080`.

### Container behaviour

| Item | Value |
|---|---|
| Default command | `signal-cli --data-dir /data [-a $SIGNAL_ACCOUNT] --censorship-circumvention daemon --http=0.0.0.0:8080 --no-receive-stdout` |
| Data volume | `/data` (owned by uid/gid `10001`; named volumes work out of the box, bind mounts need `chown -R 10001:10001`) |
| User | `signal` (uid `10001`) |
| Port | `8080` (HTTP JSON-RPC + SSE) |
| Healthcheck | `curl -fsS http://127.0.0.1:8080/api/v1/check` every 30 s |
| `SIGNAL_ACCOUNT` | adds `-a <account>` (ignored for `link`) |
| `CENSORSHIP_CIRCUMVENTION` | default `1` (enabled); set `0`/`false` to disable domain fronting |
| `TLS_PROXY` | optional Signal TLS proxy, e.g. `https://signal.tube/#host` (takes priority) |
| `SIGNAL_DATA_DIR` | default `/data` |
| `SIGNAL_DAEMON_ARGS` | override daemon args (default `--http=0.0.0.0:8080 --no-receive-stdout`) |

Any other arguments are passed to `signal-cli`:

```bash
docker run --rm -v signal-data:/data ghcr.io/hertzyang/signal-cli:latest --version
docker run --rm -v signal-data:/data -e SIGNAL_ACCOUNT=+14248359212 \
  ghcr.io/hertzyang/signal-cli:latest send --note-to-self -m "hello"
```

## Build from source

Requirements: JDK 25 (Temurin). The `libsignal-client` jar is not fetched from `build-artifacts.signal.org`
here; the workflow (and the command below) reuse the jar from the matching upstream release tarball.

```bash
VERSION=0.14.11
mkdir -p /tmp/upstream
curl -fsSL -o /tmp/upstream/signal-cli.tar.gz \
  "https://github.com/AsamK/signal-cli/releases/download/v${VERSION}/signal-cli-${VERSION}.tar.gz"
tar -xzf /tmp/upstream/signal-cli.tar.gz -C /tmp/upstream --wildcards '*/lib/libsignal-client-*.jar'
LIBSIGNAL_JAR=$(find /tmp/upstream -name 'libsignal-client-*.jar' | head -1)

./gradlew --no-daemon --console=plain installDist -Plibsignal_client_path="${LIBSIGNAL_JAR}"
build/install/signal-cli/bin/signal-cli --version

docker build -t signal-cli-df .
```

## Logs and debugging

```bash
# show FrontManager decisions (probes, backoff, failovers, switches)
-v or -vv via SIGNAL_DAEMON_ARGS="-v --http=0.0.0.0:8080 --no-receive-stdout"

# direct probe of each front (SNI front + Signal Fastly Host)
curl -sS -D - -o /dev/null -H 'Host: chat-signal.global.ssl.fastly.net' \
  https://github.githubassets.com/api/v1/check
# expect HTTP 404 with an x-signal-timestamp header
```

FrontManager logs: `Front manager started: priority=githubassets > redditstatic > pinterest ...`,
`Front probe githubassets: 2585 ms (HTTP 404)`, `Front pinterest failed (...); backing off 5000 ms`,
`Domain-fronting front: ... -> ... (lower score ...)`, `Domain-fronted request: POST https://... -> HTTP 201`.

## Known limitations

- Front selection covers OkHttp (REST, CDN/uploads, storage, CDSI, SVR2). The libsignal chat WebSocket uses
  fronts compiled into libsignal itself; signal-cli only toggles `setCensorshipCircumventionEnabled`.
- Upstream's startup account check is not retried: under a flaky network daemon startup may fail with
  `Error while checking account ... Closed unexpectedly`; use a container restart policy. Once running,
  the receive loop reconnects automatically (exponential backoff up to ~51 s) without dropping downstream SSE clients.
- Google Cloud Run reflector fronts (`www.google.com` etc.) and the `google` group were tested and are
  not included: uploads over OkHttp failed TLS locally and those domains are generally not reachable from
  mainland China.
- Front domains/Host headers/trust store come from Signal-Android and must be kept in sync when Signal changes
  its infrastructure (`SignalServiceNetworkAccess.kt`, `res/raw/censorship_digicert.store`).
- Real-world censorship circumvention success depends on the network; test in the target environment.

## Credits

- Upstream: [AsamK/signal-cli](https://github.com/AsamK/signal-cli) (GPL-3.0)
- Front configuration ported from [signalapp/Signal-Android](https://github.com/signalapp/Signal-Android)
- Value set of the trust store: `res/raw/censorship_digicert.store` from Signal-Android
