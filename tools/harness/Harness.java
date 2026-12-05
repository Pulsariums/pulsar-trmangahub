import java.lang.reflect.Method;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import org.json.JSONArray;
import org.json.JSONObject;

import eu.kanade.tachiyomi.source.CatalogueSource;
import eu.kanade.tachiyomi.source.Source;
import eu.kanade.tachiyomi.source.model.FilterList;
import eu.kanade.tachiyomi.source.model.MangasPage;
import eu.kanade.tachiyomi.source.model.Page;
import eu.kanade.tachiyomi.source.model.SChapter;
import eu.kanade.tachiyomi.source.model.SManga;

import org.skepsun.kototoro.core.source.LoadedMihonExtension;
import org.skepsun.kototoro.core.source.MihonJarIdentity;
import org.skepsun.kototoro.core.source.MihonJarMetadata;
import org.skepsun.kototoro.core.source.MihonSourceDescriptor;
import org.skepsun.kototoro.desktop.compat.MihonDesktopPlatform;
import org.skepsun.kototoro.source.host.FileSourcePreferenceStore;
import org.skepsun.kototoro.source.host.MihonJarInspector;
import org.skepsun.kototoro.source.host.MihonJarRegistry;

/**
 * Kototoro masaüstü çalışma zamanıyla eklenti JAR'ını yerelde koşturur.
 *
 * Kullanım: Harness <extension.jar> <domain> [domain...]
 * Çıktı: her domain için tek satır JSON.
 *
 * Not: eklenti JAR'ı sistem sınıf yoluna KONMAZ; MihonJarRegistry onu
 * kendi URLClassLoader'ıyla açar. Aksi halde giriş sınıfı parent'tan
 * çözülür ve registry INVALID_ARCHIVE verir.
 */
public final class Harness {

    private static final long CALL_TIMEOUT_SECONDS = Long.parseLong(
            System.getenv().getOrDefault("HARNESS_CALL_TIMEOUT", "90"));
    /** Ad ile eşleştirme ön eki: `@name:<parça>`. */
    private static final String NAME_PREFIX = "@name:";

    /**
     * HARNESS_META=1: bölüm HTML/JSON'unda karıştırma/çözme metadata'sı var mı?
     * Varsa kaynak params'ında çözme anahtarı aranır; yoksa META_EKSIK FAIL yazılır.
     */
    private static final String[][] META_TOKENS = {
            {"tiled-v1", "tiled-v1"},
            {"scramble", "scramble"},
            {"drawImage", "drawimage"},
            {"variant_hash", "variant_hash"},
    };
    /** domain → kaynak params anahtarları (küçük harf); HARNESS_META için tek sefer yüklenir. */
    private static Map<String, Set<String>> metaParamsCache;

    /** HARNESS_OKUMA: OkHttp masaüstünde Cloudflare çözücüsü olmadan düştüyse curl'e geç. */
    private static volatile boolean OKUMA_OKHTTP_CF = false;

    /**
     * HARNESS_KODLAMA=1: bölüm adlarında mojibake imzası. UTF-8 metnin
     * Latin-1/ISO-8859-1 olarak çözülmesi Ã, Â, Å, Ä ve U+FFFD üretir
     * (ör. "Bölüm" → "BÃ¶lÃ¼m", "ı" → "Ä±").
     */
    private static final java.util.regex.Pattern KODLAMA_BOZUK =
            java.util.regex.Pattern.compile("[ÃÂÅÄ�]|Ã.|Â.|Å.|Ä.");

    public static void main(String[] args) {
        if (args.length < 2 && System.getenv("HARNESS_DUMP") == null) {
            System.err.println("kullanım: Harness <extension.jar> <domain> [domain...]");
            System.exit(2);
        }

        String jarArg = args[0];
        List<String> domains = new ArrayList<>();
        for (int i = 1; i < args.length; i++) {
            String raw = args[i].trim();
            // `@name:<parça>` motor kaynaklarını ad ile eşleştirir; büyük/küçük
            // harf korunur ki çıktı satırındaki "domain" alanı verilen değerle
            // birebir aynı olsun (normalizeName zaten harfe duyarsızdır).
            if (isNameQuery(raw)) {
                String part = raw.substring(NAME_PREFIX.length()).trim();
                if (!part.isEmpty()) {
                    domains.add(NAME_PREFIX + part);
                }
                continue;
            }
            String d = raw.toLowerCase(Locale.ROOT).replaceFirst("^www\\.", "");
            if (!d.isEmpty()) {
                domains.add(d);
            }
        }

        MihonDesktopPlatform platform = null;
        MihonJarRegistry registry = null;
        FileSourcePreferenceStore preferences = null;
        try {
            // Paralel koşu: her süreç kendi kök dizinini kullanır (HARNESS_ROOT),
            // aksi hâlde iki JVM aynı `.work/harness-tmp/preferences` kilidine
            // takılıp "Preference directory already has an owner" veriyor.
            String rootOverride = System.getenv("HARNESS_ROOT");
            Path root = (rootOverride == null || rootOverride.isBlank())
                    ? Paths.get("").toAbsolutePath()
                    : Paths.get(rootOverride).toAbsolutePath();
            Path work = root.resolve(".work").resolve("harness-tmp");
            Path compat = work.resolve("compat");
            Path prefsDir = work.resolve("preferences");
            Path catalog = work.resolve("catalog");
            Files.createDirectories(compat);
            Files.createDirectories(prefsDir);
            Files.createDirectories(catalog);

            Path jar = Paths.get(jarArg).toAbsolutePath().normalize();
            if (!Files.isRegularFile(jar)) {
                throw new IllegalStateException("jar yok: " + jar);
            }

            // 1) Kototoro masaüstü platformu: Injekt/Koin bağlamını kurar;
            //    eklentinin `Injekt.get<Application>()` çağrısı ancak bundan
            //    sonra gerçek bir Application döndürür.
            preferences = new FileSourcePreferenceStore(prefsDir, 8 * 1024 * 1024);
            platform = new MihonDesktopPlatform(compat, null, false, null, null);
            ClassLoader compatibilityLoader = platform.initialize(preferences);
            if (compatibilityLoader == null) {
                compatibilityLoader = Thread.currentThread().getContextClassLoader();
            }

            // 2) JAR kimliği ve kaydı.
            MihonJarInspector inspector = new MihonJarInspector();
            MihonJarMetadata metadata = inspector.inspect(jar);
            MihonJarIdentity identity = new MihonJarIdentity(
                    metadata.getPackageName(), metadata.getVersionCode(), metadata.getSha256());
            registry = new MihonJarRegistry(compatibilityLoader, inspector, catalog);
            LoadedMihonExtension extension = registry.load(jar, identity);

            List<MihonSourceDescriptor> descriptors = extension.getSources();
            System.out.println("# KAYNAK_SAYISI " + descriptors.size());

            Object anchor = null;
            if (!descriptors.isEmpty()) {
                kotlin.jvm.functions.Function1<Object, Object> anchorIdentity = value -> value;
                try {
                    anchor = registry.withSource$Kototoro_source_host(
                            descriptors.get(0).getSource().getName(), anchorIdentity);
                } catch (Throwable ignored) {
                    // aşağıdaki onarım yolu yine de denenir
                }
            }

            List<Object> instances = repairedSources(jar, anchor, descriptors, registry);
            System.out.println("# KAYNAK_SAYISI_ONARIM " + instances.size());

            Map<String, JSONObject> catalogue = loadCatalogue(jar);
            System.out.println("# KATALOG_SAYISI " + catalogue.size());

            // Paket allowlist'i (PulsarData allowed) yayınlanmamış katalog
            // kaynaklarını eler; hiçbir pakette bulunmayanlar bu yüzden
            // KAPSAM_DISI kalıyordu. HARNESS_KATALOG=1 ile eksik katalog
            // kaynakları doğrudan PulsarSource olarak örneklenir.
            instances = addCatalogueOnlySources(instances, catalogue);
            System.out.println("# KAYNAK_SAYISI_KATALOG " + instances.size());

            if (System.getenv("HARNESS_DUMP") != null) {
                dumpSources(instances, catalogue);
            }

            for (String domain : domains) {
                System.out.println(runDomain(instances, domain, catalogue.get(domain)));
            }
        } catch (Throwable t) {
            // Hata olsa bile her domain için satır yaz.
            String error = shortError(t);
            for (String domain : domains) {
                System.out.println(errorLine(domain, 0, 0, 0, error, ""));
            }
            System.err.println("HARNESS_FATAL " + error);
        } finally {
            if (registry != null) {
                try {
                    registry.close();
                } catch (Throwable ignored) {
                    // kapanış hatası sonucu değiştirmez
                }
            }
            if (platform != null) {
                try {
                    platform.close();
                } catch (Throwable ignored) {
                    // kapanış hatası sonucu değiştirmez
                }
            }
            if (preferences != null) {
                try {
                    preferences.close();
                } catch (Throwable ignored) {
                    // kapanış hatası sonucu değiştirmez
                }
            }
        }
    }

