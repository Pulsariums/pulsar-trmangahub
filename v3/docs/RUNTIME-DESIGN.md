# V3 Çalışma Zamanı Tasarımı

Sorumlu rol: 03 Runtime Engineer. Girdi: `V3-MIMARI.md`, `PARADOX-BEHAVIOR.md`,
`ENGINE-CONTRACT.md`. Bu belge kendi kendine yeterlidir; hiçbir önceki sürümün dosya,
sınıf veya anahtar adını taşımaz.

Etiketler: **kanıt** = ölçülmüş/doğrulanmış davranış; **politika** = bu belgede verilen
tasarım kararı; **DOĞRULANMADI** = ölçülmemiş, varsayım.

## 1. Mihon `HttpSource` yaşam döngüsü ve delegasyon

Host, eklenti sınıf yükleyicisi içinde `SourceFactory.createSources()` çağırır ve dönen
`CatalogueSource` nesnelerini bellekte tutar. Kaynak nesnesi:

- **Bir kez** kurulur; `client`, `headers`, motor ve `NetworkProfile` tembel (`by lazy`) türetilir.
- Host metotları **arka plan iş parçacığından** çağırır; aynı kaynak için eşzamanlı çağrı olabilir.
- `id` ve `name` kullanıcı kütüphanesinde kalıcıdır; `id` sürümler arası değişemez.
- Ağ/ayrıştırma hataları host'a `IOException` olarak gitmelidir; host bunu "yeniden dene" olarak
  gösterir. `CancellationException` ve `OutOfMemoryError` sarılmaz.

`PulsarHttpSource` site mantığı içermez; yalnız host sözleşmesini `EnginePort`'a bağlar:

| Host yüzeyi (adlar sürüme göre değişebilir) | Runtime davranışı |
|---|---|
| `name`, `lang`, `baseUrl`, `id`, `versionId` | `SourceSpec`'ten; `versionId` kaynak yapısı değişince artar |
| `client` | `HttpEngine.build(profile, hostClient)` — tembel, kaynak başına |
| `headersBuilder()` | §4.4 öncelik sırası |
| `popularManga(page)` / `latestManga(page)` | `engine.popular/latest(page)` |
| `searchManga(query, filters, page)` | `engine.search(query, filters, page)` |
| `getMangaDetails(manga)` | `engine.details(manga)` |
| `getChapterList(manga)` | `engine.chapters(manga)` |
| `getPageList(chapter)` | `engine.pages(chapter)` |
| `imageRequest(page)` | `engine.imageRequest(page)` (URL + başlık kararı motorda) |
| `getFilterList()` | `engine.filters()` (motor şeması) |

Kurallar:

1. **Bloklayan yüzey.** Mihon/Keiyoushi `HttpSource` sözleşmesi bloklayandır; runtime da bloklayan
   OkHttp kullanır. Coroutine sınırı host tarafındadır. Kototoro gibi suspending host için ayrı
   adaptör yazılır; çekirdek host-agnostik kalır.
2. Motorun `SourceEngine` yüzeyi `suspend`'tir (`ENGINE-CONTRACT.md` §2.3). Runtime bunu host'un
   bloklayan geri çağrısı içinde `EnginePortAdapter.bridge` üzerinden köprüler. Bu çağrı host
   tarafından **zaten arka plan iş parçacığında** yapılır; runtime ana iş parçacığına girmez ve
   ana thread'de `runBlocking` çağırmaz.
3. Motor çağrısı host yüzeyinde tek noktadan sarılır: `RuntimeCall { ... }` — hata sınıflandırma,
   kaynak anahtarı ve URL bağlamı burada eklenir.
4. `PulsarHttpSource` durum tutmaz; tüm önbellekler (DNS, TLS sticky, CF single-flight) süreç
   düzeyinde `object`/`ConcurrentHashMap` içindedir ve kaynak anahtarıyla ayrılır.

## 2. Lazy fabrika ve tek kayıt hatasının izolasyonu

`PulsarEngineFactory` (host `SourceFactory`) veri setindeki her `Source` için bir `PulsarHttpSource`
üretir. **Bir satırın bozuk olması diğerlerini düşürmez.**

```kotlin
class PulsarEngineFactory(
    private val specs: List<SourceSpec>,
) : SourceFactory {
    override fun createSources(): List<CatalogueSource> =
        specs.mapNotNull { spec ->
            runCatching { PulsarHttpSource(spec).also { it.selfCheck() } }
                .onFailure { RuntimeLog.sourceSkipped(spec.key, it) } // yalnız log, throw yok
                .getOrNull()
        }
}
```

