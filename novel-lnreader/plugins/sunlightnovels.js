"use strict";
Object.defineProperty(exports, "__esModule", { value: true });
const cheerio = require("cheerio");
const { fetchApi } = require("@libs/fetch");

const SITE = "https://sunlightnovels.com/";
const MONTHS = [
  "oca", "şub", "mar", "nis", "may", "haz",
  "tem", "ağu", "eyl", "eki", "kas", "ara"
];

class SunlightNovels {
  constructor() {
    this.id = "sunlightnovels";
    this.name = "Sunlight Novels";
    this.site = "https://sunlightnovels.com/";
    this.version = "1.0.2";
    this.lang = "Türkçe";
    this.icon = "";
    this.imageRequestInit = { headers: { Referer: SITE } };
    this.filters = {
      genre: {
        label: "Tür",
        type: "picker",
        value: "",
        options: [
          { label: "Tümü", value: "" },
          { label: "Aksiyon", value: "Aksiyon" },
          { label: "Bilim Kurgu", value: "Bilim Kurgu" },
          { label: "Büyü", value: "Büyü" },
          { label: "Büyü Akademisi", value: "Büyü Akademisi" },
          { label: "Dram", value: "Dram" },
          { label: "Fantastik", value: "Fantastik" },
          { label: "Gençlik", value: "Gençlik" },
          { label: "Gerilim", value: "Gerilim" },
          { label: "Gizem", value: "Gizem" },
          { label: "Harem", value: "Harem" },
          { label: "Hayattan Kesitler", value: "Hayattan Kesitler" },
          { label: "Komedi", value: "Komedi" },
          { label: "Korku", value: "Korku" },
          { label: "Kıyamet Sonrası", value: "Kıyamet Sonrası" },
          { label: "Macera", value: "Macera" },
          { label: "Mecha", value: "Mecha" },
          { label: "Military", value: "Military" },
          { label: "Okul", value: "Okul" },
          { label: "OneShot", value: "OneShot" },
          { label: "Psikolojik", value: "Psikolojik" },
          { label: "Reenkarnasyon", value: "Reenkarnasyon" },
          { label: "Romantik", value: "Romantik" },
          { label: "Seinen", value: "Seinen" },
          { label: "Shounen", value: "Shounen" },
          { label: "Sistem", value: "Sistem" },
          { label: "Zaman Dongusu", value: "Zaman Dongusu" }
        ]
      },
      source: {
        label: "Kaynak",
        type: "picker",
        value: "",
        options: [
          { label: "Tüm kaynaklar", value: "" },
          { label: "Çeviri", value: "translation" },
          { label: "Orijinal", value: "original" }
        ]
      },
      status: {
        label: "Durum",
        type: "picker",
        value: "",
        options: [
          { label: "Tüm durumlar", value: "" },
          { label: "Devam ediyor", value: "published" },
          { label: "Tamamlandı", value: "completed" }
        ]
      },
      sort: {
        label: "Sıralama",
        type: "picker",
        value: "",
        options: [
          { label: "Varsayılan", value: "" },
          { label: "Son güncellenen", value: "updated" },
          { label: "En yeni seri", value: "new" },
          { label: "En çok okunan", value: "popular" },
          { label: "En yüksek puan", value: "rating" },
          { label: "A → Z", value: "az" }
        ]
      }
    };
  }

  async load(url) {
    const res = await fetchApi(url);
    if (!res.ok) throw new Error("HTTP " + res.status + " for " + url);
    const html = await res.text();
    return cheerio.load(html);
  }

  async listFromHome() {
    const $ = await this.load(SITE);
    const result = [];
    const seen = new Set();
    $("a[href]").each(function () {
      const anchor = $(this);
      const path = toSitePath(anchor.attr("href"), SITE);
      if (!path) return;
      const parts = path.split("/").filter(function (part) { return part.length > 0; });
      if (parts.length !== 2 || parts[0] !== "novel") return;
      const normalized = "/novel/" + parts[1];
      if (seen.has(normalized)) return;
      seen.add(normalized);
      const title =
        titleFromLabel(anchor.attr("aria-label")) ||
        titleFromLabel(anchor.attr("title")) ||
        clean(anchor.find("span.truncate, h3, h2, h4").first().text()) ||
        clean(anchor.text()) ||
        parts[1].replace(/-/g, " ");
      result.push({
        name: title || "Untitled",
        path: normalized,
        cover: coverOf($, anchor, SITE)
      });
    });
    return result;
  }