    private static String runDomain(List<Object> instances, String domain, JSONObject entry) {
        try {
            Object instance = findSource(instances, domain, entry);
            if (instance == null) {
                // Katalogda olup 288'lik çalıştırılabilir listede kaynağı olmayan
                // domainler site hatası değil, kapsam dışıdır. `@name:` sorgusunda
                // ise kaynak adı hiçbir örnekle eşleşmemiştir.
                String reason = isNameQuery(domain)
                        ? "AD_ESLESMEDI"
                        : (entry != null ? "KAPSAM_DISI" : "KATALOG_DISI");
                return errorLine(domain, 0, 0, 0, reason, "");
            }
            if (!(instance instanceof CatalogueSource)) {
                return errorLine(domain, 0, 0, 0,
                        "kaynak CatalogueSource değil: " + instance.getClass().getName(), "");
            }
            CatalogueSource source = (CatalogueSource) instance;
            // Motor kaynakları (PulsarKotatsuSource) yalnız yeni suspend API'yi
            // (getPopularManga/getMangaUpdate/getPageList) uygular; HttpSource'un
            // legacy fetch* yolu bu sınıfta bilinçli olarak UnsupportedOperation
            // atar. Katalog kaynakları ise legacy yolu kullanır; iki yol ayrı
            // tutulur ki domain davranışı birebir aynı kalsın.
            boolean engine = isEngineSource(instance);

            MangasPage page = engine
                    ? (MangasPage) callSuspend(instance, "getPopularManga",
                            new Class<?>[]{int.class}, 1)
                    : source.fetchPopularManga(1)
                            .timeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                            .toBlocking().first();
            List<SManga> manga = page != null ? page.getMangas() : new ArrayList<>();
            int listCount = manga.size();
            if (listCount == 0) {
                return errorLine(domain, 0, 0, 0, "popüler liste boş", "");
            }

            // HARNESS_TAM=1: telefon raporundaki kapak ve arama kontrolleri.
            // Kapak: listenin ilk en fazla 3 kartı detay çağrısıyla denenir.
            // Arama: "a" ve "one" sorguları; ikisi de 0 sonuç verirse arama kırık.
            boolean tam = System.getenv("HARNESS_TAM") != null;
            int kapakDolu = 0;
            int kapakDenenen = 0;
            int aramaIsabet = 0;
            String tamExtra = "";
            if (tam) {
                kapakDenenen = Math.min(3, listCount);
                kapakDolu = tamKapakCheck(domain, source, instance, manga, kapakDenenen, engine);
                aramaIsabet = tamAramaCheck(domain, source, instance, engine);
                tamExtra = "\"kapak\":\"" + kapakDolu + "/" + kapakDenenen
                        + "\",\"arama\":\"" + aramaIsabet + "/2\"";
                if (kapakDolu < Math.min(2, kapakDenenen)) {
                    System.err.println("HARNESS_TAM kapak=FAIL " + domain + " "
                            + kapakDolu + "/" + kapakDenenen);
                }
                if (aramaIsabet == 0) {
                    System.err.println("HARNESS_TAM arama=FAIL " + domain);
                }
            }

            // HARNESS_KART=1: liste kartları gerçekten seri mi (tekrar/genel başlık)?
            if (System.getenv("HARNESS_KART") != null) {
                kartCheck(domain, manga);
            }

            // HARNESS_SAYFALAMA=1: 2. sayfa gerçekten farklı mı, yoksa 1. sayfa mı?
            // HARNESS_SAYFALAMA=2: aynı ölçüm + SAME ise alternatif sayfalama kalıpları.
            String sayfalama = System.getenv("HARNESS_SAYFALAMA");
            if (sayfalama != null) {
                boolean same = sayfalamaCheck(domain, source, instance, engine, manga);
                if ("2".equals(sayfalama.trim()) && same) {
                    sayfalamaAltCheck(domain, instance, engine, manga);
                }
            }

            // HARNESS_ESLESME=1: kart ile açılan detay sayfası aynı eseri mi gösteriyor?
            // "Kartın adı/kapağı başka, açılan içerik başka" şikâyeti için ölçüm.
            if (System.getenv("HARNESS_ESLESME") != null) {
                coherenceCheck(domain, source, instance, manga, Math.min(6, listCount));
            }

            // İlk kart her sitede dolu değil (ör. okutoon'da Personant 0 bölümlü,
            // Absolute Domination 234 bölümlü). Bölüm ölçümü için listedeki ilk
            // 6 seriyi sırayla dene; ilk bölümlü seride dur.
            int maxSeries = Math.min(6, listCount);
            // HARNESS_SERI_ATLA=N: ilk N seriyi atla. Metin/roman karışık
            // listelerde ilk kartın bölümleri görsel içermeyebilir; kaynağın
            // okuyucu ürettiğini doğrulamak için sonraki seriye geçilir.
            int seriesStart = 0;
            String seriesSkip = System.getenv("HARNESS_SERI_ATLA");
            if (seriesSkip != null) {
                try {
                    seriesStart = Math.max(0, Integer.parseInt(seriesSkip.trim()));
                } catch (NumberFormatException ignored) {
                    seriesStart = 0;
                }
            }
            int attemptedSeries = 0;
            SManga sampled = null;
            List<SChapter> chapters = null;
            int chapterCount = 0;
            // HARNESS_MIN_BOLUM=N: en az N bölümlü seriyi örnekle. Kısa/roman
            // kartlarının boş bölümleriyle vakit kaybetmemek için.
            int minChapters = 1;
            String minEnv = System.getenv("HARNESS_MIN_BOLUM");
            if (minEnv != null) {
                try {
                    minChapters = Math.max(1, Integer.parseInt(minEnv.trim()));
                } catch (NumberFormatException ignored) {
                    minChapters = 1;
                }
            }
            for (int i = seriesStart; i < maxSeries; i++) {
                SManga candidate = manga.get(i);
                // HARNESS_SERI_HARIC=<parça>: başlık veya URL bu parçayı içeren
                // seriyi atla (ör. roman/novel karışık listelerde).
                String seriesExclude = System.getenv("HARNESS_SERI_HARIC");
                if (seriesExclude != null && !seriesExclude.trim().isEmpty()) {
                    String needle = seriesExclude.trim().toLowerCase(Locale.ROOT);
                    String title = candidate.getTitle() != null
                            ? candidate.getTitle().toLowerCase(Locale.ROOT) : "";
                    String url = candidate.getUrl() != null
                            ? candidate.getUrl().toLowerCase(Locale.ROOT) : "";
                    if (title.contains(needle) || url.contains(needle)) {
                        continue;
                    }
                }
                attemptedSeries++;
                try {
                    List<SChapter> candidateChapters;
                    if (engine) {
                        // Detay + bölüm tek çağrıda; motor kaynağı parser'dan
                        // ikisini birlikte döndürür.
                        eu.kanade.tachiyomi.source.model.SMangaUpdate update =
                                (eu.kanade.tachiyomi.source.model.SMangaUpdate) callSuspend(
                                        instance, "getMangaUpdate",
                                        new Class<?>[]{SManga.class, List.class,
                                                boolean.class, boolean.class},
                                        candidate, new ArrayList<SChapter>(), true, true);
                        candidateChapters = update != null ? update.getChapters() : null;
                    } else {
                        SManga details = source.fetchMangaDetails(candidate)
                                .timeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                                .toBlocking().first();
                        if (details == null) {
                            details = candidate;
                        }
                        candidateChapters = source.fetchChapterList(details)
                                .timeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                                .toBlocking().first();
                    }
                    int candidateCount = candidateChapters != null ? candidateChapters.size() : 0;
                    if (candidateCount >= minChapters) {
                        sampled = candidate;
                        chapters = candidateChapters;
                        chapterCount = candidateCount;
                        break;
                    }
                } catch (Throwable t) {
                    System.err.println("HARNESS_SERI_ATLANDI " + domain + " #" + i
                            + " " + shortError(t));
                }
            }

            String sample = sampled != null
                    ? (sampled.getTitle() != null ? sampled.getTitle() : "")
                    : attemptedSeries + " seri denendi";
            if (chapterCount == 0) {
                return errorLine(domain, listCount, 0, 0, "bölüm listesi boş", sample, tamExtra);
            }

            // HARNESS_BOLUM=1: bölüm adresleri gerçek bölüm mü (menü linki/rakamsız)?
            if (System.getenv("HARNESS_BOLUM") != null) {
                bolumCheck(domain, chapters);
            }

            // HARNESS_KODLAMA=1: bölüm adlarında mojibake var mı? Yalnız stderr'e
            // yazar; TAM JSON satırı değişmez.
            if (System.getenv("HARNESS_KODLAMA") != null) {
                kodlamaCheck(domain, chapters);
            }

            // HARNESS_SIRA=1: bölüm URL/ad/numara tutarlılığı. Yalnız stderr'e
            // karar satırı yazar; TAM JSON satırı değişmez.
            if (System.getenv("HARNESS_SIRA") != null) {
                siraCheck(domain, chapters);
            }

            // Sayfa ölçümü için ilk, orta ve son bölüm (en fazla 3).
            int[] probeIndexes = {0, chapterCount / 2, chapterCount - 1};
            int pageCount = 0;
            int probed = 0;
            String firstImageUrl = null;
            Page firstPage = null;
            int probedChapterIndex = -1;
            for (int i = 0; i < probeIndexes.length && probed < 3; i++) {
                int index = probeIndexes[i];
                boolean duplicate = false;
                for (int j = 0; j < i; j++) {
                    if (probeIndexes[j] == index) {
                        duplicate = true;
                        break;
                    }
                }
                if (duplicate) {
                    continue;
                }
                probed++;
                try {
                    List<Page> pages = engine
                            ? (List<Page>) callSuspend(instance, "getPageList",
                                    new Class<?>[]{SChapter.class}, chapters.get(index))
                            : source.fetchPageList(chapters.get(index))
                                    .timeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                                    .toBlocking().first();
                    pageCount = pages != null ? pages.size() : 0;
                    // Sahte geçiş koruması: sayfa listesi HTML belgesi döndürüyorsa
                    // okuyucuda kırık görsel olur. Yalnız kesin text/html reddedilir;
                    // ağ hatasında sayı korunur (yanlış negatif üretmemek için).
                    // DİKKAT: Page.url bölüm adresidir; görsel adresi imageUrl'dedir.
                    if (pageCount > 0) {
                        String img = pages.get(0).getImageUrl();
                        if (img == null || img.isEmpty()) img = pages.get(0).getUrl();
                        firstImageUrl = img;
                        firstPage = pages.get(0);
                        if (isHtmlPage(img)) {
                            System.err.println("HARNESS_SAYFA_HTML " + domain + " #" + index + " " + img);
                            pageCount = 0;
                        }
                    }
                } catch (Throwable t) {
                    System.err.println("HARNESS_SAYFA_ATLANDI " + domain + " #" + index
                            + " " + shortError(t));
                    pageCount = 0;
                }
                if (pageCount > 0) {
                    probedChapterIndex = index;
                    break;
                }
            }

            if ((System.getenv("HARNESS_MEDYA") != null || tam)
                    && pageCount > 0 && firstImageUrl != null) {
                medyaCheck(domain, instance, firstPage, firstImageUrl, source, engine);
            }

            // HARNESS_META=1: URL dışındaki sayfa metadata'sını (scramble/tile/plan)
            // yalnız HTTP 200 ile geçen kaynakları yakalar. JSON satırı değişmez;
            // yalnız stderr'e ek satır yazılır.
            if (System.getenv("HARNESS_META") != null
                    && pageCount > 0 && probedChapterIndex >= 0) {
                metaCheck(domain, chapters.get(probedChapterIndex));
            }

            // HARNESS_OKUMA=1: gerçek okuma turu. İlk bölümün tüm sayfalarını
            // sırayla indirir, kaydırma/30 sn sonra yeniden açma davranışını
            // ölçer ve TAM JSON satırını değiştirmeden OKUMA= satırı yazar.
            if (System.getenv("HARNESS_OKUMA") != null) {
                try {
                    okumaCheck(domain, instance, source, engine, sampled, chapters, chapterCount);
                } catch (Throwable t) {
                    System.err.println("OKUMA=FAIL detay=istisna " + shortError(t));
                }
            }

            return jsonLine(domain, listCount, chapterCount, pageCount, "", sample, tamExtra);
        } catch (Throwable t) {
            return errorLine(domain, 0, 0, 0, shortError(t), "");
        }
    }

    // ------------------------------------------------------------------ okuma

    /**
     * HARNESS_OKUMA=1: gerçek bir okuyucu turu.
     *
     * İlk bölümün (gerekirse ikinci bölümün de) tüm sayfalarını SIRAYLA,
     * aralıklı indirir; ilk üç sayfadan sonra "kaydırma" beklemesi koyar,
     * bölüm bitince 30 sn bekleyip aynı bölümü yeniden açar. TAM JSON satırı
     * değişmez; ayrıntılar `beta-okuma-ham.json` + `beta-okuma-sayfalar.tsv`
     * dosyasına, karar satırı stderr'e `OKUMA=OK|FAIL detay=...` olarak yazılır.
     *
     * Ölçütler: HTTP 200/206 dışı, 403, kalıcı 503, text/html/HTML gövde,
     * <5 KB veya <100 px görsel, 1x1, aynı URL'nin tekrarı, panel indeks
     * boşluğu, 10 sn üstü yanıt. 503 bir kez 3 sn sonra yeniden denenir.
     */
    private static void okumaCheck(String domain, Object instance, CatalogueSource source,
                                   boolean engine, SManga manga, List<SChapter> chapters,
                                   int chapterCount) throws Exception {
        if (manga == null || chapters == null || chapters.isEmpty()) {
            System.err.println("OKUMA=FAIL detay=bölüm yok");
            return;
        }
        okhttp3.OkHttpClient client;
        try {
            client = (okhttp3.OkHttpClient) instance.getClass().getMethod("getClient").invoke(instance);
        } catch (Throwable t) {
            System.err.println("OKUMA=FAIL detay=istemci yok " + shortError(t));
            return;
        }
        if (client == null) {
            System.err.println("OKUMA=FAIL detay=istemci null");
            return;
        }

        List<Integer> indexes = new ArrayList<>();
        String order = System.getenv().getOrDefault("HARNESS_OKUMA_BOLUM", "0,1");
        for (String part : order.split(",")) {
            try {
                int value = Integer.parseInt(part.trim());
                if (value >= 0 && value < chapters.size() && !indexes.contains(value)) {
                    indexes.add(value);
                }
            } catch (NumberFormatException ignored) {
                // geçersiz parça atlanır
            }
        }
        if (indexes.isEmpty()) {
            indexes.add(0);
        }
        long aralikMs = okumaEnvLong("HARNESS_OKUMA_ARALIK", 1200L);
        long kaydirmaBekleMs = okumaEnvLong("HARNESS_OKUMA_KAYDIRMA_BEKLE", 3000L);
        long tekrarBekleSn = okumaEnvLong("HARNESS_OKUMA_TEKRAR_SN", 30L);
        int tekrarSayfa = (int) Math.max(1, okumaEnvLong("HARNESS_OKUMA_TEKRAR_SAYFA", 3L));

        JSONObject root = new JSONObject();
        root.put("zaman", java.time.Instant.now().toString());
        root.put("domain", domain);
        root.put("seri", manga.getTitle() != null ? manga.getTitle() : "");
        root.put("seri_url", manga.getUrl() != null ? manga.getUrl() : "");
        root.put("bolum_sayisi", chapterCount);
        JSONArray bolumler = new JSONArray();

        int toplam = 0, okToplam = 0, s503 = 0, s403 = 0, reklam = 0, kucuk = 0;
        int tekrar = 0, eksik = 0, yavas = 0, hata = 0, cihaz = 0;
        List<String> failNeden = new ArrayList<>();

        for (int sira = 0; sira < indexes.size(); sira++) {
            int bolumIndex = indexes.get(sira);
            SChapter chapter = chapters.get(bolumIndex);
            String chapterUrl = chapter.getUrl();
            JSONObject bolum = new JSONObject();
            bolum.put("sira", bolumIndex);
            bolum.put("ad", chapter.getName() != null ? chapter.getName() : "");
            bolum.put("url", chapterUrl != null ? chapterUrl : "");
            JSONArray sayfalar = new JSONArray();
            JSONObject kaydirma = new JSONObject();
            kaydirma.put("ilk", 3);
            kaydirma.put("bekleme_ms", kaydirmaBekleMs);
            bolum.put("kaydirma", kaydirma);

            boolean chFail = false;
            try {
                List<Page> pages = okumaPages(instance, source, engine, chapter);
                int pageSize = pages != null ? pages.size() : 0;
                bolum.put("panel_sayfa", pageSize);
                if (pages != null && !pages.isEmpty()
                        && pages.get(0).getUrl() != null) {
                    bolum.put("url", pages.get(0).getUrl());
                }
                if (pageSize == 0) {
                    chFail = true;
                    failNeden.add("bolum" + bolumIndex + ": panel sayfa yok");
                } else {
                    Map<String, Integer> ilkUrl = new HashMap<>();
                    for (int i = 0; i < pages.size(); i++) {
                        if (i == 3 && kaydirmaBekleMs > 0) {
                            Thread.sleep(kaydirmaBekleMs);
                        }
                        if (i > 0 && aralikMs > 0) {
                            Thread.sleep(aralikMs);
                        }
                        Page page = pages.get(i);
                        JSONObject rec = okumaIndir(client, instance, engine, page, chapterUrl, i);
                        sayfalar.put(rec);
                        String url = rec.optString("url", "");
                        if (ilkUrl.putIfAbsent(url, i) != null) {
                            okumaBayrakEkle(rec, "TEKRAR");
                        }
                    }
                    // Panel indeksleri: aynı indeks veya aralık boşluğu eksik sayfa demektir.
                    JSONArray eksikIndexler = new JSONArray();
                    Set<Integer> gorulen = new HashSet<>();
                    List<Integer> sirali = new ArrayList<>();
                    for (int i = 0; i < sayfalar.length(); i++) {
                        JSONObject rec = sayfalar.getJSONObject(i);
                        int index = rec.optInt("index", -1);
                        if (index < 0 || !gorulen.add(index)) {
                            okumaBayrakEkle(rec, "EKSIK");
                            eksikIndexler.put(index);
                        } else {
                            sirali.add(index);
                        }
                    }
                    java.util.Collections.sort(sirali);
                    for (int i = 1; i < sirali.size(); i++) {
                        int onceki = sirali.get(i - 1);
                        int simdiki = sirali.get(i);
                        if (simdiki != onceki + 1) {
                            for (int k = onceki + 1; k < simdiki; k++) {
                                eksikIndexler.put(k);
                            }
                            if (sayfalar.length() > 0) {
                                okumaBayrakEkle(sayfalar.getJSONObject(0), "EKSIK");
                            }
                        }
                    }
                    if (eksikIndexler.length() > 0) {
                        bolum.put("eksik_indexler", eksikIndexler);
                    }
                    int[] c = okumaSay(sayfalar);
                    for (int si = 0; si < sayfalar.length(); si++) {
                        if (okumaBayrakVar(sayfalar.getJSONObject(si), "CIHAZ_GEREK")) {
                            cihaz++;
                        }
                    }
                    okToplam += c[0];
                    s503 += c[1];
                    s403 += c[2];
                    reklam += c[3];
                    kucuk += c[4];
                    tekrar += c[5];
                    eksik += c[6];
                    yavas += c[7];
                    hata += c[8];
                    toplam += sayfalar.length();
                    chFail = c[1] + c[2] + c[3] + c[4] + c[5] + c[6] + c[8] > 0;
                    if (cihaz > 0) {
                        chFail = true;
                        failNeden.add("bolum" + bolumIndex + ": cihaz gereken " + cihaz
                                + " sayfa (loopback/plan, masaüstünde çözülemez)");
                    }
                    if (chFail) {
                        failNeden.add("bolum" + bolumIndex + ": 503=" + c[1] + " 403=" + c[2]
                                + " reklam=" + c[3] + " kucuk=" + c[4] + " tekrar=" + c[5]
                                + " eksik=" + c[6] + " hata=" + c[8]);
                    }
                }
            } catch (Throwable t) {
                chFail = true;
                failNeden.add("bolum" + bolumIndex + ": " + shortError(t));
                System.err.println("OKUMA_BOLUM_HATA " + domain + " #" + bolumIndex
                        + " " + shortError(t));
            }
            bolum.put("sayfalar", sayfalar);

            // 30 sn sonra aynı bölümü yeniden aç (ilk bölümde).
            if (sira == 0) {
                JSONObject tekrarObj = new JSONObject();
                tekrarObj.put("bekleme_sn", tekrarBekleSn);
                try {
                    if (tekrarBekleSn > 0) {
                        Thread.sleep(tekrarBekleSn * 1000L);
                    }
                    List<Page> pages2 = okumaPages(instance, source, engine, chapter);
                    int size2 = pages2 != null ? pages2.size() : 0;
                    tekrarObj.put("panel_sayfa", size2);
                    JSONArray tekrarSayfalar = new JSONArray();
                    int ayni = 0;
                    int karsilastirilan = Math.min(size2, sayfalar.length());
                    for (int i = 0; i < karsilastirilan; i++) {
                        String u1 = sayfalar.getJSONObject(i).optString("url", "");
                        String u2 = okumaTemizUrl(pages2.get(i).getImageUrl());
                        if (u1.equals(u2)) {
                            ayni++;
                        }
                    }
                    tekrarObj.put("url_ayni", ayni + "/" + karsilastirilan);
                    int denenecek = Math.min(tekrarSayfa, size2);
                    for (int i = 0; i < denenecek; i++) {
                        if (i > 0 && aralikMs > 0) {
                            Thread.sleep(aralikMs);
                        }
                        tekrarSayfalar.put(okumaIndir(client, instance, engine, pages2.get(i), chapterUrl, i));
                    }
                    tekrarObj.put("sayfalar", tekrarSayfalar);
                    int[] tc = okumaSay(tekrarSayfalar);
                    boolean tFail = size2 != sayfalar.length()
                            || tc[1] + tc[2] + tc[3] + tc[4] + tc[5] + tc[6] + tc[8] > 0;
                    tekrarObj.put("durum", tFail ? "FAIL" : "OK");
                    if (tFail) {
                        chFail = true;
                        failNeden.add("bolum" + bolumIndex + " tekrar: sayfa=" + size2
                                + "/" + sayfalar.length() + " hata=" + (tc[1] + tc[2] + tc[3] + tc[8]));
                    }
                } catch (Throwable t) {
                    tekrarObj.put("durum", "FAIL");
                    tekrarObj.put("hata", shortError(t));
                    chFail = true;
                    failNeden.add("bolum" + bolumIndex + " tekrar: " + shortError(t));
                }
                bolum.put("tekrar", tekrarObj);
            }

            bolum.put("durum", chFail ? "FAIL" : "OK");
            bolumler.put(bolum);
            System.err.println("OKUMA_BOLUM " + domain + " sira=" + bolumIndex
                    + " sayfa=" + sayfalar.length() + " durum=" + (chFail ? "FAIL" : "OK"));
        }

        root.put("bolumler", bolumler);
        JSONObject ozet = new JSONObject();
        ozet.put("toplam_sayfa", toplam);
        ozet.put("ok", okToplam);
        ozet.put("503", s503);
        ozet.put("403", s403);
        ozet.put("reklam", reklam);
        ozet.put("kucuk", kucuk);
        ozet.put("tekrar", tekrar);
        ozet.put("eksik", eksik);
        ozet.put("yavas", yavas);
        ozet.put("hata", hata);
        ozet.put("cihaz", cihaz);
        boolean fail = !failNeden.isEmpty() || toplam == 0 || okToplam != toplam;
        ozet.put("okuma", fail ? "FAIL" : "OK");
        ozet.put("detay", fail ? String.join("; ", failNeden) : "tüm sayfalar ok");
        root.put("ozet", ozet);

        Path dir = Paths.get(System.getenv().getOrDefault(
                "HARNESS_OKUMA_DIR", ".work/v3/tamir/mangatr"));
        try {
            Files.createDirectories(dir);
            Files.writeString(dir.resolve("beta-okuma-ham.json"), root.toString(2),
                    java.nio.charset.StandardCharsets.UTF_8);
            StringBuilder tsv = new StringBuilder(
                    "bolum\tsira\tindex\tdurum\tcontent_type\tbayt\tcontent_length\tw\th\tms\tbayrak\turl\n");
            for (int b = 0; b < bolumler.length(); b++) {
                JSONObject bolum = bolumler.getJSONObject(b);
                JSONArray sayfalar = bolum.optJSONArray("sayfalar");
                if (sayfalar == null) continue;
                for (int i = 0; i < sayfalar.length(); i++) {
                    JSONObject rec = sayfalar.getJSONObject(i);
                    tsv.append(bolum.optInt("sira", b)).append('\t')
                            .append(rec.optInt("sira", i)).append('\t')
                            .append(rec.optInt("index", -1)).append('\t')
                            .append(rec.optInt("durum", -1)).append('\t')
                            .append(rec.optString("content_type", "")).append('\t')
                            .append(rec.optLong("bayt", -1)).append('\t')
                            .append(rec.optLong("content_length", -1)).append('\t')
                            .append(rec.optInt("w", -1)).append('\t')
                            .append(rec.optInt("h", -1)).append('\t')
                            .append(rec.optLong("ms", -1)).append('\t')
                            .append(rec.optJSONArray("bayrak") != null
                                    ? rec.getJSONArray("bayrak").join(",") : "").append('\t')
                            .append(rec.optString("url", "")).append('\n');
                }
            }
            Files.writeString(dir.resolve("beta-okuma-sayfalar.tsv"), tsv.toString(),
                    java.nio.charset.StandardCharsets.UTF_8);
        } catch (Throwable t) {
            System.err.println("OKUMA_YAZ_HATA " + shortError(t));
        }

        String detay = ozet.optString("detay", "");
        detay = detay.replace('\n', ' ').replace('\r', ' ');
        System.err.println("OKUMA=" + ozet.optString("okuma", "FAIL")
                + " detay=" + detay);
    }