İzolasyon sınırları:

| Aşama | Hata olursa | Sonuç |
|---|---|---|
| `SourceSpec` ayrıştırma | satır atlanır, `sourceSkipped` loglanır | diğer kaynaklar listede |
| `PulsarHttpSource` kurulumu | aynı | aynı |
| `engine` tembel kurulumu | kaynak listede kalır; ilk çağrı `ENGINE_INIT` fırlatır | kullanıcı kaynağı görür, açınca hata |
| `NetworkProfile` ayrıştırma | geçersiz alan varsayılana düşer + uyarı | kaynak çalışır |
| `client` kurulumu | ilk ağ çağrısında `NETWORK_IO` | diğer kaynaklar etkilenmez |
| yinelenen `id` | ikinci satır atlanır, deterministik ilk kazanır | dataset hatası olarak raporlanır |

Motor durumu tek kez hesaplanır, başarısızlık her çağrıda yeniden denenmez:

```kotlin
private sealed interface EngineState {
    data object Uninitialized : EngineState
    class Ready(val engine: EnginePort) : EngineState
    class Failed(val error: PulsarError) : EngineState
}

private val engineState = AtomicReference<EngineState>(EngineState.Uninitialized)

private fun engine(): EnginePort = when (val s = engineState.get()) {
    is EngineState.Ready -> s.engine
    is EngineState.Failed -> throw s.error
    EngineState.Uninitialized -> synchronized(engineState) {
        when (val again = engineState.get()) {
            is EngineState.Ready -> again.engine
            is EngineState.Failed -> throw again.error
            EngineState.Uninitialized -> runCatching { EngineRegistry.create(spec) }
                .onSuccess { engineState.set(EngineState.Ready(it)) }
                .onFailure {
                    val e = PulsarError.engineInit(spec.key, it)
                    engineState.set(EngineState.Failed(e))
                    throw e
                }.getOrThrow()
        }
    }
}
```

Tembel kurulum **ağ yapmaz**; kilit içinde I/O yoktur. Başarısız motor, aynı süreçte yeniden
denenmez; yeni oturum/yeni kaynak nesnesi yeni denemedir.

## 3. `NetworkProfile` — V3 veri modeli

Veri satırındaki `network` nesnesi V3'ün kendi alan adlarını kullanır:

```json
{
  "tlsFragment": false,
  "fragmentSizes": "1,2",
  "fragmentDelay": 10,
  "dohUrl": "",
  "proxyUrl": "",
  "userAgent": "",
  "cookie": "",
  "referer": "",
  "headers": { "X-Requested-With": "XMLHttpRequest" },
  "http1": false,
  "cloudflare": "auto"
}
```

| Alan | Tip | Varsayılan | Kural |
|---|---|---|---|
| `tlsFragment` | bool | `false` | `true` ise ClientHello parçalanır (**politika**: kaynak başına açık) |
| `fragmentSizes` | string | `"1,2"` | virgüllü; en fazla 4 parça, her parça 1-64 bayt; geçersizler atlanır; hiç geçerli yoksa `[1,2]` (**kanıt**) |
| `fragmentDelay` | int ms | `10` | 0-100 aralığına kırpılır; 0 gecikmeyi kapatır; jitter ±5 ms → 5-25 ms (**kanıt**) |
| `dohUrl` | string | `""` | Boş → yedek DoH açık (Cloudflare); `"off"` → yalnız sistem DNS; dolu → o uç önce |
| `proxyUrl` | string | `""` | `http://host:port` veya `socks5://host:port`; şema `socks*` → `Proxy.Type.SOCKS`, port yoksa 1080, aksi halde 8080 (**kanıt**) |
| `userAgent` | string | Chrome 124 masaüstü | Boşsa varsayılan; CF çerezi aynı UA ile geçerli olduğundan kilitli |
| `cookie` | string | `""` | Ham `Cookie` başlığı; `headers.Cookie` varsa o kazanır (**kanıt**) |
| `referer` | string | `"$baseUrl/"` | Boşsa kök; motor sayfa çağrısında daha özel Referer verebilir |
| `headers` | object | `{}` | Ek başlıklar; `Cookie` burada varsa `cookie` alanını ezer |
| `http1` | bool | `false` | `true` ise `Protocol.HTTP_1_1` sabitlenir (**kanıt**) |
| `cloudflare` | enum | `"auto"` | `auto` / `off`; `webview` ayrı zorlama değildir |

