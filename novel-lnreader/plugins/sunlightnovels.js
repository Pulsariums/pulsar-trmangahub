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
    this.version = "1.0.0";
    this.lang = "Türkçe";
    this.icon = "";
    this.imageRequestInit = { headers: { Referer: SITE } };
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

  async popularNovels(page, options) {
    try {
      if (page > 1) return [];
      return await this.listFromHome();
    } catch (e) {
      throw new Error("sunlightnovels popularNovels: " + (e && e.message ? e.message : String(e)));
    }
  }

  async searchNovels(searchTerm, page) {
    if (page > 1) return [];
    try {
      const list = await this.listFromHome();
      const query = normalizeKey(searchTerm);
      if (!query) return list;
      return list.filter(function (item) { return normalizeKey(item.name).indexOf(query) !== -1; });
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