  async loadCatalog() {
    try {
      const res = await fetchApi(SITE + "categories");
      if (res.ok) {
        const html = await res.text();
        const novels = extractAllNovels(html);
        if (Array.isArray(novels) && novels.length) {
          return novels.map(function (n) {
            return {
              name: clean(n.title || ""),
              path: "/novel/" + String(n.slug || ""),
              cover: clean(n.cover_url || ""),
              genres: Array.isArray(n.genres) ? n.genres : [],
              source: String(n.work_type || ""),
              status: String(n.status || ""),
              updated: (n.latest_chapter && n.latest_chapter.created_at) || n.created_at || "",
              created: n.created_at || "",
              views: Number(n.view_count) || 0,
              rating: Number(n.weighted_rating || n.average_rating) || 0,
              author: clean(n.author || "")
            };
          });
        }
      }
    } catch (e) {
      // fall back to the homepage list below
    }
    const list = await this.listFromHome();
    return list.map(function (item) {
      return Object.assign({}, item, {
        genres: [], source: "", status: "", updated: "", created: "",
        views: 0, rating: 0, author: ""
      });
    });
  }

  async popularNovels(page, options) {
    try {
      let list = await this.loadCatalog();
      const filters = (options && options.filters) || {};
      const genre = filters.genre ? String(filters.genre.value || "").trim() : "";
      const source = filters.source ? String(filters.source.value || "").trim() : "";
      const status = filters.status ? String(filters.status.value || "").trim() : "";
      const sort = filters.sort ? String(filters.sort.value || "").trim().toLowerCase() : "";
      if (genre) {
        list = list.filter(function (item) { return item.genres.indexOf(genre) !== -1; });
      }
      if (source) {
        list = list.filter(function (item) { return item.source === source; });
      }
      if (status) {
        list = list.filter(function (item) { return item.status === status; });
      }
      if (sort) {
        list = list.slice().sort(function (a, b) {
          if (sort === "az") return String(a.name).localeCompare(String(b.name), "tr");
          if (sort === "updated") return parseTime(b.updated) - parseTime(a.updated);
          if (sort === "new") return parseTime(b.created) - parseTime(a.created);
          if (sort === "popular") return b.views - a.views;
          if (sort === "rating") return b.rating - a.rating;
          return 0;
        });
      } else if (options && options.showLatestNovels) {
        list = list.slice().sort(function (a, b) {
          return parseTime(b.updated) - parseTime(a.updated);
        });
      }
      return pageSlice(list, page);
    } catch (e) {
      throw new Error("sunlightnovels popularNovels: " + (e && e.message ? e.message : String(e)));
    }
  }

  async searchNovels(searchTerm, page) {
    try {
      const list = await this.loadCatalog();
      const query = normalizeKey(searchTerm);
      const filtered = query
        ? list.filter(function (item) {
            return (
              normalizeKey(item.name).indexOf(query) !== -1 ||
              normalizeKey(item.author).indexOf(query) !== -1
            );
          })
        : list;
      return pageSlice(filtered, page);
    } catch (e) {
      throw new Error("sunlightnovels searchNovels: " + (e && e.message ? e.message : String(e)));
    }
  }

  async parseNovel(path) {
    try {
      const novelPath = String(path == null ? "" : path).trim();
      const url = SITE + novelPath.replace(/^\/+/, "");
      const $ = await this.load(url);

      const title =
        clean($("h1").first().text()) ||
        clean($('meta[property="og:title"]').attr("content") || "") ||
        slugOf(novelPath) ||
        "Untitled";
      const cover = clean($('meta[property="og:image"]').attr("content") || "");
      const description = clean($('meta[name="description"]').attr("content") || "");

      const slug = slugOf(novelPath);
      const chapterPrefix = "/read/" + slug + "/";
      const chapters = [];
      const seen = new Set();
      $("a[href]").each(function () {
        const anchor = $(this);
        const chapterPath = toSitePath(anchor.attr("href"), url);
        if (!chapterPath) return;
        if (chapterPath.indexOf(chapterPrefix) !== 0) return;
        if (!/^\/read\/[^/]+\/bolum-\d+$/.test(chapterPath)) return;
        if (seen.has(chapterPath)) return;
        seen.add(chapterPath);
        const fullText = clean(anchor.text());
        const date = parseDate(fullText);
        let name = fullText
          .replace(/\s+\d{1,2}\s+[A-Za-zÇĞİÖŞÜçğıöşü]{3,4}\s+\d{4}$/, "")
          .trim();
        if (!name) name = "Bölüm " + Math.trunc(chapterNumber(chapterPath));
        chapters.push({
          name: name,
          path: chapterPath,
          number: chapterNumber(chapterPath),
          time: date ? date.ms : 0,
          iso: date ? date.iso : undefined
        });
      });
      chapters.sort(function (a, b) {
        return a.number - b.number || a.time - b.time;
      });

      return {
        path: novelPath,
        name: title,
        cover: cover,
        author: "",
        summary: description,
        genres: "",
        status: "Unknown",
        totalPages: 1,
        chapters: chapters.map(function (chapter) {
          const out = { name: chapter.name, path: chapter.path, chapterNumber: chapter.number };
          if (chapter.iso) out.releaseTime = chapter.iso;
          return out;
        })
      };
    } catch (e) {
      throw new Error("sunlightnovels parseNovel: " + (e && e.message ? e.message : String(e)));
    }
  }