Varsayılan UA (**kanıt**):
`Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36`

Ayrıştırma politikası: bilinmeyen anahtar yok sayılır + `runtimeWarnings` listesine yazılır; aralık
dışı sayı kırpılır; yanlış tip varsayılana düşer; **profil hatası kaynak kaydını düşürmez**.
DoH uçları (**kanıt**): `https://cloudflare-dns.com/dns-query`,
`https://dns.google/resolve`, `https://dns.quad9.net:5053/dns-query`; `Accept: application/dns-json`;
başarılı sonuç 10 dk bellekte.

`schema_version` notu: `v3/schemas/source.schema.json` şu an `"network": { "type": "object" }`
(**kanıt**). Bu belgedeki alanlarla daraltılması ayrı iştir; runtime bilinmeyen alanı tolere eder.

## 4. HTTP istemcisi kurulumu (`HttpEngine`)

Katmanlar, alttan üste:

1. **Temel istemci** — host'un `network.client`'ından `newBuilder()`; host ayarları (çerez kavanozu,
   sertifika depoları, genel proxy) korunur.
2. **Proxy** — yalnız profil doluysa.
3. **DNS** — `DohResolver`: önce sistem; `UnknownHostException`/boş sonuç → DoH sırası.
   Yedek istemcide `preferDoh = true`: önce DoH, sonra sistem (**kanıt**: ISP DNS'inin sahte IP
   döndürmesi durumu).
4. **TLS** — `tlsFragment` ise `TlsFragmenter(sizes, delay)` + sistem `X509TrustManager`.
   **Trust-all yok**; sertifika toleransı yalnız "trust anchor" hatasını TLS-reset sayıp parçalı
   istemciyle tekrar denemektir (**kanıt**).
5. **HTTP/1.1** — `http1` ise protokol sabitlenir.
6. **Geçici 403** — profilde `transient403Retries > 0` ise yalnız GET'te, artan bekleme
   (250 ms × deneme + 0-150 ms jitter); referans uygulamada 5 deneme (**kanıt**), V3'te varsayılan 0.
7. **TLS retry** — `tlsFragment` kapalıysa: reset/trust-anchor yakalanınca istek bir kez parçalı
   istemciyle tekrarlanır; host 30 dk "sticky" işaretlenir (**kanıt**). `tlsFragment` açıksa ek
   istemci kurulmaz.
8. **Görsel Referer retry** — 403/503 + görsel isteği ise Referer site köküne çevrilip bir kez
   denenir (**kanıt**).
9. **Cloudflare köprüsü** — §5.

İki istemci (düz + parçalı) aynı bağlantı havuzunu paylaşmaz; parçalı istemci yalnız gerektiğinde
kurulur ve kaynak nesnesiyle yaşar.

### 4.4 Başlık önceliği

Düşükten yükseğe:

1. `HttpSource` varsayılanları
2. `profile.userAgent` (her zaman tek `User-Agent`)
3. `profile.referer`
4. `profile.headers` (verilen sırayla, `set` semantiği)
5. `profile.cookie` — yalnız `headers` içinde `Cookie` yoksa
6. istek başına motor başlıkları (`Referer`, `X-Requested-With`, `X-WP-Nonce` vb.)

`User-Agent` yalnız profilden gelir; motor isteği bile değiştiremez (CF çerezi UA'ya bağlı —
**kanıt**).

## 5. Cloudflare köprüsü

V3, Mihon host API'sinin WebView tabanlı CF çözücüsünü kullanır; runtime kendi WebView'ini açmaz.
Host tarafındaki çözücü yüzeyi (§8 `CloudflareHost`) bu API'ye bağlanır. **Host API imzası
(method adı, parametreler, dönüş tipi ve UA enjeksiyonu) derleme anında `source-api` ile
doğrulanmadan bu belgede sabitlenmiştir: DOĞRULANMADI.**

Akış:

```text
istek → yanıt
  ├─ CF sinyali yok            → yanıtı döndür
  ├─ CF sinyali var, mod=off   → CloudflareBlocked (retry yok)
  └─ CF sinyali var, mod=auto  → host.solveBlocking(host, url, ua, timeout)
                                   ├─ true  → istek çereziyle BİR kez tekrar
                                   └─ false → CloudflareBlocked
```

CF sinyali (en az biri): HTTP 403/503 **ve** `cf-mitigated: challenge` başlığı; gövdede
`Just a moment...`, `__cf_chl_`, `cf-challenge` işaretleri; `Server: cloudflare` + HTML challenge.
**Düz 403 CF sayılmaz** (kör 5×403 denemesi bu yüzden pahalıdır).

