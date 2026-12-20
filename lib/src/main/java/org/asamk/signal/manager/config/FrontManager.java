package org.asamk.signal.manager.config;

import okhttp3.ConnectionSpec;
import okhttp3.Interceptor;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.signal.network.config.TrustStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.whispersystems.signalservice.internal.util.BlacklistingTrustManager;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.IOException;
import java.security.KeyManagementException;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * "Aware" selection of Fastly domain-fronting fronts (githubassets / redditstatic / pinterest):
 * <ul>
 *   <li><b>Selection</b>: the front with the lowest measured latency (EWMA) is always preferred; the built-in
 *       order is only the initial guess and tie-breaker. There is intentionally no user-facing front selection
 *       option.</li>
 *   <li><b>Backoff</b>: every transport failure or HTTP 5xx/429 puts that front in exponential backoff
 *       (5s, 10s, 20s, ... capped at 30s); a success resets it. Backed-off fronts are skipped while probing and
 *       re-probed once their backoff expires, so a recovered front is picked up automatically.</li>
 *   <li><b>Failover</b>: every attempt has short connect/read/write timeouts; on timeout or HTTP 5xx/429 the
 *       request is immediately retried on the next-best available front (when the request body is repeatable),
 *       and the failed front is put in backoff so subsequent requests avoid it.</li>
 *   <li><b>Continuous probing</b>: a daemon thread probes every available front every 5s via the Signal front
 *       endpoint and updates an EWMA latency. The current front switches to the lowest-latency candidate; a
 *       front in backoff is never promoted until it recovers.</li>
 * </ul>
 * Only the OkHttp paths (REST/CDN/storage/CDSI/SVR2) go through this manager. The libsignal native chat
 * WebSocket uses fronts compiled into libsignal itself and is not controlled here.
 */
public final class FrontManager {

    private static final Logger logger = LoggerFactory.getLogger(FrontManager.class);

    private static final long PROBE_INITIAL_DELAY_MS = 1_500;
    private static final long PROBE_INTERVAL_MS = 5_000;
    private static final long PROBE_TIMEOUT_MS = 4_000;
    private static final long BASE_BACKOFF_MS = 5_000;
    private static final long MAX_BACKOFF_MS = 30_000;
    private static final double EWMA_ALPHA = 0.3;
    private static final double UNKNOWN_LATENCY_MS = 400.0;
    private static final int MAX_ATTEMPTS = 3;
    private static final long REQUEST_CONNECT_TIMEOUT_MS = 1_500;
    private static final long REQUEST_READ_TIMEOUT_MS = 4_000;
    private static final long REQUEST_WRITE_TIMEOUT_MS = 4_000;
    private static final String PROBE_HOST_HEADER = "chat-signal.global.ssl.fastly.net";

    private static volatile FrontManager instance;

    public record FrontSpec(String name, String domain) {
    }

    private final List<Front> fronts;
    private final AtomicReference<Front> current = new AtomicReference<>();
    private final OkHttpClient probeClient;
    private final Interceptor interceptor;
    private final ScheduledExecutorService scheduler;
    private final java.util.concurrent.ExecutorService probePool;