  async parseChapter(chapterPath) {
    try {
      const raw = String(chapterPath == null ? "" : chapterPath);
      const url = /^https?:\/\//i.test(raw) ? raw : SITE + raw.replace(/^\/+/, "");
      const $ = await this.load(url);
      let content = $("#chapter-text-container").first();
      if (!content.length) content = $("div.reader-prose").first();
      if (!content.length) throw new Error("chapter content not found at " + url);
      const out = cleanContent($, content, url, []);
      if (!out) throw new Error("empty chapter content at " + url);
      return out;
    } catch (e) {
      throw new Error("sunlightnovels parseChapter: " + (e && e.message ? e.message : String(e)));
    }
  }

  async parsePage() {
    return { chapters: [] };
  }
}

const PAGE_SIZE = 10;

function pageSlice(items, page) {
  const pageNo = Math.max(1, parseInt(page, 10) || 1);
  const start = (pageNo - 1) * PAGE_SIZE;
  return items.slice(start, start + PAGE_SIZE);
}

function parseTime(value) {
  const ms = Date.parse(String(value || ""));
  return Number.isFinite(ms) ? ms : 0;
}

function extractAllNovels(html) {
  const marker = 'allNovels\\":';
  let i = html.indexOf(marker);
  if (i < 0) return null;
  i += marker.length;
  if (html.charAt(i) !== "[") return null;
  let depth = 0;
  let inStr = false;
  let esc = false;
  let end = -1;
  for (let j = i; j < html.length; j++) {
    const ch = html.charAt(j);
    if (esc) {
      esc = false;
      continue;
    }
    if (ch === "\\") {
      esc = true;
      continue;
    }
    if (ch === '"') {
      inStr = !inStr;
      continue;
    }
    if (inStr) continue;
    if (ch === "[") depth++;
    else if (ch === "]") {
      depth--;
      if (depth === 0) {
        end = j + 1;
        break;
      }
    }
  }
  if (end < 0) return null;
  const raw = html.slice(i, end);
  let jsonText;
  try {
    jsonText = JSON.parse('"' + raw + '"');
  } catch (e) {
    return null;
  }
  try {
    return JSON.parse(jsonText);
  } catch (e) {
    return null;
  }
}

function clean(text) {
  return String(text == null ? "" : text).replace(/\s+/g, " ").trim();
}

function pad2(value) {
  return value < 10 ? "0" + value : String(value);
}

function normalizeKey(value) {
  return String(value == null ? "" : value)
    .toLowerCase()
    .replace(/[^0-9A-Za-zÇĞİÖŞÜçğıöşü]+/g, "");
}

function slugOf(path) {
  const parts = String(path == null ? "" : path).replace(/\/+$/, "").split("/");
  return parts[parts.length - 1] || "";
}

function toSitePath(href, baseUrl) {
  if (!href || !String(href).trim()) return null;
  let url;
  try {
    url = new URL(String(href).trim(), baseUrl || SITE);
  } catch (e) {
    return null;
  }
  if (url.protocol !== "http:" && url.protocol !== "https:") return null;
  const host = url.hostname.toLowerCase().replace(/^www\./, "");
  if (host !== "sunlightnovels.com") return null;
  const rawPath = url.pathname;
  if (!rawPath || rawPath === "/") return null;
  return rawPath;
}

function titleFromLabel(label) {
  const raw = clean(label);
  if (!raw) return "";
  if (raw.endsWith(" sayfasına git")) return raw.slice(0, raw.length - " sayfasına git".length).trim();
  const separator = raw.indexOf(" · ");
  return separator >= 0 ? raw.substring(0, separator).trim() : raw;
}

function coverOf($, anchor, baseUrl) {
  if (!anchor || !anchor.length) return "";
  const img = anchor.find("img").first();
  if (!img.length) return "";
  let src = img.attr("src") || "";
  if (!src.trim()) {
    const srcset = img.attr("srcset") || "";
    src = srcset.split(",")[0].split(" ")[0].trim();
  }
  if (!src.trim()) return "";
  return resolveNovelImageUrl(src.trim(), baseUrl || SITE);
}

