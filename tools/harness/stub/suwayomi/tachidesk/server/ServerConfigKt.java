package suwayomi.tachidesk.server;

/**
 * Kototoro masaüstü paketinde eksik olan `ServerConfigKt.getServerConfig()`
 * köprüsü. Tek bir vekil ServerConfig döndürür; böylece CFClearance sınıfı
 * yüklenirken ClassNotFoundException oluşmaz.
 */
public final class ServerConfigKt {

    private static final ServerConfig INSTANCE = new ServerConfig();

    public static ServerConfig getServerConfig() {
        return INSTANCE;
    }

    private ServerConfigKt() {
    }
}