    private FrontManager(
            final List<FrontSpec> specs,
            final TrustStore trustStore,
            final ConnectionSpec connectionSpec
    ) {
        this.fronts = new ArrayList<>(specs.size());
        for (int i = 0; i < specs.size(); i++) {
            this.fronts.add(new Front(specs.get(i).name(), specs.get(i).domain()));
        }
        this.probeClient = buildProbeClient(trustStore, connectionSpec);
        this.interceptor = new SelectionInterceptor(this);
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            final var t = new Thread(r, "front-probe");
            t.setDaemon(true);
            return t;
        });
        this.probePool = Executors.newCachedThreadPool(r -> {
            final var t = new Thread(r, "front-probe-worker");
            t.setDaemon(true);
            return t;
        });
        if (!this.fronts.isEmpty()) {
            this.current.set(this.fronts.get(0));
        }
    }

    /**
     * Create (or return the existing process-wide) manager and start background probing.
     */
    public static synchronized FrontManager getOrCreate(
            final List<FrontSpec> specs,
            final TrustStore trustStore,
            final ConnectionSpec connectionSpec
    ) {
        if (instance != null) {
            return instance;
        }
        final var manager = new FrontManager(specs, trustStore, connectionSpec);
        manager.scheduler.scheduleWithFixedDelay(manager::probeAll,
                PROBE_INITIAL_DELAY_MS,
                PROBE_INTERVAL_MS,
                TimeUnit.MILLISECONDS);
        instance = manager;
        logger.info("Front manager started: fronts={}, probe every {}s, backoff {}..{}ms",
                manager.describe(),
                PROBE_INTERVAL_MS / 1000,
                BASE_BACKOFF_MS,
                MAX_BACKOFF_MS);
        return manager;
    }

    public static FrontManager getInstance() {
        return instance;
    }

    public Interceptor interceptor() {
        return interceptor;
    }

    public String describe() {
        final var sb = new StringBuilder();
        for (final var f : fronts) {
            if (sb.length() > 0) {
                sb.append(" > ");
            }
            sb.append(f.name);
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ selection / state

    synchronized Front chooseExcluding(final Set<Front> excluded) {
        final long now = System.currentTimeMillis();
        final var cur = current.get();
        if (cur != null && !excluded.contains(cur) && cur.available(now)) {
            return cur;
        }
        Front best = pickBest(now, excluded, true);
        if (best == null) {
            // Everything is in backoff (or excluded): try the one whose backoff ends soonest, so a request
            // still has a chance instead of failing locally without touching the network.
            best = pickBest(now, excluded, false);
        }
        if (best != null && best != cur && (best.available(now) || cur == null)) {
            switchTo(best,
                    cur == null
                            ? "initial"
                            : (excluded.contains(cur) ? "failover: " + cur.name + " failed" : "current front "
                                    + cur.name + " in backoff"));
        }
        return best;
    }

    synchronized void reportSuccess(final Front front, final long rttMs) {
        recordSuccess(front, rttMs);
    }

    private void recordSuccess(final Front front, final long rttMs) {
        front.totalOk++;
        front.lastMs = rttMs;
        front.ewmaMs = Double.isNaN(front.ewmaMs)
                ? rttMs
                : EWMA_ALPHA * rttMs + (1 - EWMA_ALPHA) * front.ewmaMs;
        front.consecutiveFailures = 0;
        front.backoffUntil = 0;
        front.lastError = null;
    }

    synchronized void reportFailure(final Front front, final String error) {
        final long now = System.currentTimeMillis();
        front.totalFailed++;
        front.consecutiveFailures++;
        front.lastError = error;
        final long backoffMs = Math.min(MAX_BACKOFF_MS,
                BASE_BACKOFF_MS << Math.min(front.consecutiveFailures - 1, 10));
        front.backoffUntil = now + backoffMs;
        if (front.consecutiveFailures == 1) {
            logger.warn("Front {} failed ({}); backing off {} ms", front.name, error, backoffMs);
        } else {
            logger.debug("Front {} failed ({}); backing off {} ms (failure #{})",
                    front.name, error, backoffMs, front.consecutiveFailures);
        }

        if (current.get() == front) {
            // Never promote a front that is itself in backoff; keep the last current front until a healthy
            // candidate is available again.
            final Front next = pickBest(now, Collections.singleton(front), true);
            if (next != null) {
                switchTo(next, "failover after " + front.name + " failed (" + error + ")");
            }
        }
    }

    private Front pickBest(final long now, final Set<Front> excluded, final boolean onlyAvailable) {
        // Prefer fronts with a measured latency; unprobed fronts (ewma NaN) are only chosen when no measured
        // front is available, otherwise an unknown front would always "win" with its optimistic default score.
        Front bestKnown = null;
        double bestKnownScore = Double.MAX_VALUE;
        Front bestUnknown = null;
        double bestUnknownScore = Double.MAX_VALUE;
        Front earliestBackoff = null;
        long earliestBackoffUntil = Long.MAX_VALUE;
        for (final var f : fronts) {
            if (excluded != null && excluded.contains(f)) {
                continue;
            }
            if (!onlyAvailable) {
                if (f.backoffUntil < earliestBackoffUntil) {
                    earliestBackoffUntil = f.backoffUntil;
                    earliestBackoff = f;
                }
                continue;
            }
            if (!f.available(now)) {
                continue;
            }
            final double score = f.score();
            if (Double.isNaN(f.ewmaMs)) {
                if (score < bestUnknownScore) {
                    bestUnknownScore = score;
                    bestUnknown = f;
                }
            } else if (score < bestKnownScore) {
                bestKnownScore = score;
                bestKnown = f;
            }
        }
        if (!onlyAvailable) {
            return earliestBackoff;
        }
        return bestKnown != null ? bestKnown : bestUnknown;
    }

    synchronized void considerSwitch() {
        final long now = System.currentTimeMillis();
        final var cur = current.get();
        final Front best = pickBest(now, null, true);
        if (best == null) {
            // Every front is in backoff: keep the current selection until probing finds a healthy one.
            return;
        }
        if (cur == null) {
            switchTo(best, "initial");
            return;
        }
        if (best == cur) {
            return;
        }
        if (!cur.available(now)) {
            switchTo(best, cur.name + " is in backoff");
            return;
        }
        if (best.score() < cur.score()) {
            switchTo(best,
                    String.format("lower score %.0f ms (ewma %.0f ms) vs %s %.0f ms (ewma %.0f ms)",
                            best.score(),
                            displayEwma(best),
                            cur.name,
                            cur.score(),
                            displayEwma(cur)));
        }
    }

    private synchronized void switchTo(final Front next, final String reason) {
        if (next == null) {
            return;
        }
        final var prev = current.getAndSet(next);
        if (prev == next) {
            return;
        }
        logger.info("Domain-fronting front: {} -> {} ({}) [score {} ms vs {} ms]",
                prev == null ? "(none)" : prev.name,
                next.name,
                reason,
                scoreText(next),
                prev == null ? "-" : scoreText(prev));
    }

    private static double displayEwma(final Front f) {
        return Double.isNaN(f.ewmaMs) ? -1 : f.ewmaMs;
    }

    private String scoreText(final Front f) {
        return String.format("%.0f", f.score());
    }

    // ------------------------------------------------------------------ probing

    private void probeAll() {
        try {
            // Probe all available fronts in parallel so one hanging front doesn't delay the others.
            // Backed-off fronts are skipped here and probed again once their backoff expires.
            final long now = System.currentTimeMillis();
            final List<java.util.concurrent.Future<?>> futures = new ArrayList<>(fronts.size());
            for (final var f : fronts) {
                if (f.available(now)) {
                    futures.add(probePool.submit(() -> probeOne(f)));
                }
            }
            for (final var future : futures) {
                try {
                    future.get(PROBE_TIMEOUT_MS + 3_000, TimeUnit.MILLISECONDS);
                } catch (java.util.concurrent.ExecutionException e) {
                    logger.debug("Front probe task failed: {}", e.getCause() == null ? e : e.getCause().toString());
                } catch (java.util.concurrent.TimeoutException e) {
                    future.cancel(true);
                }
            }
            considerSwitch();
        } catch (Throwable t) {
            logger.warn("Front probing failed", t);
        }
    }

    private void probeOne(final Front f) {
        f.lastProbeMs = 0;
        final long start = System.nanoTime();
        final var request = new Request.Builder().url("https://" + f.domain + "/api/v1/check")
                .header("Host", PROBE_HOST_HEADER)
                .get()
                .build();
        try (final var response = probeClient.newCall(request).execute()) {
            final long ms = (System.nanoTime() - start) / 1_000_000L;
            final var signalHeader = response.header("x-signal-timestamp");
            if (signalHeader == null) {
                reportFailure(f, "probe: unexpected response HTTP " + response.code());
            } else {
                f.lastProbeMs = ms;
                logger.debug("Front probe {}: {} ms (HTTP {})", f.name, ms, response.code());
                synchronized (this) {
                    recordSuccess(f, ms);
                }
            }
        } catch (IOException e) {
            reportFailure(f, "probe: " + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    private static OkHttpClient buildProbeClient(final TrustStore trustStore, final ConnectionSpec spec) {
        try {
            final TrustManager[] trustManagers = BlacklistingTrustManager.createFor(trustStore);
            final var sslContext = SSLContext.getInstance("TLS");
            sslContext.init(null, trustManagers, null);
            return new OkHttpClient.Builder().sslSocketFactory(sslContext.getSocketFactory(),
                            (X509TrustManager) trustManagers[0])
                    .connectionSpecs(List.of(spec))
                    .connectTimeout(PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    .readTimeout(PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    .callTimeout(PROBE_TIMEOUT_MS + 1_500, TimeUnit.MILLISECONDS)
                    .build();
        } catch (NoSuchAlgorithmException | KeyManagementException e) {
            throw new AssertionError(e);
        }
    }

    // ------------------------------------------------------------------ request interceptor

    private static final class SelectionInterceptor implements Interceptor {

        private final FrontManager manager;

        private SelectionInterceptor(final FrontManager manager) {
            this.manager = manager;
        }

        @Override
        public Response intercept(final Chain chain) throws IOException {
            final Request original = chain.request();
            final String hostHeader = original.header("Host");
            if (hostHeader == null) {
                // Not a domain-fronted request; nothing to select.
                return chain.proceed(original);
            }
            final var excluded = new HashSet<Front>();
            IOException lastException = null;
            final int attempts = Math.min(MAX_ATTEMPTS, Math.max(1, manager.fronts.size()));

            for (int attempt = 1; attempt <= attempts; attempt++) {
                final Front front = manager.chooseExcluding(excluded);
                if (front == null) {
                    break;
                }
                final Request rewritten = original.newBuilder()
                        .url(original.url().newBuilder().host(front.domain).build())
                        .build();
                final long start = System.nanoTime();
                try {
                    // Fail over quickly when the selected front is blackholed. Keep WebSocket upgrades on the
                    // original long-lived read timeout so idle sockets are not dropped.
                    final Response response = isWebSocket(original)
                            ? chain.proceed(rewritten)
                            : chain.withConnectTimeout((int) REQUEST_CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                                    .withReadTimeout((int) REQUEST_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                                    .withWriteTimeout((int) REQUEST_WRITE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                                    .proceed(rewritten);
                    final long ms = (System.nanoTime() - start) / 1_000_000L;
                    if (response.code() >= 500 || response.code() == 429) {
                        manager.reportFailure(front, "HTTP " + response.code());
                        response.close();
                        excluded.add(front);
                        if (!canRetry(original) || attempt == attempts) {
                            break;
                        }
                        continue;
                    }
                    manager.reportSuccess(front, ms);
                    manager.considerSwitch();
                    logger.debug("Domain-fronted request: {} https://{}{} (Host: {}, front: {}) -> HTTP {} ({} ms)",
                            original.method(),
                            front.domain,
                            original.url().encodedPath(),
                            hostHeader,
                            front.name,
                            response.code(),
                            ms);
                    return response;
                } catch (IOException e) {
                    manager.reportFailure(front, e.getClass().getSimpleName() + ": " + e.getMessage());
                    lastException = e;
                    excluded.add(front);
                    if (!canRetry(original)) {
                        break;
                    }
                }
            }
            if (lastException != null) {
                throw lastException;
            }
            throw new IOException("All domain-fronting fronts failed");
        }

        private static boolean isWebSocket(final Request request) {
            return "websocket".equalsIgnoreCase(request.header("Upgrade"));
        }

        private static boolean canRetry(final Request original) {
            final var body = original.body();
            return body == null || !body.isOneShot();
        }
    }

    // ------------------------------------------------------------------ front state

    public static final class Front {

        final String name;
        final String domain;
        volatile double ewmaMs = Double.NaN;
        volatile long lastMs = -1;
        volatile long lastProbeMs = 0;
        volatile int consecutiveFailures = 0;
        volatile long backoffUntil = 0;
        volatile long totalOk = 0;
        volatile long totalFailed = 0;
        volatile String lastError = null;

        Front(final String name, final String domain) {
            this.name = name;
            this.domain = domain;
        }

        boolean available(final long now) {
            return now >= backoffUntil;
        }

        double score() {
            return Double.isNaN(ewmaMs) ? UNKNOWN_LATENCY_MS : ewmaMs;
        }

        public String name() {
            return name;
        }

        public String domain() {
            return domain;
        }
    }
}