function parseDate(text) {
  const match = String(text == null ? "" : text)
    .trim()
    .match(/(\d{1,2})\s+([A-Za-zÇĞİÖŞÜçğıöşü]{3,4})\s+(\d{4})$/);
  if (!match) return null;
  const day = parseInt(match[1], 10);
  const month = MONTHS.indexOf(match[2].toLowerCase().slice(0, 3));
  const year = parseInt(match[3], 10);
  if (month < 0) return null;
  const ms = Date.UTC(year, month, day);
  const check = new Date(ms);
  if (
    !Number.isFinite(ms) ||
    check.getUTCFullYear() !== year ||
    check.getUTCMonth() !== month ||
    check.getUTCDate() !== day
  ) {
    return null;
  }
  return { ms: ms, iso: year + "-" + pad2(month + 1) + "-" + pad2(day) };
}

function chapterNumber(path) {
  const match = String(path == null ? "" : path).match(/bolum-(\d+)/i);
  if (!match) return 0;
  const num = parseFloat(match[1]);
  return Number.isFinite(num) ? num : 0;
}

function resolveNovelImageUrl(raw, baseUrl) {
  let src = String(raw == null ? "" : raw).trim();
  if (!src) return "";
  if (src.indexOf("//") === 0) src = "https:" + src;
  if (src.indexOf("/_next/image") !== -1) {
    const match = src.match(/[?&]url=([^&]+)/);
    if (match) {
      try {
        const decoded = decodeURIComponent(match[1].replace(/\+/g, "%20"));
        if (decoded.trim()) src = decoded;
      } catch (e) {
        // keep the original URL when decoding fails
      }
    }
  }
  const colon = src.indexOf(":");
  const scheme = colon > 0 ? src.substring(0, colon).toLowerCase() : "";
  if (scheme === "http" || scheme === "https" || scheme === "data") return src;
  try {
    return new URL(src, baseUrl).href;
  } catch (e) {
    return src;
  }
}

function cleanContent($, root, baseUrl, extraSelectors) {
  root
    .find(
      "script, style, noscript, iframe, object, embed, form, input, button, ins, " +
        ".adsbygoogle, .sharedaddy, .wp-block-post-navigation-link"
    )
    .remove();
  (extraSelectors || []).forEach(function (selector) {
    root.find(selector).remove();
  });
  root
    .find("p")
    .filter(function () {
      const t = String($(this).text()).trim();
      return /^\[adinserter/i.test(t) && t.endsWith("]");
    })
    .remove();
  root
    .find(".wp-block-columns")
    .filter(function () {
      return String($(this).text()).trim() === "" && $(this).find("img").length === 0;
    })
    .remove();
  root.find("*").each(function () {
    const el = $(this);
    const attribs = this.attribs || {};
    Object.keys(attribs).forEach(function (attr) {
      const low = attr.toLowerCase();
      const value = String(attribs[attr] == null ? "" : attribs[attr]);
      if (
        low.indexOf("on") === 0 ||
        low === "style" ||
        low === "class" ||
        low === "id" ||
        /^\s*javascript:/i.test(value)
      ) {
        el.removeAttr(attr);
      }
    });
  });
  root.find("img").each(function () {
    const img = $(this);
    const srcset = String(img.attr("srcset") || "");
    const candidates = [
      img.attr("data-src"),
      img.attr("data-lazy-src"),
      img.attr("src"),
      srcset.split(",")[0].split(" ")[0].trim()
    ];
    let raw = "";
    for (const candidate of candidates) {
      if (candidate && String(candidate).trim()) {
        raw = String(candidate).trim();
        break;
      }
    }
    const abs = resolveNovelImageUrl(raw, baseUrl);
    if (
      !abs ||
      /^data:image\/svg/i.test(abs) ||
      /sloading\.svg/i.test(abs)
    ) {
      img.remove();
      return;
    }
    img.attr("src", abs);
    ["data-src", "data-lazy-src", "srcset", "sizes", "loading"].forEach(function (attr) {
      img.removeAttr(attr);
    });
    img.attr("referrerpolicy", "no-referrer");
  });
  root
    .find("p")
    .filter(function () {
      const t = String($(this).text()).replace(/\u00a0/g, " ");
      return t.trim() === "" && $(this).find("img").length === 0;
    })
    .remove();
  return String(root.html() || "").trim();
}

exports.default = new SunlightNovels();