    private static List<Page> okumaPages(Object instance, CatalogueSource source, boolean engine,
                                         SChapter chapter) throws Throwable {
        if (engine) {
            return (List<Page>) callSuspend(instance, "getPageList",
                    new Class<?>[]{SChapter.class}, chapter);
        }
        return source.fetchPageList(chapter)
                .timeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .toBlocking().first();
    }

    private static JSONObject okumaIndir(okhttp3.OkHttpClient client, Object instance,
                                         boolean engine, Page page,
                                         String referer, int sira) {
        JSONObject out = new JSONObject();
        out.put("sira", sira);
        out.put("index", page.getIndex());
        String raw = page.getImageUrl();
        if (raw == null || raw.isEmpty()) {
            raw = page.getUrl();
        }
        String url = okumaTemizUrl(raw);
        out.put("url", url);
        // SChapter.url göreli olabilir ("/id-...html"); Referer mutlak olmalı,
        // yoksa Cloudflare 403 text/html döndürüyor. Page.url mutlak bölüm adresidir.
        if (page.getUrl() != null && page.getUrl().startsWith("http")) {
            referer = page.getUrl();
        }
        // Loopback tile/plan sunucusu Android Bitmap/Canvas kullanır; masaüstü
        // JVM'de çözülemez. İndirmeye kalkışmak her sayfada 90 sn timeout
        // üretiyordu. Cihaz gerektiğini açıkça işaretle, sahte başarı yazma.
        if (url.startsWith("http://127.0.0.1")
                || url.startsWith("http://localhost")
                || url.startsWith("https://127.0.0.1")) {
            out.put("durum", 0);
            out.put("hata", "masaustu-loopback");
            JSONArray fl = new JSONArray();
            fl.put("CIHAZ_GEREK");
            out.put("bayrak", fl);
            return out;
        }
        long t0 = System.nanoTime();
        OkumaCevap cevap;
        // Masaüstü JVM'de uygulamanın Cloudflare çözücüsü (WebView) yok;
        // OkHttp görsel hostunda "Cloudflare bypass currently disabled" atıyor.
        // Bu yüzden varsayılan yol curl; HARNESS_OKUMA_OKHTTP=1 ile OkHttp
        // yolu ayrıca denenebilir.
        boolean okhttpDene = !OKUMA_OKHTTP_CF
                && "1".equals(System.getenv("HARNESS_OKUMA_OKHTTP"));
        if (!okhttpDene) {
            cevap = okumaCurl(url, referer);
            out.put("indirme_yolu", "curl");
        } else {
            // Görsel isteğini KAYNAĞIN KENDİSİ kurar: özel başlık, çerez ve
            // loopback/tile adresleri ancak böyle uygulanır. Masaüstünde
            // Cloudflare çözücüsü kapalıysa curl yedeğine düşülür.
            cevap = okumaOkHttp(client, instance, engine, page, url, referer);
            if (cevap.err != null) {
                out.put("okhttp", cevap.err);
                if (cevap.err.toLowerCase(Locale.ROOT).contains("cloudflare bypass")) {
                    OKUMA_OKHTTP_CF = true;
                }
                cevap = okumaCurl(url, referer);
                out.put("indirme_yolu", "curl");
            } else {
                out.put("indirme_yolu", "okhttp");
            }
        }
        int code = cevap.code;
        String ct = cevap.ct;
        long declared = cevap.declared;
        byte[] body = cevap.body;
        String err = cevap.err;
        boolean retry503 = cevap.retry503;
        int ilkKod = cevap.ilkKod;
        long ms = (System.nanoTime() - t0) / 1_000_000L;
        int[] dims = okumaBoyut(body);
        int w = dims != null ? dims[0] : -1;
        int h = dims != null ? dims[1] : -1;

        JSONArray flags = new JSONArray();
        if (err != null) {
            flags.put("HATA");
        }
        if (code == 503) {
            flags.put("503");
        } else if (code == 403) {
            flags.put("403");
        } else if (code < 200 || code >= 300) {
            flags.put("HTTP_" + code);
        }
        String ctLower = ct == null ? "" : ct.toLowerCase(Locale.ROOT);
        if (ctLower.contains("text/html") || okumaHtml(body)) {
            flags.put("REKLAM");
        } else if (!ctLower.isEmpty() && !ctLower.startsWith("image/") && body.length > 0) {
            flags.put("REKLAM");
        }
        // AVIF boyut çözücü yok; AVIF dilimleri 300 bayta kadar küçülebiliyor.
        // AVIF'i gövde boyutuyla "küçük" saymak yanlış pozitif üretiyor
        // (Afrodit: 900x10 geçerli dilimler). 1x1 AVIF nadir; diğer bayraklar
        // (HTML/HTTP/tekrar) yine çalışır.
        boolean avif = ctLower.startsWith("image/avif");
        long alan = (w > 0 && h > 0) ? (long) w * h : -1L;
        if (!avif && body.length < 5120L && alan < 4096L) {
            flags.put("KUCUK");
        }
        if (w > 0 && h > 0) {
            if (w <= 2 && h <= 2) {
                flags.put("1X1");
                flags.put("KUCUK");
            } else if ((w < 100 && h < 100) || alan < 4096L) {
                flags.put("KUCUK");
            }
        } else if (!avif && body.length >= 5120L) {
            flags.put("BOYUT_YOK");
        }
        String urlLower = url.toLowerCase(Locale.ROOT);
        if (urlLower.contains("doubleclick") || urlLower.contains("googlesyndication")
                || urlLower.contains("/pixel") || urlLower.contains("analytics")
                || urlLower.contains("adservice") || urlLower.contains("banner")) {
            flags.put("TRACKING");
        }
        if (ms > 10000L) {
            flags.put("YAVAS");
        }
        if (retry503) {
            out.put("ilk_kod", ilkKod);
            out.put("503_retry_kod", code);
            if (code == 200 || code == 206) {
                flags.put("503_RETRY_OK");
            }
        }
        out.put("durum", code);
        if (err != null) {
            out.put("hata", err);
        }
        out.put("content_type", ct == null ? "" : ct);
        out.put("bayt", body.length);
        out.put("content_length", declared);
        out.put("w", w);
        out.put("h", h);
        out.put("ms", ms);
        out.put("bayrak", flags);
        return out;
    }

    private static final class OkumaCevap {
        int code = -1;
        String ct = "";
        long declared = -1L;
        byte[] body = new byte[0];
        String err;
        String yol = "";
        boolean retry503;
        int ilkKod = -1;
    }

    private static OkumaCevap okumaOkHttp(okhttp3.OkHttpClient client, Object instance,
                                          boolean engine, Page page, String url, String referer) {
        OkumaCevap out = new OkumaCevap();
        out.yol = "okhttp";
        try {
            okhttp3.Request req = sourceImageRequest(instance, page, url, engine);
            if (req == null) {
                req = okumaIstek(url, referer);
            }
            try (okhttp3.Response r = client.newCall(req).execute()) {
                out = okumaOku(r);
            }
            if (out.code == 503) {
                Thread.sleep(3000L);
                OkumaCevap ikinci = new OkumaCevap();
                try (okhttp3.Response r2 = client.newCall(req).execute()) {
                    ikinci = okumaOku(r2);
                }
                ikinci.retry503 = true;
                ikinci.ilkKod = 503;
                ikinci.yol = "okhttp";
                return ikinci;
            }
        } catch (Throwable t) {
            out.err = shortError(t);
        }
        return out;
    }

    private static OkumaCevap okumaOku(okhttp3.Response r) throws Exception {
        OkumaCevap c = new OkumaCevap();
        c.code = r.code();
        c.ct = r.header("Content-Type", "");
        c.declared = r.body() != null ? r.body().contentLength() : -1L;
        c.body = r.body() != null ? r.body().bytes() : new byte[0];
        c.yol = "okhttp";
        return c;
    }