Kurallar:

- **Single-flight:** host başına `Mutex`; aynı host için eşzamanlı N istek tek WebView çözümü bekler.
- **Tekrar sınırı:** istek başına en fazla 1 çözüm + 1 tekrar; hâlâ challenge → `CloudflareBlocked`.
- **UA eşleşmesi:** `profile.userAgent` host çözücüsüne aktarılır (API destekliyorsa). Aktarılamıyorsa
  ve profil UA'sı varsayılandan farklıysa CF modu o kaynak için `off` sayılır ve uyarı loglanır —
  uyuşmayan UA ile alınan `cf_clearance` geçersizdir.
- **Çerez kaynağı:** host çerez kavanozu tek doğrudur; `profile.cookie` tohum/override'dır, çözüm
  sonrası kavanoz güncellenir. Çerez ve `cf_clearance` loglanmaz.
- **Zaman aşımı:** çözüm en fazla 90 s (politika); aşılırsa `CloudflareBlocked(timeout)`.
- **JVM test koşucusu:** WebView yok → `cloudflare` senaryosu `SKIP` (sebep açık yazılır), sahte
  çözücü enjekte edilerek akış test edilir.
- **Thread:** host çözücüsü ana iş parçacığı ister; çağrı arka plandan yapılır, host kendi
  `Handler`'ına postalar. Runtime ana thread'e dokunmaz.

## 6. Timeout ve retry tablosu

Zaman aşımları (**kanıt**: connect 15 s, read 20 s; diğerleri politika):

| Aşama | Varsayılan | Üst sınır | Not |
|---|---|---|---|
| `connectTimeout` | 15 s | 30 s | ölçülen değer |
| `readTimeout` | 20 s | 60 s | ölçülen değer; büyük görsellerde profil artırabilir |
| `writeTimeout` | 20 s | 60 s | politika |
| `callTimeout` | 60 s | 120 s | politika; read'den büyük olmalı |
| CF WebView | 90 s | 120 s | politika |

Retry matrisi:

| Durum | Deneme | Bekleme | Kapsam |
|---|---|---|---|
| DNS `UnknownHostException` | 1 (DoH) | yok | tüm istekler |
| TLS reset / trust anchor | 1 (parçalı istemci) | yok | tüm istekler; host 30 dk sticky |
| CF challenge | 1 çözüm + 1 tekrar | host çözücü | tüm istekler |
| 403 görsel (hotlink) | 1 | yok | yalnız görsel; Referer = site kökü |
| 403 geçici (`transient403Retries`) | profil N (varsayılan 0; referans uygulamada 5) | 250 ms × n + jitter | yalnız GET |
| 429 | 2 | `Retry-After` yoksa 1 s, 3 s | GET |
| 5xx | 2 | 500 ms, 1500 ms | GET |
| boş liste gövdesi | 1 | yok | liste/arama; parçalı istemciyle (**kanıt**) |
| `SocketTimeoutException` | 0 | — | tekrar yok; görselde 1 |
| `chapter-key` 403 challenge | 1 | ~500 ms | Paradox akışı (**kanıt**) |

Yalnız idempotent istekler (GET/HEAD) otomatik tekrarlanır. POST yalnız açık iş kuralıyla
(`chapter-key` challenge) tekrarlanır; gövde baytları yeniden üretilebilir olmalıdır.

## 7. Hata sınıfları

```kotlin
enum class PulsarErrorKind {
    CONFIG, ENGINE_INIT, DNS, TLS_RESET, TIMEOUT,
    HTTP_STATUS, CLOUDFLARE, RATE_LIMITED, NETWORK_IO,
    PARSE, DECRYPT, LOCKED, CONTRACT, UNSUPPORTED,
}

class PulsarError(
    val kind: PulsarErrorKind,
    val sourceKey: String,
    val url: String?,
    val httpCode: Int? = null,
    val retryable: Boolean = kind in RETRYABLE,
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause) {

    companion object {
        private val RETRYABLE = setOf(
            PulsarErrorKind.DNS, PulsarErrorKind.TLS_RESET, PulsarErrorKind.TIMEOUT,
            PulsarErrorKind.RATE_LIMITED, PulsarErrorKind.NETWORK_IO,
        )
    }
}
```

Eşleme:

| Kind | Üretildiği yer | Host'a görünüm |
|---|---|---|
| `CONFIG` | profil/veri ayrıştırma (ölümcül değilse yutulur) | kaynak açılmaz / alan varsayılan |
| `ENGINE_INIT` | `EngineRegistry.create` | `IOException`, yeniden denenebilir |
| `DNS` | `DohResolver` tükendi | `IOException` |
| `TLS_RESET` | TLS retry tükendi | `IOException` |
| `TIMEOUT` | OkHttp timeout | `IOException` |
| `HTTP_STATUS` | 4xx/5xx (CF/429 hariç) | `IOException` + kod |
| `CLOUDFLARE` | çözücü başarısız/zaman aşımı | `IOException`, kullanıcıya "tarayıcı doğrulaması" |
| `RATE_LIMITED` | 429 | `IOException`, retryable |
| `NETWORK_IO` | diğer `IOException` | `IOException` |
| `PARSE` | HTML/JSON beklenen yapıda değil | `Exception` (retry yok) |
| `DECRYPT` | AES/anahtar hatası | `Exception` (retry yok; görsel hattı `IMAGE-PIPELINE.md`) |
| `LOCKED` | `ChapterReadResult.Locked` sonucu (istisna değil) | kullanıcıya "kilitli", istisna sızmaz |
| `CONTRACT` | motor sözleşme ihlali | `Exception` (retry yok; testte kırmızı) |
| `UNSUPPORTED` | yetenek yok | `UnsupportedOperationException` |

`ENGINE-CONTRACT.md` §5 istisnaları bu tabloya şöyle düşer: `NotFound` → `HTTP_STATUS(404)`,
`ParseFailure` → `PARSE`, `Blocked(CLOUDFLARE)` → §5 köprüsü, `Blocked(WAF/RATE_LIMIT)` →
`HTTP_STATUS`/`RATE_LIMITED`, `ChallengeRequired` → motor içinde çözülür, sızarsa `ENGINE_INIT`,
`ChapterReadResult.Locked` (sonuç, istisna değil) → `LOCKED`, `AuthRequired` → `CONFIG`, `RateLimited` → `RATE_LIMITED`,
`NetworkFailure(DNS/TLS/TIMEOUT/RESET)` → `DNS`/`TLS_RESET`/`TIMEOUT`/`NETWORK_IO`,
`Unsupported` → `UNSUPPORTED`, `MirrorExhausted` → `NETWORK_IO`, `ImageDecodeFailure` → `DECRYPT`,
`ContractViolation` → `CONTRACT`.

Kurallar: kaynak anahtarı ve URL her hatada taşınır; çerez/anahtar/ciphertext mesaja yazılmaz;
`PulsarError` host dışına sızmadan önce `RuntimeCall` içinde bir kez loglanır.

## 8. Kotlin imzaları (runtime yüzeyi)

