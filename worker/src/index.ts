/// <reference lib="dom" />
// ---------------------------------------------------------------------------
// Pulsar V3 — kaynak üretim atölyesi (Cloudflare Worker, MVP iskeleti)
//
// Akış: tarayıcı URL verir -> /api/probe sayfayı bir kez çeker ve
// `engine:generic-html` için sezgisel seçiciler önerir -> /api/test aynı
// seçicileri liste/detay/bölüm sayfalarında sayar.
//
// Bu worker MOTOR ÇALIŞTIRMAZ. Seçici sayımı yapar; gerçek doğrulama
// GitHub Action'daki harness ile yapılır (docs/KAYNAK-URETIM.md §6).
//
// Tasarım sınırları:
// - Yalnız http/https; özel/ayrılmış IP'ler, localhost ve metadata uçları kapalı.
// - Yönlendirme en fazla 3; istek başına 15 sn; yanıt gövdesi en fazla 2 MB.
// - HTMLRewriter kullanılır (Worker'ın yerleşik parser'ı); harici bağımlılık yok.
// - Secret yok. Kalıcılık ve hız sınırı bilinçli olarak TODO.
// ---------------------------------------------------------------------------

const SERVICE = "pulsar-kaynak-uret";
const VERSION = "0.1.0";

const MAX_BYTES = 2 * 1024 * 1024;
const MAX_POST_BYTES = 64 * 1024;
const TIMEOUT_MS = 15_000;
const MAX_REDIRECTS = 3;
const MAX_SELECTOR_LENGTH = 500;

const USER_AGENT =
  "PulsarSourceScout/0.1 (+https://github.com/Pulsariums/pulsar-trmangahub)";

// TODO(rate-limit): Cloudflare Rate Limiting binding veya KV tabanlı kova.
// Öneri: IP başına saatte 10 probe + 30 test; 429 ve Retry-After döndür.
// TODO(persist): Onay bekleyen adayları env.SOURCES_KV içine yazmak için
//   key = `candidate:${host}:${Date.now()}`, value = JSON.stringify(record).
//   MVP bilinçli olarak yazmıyor: onay GitHub issue/PR akışında.
export interface Env {
  // TODO(persist): SOURCES_KV?: KVNamespace;
}

// ---------------------------------------------------------------------------
// Tipler
// ---------------------------------------------------------------------------

interface HTMLRewriterElementLike {
  readonly tagName: string;
  getAttribute(name: string): string | null;
  text(): Promise<string>;
}

interface HTMLRewriterHandlerLike {
  element?(element: HTMLRewriterElementLike): void | Promise<void>;
  text?(chunk: { text: string; lastInTextNode: boolean }): void | Promise<void>;
}

interface HTMLRewriterLike {
  on(selector: string, handlers: HTMLRewriterHandlerLike): HTMLRewriterLike;
  transform(response: Response): Response;
}

interface FetchedPage {
  status: number;
  finalUrl: string;
  contentType: string;
  bytes: number;
  text: string;
}

interface RankedItem {
  selector: string;
  count: number;
  links: number;
  imgs: number;
  score: number;
}

interface RatioStat {
  selector: string;
  count: number;
  ratio: number;
}

interface CountStat {
  selector: string;
  count: number;
  hrefs: string[];
}

interface PickResult {
  selector: string;
  count: number;
  ratio: number;
  confidence: "high" | "medium" | "low";
}

interface ScanSpec {
  key: string;
  selector: string;
  capture?: "href" | "img";
  hrefKey?: string;
  hrefLimit?: number;
  textKey?: string;
  attr?: { name: string; key: string };
}

interface ScanResult {
  counts: Record<string, number>;
  hrefs: Record<string, string[]>;
  texts: Record<string, string>;
  attrs: Record<string, string>;
}

interface PageAnalysis {
  itemStats: RankedItem[];
  chapterStats: CountStat[];
  readerStats: CountStat[];
  meta: {
    ogSiteName: string;
    ogTitle: string;
    ogImage: string;
    title: string;
    h1: string;
  };
  itemSampleHrefs: Record<string, string[]>;
}

interface ChosenAnalysis {
  itemCount: number;
  titles: RatioStat[];
  covers: RatioStat[];
  chapters: CountStat[];
  readers: CountStat[];
}

interface TestScan {
  counts: Record<string, number>;
  detailHref: string | null;
  chapterHref: string | null;
  readerSrc: string | null;
  chapterCandidates: Array<{ selector: string; count: number }>;
  readerCandidates: Array<{ selector: string; count: number }>;
}

interface TestStep {
  name: "list" | "detail" | "chapter";
  url: string;
  status: number | null;
  ok: boolean;
  counts: Record<string, number>;
  message: string;
}

// ---------------------------------------------------------------------------
// Sabitler — sezgisel adaylar
// ---------------------------------------------------------------------------

const ITEM_CANDIDATES = [
  "article",
  "li",
  'div[class*="card"]',
  'div[class*="item"]',
  'div[class*="manga"]',
  'div[class*="seri"]',
  'div[class*="poster"]',
  'div[class*="cover"]',
  'div[class*="book"]',
  'div[class*="truyen"]',
  'a[class*="card"]',
  'a[class*="item"]',
  'a[href*="/manga/"]',
  'a[href*="/seri/"]',
  'a[href*="/series/"]',
  'a[href*="/webtoon/"]',
] as const;

const TITLE_CANDIDATES = [
  "h3 a",
  "h2 a",
  "h1 a",
  "h3",
  "h2",
  "h4 a",
  "a[title]",
  "a",
] as const;

const COVER_CANDIDATES = [
  'img[class*="cover"]',
  "img[data-src]",
  "img[src]",
  'img[loading="lazy"]',
  "img",
] as const;

const CHAPTER_CANDIDATES = [
  'a[href*="bolum"]',
  'a[href*="chapter"]',
  'a[href*="episode"]',
  'a[href*="-bolum"]',
  'a[href*="/oku"]',
  'a[href*="read"]',
  ".chapter-list a",
  ".bolum-list a",
  "li.chapter a",
] as const;

const READER_CANDIDATES = [
  'img[class*="page"]',
  ".reader img",
  "#reader img",
  'img[src*="cdn"]',
  "img[data-src]",
  'img[loading="lazy"]',
] as const;

const ASSET_RE =
  /\.(?:jpg|jpeg|png|webp|gif|svg|css|js|ico|woff2?|ttf|otf)(?:$|\?)/i;
const CHAPTER_HINT =
  /(bolum|bölüm|chapter|episode|\/oku(?:\/|$)|\/read(?:\/|$))/i;

// ---------------------------------------------------------------------------
// Hata / HTTP yardımcıları
// ---------------------------------------------------------------------------

class HttpError extends Error {
  readonly status: number;
  readonly code: string;
  readonly hint?: string;
  upstreamStatus?: number;

  constructor(status: number, code: string, message: string, hint?: string) {
    super(message);
    this.name = "HttpError";
    this.status = status;
    this.code = code;
    this.hint = hint;
  }
}

function corsHeaders(): Record<string, string> {
  return {
    "access-control-allow-origin": "*",
    "access-control-allow-methods": "GET,POST,OPTIONS",
    "access-control-allow-headers": "content-type",
    "access-control-max-age": "86400",
  };
}

function json(data: unknown, status = 200): Response {
  return new Response(JSON.stringify(data, null, 2), {
    status,
    headers: {
      "content-type": "application/json; charset=utf-8",
      "cache-control": "no-store",
      "x-content-type-options": "nosniff",
      ...corsHeaders(),
    },
  });
}

