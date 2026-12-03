package suwayomi.tachidesk.server;

import kotlinx.coroutines.flow.MutableStateFlow;
import kotlinx.coroutines.flow.StateFlowKt;

/**
 * Kototoro masaüstü paketinde `suwayomi.tachidesk.server.ServerConfig` sınıfı yok
 * (CFClearance onu çağırıyor). Harness için yalnız CFClearance'ın okuduğu
 * FlareSolverr akışlarını sağlayan asgari bir vekil. Gerçek sunucu yapılandırması
 * değildir; FlareSolverr adresi boş bırakılır, yani Cloudflare çözümü devre dışı.
 */
public final class ServerConfig {

    private static final MutableStateFlow<Boolean> FLARE_ENABLED =
            StateFlowKt.MutableStateFlow(Boolean.FALSE);
    private static final MutableStateFlow<Integer> FLARE_TIMEOUT =
            StateFlowKt.MutableStateFlow(Integer.valueOf(60));
    private static final MutableStateFlow<String> FLARE_URL =
            StateFlowKt.MutableStateFlow("");
    private static final MutableStateFlow<String> FLARE_SESSION =
            StateFlowKt.MutableStateFlow("flaresolverr");
    private static final MutableStateFlow<Integer> FLARE_TTL =
            StateFlowKt.MutableStateFlow(Integer.valueOf(0));

    public MutableStateFlow<Boolean> getFlareSolverrEnabled() {
        return FLARE_ENABLED;
    }

    public MutableStateFlow<Integer> getFlareSolverrTimeout() {
        return FLARE_TIMEOUT;
    }

    public MutableStateFlow<String> getFlareSolverrUrl() {
        return FLARE_URL;
    }

    public MutableStateFlow<String> getFlareSolverrSessionName() {
        return FLARE_SESSION;
    }

    public MutableStateFlow<Integer> getFlareSolverrSessionTtl() {
        return FLARE_TTL;
    }
}