```kotlin
// Fabrika ve host adaptörü
class PulsarEngineFactory(specs: List<SourceSpec>) : SourceFactory
class PulsarHttpSource(val spec: SourceSpec) : HttpSource()

// Kaynak verisi
data class SourceSpec(
    val key: String,            // "paradoxscans|tr|manga"
    val name: String,
    val lang: String,
    val baseUrl: String,
    val endpoints: List<EndpointSpec>,
    val network: NetworkProfile,
    val filters: FilterList,
)

// Ağ profili (V3 veri modeli)
data class NetworkProfile(
    val tlsFragment: Boolean = false,
    val fragmentSizes: IntArray = intArrayOf(1, 2),
    val fragmentDelayMs: Int = 10,
    val dohUrl: String? = null,             // null/blank = yedek açık, "off" = kapalı
    val proxy: Proxy? = null,
    val userAgent: String = DEFAULT_UA,
    val cookie: String? = null,
    val referer: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val http1: Boolean = false,
    val cloudflare: CloudflareMode = CloudflareMode.AUTO,
    val transient403Retries: Int = 0,
    val connectTimeoutMs: Int = 15_000,
    val readTimeoutMs: Int = 20_000,
    val callTimeoutMs: Int = 60_000,
) {
    companion object { fun from(json: JSONObject?, baseUrl: String): NetworkProfile }
}

// İstemci kurulumu
object HttpEngine {
    fun build(profile: NetworkProfile, base: OkHttpClient): OkHttpClient
}

class DohResolver(configuredUrl: String?, preferDoh: Boolean = false) : Dns

class TlsFragmenter(
    private val fragmentSizes: IntArray = intArrayOf(1, 2),
    private val delayMs: Int = 10,
) : SSLSocketFactory {
    companion object {
        const val MAX_FRAGMENTS = 4
        const val MAX_FRAGMENT_SIZE = 64
        fun parseSizes(raw: String?): IntArray
    }
}

object TlsStickyRegistry {           // 30 dk, host bazlı
    fun isSticky(host: String): Boolean
    fun mark(host: String)
}

// Cloudflare köprüsü (Mihon host WebView çözücüsü enjekte edilir; imza DOĞRULANMADI)
fun interface CloudflareHost {
    /** true = çerez alındı; çağrı bloklayandır, ana thread'e host postalar. */
    fun solveBlocking(host: String, url: String, userAgent: String?, timeoutMs: Long): Boolean
}

class CloudflareBridge(
    private val host: CloudflareHost,
    private val profile: NetworkProfile,
) {
    fun execute(request: Request, client: OkHttpClient): Response
}

// Host yüzeyi → ENGINE-CONTRACT SourceEngine köprüsü
interface EnginePort {
    fun popular(page: Int): MangaPage
    fun latest(page: Int): MangaPage
    fun search(query: SearchQuery, page: Int): MangaPage
    fun filters(): FilterSchema
    fun details(ref: MangaRef): MangaDetails
    fun chapters(ref: MangaRef, page: Int): ChapterPage
    fun pages(chapter: ChapterRef): ChapterReadResult
    fun imageRequest(page: PageRef): ImageRequest
}

class EnginePortAdapter(
    private val engine: SourceEngine,
    private val ctx: EngineContext,
) : EnginePort {
    // Host geri çağrısı zaten arka plan iş parçacığındadır; ana thread'e girmez.
    private fun <T> bridge(block: suspend () -> T): T = runBlocking { block() }
}

object EngineRegistry {
    fun create(spec: SourceSpec): EnginePort   // bilinmeyen motor → Unsupported
}
```

## 9. Test kancaları

- JVM: `NetworkProfile.from` tablo testi (aralık/tip/öncelik), `TlsFragmenter.parseSizes` sınırları,
  retry matrisi sahte `Interceptor` zinciriyle, `DohResolver` sahte DNS ile.
- Sahte sunucu: 403 → CF challenge → 200 dizisi; 429 `Retry-After`; boş liste → dolu liste.
- Cihaz: gerçek WebView CF çözümü, TLS parçalama (DPI ağı), gerçek görsel indirme.
- Her senaryo `QA-MATRIX.md` kanıt biçimine uyar; `SKIP` sebepsiz olamaz.

## 10. Açık noktalar

1. `ENGINE-CONTRACT.md` sürüm 1 yayınlandı; `EnginePort` adları `SourceEngine` yüzeyine bağlandı
   (§8). Sözleşme değişirse bu eşleme güncellenir.
2. Mihon host CF çözücü imzası ve UA enjeksiyonu **DOĞRULANMADI**; derleme anında host
   `source-api`ye göre doğrulanmalı.
3. Paradox'ta CF challenge'ı ölçülmedi; CF sinyal kümesi genel bilgi (**DOĞRULANMADI**).
4. `transient403Retries` üst sınırı (öneri: 5) ve `callTimeout` üst sınırı saha verisiyle
   doğrulanmalı.
5. Kototoro suspending adaptörü bu belgenin kapsamı dışında; çekirdek bilinçli olarak host-agnostik.

## 11. Bağımsızlık kontrolü

Bu belge hiçbir önceki sürümün dosya, sınıf veya anahtar adını taşımaz. Doğrulama komutu
(desen, kendi satırıyla eşleşmemesi için karakter sınıfıyla yazılır):

```bash
grep -nE "pulsar-[v]2|Pulsar[S]ource|Tls[F]ragmentingSocketFactory|[V]2[ ]anahtar" v3/docs/RUNTIME-DESIGN.md
```

Beklenen çıktı: **boş** (eşleşme yok).

## 12. Hizalama

- 2026-12-03 — Doc Aligner: `EnginePort.pages` dönüşü `List<PageRef>` → `ChapterReadResult`
  (ENGINE-CONTRACT §2.2). Paket adı `tr.pulsar.v3.core`; §7 `Locked → LOCKED` host eşlemesi
  kilit sonucunun host katmanındaki karşılığı olarak kalır (açık nokta).
- 2026-12-03 — Son hizalama: §7 `LOCKED` eşlemesi `ChapterReadResult.Locked` sonucuna bağlandı;
  kilit istisna olarak üretilmez, host'a durum olarak taşınır.