function errorResponse(error: unknown): Response {
  if (error instanceof HttpError) {
    return json(
      {
        ok: false,
        error: {
          code: error.code,
          message: error.message,
          hint: error.hint,
        },
      },
      error.status,
    );
  }
  console.error("beklenmeyen worker hatası", error);
  return json(
    {
      ok: false,
      error: {
        code: "INTERNAL",
        message: "Beklenmeyen worker hatası.",
        hint: "Ayrıntı worker logunda; isteği tekrar deneyin.",
      },
    },
    500,
  );
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

async function readJson(request: Request): Promise<Record<string, unknown>> {
  const declared = Number(request.headers.get("content-length") ?? "");
  if (Number.isFinite(declared) && declared > MAX_POST_BYTES) {
    throw new HttpError(
      413,
      "BODY_TOO_LARGE",
      "İstek gövdesi 64 KB sınırını aşıyor.",
    );
  }
  const text = await request.text();
  if (text.length > MAX_POST_BYTES) {
    throw new HttpError(
      413,
      "BODY_TOO_LARGE",
      "İstek gövdesi 64 KB sınırını aşıyor.",
    );
  }
  if (!text.trim()) {
    throw new HttpError(400, "EMPTY_BODY", "İstek gövdesi boş.");
  }
  let parsed: unknown;
  try {
    parsed = JSON.parse(text);
  } catch {
    throw new HttpError(
      400,
      "BAD_JSON",
      "Gövde geçerli JSON değil.",
      'Content-Type: application/json gönderin; ör. {"url":"https://site.tld"}.',
    );
  }
  if (!isRecord(parsed)) {
    throw new HttpError(400, "BAD_JSON", "Gövde bir JSON nesnesi olmalı.");
  }
  return parsed;
}

function requireString(
  body: Record<string, unknown>,
  key: string,
  maxLength: number,
): string {
  const value = body[key];
  if (typeof value !== "string" || !value.trim()) {
    throw new HttpError(400, "BAD_REQUEST", `"${key}" zorunlu ve metin olmalı.`);
  }
  if (value.length > maxLength) {
    throw new HttpError(
      400,
      "BAD_REQUEST",
      `"${key}" en fazla ${maxLength} karakter olabilir.`,
    );
  }
  return value.trim();
}

function optionalString(
  value: unknown,
  key: string,
  maxLength: number,
): string | null {
  if (value === undefined || value === null || value === "") return null;
  if (typeof value !== "string") {
    throw new HttpError(400, "BAD_REQUEST", `"${key}" metin olmalı.`);
  }
  if (value.length > maxLength) {
    throw new HttpError(
      400,
      "BAD_REQUEST",
      `"${key}" en fazla ${maxLength} karakter olabilir.`,
    );
  }
  const trimmed = value.trim();
  return trimmed || null;
}

function requireLang(body: Record<string, unknown>): string {
  const raw = requireString(body, "lang", 16).toLowerCase();
  const lang = raw.split("-")[0] ?? raw;
  if (lang === "all") return "all";
  if (!/^[a-z]{2}$/.test(lang)) {
    throw new HttpError(
      400,
      "BAD_LANG",
      '"lang" iki harfli dil kodu ("tr") veya "all" olmalı.',
    );
  }
  return lang;
}

// ---------------------------------------------------------------------------
// SSRF koruması
// ---------------------------------------------------------------------------

const ALLOWED_PORTS = new Set(["", "80", "443", "8080", "8443"]);

const BLOCKED_IPV4: Array<{ base: [number, number, number, number]; bits: number }> = [
  { base: [0, 0, 0, 0], bits: 8 },
  { base: [10, 0, 0, 0], bits: 8 },
  { base: [100, 64, 0, 0], bits: 10 },
  { base: [127, 0, 0, 0], bits: 8 },
  { base: [169, 254, 0, 0], bits: 16 },
  { base: [172, 16, 0, 0], bits: 12 },
  { base: [192, 0, 0, 0], bits: 24 },
  { base: [192, 0, 2, 0], bits: 24 },
  { base: [192, 168, 0, 0], bits: 16 },
  { base: [198, 18, 0, 0], bits: 15 },
  { base: [198, 51, 100, 0], bits: 24 },
  { base: [203, 0, 113, 0], bits: 24 },
  { base: [224, 0, 0, 0], bits: 4 },
  { base: [240, 0, 0, 0], bits: 4 },
];

const BLOCKED_HOSTNAMES = new Set([
  "localhost",
  "metadata",
  "metadata.google.internal",
  "instance-data",
]);

const BLOCKED_HOST_SUFFIXES = [
  ".localhost",
  ".local",
  ".internal",
  ".home.arpa",
  ".localdomain",
  // Herkese açık wildcard DNS servisleri özel IP'ye çözülebilir.
  ".nip.io",
  ".sslip.io",
  ".xip.io",
  ".localtest.me",
  ".lvh.me",
];

function parseIpv4Part(part: string): number | null {
  if (/^0x[0-9a-f]+$/i.test(part)) {
    return Number.parseInt(part, 16);
  }
  if (/^0[0-7]+$/.test(part)) {
    return Number.parseInt(part, 8);
  }
  if (/^\d+$/.test(part)) {
    return Number.parseInt(part, 10);
  }
  return null;
}

function parseIpv4(host: string): [number, number, number, number] | null {
  if (/^\d+$/.test(host)) {
    const value = Number(host);
    if (!Number.isSafeInteger(value) || value < 0 || value > 0xffffffff) {
      return null;
    }
    return [
      (value >>> 24) & 255,
      (value >>> 16) & 255,
      (value >>> 8) & 255,
      value & 255,
    ];
  }

  const parts = host.split(".");
  if (parts.length < 1 || parts.length > 4) return null;
  const nums: number[] = [];
  for (const part of parts) {
    const value = parseIpv4Part(part);
    if (value === null || value > 0xffffffff) return null;
    nums.push(value);
  }

  if (nums.length === 1) {
    const value = nums[0]!;
    return [
      (value >>> 24) & 255,
      (value >>> 16) & 255,
      (value >>> 8) & 255,
      value & 255,
    ];
  }
  if (nums.length === 2) {
    const [a, value] = nums as [number, number];
    if (value > 0xffffff) return null;
    return [a, (value >>> 16) & 255, (value >>> 8) & 255, value & 255];
  }
  if (nums.length === 3) {
    const [a, b, value] = nums as [number, number, number];
    if (value > 0xffff) return null;
    return [a, b, (value >>> 8) & 255, value & 255];
  }
  const [a, b, c, d] = nums as [number, number, number, number];
  return [a, b, c, d];
}

function ipv4ToInt(ip: [number, number, number, number]): number {
  return ((ip[0] << 24) | (ip[1] << 16) | (ip[2] << 8) | ip[3]) >>> 0;
}

function isBlockedIpv4(ip: [number, number, number, number]): boolean {
  const value = ipv4ToInt(ip);
  for (const range of BLOCKED_IPV4) {
    const base = ipv4ToInt(range.base);
    const mask =
      range.bits === 0 ? 0 : (0xffffffff << (32 - range.bits)) >>> 0;
    if ((value & mask) === (base & mask)) return true;
  }
  return false;
}

function isBlockedIpv6(rawHost: string): boolean {
  const host = rawHost.replace(/^\[|\]$/g, "").toLowerCase().replace(/\.$/, "");
  if (host === "::" || host === "::1") return true;

  const mappedDotted = /^::ffff:(\d+\.\d+\.\d+\.\d+)$/.exec(host);
  if (mappedDotted) {
    const ip = parseIpv4(mappedDotted[1]!);
    return ip === null ? true : isBlockedIpv4(ip);
  }

  const mappedHex = /^::ffff:([0-9a-f]{1,4}):([0-9a-f]{1,4})$/.exec(host);
  if (mappedHex) {
    const high = Number.parseInt(mappedHex[1]!, 16);
    const low = Number.parseInt(mappedHex[2]!, 16);
    return isBlockedIpv4([
      (high >> 8) & 255,
      high & 255,
      (low >> 8) & 255,
      low & 255,
    ]);
  }

  if (/^0:0:0:0:0:0:0:1$/.test(host)) return true;

  const first = host.split(":")[0] ?? "";
  if (/^f[cd][0-9a-f]{2}$/.test(first)) return true; // fc00::/7
  if (/^fe[89ab][0-9a-f]$/.test(first)) return true; // fe80::/10
  if (/^ff[0-9a-f]{2}$/.test(first)) return true; // ff00::/8
  return false;
}

function isBlockedHost(hostname: string): boolean {
  const host = hostname.toLowerCase().replace(/\.$/, "");
  if (!host) return true;
  if (BLOCKED_HOSTNAMES.has(host)) return true;
  if (BLOCKED_HOST_SUFFIXES.some((suffix) => host.endsWith(suffix))) {
    return true;
  }

  const ipv4 = parseIpv4(host);
  if (ipv4 !== null) return isBlockedIpv4(ipv4);
  if (host.includes(":")) return isBlockedIpv6(host);
  return false;
}

function assertFetchableUrl(raw: string): URL {
  let url: URL;
  try {
    url = new URL(raw);
  } catch {
    throw new HttpError(
      400,
      "BAD_URL",
      "Adres geçerli bir URL değil.",
      'Örnek: https://ornek-site.com',
    );
  }

  if (url.protocol !== "http:" && url.protocol !== "https:") {
    throw new HttpError(
      403,
      "SSRF_SCHEME",
      "Yalnız http:// ve https:// adresleri çekilebilir.",
    );
  }
  if (url.username || url.password) {
    throw new HttpError(
      403,
      "SSRF_CREDENTIALS",
      "Kimlik bilgisi içeren adresler kabul edilmez.",
    );
  }
  if (isBlockedHost(url.hostname)) {
    throw new HttpError(
      403,
      "SSRF_BLOCKED",
      "Bu adres özel, yerel veya metadata ağına işaret ediyor; çekilmedi.",
      "Yalnız herkese açık bir site adresi girin.",
    );
  }
  if (url.hostname.includes(":")) {
    throw new HttpError(
      403,
      "SSRF_IPV6",
      "IPv6 adresli siteler bu MVP'de çekilmez.",
      "Siteyi alan adı (hostname) ile girin.",
    );
  }
  if (!ALLOWED_PORTS.has(url.port)) {
    throw new HttpError(
      403,
      "SSRF_PORT",
      "Bu bağlantı noktasına izin verilmiyor (80, 443, 8080, 8443).",
    );
  }
  url.hash = "";
  return url;
}

function sameSite(a: URL, b: URL): boolean {
  const hostA = a.hostname.toLowerCase().replace(/^www\./, "");
  const hostB = b.hostname.toLowerCase().replace(/^www\./, "");
  return (
    hostA === hostB ||
    hostA.endsWith(`.${hostB}`) ||
    hostB.endsWith(`.${hostA}`)
  );
}

// ---------------------------------------------------------------------------
// Ağ: sınırlı getirme
// ---------------------------------------------------------------------------

function isAbortError(error: unknown): boolean {
  if (typeof error !== "object" || error === null) return false;
  const name = (error as { name?: unknown }).name;
  return name === "AbortError" || name === "TimeoutError";
}

async function readBodyCapped(response: Response): Promise<Uint8Array> {
  const declared = Number(response.headers.get("content-length") ?? "");
  if (Number.isFinite(declared) && declared > MAX_BYTES) {
    await response.body?.cancel();
    throw new HttpError(
      413,
      "RESPONSE_TOO_LARGE",
      "Site yanıtı 2 MB sınırını aşıyor.",
    );
  }
  if (!response.body) return new Uint8Array(0);

  const reader = response.body.getReader();
  const chunks: Uint8Array[] = [];
  let total = 0;

  while (true) {
    const { done, value } = await reader.read();
    if (done) break;
    if (!value) continue;
    total += value.byteLength;
    if (total > MAX_BYTES) {
      await reader.cancel();
      throw new HttpError(
        413,
        "RESPONSE_TOO_LARGE",
        "Site yanıtı 2 MB sınırını aşıyor.",
      );
    }
    chunks.push(value);
  }

  const merged = new Uint8Array(total);
  let offset = 0;
  for (const chunk of chunks) {
    merged.set(chunk, offset);
    offset += chunk.byteLength;
  }
  return merged;
}

function normalizeCharset(raw: string | undefined): string {
  if (!raw) return "utf-8";
  const charset = raw.toLowerCase();
  if (
    charset === "iso-8859-9" ||
    charset === "latin5" ||
    charset === "windows-1254" ||
    charset === "cp1254"
  ) {
    return "windows-1254";
  }
  if (charset === "utf8") return "utf-8";
  return charset;
}

function decodeBody(bytes: Uint8Array, contentType: string): string {
  const headerCharset = /charset\s*=\s*["']?([\w-]+)/i.exec(contentType)?.[1];
  let charset = normalizeCharset(headerCharset);

  if (!headerCharset) {
    const head = new TextDecoder("utf-8", { fatal: false }).decode(
      bytes.subarray(0, 4096),
    );
    const metaCharset =
      /<meta[^>]+charset\s*=\s*["']?([\w-]+)/i.exec(head)?.[1];
    charset = normalizeCharset(metaCharset);
  }

  try {
    return new TextDecoder(charset, { fatal: false }).decode(bytes);
  } catch {
    return new TextDecoder("utf-8", { fatal: false }).decode(bytes);
  }
}

async function fetchPage(rawUrl: string): Promise<FetchedPage> {
  let current = assertFetchableUrl(rawUrl);

  for (let hop = 0; hop <= MAX_REDIRECTS; hop += 1) {
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), TIMEOUT_MS);
    let response: Response;

    try {
      response = await fetch(current.toString(), {
        method: "GET",
        redirect: "manual",
        signal: controller.signal,
        headers: {
          accept:
            "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.5",
          "accept-language": "tr,en;q=0.8",
          "user-agent": USER_AGENT,
        },
      });
    } catch (error) {
      clearTimeout(timer);
      if (isAbortError(error)) {
        throw new HttpError(
          504,
          "TIMEOUT",
          "Site 15 saniye içinde yanıt vermedi.",
          "Site yavaş veya erişilemiyor olabilir; daha sonra tekrar deneyin.",
        );
      }
      const message = error instanceof Error ? error.message : "bilinmeyen hata";
      throw new HttpError(
        502,
        "FETCH_FAILED",
        `Siteye ulaşılamadı: ${message}`,
        "Adresin tarayıcıda açıldığını doğrulayın.",
      );
    }

    try {
      if ([301, 302, 303, 307, 308].includes(response.status)) {
        const location = response.headers.get("location");
        await response.body?.cancel();
        if (!location) {
          throw new HttpError(
            502,
            "BAD_REDIRECT",
            "Site yönlendirme başlığı olmadan 3xx döndürdü.",
          );
        }
        if (hop === MAX_REDIRECTS) {
          throw new HttpError(
            502,
            "TOO_MANY_REDIRECTS",
            "Yönlendirme sınırı (3) aşıldı.",
            "Doğrudan nihai adresi girmeyi deneyin.",
          );
        }
        current = assertFetchableUrl(
          new URL(location, current).toString(),
        );
        continue;
      }

      if (response.status >= 400) {
        await response.body?.cancel();
        const error = new HttpError(
          502,
          "UPSTREAM_HTTP",
          `Site ${response.status} HTTP durumu döndürdü.`,
          "Adresin herkese açık ve doğru olduğunu doğrulayın.",
        );
        error.upstreamStatus = response.status;
        throw error;
      }

      const contentType = (
        response.headers.get("content-type") ?? ""
      ).toLowerCase();
      if (
        contentType &&
        !/^(text\/|application\/(xhtml\+xml|xml))/i.test(contentType)
      ) {
        await response.body?.cancel();
        throw new HttpError(
          422,
          "NOT_HTML",
          "Site HTML yerine başka bir içerik döndürdü.",
          "Adresin bir manga sayfası olduğundan emin olun.",
        );
      }

      let bytes: Uint8Array;
      try {
        bytes = await readBodyCapped(response);
      } catch (error) {
        if (isAbortError(error)) {
          throw new HttpError(
            504,
            "TIMEOUT",
            "Site gövdesi 15 saniye içinde tamamlanmadı.",
          );
        }
        throw error;
      }

      return {
        status: response.status,
        finalUrl: current.toString(),
        contentType,
        bytes: bytes.byteLength,
        text: decodeBody(bytes, contentType),
      };
    } finally {
      clearTimeout(timer);
    }
  }

  throw new HttpError(502, "FETCH_FAILED", "Site çekilemedi.");
}

// ---------------------------------------------------------------------------
// HTML tarama
// ---------------------------------------------------------------------------

function newHtmlRewriter(): HTMLRewriterLike {
  const ctor = (
    globalThis as unknown as {
      HTMLRewriter?: new () => HTMLRewriterLike;
    }
  ).HTMLRewriter;
  if (!ctor) {
    throw new HttpError(
      500,
      "RUNTIME",
      "HTMLRewriter bu çalışma ortamında bulunamadı.",
    );
  }
  return new ctor();
}

function cleanText(value: string): string {
  return value
    .replace(/[\u0000-\u001f\u007f]+/g, " ")
    .replace(/\s+/g, " ")
    .trim()
    .slice(0, 300);
}

function normalizeHref(raw: string | null, baseUrl: string): string | null {
  if (!raw) return null;
  const value = raw.trim();
  if (!value || value.startsWith("#")) return null;
  if (/^(javascript|mailto|tel|data|blob):/i.test(value)) return null;
  try {
    const url = new URL(value, baseUrl);
    if (url.protocol !== "http:" && url.protocol !== "https:") return null;
    url.hash = "";
    return url.toString();
  } catch {
    return null;
  }
}

function pushHref(
  store: Record<string, string[]>,
  key: string,
  raw: string | null,
  baseUrl: string,
  limit: number,
): void {
  const normalized = normalizeHref(raw, baseUrl);
  if (!normalized) return;
  const list = store[key] ?? [];
  if (list.length < limit && !list.includes(normalized)) {
    list.push(normalized);
  }
  store[key] = list;
}

function safeDecode(value: string): string {
  try {
    return decodeURIComponent(value);
  } catch {
    return value;
  }
}

function isChapterCandidate(raw: string, baseUrl: string): boolean {
  try {
    const url = new URL(raw, baseUrl);
    const path = safeDecode(url.pathname).toLowerCase();
    const query = safeDecode(url.search).toLowerCase();
    if (ASSET_RE.test(url.pathname)) return false;
    return CHAPTER_HINT.test(`${path}${query}`);
  } catch {
    return false;
  }
}

function isDetailCandidate(raw: string, baseUrl: string): boolean {
  try {
    const url = new URL(raw, baseUrl);
    if (url.protocol !== "http:" && url.protocol !== "https:") return false;
    if (url.pathname === "/" || url.pathname === "") return false;
    if (ASSET_RE.test(url.pathname)) return false;
    if (isChapterCandidate(raw, baseUrl)) return false;
    return sameSite(url, new URL(baseUrl));
  } catch {
    return false;
  }
}

function onSafe(
  rewriter: HTMLRewriterLike,
  selector: string,
  handler: HTMLRewriterHandlerLike,
): void {
  try {
    rewriter.on(selector, handler);
  } catch {
    throw new HttpError(
      400,
      "BAD_SELECTOR",
      `Seçici ayrıştırılamadı: ${selector}`,
      "CSS seçici sözdizimini kontrol edin.",
    );
  }
}

async function runScan(
  html: string,
  baseUrl: string,
  specs: ScanSpec[],
): Promise<ScanResult> {
  const result: ScanResult = {
    counts: {},
    hrefs: {},
    texts: {},
    attrs: {},
  };
  const rewriter = newHtmlRewriter();

  for (const spec of specs) {
    const { key, selector, capture, hrefKey, textKey } = spec;
    const hrefLimit = spec.hrefLimit ?? 12;
    const attr = spec.attr;

    const handler: HTMLRewriterHandlerLike = {
      element(element) {
        result.counts[key] = (result.counts[key] ?? 0) + 1;

        if (capture === "href") {
          pushHref(
            result.hrefs,
            hrefKey ?? key,
            element.getAttribute("href"),
            baseUrl,
            hrefLimit,
          );
        } else if (capture === "img") {
          const raw =
            element.getAttribute("data-src") ||
            element.getAttribute("src") ||
            element.getAttribute("srcset")?.split(",")[0]?.trim().split(/\s+/)[0] ||
            null;
          pushHref(result.hrefs, hrefKey ?? key, raw, baseUrl, hrefLimit);
        }

        if (attr && !result.attrs[attr.key]) {
          const value = element.getAttribute(attr.name);
          if (value) result.attrs[attr.key] = cleanText(value);
        }
      },
    };

    if (textKey) {
      const targetKey: string = textKey;
      handler.text = (chunk) => {
        if (!chunk.text) return;
        const current = result.texts[targetKey] ?? "";
        if (current.length < 600) {
          result.texts[targetKey] = (current + chunk.text).slice(0, 600);
        }
      };
    }

    onSafe(rewriter, selector, handler);
  }

  try {
    await rewriter.transform(new Response(html)).text();
  } catch {
    throw new HttpError(
      422,
      "PARSE_FAILED",
      "HTML ayrıştırılamadı.",
      "Site geçerli HTML döndürüyor mu kontrol edin.",
    );
  }

  for (const key of Object.keys(result.texts)) {
    result.texts[key] = cleanText(result.texts[key] ?? "");
  }
  return result;
}

function scoreItem(
  selector: string,
  count: number,
  links: number,
  imgs: number,
): number {
  if (count < 3) return 0;
  const linkRatio = links / count;
  const imgRatio = imgs / count;
  if (linkRatio < 0.5 || imgRatio < 0.25) return 0;

  const density =
    Math.min(linkRatio, 1.5) * 0.55 + Math.min(imgRatio, 1.2) * 0.45;
  const prior =
    selector === "article"
      ? 1.15
      : selector === "li"
        ? 1.05
        : selector.startsWith("a")
          ? 0.9
          : 1;
  const sizePenalty = count > 150 ? 0.7 : count > 80 ? 0.85 : 1;
  return count * density * prior * sizePenalty;
}

function pickItem(stats: RankedItem[]): PickResult | null {
  const viable = [...stats]
    .filter((item) => item.score > 0)
    .sort((a, b) => b.score - a.score);

  if (viable.length > 0) {
    const best = viable[0]!;
    return {
      selector: best.selector,
      count: best.count,
      ratio: Math.min(best.links / Math.max(best.count, 1), 1),
      confidence: best.count >= 5 ? "high" : "medium",
    };
  }

  const fallback = [...stats]
    .filter((item) => item.count > 0)
    .sort((a, b) => {
      const ratioA = a.links / Math.max(a.count, 1);
      const ratioB = b.links / Math.max(b.count, 1);
      return ratioB - ratioA || b.count - a.count;
    })[0];

  if (!fallback) return null;
  return {
    selector: fallback.selector,
    count: fallback.count,
    ratio: 0,
    confidence: "low",
  };
}

function pickBestByRatio(
  stats: RatioStat[],
  fallback: string,
  minRatio: number,
): PickResult {
  // Aday listesi tercih sırasıyla gelir (h3 a, h2 a, ...). Önce yeterince
  // kapsayan ilk adayı seç; hiçbiri eşiği geçmezse en yüksek kapsamı al.
  const preferred = stats.find((stat) => stat.ratio >= Math.max(minRatio, 0.75));
  const best =
    preferred ??
    [...stats].sort((a, b) => b.ratio - a.ratio)[0];

  if (best && best.ratio >= minRatio) {
    return {
      selector: best.selector,
      count: best.count,
      ratio: best.ratio,
      confidence: best.ratio >= 0.95 ? "high" : "medium",
    };
  }
  return {
    selector: fallback,
    count: best?.count ?? 0,
    ratio: best?.ratio ?? 0,
    confidence: "low",
  };
}

function pickBestByCount(stats: CountStat[], fallback: string): PickResult {
  const sorted = [...stats].sort((a, b) => b.count - a.count);
  const best = sorted[0];
  if (best && best.count > 0) {
    return {
      selector: best.selector,
      count: best.count,
      ratio: 0,
      confidence: best.count >= 5 ? "high" : "medium",
    };
  }
  return { selector: fallback, count: 0, ratio: 0, confidence: "low" };
}

function detectSearchPath(html: string, pageUrl: string): string | null {
  const forms = html
    .slice(0, 600_000)
    .match(/<form\b[^>]*>[\s\S]*?<\/form>/gi);
  if (!forms) return null;

  for (const form of forms.slice(0, 20)) {
    const method = /\bmethod\s*=\s*["']?([a-z]+)/i
      .exec(form)?.[1]
      ?.toLowerCase();
    if (method && method !== "get") continue;

    let field: string | null = null;
    for (const input of form.match(/<input\b[^>]*>/gi) ?? []) {
      const name = /\bname\s*=\s*["']?([\w[\]-]+)/i.exec(input)?.[1];
      if (
        name &&
        /^(s|q|query|search|keyword|ara|arama|kelime)$/i.test(name)
      ) {
        field = name;
        break;
      }
    }
    if (!field) continue;

    const actionRaw = /\baction\s*=\s*["']([^"']*)["']/i.exec(form)?.[1] ?? "";
    let actionUrl: URL;
    try {
      // action yoksa sitenin kökünü kullan; detay sayfasının yolunu miras alma.
      actionUrl = new URL(actionRaw || "/", pageUrl);
    } catch {
      continue;
    }

    if (actionUrl.protocol !== "http:" && actionUrl.protocol !== "https:") {
      continue;
    }
    if (!sameSite(actionUrl, new URL(pageUrl))) continue;

    actionUrl.searchParams.set(field, "{query}");
    const query = actionUrl.searchParams
      .toString()
      .replace(/%7Bquery%7D/gi, "{query}");
    return `${actionUrl.pathname || "/"}?${query}`;
  }
  return null;
}

async function analyzePage(
  html: string,
  baseUrl: string,
): Promise<PageAnalysis> {
  const specs: ScanSpec[] = [];

  for (const selector of ITEM_CANDIDATES) {
    specs.push({
      key: `item|${selector}`,
      selector,
      capture: "href",
      hrefKey: `sample|${selector}`,
    });
    specs.push({
      key: `link|${selector}`,
      selector: `${selector} a[href]`,
      capture: "href",
      hrefKey: `sample|${selector}`,
    });
    specs.push({ key: `img|${selector}`, selector: `${selector} img` });
  }

  for (const selector of CHAPTER_CANDIDATES) {
    specs.push({
      key: `chapter|${selector}`,
      selector,
      capture: "href",
      hrefKey: `chapters|${selector}`,
    });
    specs.push({
      key: `chapterNested|${selector}`,
      selector: `${selector} a[href]`,
      capture: "href",
      hrefKey: `chapters|${selector}`,
    });
  }

  for (const selector of READER_CANDIDATES) {
    specs.push({
      key: `reader|${selector}`,
      selector,
      capture: "img",
      hrefKey: `readerSrc|${selector}`,
      hrefLimit: 4,
    });
  }

  specs.push({ key: "h1", selector: "h1", textKey: "h1" });
  specs.push({ key: "title", selector: "title", textKey: "title" });
  specs.push({
    key: "ogSiteName",
    selector: 'meta[property="og:site_name"]',
    attr: { name: "content", key: "ogSiteName" },
  });
  specs.push({
    key: "ogTitle",
    selector: 'meta[property="og:title"]',
    attr: { name: "content", key: "ogTitle" },
  });
  specs.push({
    key: "ogImage",
    selector: 'meta[property="og:image"]',
    attr: { name: "content", key: "ogImage" },
  });

  const scan = await runScan(html, baseUrl, specs);

  const itemStats: RankedItem[] = ITEM_CANDIDATES.map((selector) => {
    const count = scan.counts[`item|${selector}`] ?? 0;
    const links = scan.counts[`link|${selector}`] ?? 0;
    const imgs = scan.counts[`img|${selector}`] ?? 0;
    return {
      selector,
      count,
      links,
      imgs,
      score: scoreItem(selector, count, links, imgs),
    };
  })
    .filter((item) => item.count > 0)
    .sort((a, b) => b.score - a.score || b.count - a.count);

  const chapterStats: CountStat[] = CHAPTER_CANDIDATES.map((selector) => ({
    selector,
    count: scan.counts[`chapter|${selector}`] ?? 0,
    hrefs: scan.hrefs[`chapters|${selector}`] ?? [],
  }))
    .filter((item) => item.count > 0)
    .sort((a, b) => b.count - a.count);

  const readerStats: CountStat[] = READER_CANDIDATES.map((selector) => ({
    selector,
    count: scan.counts[`reader|${selector}`] ?? 0,
    hrefs: scan.hrefs[`readerSrc|${selector}`] ?? [],
  }))
    .filter((item) => item.count > 0)
    .sort((a, b) => b.count - a.count);

  const itemSampleHrefs: Record<string, string[]> = {};
  for (const selector of ITEM_CANDIDATES) {
    itemSampleHrefs[selector] = scan.hrefs[`sample|${selector}`] ?? [];
  }

  return {
    itemStats,
    chapterStats,
    readerStats,
    meta: {
      ogSiteName: scan.attrs.ogSiteName ?? "",
      ogTitle: scan.attrs.ogTitle ?? "",
      ogImage: scan.attrs.ogImage ?? "",
      title: scan.texts.title ?? "",
      h1: scan.texts.h1 ?? "",
    },
    itemSampleHrefs,
  };
}

async function analyzeChosen(
  html: string,
  baseUrl: string,
  itemSelector: string,
): Promise<ChosenAnalysis> {
  const specs: ScanSpec[] = [{ key: "item", selector: itemSelector }];

  for (const title of TITLE_CANDIDATES) {
    specs.push({
      key: `title|${title}`,
      selector: `${itemSelector} ${title}`,
    });
  }
  for (const cover of COVER_CANDIDATES) {
    specs.push({
      key: `cover|${cover}`,
      selector: `${itemSelector} ${cover}`,
    });
  }
  for (const chapter of CHAPTER_CANDIDATES) {
    specs.push({
      key: `chapter|${chapter}`,
      selector: chapter,
      capture: "href",
      hrefKey: `chapters|${chapter}`,
    });
    specs.push({
      key: `chapterNested|${chapter}`,
      selector: `${chapter} a[href]`,
      capture: "href",
      hrefKey: `chapters|${chapter}`,
    });
  }
  for (const reader of READER_CANDIDATES) {
    specs.push({
      key: `reader|${reader}`,
      selector: reader,
      capture: "img",
      hrefKey: `readerSrc|${reader}`,
      hrefLimit: 4,
    });
  }

  const scan = await runScan(html, baseUrl, specs);
  const itemCount = scan.counts.item ?? 0;

  const titles: RatioStat[] = TITLE_CANDIDATES.map((selector) => {
    const count = scan.counts[`title|${selector}`] ?? 0;
    return {
      selector,
      count,
      // Kapsam 1'i aşamaz: bir kartta iki <a> olması seçiciyi daha iyi yapmaz.
      ratio: itemCount > 0 ? Math.min(count / itemCount, 1) : 0,
    };
  });

  const covers: RatioStat[] = COVER_CANDIDATES.map((selector) => {
    const count = scan.counts[`cover|${selector}`] ?? 0;
    return {
      selector,
      count,
      ratio: itemCount > 0 ? Math.min(count / itemCount, 1) : 0,
    };
  });

  const chapters: CountStat[] = CHAPTER_CANDIDATES.map((selector) => ({
    selector,
    count: scan.counts[`chapter|${selector}`] ?? 0,
    hrefs: scan.hrefs[`chapters|${selector}`] ?? [],
  }))
    .filter((item) => item.count > 0)
    .sort((a, b) => b.count - a.count);

  const readers: CountStat[] = READER_CANDIDATES.map((selector) => ({
    selector,
    count: scan.counts[`reader|${selector}`] ?? 0,
    hrefs: scan.hrefs[`readerSrc|${selector}`] ?? [],
  }))
    .filter((item) => item.count > 0)
    .sort((a, b) => b.count - a.count);

  return { itemCount, titles, covers, chapters, readers };
}

// ---------------------------------------------------------------------------
// Kayıt üretimi
// ---------------------------------------------------------------------------

function pickSiteName(
  meta: PageAnalysis["meta"],
  host: string,
): string {
  const cleanedTitle = meta.title
    .replace(
      /\s*[|·—–-]\s*(manga|manhwa|webtoon|oku|read|ana sayfa|home).*$/i,
      "",
    )
    .trim();

  for (const candidate of [
    meta.ogSiteName,
    meta.h1,
    cleanedTitle,
    meta.ogTitle,
  ]) {
    const value = cleanText(candidate);
    if (value) return value.slice(0, 80);
  }
  return host.slice(0, 80);
}

function flavorsFor(lang: string, nsfw: boolean): string[] {
  if (lang === "tr") return [nsfw ? "tr18" : "tr"];
  return [nsfw ? "global18" : "global"];
}

function listPathFor(base: URL, itemCount: number): string {
  if (itemCount >= 3) return base.pathname || "/";
  return "/";
}

function firstDetailHref(
  hrefs: string[],
  baseUrl: string,
): string | null {
  for (const href of hrefs) {
    if (isDetailCandidate(href, baseUrl)) return href;
  }
  return null;
}

function firstChapterHref(
  hrefs: string[],
  baseUrl: string,
): string | null {
  for (const href of hrefs) {
    if (isChapterCandidate(href, baseUrl)) return href;
  }
  return null;
}

interface ProbeResult {
  ok: true;
  service: string;
  version: string;
  input: { url: string; lang: string; nsfw: boolean };
  fetched: {
    finalUrl: string;
    status: number;
    bytes: number;
    contentType: string;
  };
  site: {
    name: string;
    host: string;
    ogSiteName: string;
    ogTitle: string;
    title: string;
    h1: string;
  };
  record: Record<string, unknown>;
  confidence: Record<string, "high" | "medium" | "low">;
  diagnostics: {
    items: number;
    titleHits: number;
    titleRatio: number;
    coverHits: number;
    coverRatio: number;
    chapterHits: number;
    readerHits: number;
    itemCandidates: Array<{ selector: string; count: number; score: number }>;
  };
  samples: { detailUrl: string | null; chapterUrl: string | null };
  warnings: string[];
}

async function probeSite(
  rawUrl: string,
  lang: string,
  nsfw: boolean,
): Promise<ProbeResult> {
  const target = assertFetchableUrl(rawUrl);

  const page = await fetchPage(target.toString());
  if (!page.text.trim()) {
    throw new HttpError(
      422,
      "EMPTY_HTML",
      "Site boş bir yanıt döndürdü.",
    );
  }

  const base = new URL(page.finalUrl);
  const analysis = await analyzePage(page.text, page.finalUrl);
  const item = pickItem(analysis.itemStats);

  if (!item || item.count === 0) {
    throw new HttpError(
      422,
      "NO_ITEMS",
      "Sayfada tekrar eden kart bloğu bulunamadı.",
      "Site JavaScript ile yükleniyor olabilir; statik HTML'de kartların göründüğü bir liste adresi girin.",
    );
  }

  const chosen = await analyzeChosen(
    page.text,
    page.finalUrl,
    item.selector,
  );
  const title = pickBestByRatio(chosen.titles, "a", 0.5);
  const cover = pickBestByRatio(chosen.covers, "img", 0.4);
  const chapterGuess = pickBestByCount(
    chosen.chapters,
    'a[href*="bolum"]',
  );
  // Liste sayfasındaki bölüm bağlantıları "son güncellenenler" olabilir;
  // gerçek detay sayfası görülmeden yüksek güven verilmez.
  const chapter: PickResult =
    item.count >= 3 && chapterGuess.count > 0
      ? { ...chapterGuess, confidence: "low" }
      : chapterGuess;

  const readerGuess = pickBestByCount(
    chosen.readers,
    'img[class*="page"]',
  );
  // Okuyucu seçici yalnız bir bölüm sayfasında doğrulanabilir; probe tek
  // sayfa çeker, bu yüzden her zaman tahmindir.
  const reader: PickResult = { ...readerGuess, confidence: "low" };

  const searchPath = detectSearchPath(page.text, page.finalUrl);
  const listPath = listPathFor(base, item.count);
  const host = base.hostname
    .replace(/^www\./, "")
    .toLowerCase()
    .replace(/[^a-z0-9.-]/g, "-");
  const name = pickSiteName(analysis.meta, host);

  const params: Record<string, string> = {
    listPath,
    itemSelector: item.selector,
    titleSelector: title.selector,
    coverSelector: cover.selector,
    chapterSelector: chapter.selector,
    readerSelector: reader.selector,
  };
  if (searchPath) params.searchPath = searchPath;

  const warnings: string[] = [];
  if (item.count < 3) {
    warnings.push(
      "Yalnız " +
        item.count +
        " kart bulundu; girilen adres liste sayfası değil, bir detay sayfası olabilir.",
    );
  }
  if (title.ratio < 0.5) {
    warnings.push(
      "titleSelector kartların yalnızca %" +
        Math.round(title.ratio * 100) +
        "'inde eşleşti; testte başlıkları kontrol edin.",
    );
  }
  if (cover.ratio < 0.4) {
    warnings.push(
      "coverSelector kartların yalnızca %" +
        Math.round(cover.ratio * 100) +
        "'inde eşleşti; tembel yükleme (data-src) kullanılıyor olabilir.",
    );
  }
  if (chapter.count === 0) {
    warnings.push(
      "Bölüm linki bulunamadı; chapterSelector tahmini. Bölüm testi bu seçiciyi doğrulamalı.",
    );
  } else if (item.count >= 3) {
    warnings.push(
      "Bölüm bağlantıları liste sayfasındaki güncellemelerden sayıldı; chapterSelector detay sayfasında test edilmeli.",
    );
  }
  if (reader.confidence === "low") {
    warnings.push(
      "readerSelector tahminîdir; yalnız bölüm sayfasında test edilerek doğrulanabilir.",
    );
  }
  if (!searchPath) {
    warnings.push(
      "Arama formu bulunamadı; searchPath eklenmedi (motorun /?s={query} varsayılanı kullanılır).",
    );
  }
  if (nsfw) {
    warnings.push(
      "NSFW kullanıcı beyanıdır; yayına girmeden önce moderatör doğrulaması gerekir.",
    );
  }
  warnings.push(
    "Öneri motor çalıştırılarak doğrulanmadı; onay öncesi /api/test ve GitHub harness gerekir.",
  );

  const record: Record<string, unknown> = {
    source_key: `${host}|${lang}|manga`,
    name,
    alt_names: [],
    content_type: "manga",
    lang,
    nsfw,
    flavors: flavorsFor(lang, nsfw),
    endpoints: [
      {
        id: `generic-html:${host}`,
        repo: "community",
        technique: "engine:generic-html",
        parser: "generic-html",
        base_url: base.origin,
        params,
        capabilities: ["list", "search", "chapters", "pages", "images"],
        license: "unknown",
        health: {
          state: "unknown",
          reason:
            "Tarayıcı önerisi; canlı doğrulama ve moderatör onayı bekliyor",
          checked_at: new Date().toISOString(),
        },
        role: "primary",
        priority: 0,
        retired: false,
      },
    ],
  };

  const detailSample = firstDetailHref(
    analysis.itemSampleHrefs[item.selector] ?? [],
    page.finalUrl,
  );
  const chapterSample = firstChapterHref(
    analysis.chapterStats
      .find((stat) => stat.selector === chapter.selector)
      ?.hrefs ?? [],
    page.finalUrl,
  );

  return {
    ok: true,
    service: SERVICE,
    version: VERSION,
    input: { url: target.toString(), lang, nsfw },
    fetched: {
      finalUrl: page.finalUrl,
      status: page.status,
      bytes: page.bytes,
      contentType: page.contentType,
    },
    site: {
      name,
      host,
      ogSiteName: analysis.meta.ogSiteName,
      ogTitle: analysis.meta.ogTitle,
      title: analysis.meta.title,
      h1: analysis.meta.h1,
    },
    record,
    confidence: {
      itemSelector: item.confidence,
      titleSelector: title.confidence,
      coverSelector: cover.confidence,
      chapterSelector: chapter.confidence,
      readerSelector: reader.confidence,
      searchPath: searchPath ? "medium" : "low",
    },
    diagnostics: {
      items: item.count,
      titleHits: title.count,
      titleRatio: Math.round(title.ratio * 100) / 100,
      coverHits: cover.count,
      coverRatio: Math.round(cover.ratio * 100) / 100,
      chapterHits: chapter.count,
      readerHits: reader.count,
      itemCandidates: analysis.itemStats.slice(0, 6).map((stat) => ({
        selector: stat.selector,
        count: stat.count,
        score: Math.round(stat.score * 10) / 10,
      })),
    },
    samples: {
      detailUrl: detailSample,
      chapterUrl: chapterSample,
    },
    warnings,
  };
}

// ---------------------------------------------------------------------------
// /api/test — seçici sayımı (motor çalışmaz)
// ---------------------------------------------------------------------------

async function scanForTest(
  html: string,
  baseUrl: string,
  params: Record<string, string>,
  kind: "list" | "detail" | "chapter",
): Promise<TestScan> {
  const item = params.itemSelector ?? "";
  const title = params.titleSelector || "a";
  const cover = params.coverSelector || "img";
  const chapter = params.chapterSelector ?? "";
  const reader = params.readerSelector ?? "";

  const specs: ScanSpec[] = [
    {
      key: "itemSelector",
      selector: item,
      capture: "href",
      hrefKey: "detailHrefs",
    },
    {
      key: "titleInItem",
      selector: `${item} ${title}`,
    },
    {
      key: "coverInItem",
      selector: `${item} ${cover}`,
    },
    { key: "titleSelector", selector: title },
    { key: "coverSelector", selector: cover },
    { key: "h1", selector: "h1" },
    { key: "ogImage", selector: 'meta[property="og:image"]' },
    { key: "imgAll", selector: "img" },
  ];

  if (chapter) {
    specs.push({
      key: "chapterSelector",
      selector: chapter,
      capture: "href",
      hrefKey: "chapterHrefs",
    });
    specs.push({
      key: "chapterNested",
      selector: `${chapter} a[href]`,
      capture: "href",
      hrefKey: "chapterHrefs",
    });
  }

  if (reader) {
    specs.push({
      key: "readerSelector",
      selector: reader,
      capture: "img",
      hrefKey: "readerSrcs",
    });
  }

  if (kind === "list") {
    // Kart bir div/article ise kendi href'i yoktur; detay bağlantısı içteki a'dadır.
    specs.push({
      key: "itemNestedHref",
      selector: `${item} a[href]`,
      capture: "href",
      hrefKey: "detailHrefs",
      hrefLimit: 12,
    });
  }

  if (kind === "detail") {
    specs.push({
      key: "allLinks",
      selector: "a[href]",
      capture: "href",
      hrefKey: "allHrefs",
      hrefLimit: 80,
    });
    for (const candidate of CHAPTER_CANDIDATES) {
      specs.push({
        key: `chapterCandidate|${candidate}`,
        selector: candidate,
        capture: "href",
        hrefKey: "chapterHrefs",
      });
    }
  }

  if (kind === "chapter") {
    for (const candidate of READER_CANDIDATES) {
      specs.push({
        key: `readerCandidate|${candidate}`,
        selector: candidate,
        capture: "img",
        hrefKey: "readerSrcs",
        hrefLimit: 4,
      });
    }
  }

  const scan = await runScan(html, baseUrl, specs);

  const chapterCandidates = CHAPTER_CANDIDATES.map((selector) => ({
    selector,
    count: scan.counts[`chapterCandidate|${selector}`] ?? 0,
  }))
    .filter((itemStat) => itemStat.count > 0)
    .sort((a, b) => b.count - a.count);

  const readerCandidates = READER_CANDIDATES.map((selector) => ({
    selector,
    count: scan.counts[`readerCandidate|${selector}`] ?? 0,
  }))
    .filter((itemStat) => itemStat.count > 0)
    .sort((a, b) => b.count - a.count);

  const allHrefs = scan.hrefs.allHrefs ?? [];
  const chapterHref =
    firstChapterHref(scan.hrefs.chapterHrefs ?? [], baseUrl) ??
    firstChapterHref(allHrefs, baseUrl);

  return {
    counts: scan.counts,
    detailHref: firstDetailHref(scan.hrefs.detailHrefs ?? [], baseUrl),
    chapterHref,
    readerSrc: (scan.hrefs.readerSrcs ?? [])[0] ?? null,
    chapterCandidates,
    readerCandidates,
  };
}

function evaluateStep(
  kind: "list" | "detail" | "chapter",
  counts: Record<string, number>,
  params: Record<string, string>,
): { ok: boolean; message: string } {
  if (kind === "list") {
    const items = counts.itemSelector ?? 0;
    const titles = counts.titleInItem ?? 0;
    const covers = counts.coverInItem ?? 0;
    const titleOk = items === 0 || titles >= Math.ceil(items * 0.5);
    // Kapak motor için opsiyoneldir (toSummary cover null kabul eder);
    // bu yüzden yokluğu testi düşürmez, yalnız mesajda görünür.
    return {
      ok: items > 0 && titleOk,
      message:
        items === 0
          ? "itemSelector hiç eşleşmedi."
          : `${items} kart; başlık ${titles}/${items}, kapak ${covers}/${items}.`,
    };
  }

  if (kind === "detail") {
    if (!params.chapterSelector) {
      return { ok: false, message: "chapterSelector parametresi yok." };
    }
    const chapters = counts.chapterSelector ?? 0;
    const title = (counts.h1 ?? 0) + (counts.titleSelector ?? 0);
    const cover = (counts.ogImage ?? 0) + (counts.coverSelector ?? 0);
    return {
      ok: chapters > 0,
      message:
        chapters === 0
          ? `chapterSelector eşleşmedi (başlık ${title}, kapak ${cover}).`
          : `${chapters} bölüm linki; başlık ${title}, kapak ${cover}.`,
    };
  }

  if (!params.readerSelector) {
    return { ok: false, message: "readerSelector parametresi yok." };
  }
  const pages = counts.readerSelector ?? 0;
  return {
    ok: pages > 0,
    message:
      pages === 0
        ? `readerSelector eşleşmedi (sayfada ${counts.imgAll ?? 0} img var).`
        : `${pages} sayfa görseli.`,
  };
}

async function testPage(
  kind: "list" | "detail" | "chapter",
  rawUrl: string,
  params: Record<string, string>,
  base: URL,
): Promise<{ step: TestStep; scan: TestScan | null }> {
  const step: TestStep = {
    name: kind,
    url: rawUrl,
    status: null,
    ok: false,
    counts: {},
    message: "",
  };

  try {
    const target = assertFetchableUrl(rawUrl);
    if (!sameSite(target, base)) {
      throw new HttpError(
        400,
        "CROSS_SITE",
        "Test URL'si siteyle aynı alan adında değil.",
        "Yalnız probe ile aynı sitenin sayfalarını test edin.",
      );
    }
    const page = await fetchPage(target.toString());
    step.status = page.status;
    const scan = await scanForTest(page.text, page.finalUrl, params, kind);
    step.counts = scan.counts;

    if (kind === "list") {
      // Sayaç anahtarlarını API'de okunur adlara çevir.
      step.counts = {
        itemSelector: scan.counts.itemSelector ?? 0,
        titleInItem: scan.counts.titleInItem ?? 0,
        coverInItem: scan.counts.coverInItem ?? 0,
        titleSelector: scan.counts.titleSelector ?? 0,
        coverSelector: scan.counts.coverSelector ?? 0,
        h1: scan.counts.h1 ?? 0,
        ogImage: scan.counts.ogImage ?? 0,
        imgAll: scan.counts.imgAll ?? 0,
      };
    }

    const verdict = evaluateStep(kind, step.counts, params);
    step.ok = verdict.ok;
    step.message = verdict.message;
    return { step, scan };
  } catch (error) {
    if (error instanceof HttpError) {
      step.status = error.upstreamStatus ?? error.status;
      step.message = error.message;
    } else {
      step.message = "Beklenmeyen test hatası.";
    }
    return { step, scan: null };
  }
}

interface TestResult {
  ok: true;
  service: string;
  version: string;
  verdict: "pass" | "partial" | "fail";
  baseUrl: string;
  params: Record<string, string>;
  steps: TestStep[];
  samples: { detailUrl: string | null; chapterUrl: string | null };
  suggestions: Record<string, string>;
  warnings: string[];
}

async function runTest(
  baseRaw: string,
  params: Record<string, string>,
  urls: { list: string | null; detail: string | null; chapter: string | null },
): Promise<TestResult> {
  const base = assertFetchableUrl(baseRaw);
  const listPath = params.listPath || "/";
  let listUrl: string;
  try {
    listUrl = urls.list ?? new URL(listPath, base).toString();
  } catch {
    throw new HttpError(400, "BAD_URL", "listPath geçerli bir yol değil.");
  }

  const steps: TestStep[] = [];
  const warnings: string[] = [];
  const suggestions: Record<string, string> = {};
  let detailUrl: string | null = urls.detail;
  let chapterUrl: string | null = urls.chapter;

  const listResult = await testPage("list", listUrl, params, base);
  steps.push(listResult.step);
  if (listResult.scan?.detailHref) {
    detailUrl = detailUrl ?? listResult.scan.detailHref;
  }
  if (!listResult.step.ok) {
    warnings.push(
      "Liste adımı geçmedi; itemSelector veya liste adresini düzeltip yeniden test edin.",
    );
  }

  if (detailUrl) {
    const detailResult = await testPage("detail", detailUrl, params, base);
    steps.push(detailResult.step);
    if (detailResult.scan) {
      chapterUrl = chapterUrl ?? detailResult.scan.chapterHref;
      const bestChapter = detailResult.scan.chapterCandidates[0];
      if (bestChapter) suggestions.chapterSelector = bestChapter.selector;
    }
    if (!detailResult.step.ok) {
      warnings.push(
        "Detay adımı geçmedi; chapterSelector'ü sayfadaki bölüm bağlantısına göre düzeltin.",
      );
    }
  } else {
    warnings.push(
      "Detay URL'si bulunamadı; list items bağlantı vermiyor veya seçici yanlış.",
    );
  }

  if (chapterUrl) {
    const chapterResult = await testPage("chapter", chapterUrl, params, base);
    steps.push(chapterResult.step);
    if (chapterResult.scan) {
      const bestReader = chapterResult.scan.readerCandidates[0];
      if (bestReader) suggestions.readerSelector = bestReader.selector;
    }
    if (!chapterResult.step.ok) {
      warnings.push(
        "Bölüm adımı geçmedi; readerSelector'ü sayfa görsellerine göre düzeltin.",
      );
    }
  } else {
    warnings.push(
      "Bölüm URL'si yok; readerSelector doğrulanmadı. Test URL'leri bölümüne bir bölüm adresi girin.",
    );
  }

  const passed = steps.filter((step) => step.ok).length;
  const chapterTested = steps.some((step) => step.name === "chapter");
  const verdict: TestResult["verdict"] =
    steps.length > 0 && steps.every((step) => step.ok) && chapterTested
      ? "pass"
      : passed > 0
        ? "partial"
        : "fail";

  return {
    ok: true,
    service: SERVICE,
    version: VERSION,
    verdict,
    baseUrl: base.toString(),
    params,
    steps,
    samples: {
      detailUrl,
      chapterUrl,
    },
    suggestions,
    warnings,
  };
}

// ---------------------------------------------------------------------------
// İstek işleyicileri
// ---------------------------------------------------------------------------

async function handleProbe(request: Request): Promise<Response> {
  // TODO(rate-limit): burada IP/kova kontrolü yapılacak.
  const body = await readJson(request);
  const rawUrl = requireString(body, "url", 2048);
  const lang = requireLang(body);
  if (body.nsfw !== undefined && typeof body.nsfw !== "boolean") {
    throw new HttpError(400, "BAD_REQUEST", '"nsfw" boolean olmalı.');
  }
  const nsfw = body.nsfw === true;
  return json(await probeSite(rawUrl, lang, nsfw));
}

async function handleTest(request: Request): Promise<Response> {
  // TODO(rate-limit): probedan bağımsız ayrı kova; test 3 sayfa çeker.
  const body = await readJson(request);
  const baseRaw = requireString(body, "baseUrl", 2048);

  const paramsRaw = body.params;
  if (!isRecord(paramsRaw)) {
    throw new HttpError(400, "BAD_REQUEST", '"params" bir nesne olmalı.');
  }
  const params: Record<string, string> = {};
  for (const [key, value] of Object.entries(paramsRaw)) {
    if (!/^[A-Za-z][A-Za-z0-9_]*$/.test(key)) {
      throw new HttpError(
        400,
        "BAD_PARAM",
        `Geçersiz parametre adı: ${key}`,
      );
    }
    if (typeof value !== "string") {
      throw new HttpError(
        400,
        "BAD_PARAM",
        `"${key}" değeri metin olmalı.`,
      );
    }
    if (value.length > MAX_SELECTOR_LENGTH) {
      throw new HttpError(
        400,
        "BAD_PARAM",
        `"${key}" en fazla ${MAX_SELECTOR_LENGTH} karakter olabilir.`,
      );
    }
    params[key] = value;
  }

  if (!params.itemSelector) {
    throw new HttpError(
      400,
      "BAD_PARAM",
      '"itemSelector" zorunlu.',
    );
  }

  const urlsRaw: Record<string, unknown> = isRecord(body.urls)
    ? body.urls
    : {};
  const urls = {
    list: optionalString(urlsRaw.list, "urls.list", 2048),
    detail: optionalString(urlsRaw.detail, "urls.detail", 2048),
    chapter: optionalString(urlsRaw.chapter, "urls.chapter", 2048),
  };

  return json(await runTest(baseRaw, params, urls));
}

export default {
  async fetch(request: Request, _env: Env): Promise<Response> {
    const url = new URL(request.url);

    if (request.method === "OPTIONS") {
      return new Response(null, { status: 204, headers: corsHeaders() });
    }

    try {
      if (url.pathname === "/api/health") {
        if (request.method !== "GET") {
          return json(
            { ok: false, error: { code: "METHOD", message: "Yalnız GET." } },
            405,
          );
        }
        return json({
          ok: true,
          service: SERVICE,
          version: VERSION,
          time: new Date().toISOString(),
        });
      }

      if (url.pathname === "/api/probe") {
        if (request.method !== "POST") {
          return json(
            { ok: false, error: { code: "METHOD", message: "Yalnız POST." } },
            405,
          );
        }
        return await handleProbe(request);
      }

      if (url.pathname === "/api/test") {
        if (request.method !== "POST") {
          return json(
            { ok: false, error: { code: "METHOD", message: "Yalnız POST." } },
            405,
          );
        }
        return await handleTest(request);
      }

      if (url.pathname === "/" && request.method === "GET") {
        return json({
          ok: true,
          service: SERVICE,
          version: VERSION,
          routes: {
            health: "GET /api/health",
            probe: "POST /api/probe",
            test: "POST /api/test",
          },
          form: "worker/public/index.html",
        });
      }

      return json(
        {
          ok: false,
          error: {
            code: "NOT_FOUND",
            message: "Böyle bir yol yok.",
          },
        },
        404,
      );
    } catch (error) {
      return errorResponse(error);
    }
  },
};
