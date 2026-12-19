package org.asamk.signal.manager.config;

import okhttp3.ConnectionSpec;
import okhttp3.Interceptor;
import org.signal.network.config.SignalCdnUrl;
import org.signal.network.config.SignalCdsiUrl;
import org.signal.network.config.SignalProxy;
import org.signal.network.config.SignalServiceConfiguration;
import org.signal.network.config.SignalServiceUrl;
import org.signal.network.config.SignalStorageUrl;
import org.signal.network.config.SignalSvr2Url;
import org.signal.network.config.TrustStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Domain-fronting ("censorship circumvention") configuration ported from the official Signal Android app
 * (SignalServiceNetworkAccess.kt, Fastly "fUrls" group). Connections go to large front domains
 * (github.githubassets.com / www.redditstatic.com / pinterest.com) while the real Signal host is only sent
 * inside the TLS session as the HTTP Host header.
 * <p>
 * Front selection is fully automatic via {@link FrontManager}: built-in priority, exponential backoff,
 * failover and continuous latency probing. There is no user-facing front selection option.
 * <p>
 * Upstream signal-cli does not ship this configuration. Keep in sync with Signal-Android's
 * SignalServiceNetworkAccess.kt and res/raw/censorship_digicert.store when Signal changes its fronts.
 */
public final class CensorshipCircumventionConfig {

    private static final Logger logger = LoggerFactory.getLogger(CensorshipCircumventionConfig.class);

    private record FrontDef(String name, String baseUrl) {
    }

    /**
     * Built-in priority order: githubassets first (the front that official Android users in mainland China
     * report as working, Signal-Android issue #15094, and the one that passed the full send/attachment tests),
     * then redditstatic, then pinterest.
     */
    private static final List<FrontDef> FRONT_POOL = List.of(new FrontDef("githubassets",
                    "https://github.githubassets.com"),
            new FrontDef("redditstatic", "https://www.redditstatic.com"),
            new FrontDef("pinterest", "https://pinterest.com"));

    private static final String F_SERVICE_HOST = "chat-signal.global.ssl.fastly.net";
    private static final String F_STORAGE_HOST = "storage.signal.org.global.prod.fastly.net";
    private static final String F_CDN_HOST = "cdn.signal.org.global.prod.fastly.net";
    private static final String F_CDN2_HOST = "cdn2.signal.org.global.prod.fastly.net";
    private static final String F_CDN3_HOST = "cdn3-signal.global.ssl.fastly.net";
    private static final String F_CDSI_HOST = "cdsi-signal.global.ssl.fastly.net";
    private static final String F_SVR2_HOST = "svr2-signal.global.ssl.fastly.net";

    private static final TrustStore FASTLY_TRUST_STORE = new ResourceTrustStore("censorship_digicert.store");

    private CensorshipCircumventionConfig() {
    }

    static SignalServiceConfiguration create(final List<Interceptor> interceptors) {
        final List<SignalServiceUrl> serviceUrls = new ArrayList<>();
        final List<SignalCdnUrl> cdn0 = new ArrayList<>();
        final List<SignalCdnUrl> cdn2 = new ArrayList<>();
        final List<SignalCdnUrl> cdn3 = new ArrayList<>();
        final List<SignalStorageUrl> storageUrls = new ArrayList<>();
        final List<SignalCdsiUrl> cdsiUrls = new ArrayList<>();
        final List<SignalSvr2Url> svr2Urls = new ArrayList<>();
        final List<FrontManager.FrontSpec> managedFronts = new ArrayList<>();

        for (final var front : FRONT_POOL) {
            final var base = front.baseUrl();
            final var spec = ConnectionSpec.MODERN_TLS;
            // Same as Android's fConfig: Fastly fronts keep the base URL without a path suffix and use MODERN_TLS.
            serviceUrls.add(new SignalServiceUrl(base, F_SERVICE_HOST, FASTLY_TRUST_STORE, spec));
            cdn0.add(new SignalCdnUrl(base, F_CDN_HOST, FASTLY_TRUST_STORE, spec));
            cdn2.add(new SignalCdnUrl(base, F_CDN2_HOST, FASTLY_TRUST_STORE, spec));
            cdn3.add(new SignalCdnUrl(base, F_CDN3_HOST, FASTLY_TRUST_STORE, spec));
            storageUrls.add(new SignalStorageUrl(base, F_STORAGE_HOST, FASTLY_TRUST_STORE, spec));
            cdsiUrls.add(new SignalCdsiUrl(base, F_CDSI_HOST, FASTLY_TRUST_STORE, spec));
            svr2Urls.add(new SignalSvr2Url(base, FASTLY_TRUST_STORE, F_SVR2_HOST, spec));
            managedFronts.add(new FrontManager.FrontSpec(front.name(), base.substring("https://".length())));
        }

        final List<Interceptor> allInterceptors = new ArrayList<>(interceptors);
        // The interceptor rewrites each Fastly-fronted OkHttp request's URL host to the front that the manager
        // currently considers best (the library's random holder selection is thereby overridden).
        final var manager = FrontManager.getOrCreate(managedFronts, FASTLY_TRUST_STORE, ConnectionSpec.MODERN_TLS);
        allInterceptors.add(manager.interceptor());

        logger.debug("Censorship circumvention enabled (automatic fronts: {}; {} service URLs)",
                manager.describe(),
                serviceUrls.size());

        return new SignalServiceConfiguration(serviceUrls.toArray(SignalServiceUrl[]::new),
                Map.of(0,
                        cdn0.toArray(SignalCdnUrl[]::new),
                        2,
                        cdn2.toArray(SignalCdnUrl[]::new),
                        3,
                        cdn3.toArray(SignalCdnUrl[]::new)),
                storageUrls.toArray(SignalStorageUrl[]::new),
                cdsiUrls.toArray(SignalCdsiUrl[]::new),
                svr2Urls.toArray(SignalSvr2Url[]::new),
                allInterceptors,
                Optional.empty(),
                Optional.<SignalProxy>empty(),
                LiveConfig.zkGroupServerPublicParams,
                LiveConfig.genericServerPublicParams,
                LiveConfig.backupServerPublicParams,
                true);
    }

    private record ResourceTrustStore(String resource) implements TrustStore {
        @Override
        public InputStream getKeyStoreInputStream() {
            return CensorshipCircumventionConfig.class.getResourceAsStream(resource);
        }

        @Override
        public String getKeyStorePassword() {
            return "whisper";
        }
    }
}