    /**
     * Görsel indirmesinin curl yedeği. Masaüstü harness'ında uygulamanın
     * Cloudflare çözücüsü (WebView) yok; aynı URL curl + Googlebot UA ile
     * 200 dönüyor. 503 bir kez 3 sn sonra yeniden denenir.
     */
    private static OkumaCevap okumaCurl(String url, String referer) {
        OkumaCevap c = new OkumaCevap();
        c.yol = "curl";
        for (int deneme = 0; deneme < 2; deneme++) {
            Path tmp = null;
            try {
                tmp = Files.createTempFile("pulsar-okuma-", ".bin");
                List<String> cmd = new ArrayList<>();
                cmd.add("curl");
                cmd.add("-sS");
                cmd.add("-L");
                cmd.add("--max-time");
                cmd.add("30");
                cmd.add("-A");
                cmd.add("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36");
                if (referer != null && !referer.isEmpty()) {
                    cmd.add("-H");
                    cmd.add("Referer: " + referer);
                }
                cmd.add("-o");
                cmd.add(tmp.toString());
                cmd.add("-w");
                cmd.add("%{http_code}\t%{content_type}\t%{size_download}");
                cmd.add(url);
                ProcessBuilder pb = new ProcessBuilder(cmd);
                pb.redirectErrorStream(true);
                Process p = pb.start();
                byte[] metaBytes = p.getInputStream().readAllBytes();
                if (!p.waitFor(35, TimeUnit.SECONDS)) {
                    p.destroyForcibly();
                    c.err = "curl zaman aşımı";
                    return c;
                }
                String meta = new String(metaBytes, java.nio.charset.StandardCharsets.UTF_8).trim();
                String[] parts = meta.split("\t");
                if (parts.length > 0) {
                    c.code = okumaParseInt(parts[0], -1);
                }
                if (parts.length > 1) {
                    c.ct = parts[1];
                }
                if (parts.length > 2) {
                    c.declared = okumaParseLong(parts[2], -1L);
                }
                c.body = Files.isRegularFile(tmp) ? Files.readAllBytes(tmp) : new byte[0];
                if (c.code < 0) {
                    c.err = "curl bağlantı hatası";
                }
                if (c.code == 503 && deneme == 0) {
                    c.retry503 = true;
                    c.ilkKod = 503;
                    Thread.sleep(3000L);
                    continue;
                }
                return c;
            } catch (Throwable t) {
                c.err = shortError(t);
                return c;
            } finally {
                if (tmp != null) {
                    try { Files.deleteIfExists(tmp); } catch (Throwable ignored) { }
                }
            }
        }
        return c;
    }

    private static int okumaParseInt(String value, int fallback) {
        try {
            return Integer.parseInt(value.trim());
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static long okumaParseLong(String value, long fallback) {
        try {
            return Long.parseLong(value.trim());
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static okhttp3.Request okumaIstek(String url, String referer) {
        okhttp3.Request.Builder b = new okhttp3.Request.Builder()
                .url(url)
                .header("User-Agent",
                        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36")
                .header("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8")
                .header("Accept-Language", "tr-TR,tr;q=0.9,en;q=0.8")
                .header("Cache-Control", "no-cache");
        if (referer != null && !referer.isEmpty()) {
            b.header("Referer", referer);
        }
        return b.get().build();
    }

    private static String okumaTemizUrl(String raw) {
        if (raw == null) return "";
        int hash = raw.indexOf('#');
        return hash >= 0 ? raw.substring(0, hash) : raw;
    }

    private static boolean okumaHtml(byte[] body) {
        if (body == null || body.length == 0) return false;
        int i = 0;
        while (i < body.length && i < 512) {
            int c = body[i] & 0xFF;
            if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                i++;
                continue;
            }
            return c == '<';
        }
        return false;
    }

    /** WebP/PNG/GIF/JPEG başlığından boyut; son çare ImageIO. */
    private static int[] okumaBoyut(byte[] b) {
        if (b == null || b.length < 24) return null;
        // WebP
        if (b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F'
                && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P') {
            String chunk = new String(b, 12, 4, java.nio.charset.StandardCharsets.US_ASCII);
            if ("VP8 ".equals(chunk) && b.length >= 30) {
                int w = ((b[26] & 0xFF) | ((b[27] & 0xFF) << 8)) & 0x3FFF;
                int h = ((b[28] & 0xFF) | ((b[29] & 0xFF) << 8)) & 0x3FFF;
                if (w > 0 && h > 0) return new int[]{w, h};
            }
            if ("VP8L".equals(chunk) && b.length >= 25) {
                int bits = (b[21] & 0xFF) | ((b[22] & 0xFF) << 8)
                        | ((b[23] & 0xFF) << 16) | ((b[24] & 0xFF) << 24);
                int w = (bits & 0x3FFF) + 1;
                int h = ((bits >>> 14) & 0x3FFF) + 1;
                if (w > 0 && h > 0) return new int[]{w, h};
            }
            if ("VP8X".equals(chunk) && b.length >= 30) {
                int w = 1 + ((b[24] & 0xFF) | ((b[25] & 0xFF) << 8) | ((b[26] & 0xFF) << 16));
                int h = 1 + ((b[27] & 0xFF) | ((b[28] & 0xFF) << 8) | ((b[29] & 0xFF) << 16));
                if (w > 0 && h > 0) return new int[]{w, h};
            }
        }
        // PNG
        if (b.length >= 24 && (b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G') {
            int w = ((b[16] & 0xFF) << 24) | ((b[17] & 0xFF) << 16)
                    | ((b[18] & 0xFF) << 8) | (b[19] & 0xFF);
            int h = ((b[20] & 0xFF) << 24) | ((b[21] & 0xFF) << 16)
                    | ((b[22] & 0xFF) << 8) | (b[23] & 0xFF);
            if (w > 0 && h > 0) return new int[]{w, h};
        }
        // GIF
        if (b.length >= 10 && b[0] == 'G' && b[1] == 'I' && b[2] == 'F') {
            int w = (b[6] & 0xFF) | ((b[7] & 0xFF) << 8);
            int h = (b[8] & 0xFF) | ((b[9] & 0xFF) << 8);
            if (w > 0 && h > 0) return new int[]{w, h};
        }
        // JPEG: SOF0/1/2/3/5/6/7/9/10/11/13/14/15
        if (b.length >= 4 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8) {
            int i = 2;
            while (i + 9 < b.length) {
                if ((b[i] & 0xFF) != 0xFF) {
                    i++;
                    continue;
                }
                int marker = b[i + 1] & 0xFF;
                if (marker == 0xD8 || marker == 0xD9 || marker == 0x01
                        || (marker >= 0xD0 && marker <= 0xD7)) {
                    i += 2;
                    continue;
                }
                int len = ((b[i + 2] & 0xFF) << 8) | (b[i + 3] & 0xFF);
                if (len < 2) break;
                boolean sof = (marker >= 0xC0 && marker <= 0xC3)
                        || (marker >= 0xC5 && marker <= 0xC7)
                        || (marker >= 0xC9 && marker <= 0xCB)
                        || (marker >= 0xCD && marker <= 0xCF);
                if (sof && i + 9 < b.length) {
                    int h = ((b[i + 5] & 0xFF) << 8) | (b[i + 6] & 0xFF);
                    int w = ((b[i + 7] & 0xFF) << 8) | (b[i + 8] & 0xFF);
                    if (w > 0 && h > 0) return new int[]{w, h};
                }
                i += 2 + len;
            }
        }
        try {
            java.awt.image.BufferedImage img = javax.imageio.ImageIO.read(
                    new java.io.ByteArrayInputStream(b));
            if (img != null && img.getWidth() > 0 && img.getHeight() > 0) {
                return new int[]{img.getWidth(), img.getHeight()};
            }
        } catch (Throwable ignored) {
            // bilinmeyen biçim
        }
        return null;
    }

    /** Sayfa bayraklarından [ok,503,403,reklam,kucuk,tekrar,eksik,yavas,hata]. */
    private static int[] okumaSay(JSONArray sayfalar) {
        int[] c = new int[9];
        if (sayfalar == null) return c;
        for (int i = 0; i < sayfalar.length(); i++) {
            JSONObject rec = sayfalar.optJSONObject(i);
            if (rec == null) continue;
            boolean bad = false;
            if (okumaBayrakVar(rec, "503")) { c[1]++; bad = true; }
            if (okumaBayrakVar(rec, "403")) { c[2]++; bad = true; }
            if (okumaBayrakVar(rec, "REKLAM")) { c[3]++; bad = true; }
            if (okumaBayrakVar(rec, "KUCUK")) { c[4]++; bad = true; }
            if (okumaBayrakVar(rec, "TEKRAR")) { c[5]++; bad = true; }
            if (okumaBayrakVar(rec, "EKSIK")) { c[6]++; bad = true; }
            if (okumaBayrakVar(rec, "YAVAS")) { c[7]++; }
            if (okumaBayrakVar(rec, "HATA")) { c[8]++; bad = true; }
            JSONArray flags = rec.optJSONArray("bayrak");
            if (flags != null) {
                for (int k = 0; k < flags.length(); k++) {
                    String f = flags.optString(k, "");
                    if (f.startsWith("HTTP_")) { c[8]++; bad = true; }
                }
            }
            if (!bad) c[0]++;
        }
        return c;
    }

    private static boolean okumaBayrakVar(JSONObject rec, String name) {
        JSONArray flags = rec.optJSONArray("bayrak");
        if (flags == null) return false;
        for (int i = 0; i < flags.length(); i++) {
            if (name.equals(flags.optString(i))) return true;
        }
        return false;
    }

    private static void okumaBayrakEkle(JSONObject rec, String name) {
        JSONArray flags = rec.optJSONArray("bayrak");
        if (flags == null) {
            flags = new JSONArray();
            rec.put("bayrak", flags);
        }
        for (int i = 0; i < flags.length(); i++) {
            if (name.equals(flags.optString(i))) return;
        }
        flags.put(name);
    }

    private static long okumaEnvLong(String name, long fallback) {
        String value = System.getenv(name);
        if (value == null || value.trim().isEmpty()) return fallback;
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    /**
     * Kaynak örneğini domain ile eşleştirir.
     *
     * `@name:<parça>` verilirse katalog kaydı yoktur; kaynak adı normalize
     * edilmiş hâliyle parçayı içeren ilk örnek döner (katalog kaynakları önce,
     * motor kaynakları sonra). Motor kaynakları (`PulsarKotatsuSource`)
     * `domain=null`, `baseUrl=""` bildirdiği için katalog id/host eşleşmesi
     * onları yakalayamıyordu.
     *
     * Domain modunda sıra: (a) kaynağın katalog `domain` alanı, (b) katalog
     * domain/lang'inden hesaplanan `pulsar/...` id'si, (c) baseUrl host'u (alt
     * domainler dahil), (d) katalog adı. 288'lik listede `PulsarSource`
     * (katalog kaynaklı) ve `PulsarKotatsuSource` (Kotatsu parser kaynaklı)
     * karışık gelir; id/host eşleşmesi ikisini de yakalar.
     */
    private static Object findSource(List<Object> instances, String domain, JSONObject entry) {
        List<Object> ordered = orderedSources(instances);

        // (n) ad: `@name:<parça>` — normalize edilmiş ad parçayı içeriyorsa.
        if (isNameQuery(domain)) {
            String needle = normalizeName(domain.substring(NAME_PREFIX.length()));
            if (needle.isEmpty()) {
                return null;
            }
            for (Object candidate : ordered) {
                String candidateName = normalizeName(nameOf(candidate));
                if (!candidateName.isEmpty() && candidateName.contains(needle)) {
                    return candidate;
                }
            }
            return null;
        }

        String lang = entry != null
                ? entry.optString("lang", "tr").toLowerCase(Locale.ROOT)
                : "tr";
        String expectedName = entry != null ? normalizeName(entry.optString("name", "")) : "";
        long expectedId = pulsarId(domain, lang);

        Set<String> hosts = new HashSet<>();
        hosts.add(hostOfUrl(domain));
        if (entry != null) {
            addHosts(hosts, entry.optJSONArray("altDomains"));
            addHosts(hosts, entry.optJSONArray("mirrors"));
        }

        // Katalog kaynağı (PulsarSource) motor kaynağından (PulsarKotatsuSource) ÖNCE
        // denenir. Aksi hâlde aynı host'u taşıyan @Broken motor kaynağı eşleşip
        // UnsupportedOperationException veriyor ve çalışan katalog kaydı hiç test
        // edilmiyordu (§30'daki aynı tuzak). Motor kaynakları yine de yedek sırada.
        // (a) katalog domain alanı
        for (Object candidate : ordered) {
            String candidateDomain = domainOf(candidate);
            if (candidateDomain != null) {
                String candidateHost = hostOfUrl(candidateDomain.toLowerCase(Locale.ROOT));
                if (candidateHost != null && candidateHost.equals(domain)) {
                    return candidate;
                }
            }
        }

        // (b) id
        for (Object candidate : ordered) {
            if (idOf(candidate) == expectedId) {
                return candidate;
            }
        }

        // (c) baseUrl host
        for (Object candidate : ordered) {
            String host = hostOfUrl(baseUrlOf(candidate));
            if (host != null && hosts.contains(host)) {
                return candidate;
            }
        }

        // (d) ad
        for (Object candidate : ordered) {
            String candidateName = normalizeName(nameOf(candidate));
            if (!candidateName.isEmpty() && candidateName.equals(expectedName)) {
                return candidate;
            }
        }
        return null;
    }

    /** `@name:` ile ad eşleştirme sorgusu mu? (Ön ek harfe duyarsız.) */
    private static boolean isNameQuery(String value) {
        return value != null && value.length() > NAME_PREFIX.length()
                && value.regionMatches(true, 0, NAME_PREFIX, 0, NAME_PREFIX.length());
    }

    /** Katalog kaynakları önce, motor kaynakları sonra. */
    private static List<Object> orderedSources(List<Object> instances) {
        List<Object> ordered = new ArrayList<>();
        for (Object candidate : instances) {
            if (isCatalogueSource(candidate)) ordered.add(candidate);
        }
        for (Object candidate : instances) {
            if (!isCatalogueSource(candidate)) ordered.add(candidate);
        }
        return ordered;
    }

    /** Motor (Kotatsu parser köprüsü) kaynağı mı? */
    private static boolean isEngineSource(Object source) {
        return source != null
                && source.getClass().getSimpleName().equals("PulsarKotatsuSource");
    }

    /**
     * Kotlin suspend metodunu çağırır ve sonucu bekler.
     *
     * Çağrı ayrı bir daemon iş parçacığında koşar: parser içinde bloklayan ağ
     * çağrısı olsa bile {@link #CALL_TIMEOUT_SECONDS} sınırı işler. Askıya
     * alınan (COROUTINE_SUSPENDED) çağrılar sürekli devam ettirilir.
     */
    private static Object callSuspend(Object target, String methodName,
                                      Class<?>[] parameterTypes, Object... args) throws Throwable {
        final Object[] result = new Object[1];
        final Throwable[] failure = new Throwable[1];
        Thread worker = new Thread(() -> {
            try {
                result[0] = invokeSuspend(target, methodName, parameterTypes, args);
            } catch (Throwable t) {
                failure[0] = t;
            }
        }, "harness-suspend-" + methodName);
        worker.setDaemon(true);
        worker.start();
        worker.join(TimeUnit.SECONDS.toMillis(CALL_TIMEOUT_SECONDS));
        if (worker.isAlive()) {
            throw new java.util.concurrent.TimeoutException(methodName + " zaman aşımı");
        }
        if (failure[0] != null) {
            throw failure[0];
        }
        return result[0];
    }

    private static Object invokeSuspend(Object target, String methodName,
                                         Class<?>[] parameterTypes, Object... args) throws Throwable {
        Class<?>[] signature = new Class<?>[parameterTypes.length + 1];
        System.arraycopy(parameterTypes, 0, signature, 0, parameterTypes.length);
        signature[parameterTypes.length] = kotlin.coroutines.Continuation.class;
        Method method = target.getClass().getMethod(methodName, signature);

        BlockingContinuation continuation = new BlockingContinuation();
        Object[] callArgs = new Object[args.length + 1];
        System.arraycopy(args, 0, callArgs, 0, args.length);
        callArgs[args.length] = continuation;

        Object immediate;
        try {
            immediate = method.invoke(target, callArgs);
        } catch (java.lang.reflect.InvocationTargetException e) {
            throw e.getCause();
        }
        if (immediate == kotlin.coroutines.intrinsics.CoroutineSingletons.COROUTINE_SUSPENDED) {
            continuation.await();
            if (continuation.failure != null) {
                throw continuation.failure;
            }
            return continuation.value;
        }
        if (immediate instanceof kotlin.Result.Failure) {
            throw ((kotlin.Result.Failure) immediate).exception;
        }
        return immediate;
    }

    /** Suspend çağrısının sonucunu toplayan tek kullanımlık continuation. */
    private static final class BlockingContinuation implements kotlin.coroutines.Continuation<Object> {

        private final java.util.concurrent.CountDownLatch latch =
                new java.util.concurrent.CountDownLatch(1);
        private volatile Object value;
        private volatile Throwable failure;

        @Override
        public kotlin.coroutines.CoroutineContext getContext() {
            return kotlin.coroutines.EmptyCoroutineContext.INSTANCE;
        }

        @Override
        public void resumeWith(Object result) {
            if (result instanceof kotlin.Result.Failure) {
                failure = ((kotlin.Result.Failure) result).exception;
            } else {
                value = result;
            }
            latch.countDown();
        }

        void await() throws InterruptedException {
            latch.await();
        }
    }

    private static List<Object> addCatalogueOnlySources(List<Object> instances,
                                                        Map<String, JSONObject> catalogue) {
        if (System.getenv("HARNESS_KATALOG") == null) {
            return instances;
        }
        Class<?> sourceClass = null;
        for (Object source : instances) {
            if ("PulsarSource".equals(source.getClass().getSimpleName())) {
                sourceClass = source.getClass();
                break;
            }
        }
        if (sourceClass == null) {
            System.err.println("HARNESS_KATALOG_ERR PulsarSource sınıfı yok");
            return instances;
        }
        java.lang.reflect.Constructor<?> ctor = null;
        for (java.lang.reflect.Constructor<?> candidate : sourceClass.getDeclaredConstructors()) {
            Class<?>[] params = candidate.getParameterTypes();
            if (params.length == 2 && "org.json.JSONObject".equals(params[0].getName())
                    && params[1] == String.class) {
                ctor = candidate;
                break;
            }
        }
        if (ctor == null) {
            System.err.println("HARNESS_KATALOG_ERR (JSONObject,String) kurucusu yok");
            return instances;
        }
        ctor.setAccessible(true);
        Set<Long> ids = new HashSet<>();
        for (Object source : instances) {
            ids.add(idOf(source));
        }
        int added = 0;
        for (JSONObject entry : catalogue.values()) {
            String domain = entry.optString("domain", "")
                    .toLowerCase(Locale.ROOT).replaceFirst("^www\\.", "");
            String lang = entry.optString("lang", "all");
            if (domain.isEmpty()) {
                continue;
            }
            long id = pulsarId(domain, lang);
            if (ids.contains(id)) {
                continue;
            }
            try {
                Object payload = entry;
                if (!ctor.getParameterTypes()[0].isInstance(payload)) {
                    payload = ctor.getParameterTypes()[0]
                            .getConstructor(String.class).newInstance(entry.toString());
                }
                instances.add(ctor.newInstance(payload, lang));
                ids.add(id);
                added++;
            } catch (Throwable t) {
                System.err.println("HARNESS_KATALOG_EKLE " + domain + " " + shortError(t));
            }
        }
        System.out.println("# KATALOG_EKLENEN " + added);
        return instances;
    }

    private static Map<String, JSONObject> loadCatalogue(Path jar) {
        Map<String, JSONObject> result = new HashMap<>();
        try {
            String text = readZipEntry(jar, "assets/catalogue.json");
            JSONArray sources = new JSONObject(text).optJSONArray("sources");
            if (sources != null) {
                for (int i = 0; i < sources.length(); i++) {
                    JSONObject entry = sources.optJSONObject(i);
                    if (entry == null) {
                        continue;
                    }
                    String domain = hostOfUrl(entry.optString("domain", "").toLowerCase(Locale.ROOT));
                    if (domain != null && !domain.isEmpty()) {
                        result.put(domain, entry);
                    }
                }
            }
        } catch (Throwable t) {
            System.err.println("HARNESS_CATALOGUE_ERR " + shortError(t));
        }
        return result;
    }

    private static void dumpSources(List<Object> instances, Map<String, JSONObject> catalogue) {
        int index = 0;
        for (Object source : instances) {
            System.out.println("# KAYNAK " + (index++)
                    + " sinif=" + source.getClass().getSimpleName()
                    + " id=" + idOf(source)
                    + " ad=" + nameOf(source)
                    + " domain=" + domainOf(source)
                    + " baseUrl=" + baseUrlOf(source));
        }
        System.out.println("# KATALOG_DOMAIN " + catalogue.size());
    }

    private static void addHosts(Set<String> hosts, JSONArray values) {
        if (values == null) {
            return;
        }
        for (int i = 0; i < values.length(); i++) {
            String host = hostOfUrl(values.optString(i, ""));
            if (host != null && !host.isEmpty()) {
                hosts.add(host);
            }
        }
    }

    private static String hostOfUrl(String value) {
        if (value == null || value.isEmpty()) {
            return null;
        }
        try {
            String host = URI.create(value.contains("://") ? value : "https://" + value).getHost();
            return host == null ? null : host.toLowerCase(Locale.ROOT).replaceFirst("^www\\.", "");
        } catch (Throwable t) {
            return null;
        }
    }

    private static String domainOf(Object source) {
        try {
            Object value = source.getClass().getMethod("getDomain").invoke(source);
            return value instanceof String ? (String) value : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static long idOf(Object source) {
        try {
            Object value = source.getClass().getMethod("getId").invoke(source);
            return value instanceof Number ? ((Number) value).longValue() : 0L;
        } catch (Throwable t) {
            return 0L;
        }
    }

    private static String nameOf(Object source) {
        try {
            Object value = source.getClass().getMethod("getName").invoke(source);
            return value instanceof String ? (String) value : "";
        } catch (Throwable t) {
            return "";
        }
    }

    private static String normalizeName(String value) {
        if (value == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = Character.toLowerCase(value.charAt(i));
            if (Character.isLetterOrDigit(c)) {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /** PulsarSource.getId() ile aynı hash: "pulsar/<domain>/<lang>". */
    private static long pulsarId(String domain, String lang) {
        String key = "pulsar/" + domain + "/" + lang;
        long hash = 1125899906842597L;
        for (int i = 0; i < key.length(); i++) {
            hash = 31L * hash + key.charAt(i);
        }
        return hash & 0x7fffffffffffffffL;
    }

    /**
     * Kaynak listesini üretir.
     *
     * APK'nın gömülü `CATALOGUE_B64` değeri bozuk (uzunluk %4==1; Android
     * Base64 "wrong 4-byte ending unit" veriyor), bu yüzden ilk
     * `createSources()` katalog katmanını boş görüyor. JAR'ın içindeki
     * sağlam `assets/catalogue.json`ı PulsarData'nın lazy alanına geri
     * bağlayıp aynı sınıf yükleyicide fabrikayı yeniden çalıştırıyoruz.
     * Bu, yalnızca bozuk gömülü kopyayı APK'nın kendi asset'iyle onarır;
     * kaynak kodu veya filtre değişmez.
     */
    private static List<Object> repairedSources(Path jar, Object anchor,
                                                List<MihonSourceDescriptor> descriptors,
                                                MihonJarRegistry registry) {
        List<Object> result = new ArrayList<>();
        try {
            if (anchor == null) {
                throw new IllegalStateException("eklenti sınıf yükleyicisi alınamadı");
            }
            String catalogue = readZipEntry(jar, "assets/catalogue.json");
            ClassLoader loader = anchor.getClass().getClassLoader();
            Class<?> dataClass = Class.forName("eu.kanade.tachiyomi.extension.all.pulsar.PulsarData", true, loader);
            Object data = dataClass.getField("INSTANCE").get(null);

            // Bozuk gömülü veriyi raporla (sayı uydurulmaz, gerçek uzunluk).
            java.lang.reflect.Field b64Field = dataClass.getDeclaredField("CATALOGUE_B64");
            b64Field.setAccessible(true);
            String rawB64 = (String) b64Field.get(data);
            System.err.println("HARNESS_PROBE gomulu_b64_len=" + rawB64.length()
                    + " mod4=" + (rawB64.length() % 4)
                    + " asset_catalogue_len=" + catalogue.length()
                    + " asset_domain_sayisi=" + countOf(catalogue, "\"domain\":"));

            kotlin.Lazy<String> fixed = new kotlin.Lazy<String>() {
                @Override
                public String getValue() {
                    return catalogue;
                }

                @Override
                public boolean isInitialized() {
                    return true;
                }
            };
            setStaticFinal(dataClass, "catalogue$delegate", fixed);
            setStaticFinal(dataClass, "CATALOGUE_B64",
                    java.util.Base64.getEncoder().encodeToString(
                            catalogue.getBytes(java.nio.charset.StandardCharsets.UTF_8)));

            Class<?> factoryClass = Class.forName(
                    "eu.kanade.tachiyomi.extension.all.pulsar.PulsarSourceFactory", true, loader);
            Object factory = factoryClass.getDeclaredConstructor().newInstance();
            Object sources = factoryClass.getMethod("createSources").invoke(factory);
            if (sources instanceof List) {
                result.addAll((List<?>) sources);
            }
            System.err.println("HARNESS_REPAIR onarimli_kaynak_sayisi=" + result.size());
        } catch (Throwable t) {
            System.err.println("HARNESS_REPAIR_ERR " + shortError(t));
        }

        if (result.isEmpty()) {
            // Onarım çalışmazsa registry'nin ürettiği kaynaklarla devam et.
            for (MihonSourceDescriptor descriptor : descriptors) {
                try {
                    kotlin.jvm.functions.Function1<Object, Object> identity = value -> value;
                    result.add(registry.withSource$Kototoro_source_host(
                            descriptor.getSource().getName(), identity));
                } catch (Throwable ignored) {
                    // bu kaynak atlanır
                }
            }
        }
        return result;
    }

    private static String readZipEntry(Path jar, String entry) throws Exception {
        try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(jar.toFile())) {
            java.util.zip.ZipEntry e = zip.getEntry(entry);
            if (e == null) {
                throw new IllegalStateException("JAR içinde yok: " + entry);
            }
            try (java.io.InputStream in = zip.getInputStream(e)) {
                return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            }
        }
    }

    /** Java 21'de static final alanı Unsafe ile değiştirir (harness'a özel). */
    private static void setStaticFinal(Class<?> owner, String name, Object value) throws Exception {
        java.lang.reflect.Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        java.lang.reflect.Field unsafeField = unsafeClass.getDeclaredField("theUnsafe");
        unsafeField.setAccessible(true);
        Object unsafe = unsafeField.get(null);
        Method base = unsafeClass.getMethod("staticFieldBase", java.lang.reflect.Field.class);
        Method offset = unsafeClass.getMethod("staticFieldOffset", java.lang.reflect.Field.class);
        Method put = unsafeClass.getMethod("putObject", Object.class, long.class, Object.class);
        put.invoke(unsafe, base.invoke(unsafe, field), offset.invoke(unsafe, field), value);
    }

    private static String sourceNameOf(Object source) {
        try {
            return String.valueOf(source.getClass().getMethod("getName").invoke(source));
        } catch (Throwable t) {
            return source.getClass().getSimpleName();
        }
    }

    private static int countOf(String text, String needle) {
        int count = 0;
        int index = 0;
        while ((index = text.indexOf(needle, index)) >= 0) {
            count++;
            index += needle.length();
        }
        return count;
    }

    private static String baseUrlOf(Object source) {
        try {
            Method m = source.getClass().getMethod("getBaseUrl");
            Object value = m.invoke(source);
            return value instanceof String ? (String) value : null;
        } catch (Throwable t) {
            // HttpSource alt sınıfı değilse alan adı yoktur.
            System.err.println("HARNESS_BASEURL_ERR " + source.getClass().getName() + " | " + shortError(t));
            return null;
        }
    }

    /** Katalog (veri-güdümlü) kaynağı mı? Motor kaynağı `PulsarKotatsuSource`'tur. */
    private static boolean isCatalogueSource(Object candidate) {
        return candidate != null && candidate.getClass().getSimpleName().equals("PulsarSource");
    }

    /**
     * Sayfa adresi gerçekten görsel mi? Yalnız kesin `text/html` reddedilir.
     *
     * Neden: sayfa listesi HTML belgesi döndüren kaynaklar (ör. `/view/12/3/`
     * okuyucu sayfası) harness'ta `pages=201` gibi "geçti" görünüyor, oysa
     * uygulamada her biri kırık görsel olur. Ağ hatasında true döneriz: yanlış
     * negatif üretip çalışan kaynağı düşürmek daha kötü.
     */
    /**
     * HARNESS_ESLESME=1: listedeki ilk kartların adı ile açılan detay sayfasının
     * başlığı uyuşuyor mu? Kart içinde bölüm bağlantısı önce geldiğinde seri
     * yerine bölüm açılıyor; bu kontrol onu yakalar.
     */
    private static void coherenceCheck(
            String domain,
            Object source,
            Object instance,
            List<SManga> manga,
            int count) {
        try {
            Method getClient = instance.getClass().getMethod("getClient");
            okhttp3.OkHttpClient client = (okhttp3.OkHttpClient) getClient.invoke(instance);
            String base = String.valueOf(source.getClass().getMethod("getBaseUrl").invoke(source));
            for (int i = 0; i < count; i++) {
                SManga m = manga.get(i);
                String url = m.getUrl() == null ? "" : m.getUrl();
                String full = url.startsWith("http") ? url : trimEnd(base) + "/" + url.replaceFirst("^/+", "");
                String card = m.getTitle() == null ? "" : m.getTitle();
                try {
                    okhttp3.Request req = new okhttp3.Request.Builder()
                            .url(full)
                            .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36")
                            .build();
                    String pageTitle = "";
                    try (okhttp3.Response r = client.newCall(req).execute()) {
                        String body = r.body() != null ? r.body().string() : "";
                        pageTitle = extractTitle(body);
                    }
                    boolean ok = titleCompatible(card, pageTitle);
                    System.err.println("HARNESS_ESLESME " + domain + " #" + i + " " + (ok ? "ok" : "FARKLI")
                            + " kart=" + oneLine(card) + " | sayfa=" + oneLine(pageTitle) + " | " + full);
                } catch (Throwable t) {
                    System.err.println("HARNESS_ESLESME " + domain + " #" + i + " HATA " + shortError(t));
                }
            }
        } catch (Throwable t) {
            System.err.println("HARNESS_ESLESME " + domain + " HATA " + shortError(t));
        }
    }

    private static String extractTitle(String body) {
        if (body == null || body.isEmpty()) return "";
        java.util.regex.Matcher h1 = java.util.regex.Pattern
                .compile("<h1[^>]*>([\\s\\S]{0,200}?)</h1>", java.util.regex.Pattern.CASE_INSENSITIVE)
                .matcher(body);
        if (h1.find()) return stripTags(h1.group(1));
        java.util.regex.Matcher og = java.util.regex.Pattern
                .compile("property=[\"']og:title[\"'][^>]*content=[\"']([^\"']{0,200})", java.util.regex.Pattern.CASE_INSENSITIVE)
                .matcher(body);
        if (og.find()) return og.group(1);
        java.util.regex.Matcher t = java.util.regex.Pattern
                .compile("<title[^>]*>([^<]{0,200})", java.util.regex.Pattern.CASE_INSENSITIVE)
                .matcher(body);
        if (t.find()) return t.group(1);
        return "";
    }

    private static String stripTags(String html) {
        return html.replaceAll("<[^>]*>", " ").replace("&amp;", "&").replace("&quot;", "\"")
                .replace("&#039;", "'").replace("&lt;", "<").replace("&gt;", ">");
    }

    private static boolean titleCompatible(String card, String page) {
        String a = normalize(card);
        String b = normalize(page);
        if (a.length() < 3 || b.length() < 3) return false;
        if (b.contains(a) || a.contains(b)) return true;
        // Kelime örtüşmesi: kart başlığının en uzun 2-3 kelimesi sayfada var mı?
        String[] words = card.toLowerCase().split("[^a-z0-9\\u00c0-\\u024f\\u0370-\\u04ff\\u4e00-\\u9fff]+");
        int hits = 0;
        for (String w : words) {
            if (w.length() < 3) continue;
            if (b.contains(normalize(w))) hits++;
            if (hits >= 2) return true;
        }
        return false;
    }

    private static String normalize(String s) {
        return s == null ? "" : s.toLowerCase().replaceAll("[^a-z0-9\\u00c0-\\u024f\\u0370-\\u04ff\\u4e00-\\u9fff]+", "");
    }

    private static String oneLine(String s) {
        String v = s == null ? "" : s.replaceAll("\\s+", " ").trim();
        return v.length() > 60 ? v.substring(0, 60) + "…" : v;
    }

    private static String trimEnd(String s) {
        return s == null ? "" : s.replaceAll("/+$", "");
    }

    /**
     * HARNESS_TAM=1: listenin ilk en fazla 3 kartını detay çağrısıyla açar
     * (engine `getMangaUpdate(fetchDetails=true)`, legacy `fetchMangaDetails`)
     * ve kapak alanının dolup dolmadığını sayar.
     */
    private static int tamKapakCheck(String domain, CatalogueSource source, Object instance,
                                     List<SManga> manga, int count, boolean engine) {
        int filled = 0;
        for (int i = 0; i < count; i++) {
            SManga card = manga.get(i);
            String title = card.getTitle() == null ? "" : card.getTitle();
            try {
                SManga details;
                if (engine) {
                    eu.kanade.tachiyomi.source.model.SMangaUpdate update =
                            (eu.kanade.tachiyomi.source.model.SMangaUpdate) callSuspend(
                                    instance, "getMangaUpdate",
                                    new Class<?>[]{SManga.class, List.class,
                                            boolean.class, boolean.class},
                                    card, new ArrayList<SChapter>(), true, false);
                    details = update != null ? update.getManga() : null;
                } else {
                    details = source.fetchMangaDetails(card)
                            .timeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                            .toBlocking().first();
                }
                String cover = thumbnailOf(details != null ? details : card);
                boolean ok = cover != null && !cover.trim().isEmpty();
                if (ok) {
                    filled++;
                }
                System.err.println("HARNESS_TAM kapak #" + i + " " + (ok ? "var" : "YOK")
                        + " " + oneLine(title) + (ok ? " " + cover : ""));
            } catch (Throwable t) {
                System.err.println("HARNESS_TAM kapak #" + i + " HATA " + shortError(t));
            }
        }
        System.err.println("HARNESS_TAM kapak=" + filled + "/" + count + " " + domain);
        return filled;
    }

    /**
     * HARNESS_TAM=1: "a" ve "one" sorgularıyla arama yapar; kaç sorgunun
     * sonuç döndürdüğünü sayar (0/2 arama kırık demektir).
     */
    private static int tamAramaCheck(String domain, CatalogueSource source, Object instance,
                                     boolean engine) {
        String[] queries = {"a", "one"};
        int hits = 0;
        for (String query : queries) {
            try {
                FilterList filters = new FilterList();
                MangasPage page = engine
                        ? (MangasPage) callSuspend(instance, "getSearchManga",
                                new Class<?>[]{int.class, String.class, FilterList.class},
                                1, query, filters)
                        : source.fetchSearchManga(1, query, filters)
                                .timeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                                .toBlocking().first();
                int found = page != null && page.getMangas() != null
                        ? page.getMangas().size() : 0;
                if (found > 0) {
                    hits++;
                }
                System.err.println("HARNESS_TAM arama \"" + query + "\" " + found + " " + domain);
            } catch (Throwable t) {
                System.err.println("HARNESS_TAM arama \"" + query + "\" HATA " + shortError(t));
            }
        }
        return hits;
    }

    /**
     * Kapak alanı `SManga.thumbnail_url`. Getter adı sürümden sürüme
     * `getThumbnail_url` / `getThumbnailUrl` olabildiği için yansıtmayla okunur.
     */
    private static String thumbnailOf(SManga manga) {
        if (manga == null) {
            return "";
        }
        String[] getters = {"getThumbnail_url", "getThumbnailUrl", "getThumbnailURL"};
        for (String name : getters) {
            try {
                Object value = manga.getClass().getMethod(name).invoke(manga);
                return value instanceof String ? (String) value : "";
            } catch (Throwable ignored) {
                // sonraki aday
            }
        }
        return "";
    }

    /**
     * HARNESS_MEDYA=1: ilk sayfanın görsel adresini kaynağın KENDİ istemcisiyle
     * indirir (Mihon okuyucuda sayfa görselini source.client ile çeker) ve
     * durum / content-type / boyut yazar. `pages>0` görselin gerçekten
     * açıldığını kanıtlamıyor; bu ölçüm onu kanıtlar.
     */
    private static void medyaCheck(String domain, Object instance, Page page, String url,
                                   Object source, boolean engine) {
        if (url == null || !url.startsWith("http")) {
            System.err.println("HARNESS_MEDYA " + domain + " YOK " + (url == null ? "" : url));
            return;
        }
        String siteBase = "";
        try {
            Method getClient = instance.getClass().getMethod("getClient");
            okhttp3.OkHttpClient client = (okhttp3.OkHttpClient) getClient.invoke(instance);
            try {
                siteBase = String.valueOf(source.getClass().getMethod("getBaseUrl").invoke(source));
            } catch (Throwable ignored) { }
            // Görsel isteği KAYNAĞIN KENDİ metoduyla kurulur: CDN'ler hotlink
            // koruması uyguluyor; Referer/UA'yı kaynak belirler. Elle kurulan
            // istek yedeği YOKTUR; istek kurulamazsa ölçüm yapılmaz.
            okhttp3.Request req = sourceImageRequest(instance, page, url, engine);
            if (req == null) {
                okhttp3.Response fetched = sourceFetchImage(instance, page);
                if (fetched != null) {
                    try (okhttp3.Response r = fetched) {
                        reportMedia(domain, r, url, "source.fetchImage");
                    }
                    return;
                }
                System.err.println("HARNESS_MEDYA " + domain + " ISTEK_YOK " + url);
                return;
            }
            try (okhttp3.Response r = client.newCall(req).execute()) {
                reportMedia(domain, r, url, "source.imageRequest");
            }
        } catch (Throwable t) {
            String err = shortError(t);
            // Masaüstü çalışma zamanında WebView CF çözücüsü yok; CDN'in bot kontrolü
            // OkHttp'nin TLS parmak izini reddediyor. Site tarafının sağlam olup
            // olmadığını ayırmak için aynı URL curl ile (Referer'lı) yoklanır.
            if (err.contains("Cloudflare bypass")) {
                String referer = siteBase.isEmpty()
                        ? ((url.indexOf('/', 8) > 0 ? url.substring(0, url.indexOf('/', 8)) : url) + "/")
                        : (siteBase.endsWith("/") ? siteBase : siteBase + "/");
                String probe = curlProbe(url, referer);
                System.err.println("HARNESS_MEDYA " + domain + " CFYEDEK " + probe + " " + url);
            } else {
                System.err.println("HARNESS_MEDYA " + domain + " HATA " + err);
            }
        }
    }

    /** Görsel yanıtı: 403 veya text/html FAIL sayılır. */
    private static void reportMedia(String domain, okhttp3.Response r, String url, String via) {
        String ct = r.header("Content-Type", "");
        long len = r.body() != null ? r.body().contentLength() : -1L;
        boolean fail = r.code() == 403
                || (ct != null && ct.toLowerCase(Locale.ROOT).contains("text/html"));
        System.err.println("HARNESS_MEDYA " + domain + " " + (fail ? "FAIL " : "")
                + r.code() + " " + ct + " " + len + " " + url + " (" + via + ")");
    }

    /**
     * Kaynağın KENDİ görsel isteğini kurar. Engine önce
     * `getImageRequest(Page, String)`, legacy önce `imageRequest(Page)` dener;
     * hiçbiri yoksa null döner (elle kurulan istek yedeği yoktur).
     */
    private static okhttp3.Request sourceImageRequest(Object instance, Page page, String url,
                                                     boolean engine) {
        if (instance == null || page == null) {
            return null;
        }
        Method twoArg = anyMethod(instance.getClass(), "getImageRequest", Page.class, String.class);
        Method oneArg = anyMethod(instance.getClass(), "getImageRequest", Page.class);
        Method baseRequest = anyMethod(instance.getClass(), "imageRequest", Page.class);
        if (engine) {
            okhttp3.Request req = invokeRequest(twoArg, instance, page, url);
            if (req == null) req = invokeRequest(oneArg, instance, page);
            if (req == null) req = invokeRequest(baseRequest, instance, page);
            return req;
        }
        okhttp3.Request req = invokeRequest(baseRequest, instance, page);
        if (req == null) req = invokeRequest(oneArg, instance, page);
        if (req == null) req = invokeRequest(twoArg, instance, page, url);
        return req;
    }

    /** Metodu çağırır; dönen değer okhttp3.Request ise onu verir, hata null. */
    private static okhttp3.Request invokeRequest(Method method, Object instance, Object... args) {
        if (method == null) {
            return null;
        }
        try {
            Object value = method.invoke(instance, args);
            return value instanceof okhttp3.Request ? (okhttp3.Request) value : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** `fetchImage(Page)` varsa döndürdüğü Observable'ı Response'a indirger. */
    private static okhttp3.Response sourceFetchImage(Object instance, Page page) throws Throwable {
        Method fetch = anyMethod(instance.getClass(), "fetchImage", Page.class);
        if (fetch == null) {
            return null;
        }
        Object value = fetch.invoke(instance, page);
        if (value instanceof okhttp3.Response) {
            return (okhttp3.Response) value;
        }
        if (value != null) {
            Object blocking = value.getClass().getMethod("toBlocking").invoke(value);
            Object first = blocking.getClass().getMethod("first").invoke(blocking);
            if (first instanceof okhttp3.Response) {
                return (okhttp3.Response) first;
            }
        }
        return null;
    }

    /** Genel (public) veya bildirilmiş (protected) metodu bulur. */
    private static Method anyMethod(Class<?> type, String name, Class<?>... params) {
        try {
            return type.getMethod(name, params);
        } catch (NoSuchMethodException ignored) {
            return declaredMethod(type, name, params);
        }
    }

    /** curl ile site-tarafı yoklama: "<kod> <content-type>". */
    private static String curlProbe(String url, String referer) {
        java.nio.file.Path out = null;
        try {
            out = java.nio.file.Files.createTempFile("pulsar-curl-", ".bin");
            ProcessBuilder pb = new ProcessBuilder(
                    "curl", "-sL", "--max-time", "25",
                    "--doh-url", "https://cloudflare-dns.com/dns-query",
                    "-A", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
                    "-H", "Referer: " + referer,
                    "-o", out.toString(),
                    "-w", "%{http_code} %{content_type}",
                    url);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            byte[] buf = p.getInputStream().readAllBytes();
            p.waitFor(30, java.util.concurrent.TimeUnit.SECONDS);
            return new String(buf, java.nio.charset.StandardCharsets.UTF_8).trim();
        } catch (Throwable t) {
            return "HATA";
        } finally {
            if (out != null) {
                try { java.nio.file.Files.deleteIfExists(out); } catch (Throwable ignored) { }
            }
        }
    }

    private static boolean isHtmlPage(String url) {
        if (url == null || !url.startsWith("http")) return false;
        java.net.HttpURLConnection c = null;
        try {
            c = (java.net.HttpURLConnection) URI.create(url).toURL().openConnection();
            c.setRequestMethod("HEAD");
            c.setInstanceFollowRedirects(true);
            c.setConnectTimeout(8000);
            c.setReadTimeout(8000);
            c.setRequestProperty("User-Agent",
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36");
            int code = c.getResponseCode();
            // Yalnız 200 + text/html KESİN reddedilir. 401/403/405/5xx belirsizdir:
            // hotlink koruması (2xstorage: referersiz 403 text/html, refererli 200 webp)
            // ve oturum çerezi isteyen uçlar aksi hâlde çalışan kaynağı düşürür.
            if (code != 200 && code != 206) {
                return false;
            }
            String ct = c.getContentType();
            return ct != null && ct.toLowerCase(Locale.ROOT).contains("text/html");
        } catch (Throwable t) {
            return false;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /**
     * HARNESS_KART=1: liste kartları gerçek seri mi?
     * Aynı url'li kartlar (hero/popüler tekrarı) ve "Read Now" gibi rozet
     * başlıkları kart sanılıyor; ikisi de ayrı satırda raporlanır.
     */
    private static void kartCheck(String domain, List<SManga> manga) {
        try {
            int total = manga.size();
            Map<String, Integer> counts = new HashMap<>();
            for (SManga m : manga) {
                String url = m.getUrl() == null ? "" : m.getUrl().trim();
                if (url.isEmpty()) {
                    continue;
                }
                counts.put(url, counts.getOrDefault(url, 0) + 1);
            }
            int repeated = 0;
            for (int count : counts.values()) {
                if (count > 1) {
                    repeated += count - 1;
                }
            }
            if (repeated > 0) {
                StringBuilder urls = new StringBuilder();
                int shown = 0;
                for (Map.Entry<String, Integer> e : counts.entrySet()) {
                    if (e.getValue() < 2) {
                        continue;
                    }
                    if (shown > 0) {
                        urls.append('|');
                    }
                    urls.append(e.getKey());
                    shown++;
                    if (shown == 3) {
                        break;
                    }
                }
                System.out.println("HARNESS_KART_TEKRAR " + domain + " " + repeated + "/" + total
                        + " ornek=" + urls);
            }

            int titles = Math.min(5, total);
            for (int i = 0; i < titles; i++) {
                System.out.println("HARNESS_KART_BASLIK " + domain + " " + (i + 1) + ": "
                        + oneLine(manga.get(i).getTitle()));
            }

            // Yalnız TAM rozet metinleri. Önek eşleşmesi ("new", "hot"…) gerçek
            // başlıkları ("New Town", "Hot Rabbit") yanlış işaretliyordu.
            java.util.regex.Pattern general = java.util.regex.Pattern.compile(
                    "(?i)^(read now|read|oku|devam|cover|kapak|okumaya devam et|read more"
                            + "|continue reading|start reading|first chapter|read first)$");
            for (SManga m : manga) {
                String title = m.getTitle();
                if (title != null && general.matcher(title.trim()).find()) {
                    System.out.println("HARNESS_KART_GENEL " + domain + " " + oneLine(title));
                }
            }
        } catch (Throwable t) {
            System.out.println("HARNESS_KART_ERR " + domain + " " + shortError(t));
        }
    }

    /**
     * HARNESS_BOLUM=1: bölüm adreslerinin kaçında rakam var? Rakamsızlar
     * (ör. /bookmarks menü linki) bölüm değildir. Ayrıca en sık path önekinin
     * (ilk iki segment) dışında kalanları sayar.
     */
    private static void bolumCheck(String domain, List<SChapter> chapters) {
        try {
            int total = chapters.size();
            // Tek bölümlü kaynakta "1 bölümün 0'ı şüpheli" bilgisi anlamsız;
            // bu satır hiç yazılmaz.
            if (total <= 1) {
                return;
            }
            java.util.regex.Pattern digit = java.util.regex.Pattern.compile("\\d");
            int suspicious = 0;
            StringBuilder samples = new StringBuilder();
            int sampleCount = 0;

            Map<String, Integer> prefixCounts = new HashMap<>();
            List<String> prefixes = new ArrayList<>();
            for (SChapter chapter : chapters) {
                String url = chapter.getUrl() == null ? "" : chapter.getUrl();
                if (!digit.matcher(url).find()) {
                    suspicious++;
                    if (sampleCount < 3) {
                        if (sampleCount > 0) {
                            samples.append('|');
                        }
                        samples.append(url);
                        sampleCount++;
                    }
                }
                String prefix = pathPrefix(url);
                prefixes.add(prefix);
                prefixCounts.put(prefix, prefixCounts.getOrDefault(prefix, 0) + 1);
            }

            String commonPrefix = "";
            int commonCount = -1;
            for (Map.Entry<String, Integer> e : prefixCounts.entrySet()) {
                if (e.getValue() > commonCount) {
                    commonCount = e.getValue();
                    commonPrefix = e.getKey();
                }
            }
            int outside = 0;
            for (String prefix : prefixes) {
                if (!prefix.equals(commonPrefix)) {
                    outside++;
                }
            }

            // Şüpheli yoksa satır yazılmaz (0/N gürültüsü).
            if (suspicious > 0) {
                System.out.println("HARNESS_BOLUM_SUPHELI " + domain + " " + suspicious + "/" + total
                        + " ornek=" + samples + " onek_disi=" + outside);
            }
        } catch (Throwable t) {
            System.out.println("HARNESS_BOLUM_ERR " + domain + " " + shortError(t));
        }
    }

    /**
     * HARNESS_KODLAMA=1: bölüm adlarında mojibake imzası arar. UTF-8'in
     * Latin-1/ISO-8859-1 olarak çözülmesi "BÃ¶lÃ¼m", "Ä±", "ÅŸ", "Ã§"
     * gibi adlar üretir. Karar satırı yalnız stderr'e yazılır; TAM JSON
     * çıktısına alan eklenmez.
     */
    private static void kodlamaCheck(String domain, List<SChapter> chapters) {
        try {
            int total = chapters.size();
            int bad = 0;
            List<String> samples = new ArrayList<>();
            for (SChapter chapter : chapters) {
                String name = chapter.getName();
                if (name == null || name.isEmpty()) {
                    continue;
                }
                if (KODLAMA_BOZUK.matcher(name).find()) {
                    bad++;
                    if (samples.size() < 5) {
                        samples.add(oneLine(name));
                    }
                }
            }
            if (bad > 0) {
                System.err.println("HARNESS_KODLAMA KODLAMA=FAIL " + domain
                        + " n=" + bad + "/" + total
                        + " ornek=" + String.join(" | ", samples));
            } else {
                System.err.println("HARNESS_KODLAMA KODLAMA=OK " + domain + " n=0/" + total);
            }
        } catch (Throwable t) {
            System.err.println("HARNESS_KODLAMA HATA " + domain + " " + shortError(t));
        }
    }

    /**
     * HARNESS_SIRA=1: bölüm listesinin URL/ad/numara tutarlılığı.
     *
     * FAIL: aynı bölüm URL'si birden çok kez, boş bölüm adı, hiç geçerli
     * (pozitif) numara olmaması — tüm numaralar null/-1 ya da 0.
     * UYARI: aynı numarayı taşıyan farklı URL'ler (side story/H/fake),
     * sıra karışıklığı (inversion > 0), numara atlaması.
     * OK: URL'ler tekil, adlar dolu, numaralar tek yönlü ve atlamasız.
     *
     * Negatif/sıfır numaralar hesaba katılmaz; ondalık değerler korunur.
     * Karar satırı yalnız stderr'e yazılır; TAM JSON çıktısı değişmez.
     */
    private static void siraCheck(String domain, List<SChapter> chapters) {
        try {
            int total = chapters.size();
            int adBos = 0;
            int urlYok = 0;
            int urlTekrar = 0;
            Map<String, Integer> urlCounts = new HashMap<>();
            Map<Float, Set<String>> noUrls = new HashMap<>();
            List<Float> numbers = new ArrayList<>();
            List<String> urlSamples = new ArrayList<>();
            List<String> adSamples = new ArrayList<>();

            for (SChapter chapter : chapters) {
                String url;
                try {
                    url = chapter.getUrl() == null ? "" : chapter.getUrl().trim();
                } catch (Throwable t) {
                    url = "";
                }
                String name;
                try {
                    name = chapter.getName();
                } catch (Throwable t) {
                    // lateinit ad okunamıyorsa boş ad sayılır (FAIL sınıfı).
                    name = null;
                }
                if (name == null || name.trim().isEmpty()) {
                    adBos++;
                    if (adSamples.size() < 3) {
                        adSamples.add(oneLine(url.isEmpty() ? "(url yok)" : url));
                    }
                }

                if (url.isEmpty()) {
                    urlYok++;
                } else {
                    int seen = urlCounts.getOrDefault(url, 0);
                    urlCounts.put(url, seen + 1);
                    if (seen == 1) {
                        urlTekrar++;
                        if (urlSamples.size() < 3) {
                            urlSamples.add(oneLine(url));
                        }
                    }
                }

                float number;
                try {
                    number = chapter.getChapter_number();
                } catch (Throwable t) {
                    number = -1f;
                }
                if (number > 0f && !Float.isInfinite(number) && !Float.isNaN(number)) {
                    numbers.add(number);
                    if (!url.isEmpty()) {
                        noUrls.computeIfAbsent(number, k -> new HashSet<>()).add(url);
                    }
                }
            }

            // Aynı numara, farklı URL: side story/H/fake olabilir → UYARI.
            int ayniNo = 0;
            List<String> noSamples = new ArrayList<>();
            for (Map.Entry<Float, Set<String>> e : noUrls.entrySet()) {
                if (e.getValue().size() > 1) {
                    ayniNo++;
                    if (noSamples.size() < 3) {
                        noSamples.add(siraNumber(e.getKey()) + ":" + e.getValue().size() + "url");
                    }
                }
            }

            // Numara atlaması: sıralı benzersiz numaralarda 1'den büyük boşluk.
            List<Float> sorted = new ArrayList<>(numbers);
            sorted.sort(Float::compare);
            int atlama = 0;
            List<String> atlamaSamples = new ArrayList<>();
            for (int i = 1; i < sorted.size(); i++) {
                float prev = sorted.get(i - 1);
                float next = sorted.get(i);
                if (next - prev > 1.001f) {
                    atlama++;
                    if (atlamaSamples.size() < 3) {
                        atlamaSamples.add(siraNumber(prev) + "->" + siraNumber(next));
                    }
                }
            }

            // Sıra karışıklığı: liste ya artan ya azalan olmalı (kaynaklar
            // genelde yeniden eskiye verir). Her iki yönde de bozulan komşu
            // çiftlerin küçüğü inversion sayılır.
            int yukariBozuk = 0;
            int asagiBozuk = 0;
            for (int i = 1; i < numbers.size(); i++) {
                float prev = numbers.get(i - 1);
                float cur = numbers.get(i);
                if (cur < prev - 0.0001f) {
                    yukariBozuk++;
                }
                if (cur > prev + 0.0001f) {
                    asagiBozuk++;
                }
            }
            int inversion = Math.min(yukariBozuk, asagiBozuk);

            int gecerli = numbers.size();
            StringBuilder detail = new StringBuilder();
            detail.append("url_tekrar=").append(urlTekrar)
                    .append(",ad_bos=").append(adBos)
                    .append(",gecerli_no=").append(gecerli).append('/').append(total)
                    .append(",ayni_no=").append(ayniNo)
                    .append(",atlama=").append(atlama)
                    .append(",inversion=").append(inversion);
            if (urlYok > 0) {
                detail.append(",url_yok=").append(urlYok);
            }
            if (!urlSamples.isEmpty()) {
                detail.append(",url_ornek=").append(String.join("|", urlSamples));
            }
            if (!adSamples.isEmpty()) {
                detail.append(",ad_ornek=").append(String.join("|", adSamples));
            }
            if (!noSamples.isEmpty()) {
                detail.append(",no_ornek=").append(String.join("|", noSamples));
            }
            if (!atlamaSamples.isEmpty()) {
                detail.append(",atlama_ornek=").append(String.join("|", atlamaSamples));
            }

            String verdict;
            if (urlTekrar > 0 || adBos > 0 || gecerli == 0) {
                verdict = "FAIL";
            } else if (ayniNo > 0 || atlama > 0 || inversion > 0) {
                verdict = "UYARI";
            } else {
                verdict = "OK";
            }
            System.err.println("HARNESS_SIRA SIRA=" + verdict + " " + domain
                    + " detay=" + detail);
        } catch (Throwable t) {
            System.err.println("HARNESS_SIRA HATA " + domain + " " + shortError(t));
        }
    }

    /** Sıra satırında numarayı kısa yazar; ondalık korunur, .0 kırpılır. */
    private static String siraNumber(float value) {
        String text = Float.toString(value);
        if (text.endsWith(".0")) {
            return text.substring(0, text.length() - 2);
        }
        return text;
    }

    /** Bölüm adresinin ilk iki path segmenti (önek); yoksa boş. */
    private static String pathPrefix(String url) {
        try {
            String path = URI.create(url.contains("://") ? url : "https://" + url).getPath();
            if (path == null) {
                return "";
            }
            StringBuilder sb = new StringBuilder();
            int taken = 0;
            for (String part : path.split("/")) {
                if (part.isEmpty()) {
                    continue;
                }
                if (taken > 0) {
                    sb.append('/');
                }
                sb.append(part);
                taken++;
                if (taken == 2) {
                    break;
                }
            }
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    /**
     * HARNESS_SAYFALAMA=1: 2. popüler sayfasını çek ve ilk 3 kartın 1. sayfada
     * olup olmadığına bak. Motor kaynağı `PulsarKotatsuSource` parser'ı
     * doğrudan çağırdığı için `popularMangaRequest` yok; aynı yol
     * `getPopularManga(2)` üzerinden yürür.
     */
    private static boolean sayfalamaCheck(String domain, CatalogueSource source, Object instance,
                                          boolean engine, List<SManga> firstPage) {
        try {
            MangasPage page2 = engine
                    ? (MangasPage) callSuspend(instance, "getPopularManga",
                            new Class<?>[]{int.class}, 2)
                    : source.fetchPopularManga(2)
                            .timeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                            .toBlocking().first();
            List<SManga> second = page2 != null ? page2.getMangas() : new ArrayList<>();
            if (second.isEmpty()) {
                System.out.println("HARNESS_SAYFA2 " + domain + " BOS");
                return false;
            }
            Set<String> secondUrls = new HashSet<>();
            for (SManga m : second) {
                if (m.getUrl() != null) {
                    secondUrls.add(m.getUrl());
                }
            }
            int compare = Math.min(3, firstPage.size());
            int different = 0;
            for (int i = 0; i < compare; i++) {
                String url = firstPage.get(i).getUrl();
                if (url == null || !secondUrls.contains(url)) {
                    different++;
                }
            }
            if (different > 0) {
                System.out.println("HARNESS_SAYFA2 " + domain + " DIFF " + different + "/3");
                return false;
            }
            System.out.println("HARNESS_SAYFA2 " + domain + " SAME");
            return true;
        } catch (Throwable t) {
            System.out.println("HARNESS_SAYFA2 " + domain + " ERR " + shortError(t));
            return false;
        }
    }

    /**
     * HARNESS_SAYFALAMA=2: 2. sayfa SAME çıktığında alternatif sayfalama
     * kalıplarını dener. 2. sayfa isteğinin URL'inden yalnız path alınır, sorgu
     * atılır; adaylar kaynağın kendi istemcisiyle çekilip
     * `popularMangaParse(Response)` ile ayrıştırılır. İlk 3 kart, 1. sayfanın
     * ilk 3 kartıyla karşılaştırılır. İlk DIFF adayı öneri olarak yazılır.
     */
    private static void sayfalamaAltCheck(String domain, Object instance, boolean engine,
                                          List<SManga> firstPage) {
        try {
            if (engine) {
                System.out.println("HARNESS_SAYFA2_ALT_ERR " + domain
                        + " motor kaynakta popularMangaRequest yok");
                return;
            }
            Method requestMethod = declaredMethod(instance.getClass(), "popularMangaRequest",
                    new Class<?>[]{int.class});
            Method parseMethod = declaredMethod(instance.getClass(), "popularMangaParse",
                    new Class<?>[]{okhttp3.Response.class});
            if (requestMethod == null || parseMethod == null) {
                System.out.println("HARNESS_SAYFA2_ALT_ERR " + domain
                        + " popularMangaRequest/Parse bulunamadi");
                return;
            }
            Method getClient = instance.getClass().getMethod("getClient");
            okhttp3.OkHttpClient client = (okhttp3.OkHttpClient) getClient.invoke(instance);
            okhttp3.Request page2Request = (okhttp3.Request) requestMethod.invoke(instance, 2);
            if (page2Request == null) {
                System.out.println("HARNESS_SAYFA2_ALT_ERR " + domain + " 2. sayfa istegi yok");
                return;
            }
            // 2. sayfa isteği gerçekten atılır; yönlendirme sonrası nihai URL
            // `response.request().url()`den alınır.
            okhttp3.HttpUrl page2Url;
            try (okhttp3.Response r = client.newCall(page2Request).execute()) {
                if (r.body() != null) {
                    r.body().close();
                }
                page2Url = r.request().url();
            }
            String path = page2Url.encodedPath();
            String origin = page2Url.newBuilder()
                    .encodedPath("/").query(null).fragment(null).build().toString();

            List<String> candidates = new ArrayList<>();
            candidates.add(path + "/page/2");
            candidates.add(path + "/page/2/");
            candidates.add(path + "?p=2");
            candidates.add(path + "?pageNum=2");
            if (path.isEmpty() || path.equals("/")) {
                candidates.add("/page/2/");
            }

            Set<String> tried = new HashSet<>();
            int compare = Math.min(3, firstPage.size());
            for (String candidate : candidates) {
                String candidatePath = candidate;
                if (candidatePath.startsWith("//")) {
                    candidatePath = candidatePath.substring(1);
                }
                if (!tried.add(candidatePath)) {
                    continue;
                }
                String full = origin + (candidatePath.startsWith("/")
                        ? candidatePath.substring(1) : candidatePath);
                String label = candidatePath;
                try {
                    okhttp3.Request req = page2Request.newBuilder().url(full).build();
                    List<SManga> got;
                    try (okhttp3.Response r = client.newCall(req).execute()) {
                        if (!r.isSuccessful()) {
                            System.out.println("HARNESS_SAYFA2_ALT " + domain + " " + label
                                    + " ERR HTTP " + r.code());
                            continue;
                        }
                        MangasPage parsed = (MangasPage) parseMethod.invoke(instance, r);
                        got = parsed != null ? parsed.getMangas() : new ArrayList<>();
                    }
                    if (got.isEmpty()) {
                        System.out.println("HARNESS_SAYFA2_ALT " + domain + " " + label + " BOS");
                        continue;
                    }
                    Set<String> urls = new HashSet<>();
                    for (SManga m : got) {
                        if (m.getUrl() != null) {
                            urls.add(m.getUrl());
                        }
                    }
                    boolean same = true;
                    for (int i = 0; i < compare; i++) {
                        String url = firstPage.get(i).getUrl();
                        if (url == null || !urls.contains(url)) {
                            same = false;
                            break;
                        }
                    }
                    if (same) {
                        System.out.println("HARNESS_SAYFA2_ALT " + domain + " " + label + " SAME");
                    } else {
                        System.out.println("HARNESS_SAYFA2_ALT " + domain + " " + label + " DIFF");
                        System.out.println("HARNESS_SAYFA2_ONERI " + domain + " " + label);
                        return;
                    }
                } catch (Throwable t) {
                    System.out.println("HARNESS_SAYFA2_ALT " + domain + " " + label
                            + " ERR " + shortError(t));
                }
            }
        } catch (Throwable t) {
            System.out.println("HARNESS_SAYFA2_ALT_ERR " + domain + " " + shortError(t));
        }
    }

    /** Sınıf zincirinde (üst sınıflar dahil) bildirilmiş metodu bulur. */
    private static Method declaredMethod(Class<?> type, String name, Class<?>... params) {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            try {
                Method m = c.getDeclaredMethod(name, params);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
                // üst sınıfa geç
            }
        }
        return null;
    }

    /**
     * HARNESS_META=1: bölüm sayfasındaki çözme metadata'sını kaynak params'ıyla karşılaştırır.
     *
     * Kural: gövdede tiled-v1/scramble/drawImage/variant_hash varsa kaynak
     * params'ında readerTileGrid, readerSeedPattern veya canvasPlan bulunmalıdır.
     * Parametre kaydı hiç yoksa kaynak yapılandırılmamış sayılır (PARAMS_YOK);
     * yanlış FAIL üretmemek için bu durum ayrı raporlanır.
     */
    private static void metaCheck(String domain, SChapter chapter) {
        String rawUrl = chapter == null ? null : chapter.getUrl();
        if (rawUrl == null || rawUrl.trim().isEmpty()) {
            System.err.println("HARNESS_META META_URL_YOK " + domain);
            return;
        }
        String url = rawUrl.trim();
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            url = "https://" + domain + (url.startsWith("/") ? url : "/" + url);
        }
        String body = fetchChapterBody(url);
        if (body == null) {
            System.err.println("HARNESS_META META_HATA " + domain + " " + url);
            return;
        }
        String lower = body.toLowerCase(Locale.ROOT);
        List<String> hits = new ArrayList<>();
        for (String[] token : META_TOKENS) {
            if (lower.contains(token[1])) {
                hits.add(token[0]);
            }
        }
        if (hits.isEmpty()) {
            return;
        }
        Set<String> params = metaParamsFor(domain);
        if (params == null) {
            System.err.println("HARNESS_META PARAMS_YOK " + domain
                    + " alan=" + String.join(",", hits));
            return;
        }
        boolean hasTile = params.contains("readertilegrid") || params.contains("reader_tile_grid");
        boolean hasSeed = params.contains("readerseedpattern") || params.contains("reader_seed_pattern");
        boolean hasPlan = params.contains("canvasplan") || params.contains("canvas_plan");
        String hitText = String.join(",", hits);
        if (!hasTile && !hasSeed && !hasPlan) {
            System.err.println("HARNESS_META META_EKSIK FAIL " + domain + " alan=" + hitText);
        } else {
            System.err.println("HARNESS_META OK " + domain + " alan=" + hitText);
        }
    }

    /** Bölüm sayfasını Chrome UA + DoH ile çeker; hata/boş gövdede null. */
    private static String fetchChapterBody(String url) {
        Path out = null;
        try {
            out = Files.createTempFile("pulsar-meta-", ".html");
            ProcessBuilder pb = new ProcessBuilder(
                    "curl", "-sL", "--max-time", "25",
                    "--doh-url", "https://cloudflare-dns.com/dns-query",
                    "-A", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
                    "-o", out.toString(),
                    url);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            p.getInputStream().readAllBytes();
            if (!p.waitFor(30, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return null;
            }
            if (p.exitValue() != 0) {
                return null;
            }
            byte[] bytes = Files.readAllBytes(out);
            return bytes.length == 0
                    ? null
                    : new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return null;
        } finally {
            if (out != null) {
                try { Files.deleteIfExists(out); } catch (Throwable ignored) { }
            }
        }
    }

    /**
     * Kaynak params haritasını yükler. Sıra: HARNESS_PARAMS → v3/data/sources.json
     * → .work/v3/tamir/cf-backlog/dataset-918-cf.json. Dosya biçimi ya düz dizi
     * ya da {"sources":[...]} olabilir; endpoint base_url host'u domain ile eşleşir.
     */
    private static synchronized Set<String> metaParamsFor(String domain) {
        if (metaParamsCache == null) {
            metaParamsCache = new HashMap<>();
            List<Path> candidates = new ArrayList<>();
            String env = System.getenv("HARNESS_PARAMS");
            if (env != null && !env.trim().isEmpty()) {
                candidates.add(Paths.get(env.trim()));
            }
            candidates.add(Paths.get("v3/data/sources.json"));
            candidates.add(Paths.get(".work/v3/tamir/cf-backlog/dataset-918-cf.json"));
            for (Path path : candidates) {
                if (!Files.isRegularFile(path)) {
                    continue;
                }
                try {
                    String text = new String(Files.readAllBytes(path),
                            java.nio.charset.StandardCharsets.UTF_8);
                    String trimmed = text.trim();
                    JSONArray sources = trimmed.startsWith("[")
                            ? new JSONArray(trimmed)
                            : new JSONObject(trimmed).optJSONArray("sources");
                    if (sources == null) {
                        continue;
                    }
                    for (int i = 0; i < sources.length(); i++) {
                        JSONObject source = sources.optJSONObject(i);
                        if (source == null) {
                            continue;
                        }
                        JSONArray endpoints = source.optJSONArray("endpoints");
                        if (endpoints == null) {
                            continue;
                        }
                        for (int j = 0; j < endpoints.length(); j++) {
                            JSONObject endpoint = endpoints.optJSONObject(j);
                            if (endpoint == null) {
                                continue;
                            }
                            String host = hostOfUrl(endpoint.optString("base_url", ""));
                            JSONObject params = endpoint.optJSONObject("params");
                            if (host == null || params == null) {
                                continue;
                            }
                            Set<String> keys = metaParamsCache.computeIfAbsent(
                                    host, k -> new HashSet<>());
                            for (String key : params.keySet()) {
                                keys.add(key.toLowerCase(Locale.ROOT));
                            }
                        }
                    }
                    if (!metaParamsCache.isEmpty()) {
                        break;
                    }
                } catch (Throwable ignored) {
                    // bozuk/eksik dosya sonraki adaya bırakılır
                }
            }
        }
        return metaParamsCache.get(domain);
    }

    private static String jsonLine(String domain, int list, int chapters, int pages, String error, String sample) {
        return jsonLine(domain, list, chapters, pages, error, sample, "");
    }

    /** TAM ek alanları (`kapak`, `arama`) JSON sonuna ekler; boşsa çıktı değişmez. */
    private static String jsonLine(String domain, int list, int chapters, int pages, String error,
                                   String sample, String extraJson) {
        StringBuilder sb = new StringBuilder(160);
        sb.append("{\"domain\":\"").append(escape(domain))
                .append("\",\"list\":").append(list)
                .append(",\"chapters\":").append(chapters)
                .append(",\"pages\":").append(pages)
                .append(",\"hata\":\"").append(escape(error))
                .append("\",\"ornek\":\"").append(escape(sample)).append('"');
        if (extraJson != null && !extraJson.isEmpty()) {
            sb.append(',').append(extraJson);
        }
        return sb.append('}').toString();
    }

    private static String errorLine(String domain, int list, int chapters, int pages, String error, String sample) {
        return errorLine(domain, list, chapters, pages, error, sample, "");
    }

    private static String errorLine(String domain, int list, int chapters, int pages, String error,
                                    String sample, String extraJson) {
        return jsonLine(domain, list, chapters, pages, error, sample, extraJson);
    }

    private static String escape(String value) {
        if (value == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '\\':
                    sb.append("\\\\");
                    break;
                case '"':
                    sb.append("\\\"");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\r':
                    sb.append("\\r");
                    break;
                case '\t':
                    sb.append("\\t");
                    break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        return sb.toString();
    }

    private static String shortError(Throwable t) {
        Throwable root = t;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        String message = root.getClass().getSimpleName()
                + (root.getMessage() != null ? ": " + root.getMessage() : "");
        // Satır sonları " | " olur: RxJava sarmalayıcısında iç istisna metni
        // ilk satırdan sonra gelir, boşlukla birleştirilince kayboluyordu.
        message = message.replace("\r\n", " | ")
                .replace("\n", " | ")
                .replace("\r", " | ")
                .trim();
        if (message.length() > 500) {
            message = message.substring(0, 500);
        }
        String rootName = root.getClass().getName();
        if (rootName.contains("OnNextValue") || rootName.endsWith("OnErrorThrowable")) {
            StringBuilder chain = new StringBuilder();
            Set<Throwable> seen = java.util.Collections.newSetFromMap(
                    new java.util.IdentityHashMap<Throwable, Boolean>());
            Throwable current = t;
            while (current != null && seen.add(current)) {
                if (chain.length() > 0) {
                    chain.append(" <- ");
                }
                chain.append(current.getClass().getName());
                if (current == root) {
                    break;
                }
                current = current.getCause();
            }
            message = message + " [zincir: " + chain + "]";
        }
        return message;
    }

    private Harness() {
    }
}
