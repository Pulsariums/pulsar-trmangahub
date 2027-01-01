"use strict";
Object.defineProperty(exports, "__esModule", { value: true });
const cheerio = require("cheerio");
const { fetchApi } = require("@libs/fetch");

const SITE = "https://www.webnoveloku.com/";

class WebnovelOku {
  constructor() {
    this.id = "webnoveloku";
    this.name = "Web Novel Oku";
    this.site = "https://www.webnoveloku.com/";
    this.version = "2.5.2";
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
          { label: "Aksiyon", value: "aksiyon" },
          { label: "Bilim Kurgu", value: "bilim-kurgu" },
          { label: "Doğaüstü", value: "dogaustu" },
          { label: "Dövüş Sanatları", value: "dovus-sanatlari" },
          { label: "Dram", value: "dram" },
          { label: "Ecchi", value: "ecchi" },
          { label: "Fantastik", value: "fantastik" },
          { label: "Fantazi", value: "fantazi" },
          { label: "Gizem", value: "gizem" },
          { label: "Harem", value: "harem" },
          { label: "Komedi", value: "komedi" },
          { label: "Macera", value: "macera" },
          { label: "Manhwa", value: "manhwa" },
          { label: "Romantizm", value: "romantizm" },
          { label: "Sci-fi", value: "sci-fi" },
          { label: "Seinen", value: "seinen" },
          { label: "Tarihi", value: "tarihi" },
          { label: "Xuanhuan", value: "xuanhuan" },
          { label: "Yetişkin", value: "yetiskin" }
        ]
      },
      sort: {
        label: "Sıralama",
        type: "picker",
        value: "",
        options: [
          { label: "Varsayılan", value: "" },
          { label: "A-Z", value: "az" },
          { label: "Z-A", value: "za" }
        ]
      }
    };
  }

  async fetchListing(url) {
    const res = await fetchApi(url);
    if (!res.ok) throw new Error("listing HTTP " + res.status + " for " + url);
    const html = await res.text();
    const $ = cheerio.load(html);
    const result = [];
    const seen = new Set();
    $("a[href]").each(function () {
      const anchor = $(this);
      const path = toSitePath(anchor.attr("href"), url);
      if (!isMangaPath(path) || seen.has(path)) return;
      seen.add(path);
      let block = anchor.closest(".page-item-detail");
      if (!block.length) block = anchor.closest(".c-tabs-item__content");
      if (!block.length) block = anchor;
      const title =
        clean(block.find(".post-title").first().text()) ||
        clean(anchor.attr("title") || "") ||
        clean(block.find("h3, h2").first().text()) ||
        clean(anchor.text()) ||
        slugOf(path);
      result.push({
        name: title || "Untitled",
        path: path,
        cover: coverOf($, block, url)
      });
    });
    return result;
  }

  async popularNovels(page, options) {
    try {
      if (page > 1) return [];
      const filters = (options && options.filters) || {};
      const genre = filters.genre ? String(filters.genre.value || "").trim() : "";
      const sortValue = filters.sort ? String(filters.sort.value || "").toLowerCase() : "";
      const url = genre
        ? SITE + "manga-genre/" + encodeURIComponent(genre) + "/"
        : SITE + "manga/";
      let list = await this.fetchListing(url);
      if (sortValue === "az" || sortValue === "za") {
        const dir = sortValue === "az" ? 1 : -1;
        list = list.slice().sort(function (a, b) {
          return dir * String(a.name).localeCompare(String(b.name), "tr");
        });
      } else if (options && options.showLatestNovels) {
        list = list.slice().reverse();
      }
      return list;
    } catch (e) {
      throw new Error("webnoveloku popularNovels: " + (e && e.message ? e.message : String(e)));
    }
  }

  async searchNovels(searchTerm, page) {
    if (page > 1) return [];
    try {
      const query = String(searchTerm == null ? "" : searchTerm).trim();
      if (!query) return await this.fetchListing(SITE + "manga/");
      const url = SITE + "?s=" + encodeURIComponent(query) + "&post_type=wp-manga";
      const list = await this.fetchListing(url);
      const normQuery = normalizeKey(query);
      if (!normQuery) return list;
      return list.filter(function (item) { return normalizeKey(item.name).indexOf(normQuery) !== -1; });
    } catch (e) {
      throw new Error("webnoveloku searchNovels: " + (e && e.message ? e.message : String(e)));
    }
  }

  async parseNovel(path) {
    try {
      const novelPath = String(path == null ? "" : path).trim().replace(/^\/+/, "");
      const url = SITE + novelPath;
      const res = await fetchApi(url);
      if (!res.ok) throw new Error("detail HTTP " + res.status + " for " + url);
      const html = await res.text();
      const $ = cheerio.load(html);

      const title =
        clean($("div.manga-title h2, div.manga-title h1, h1").first().text()) ||
        clean($('meta[property="og:title"]').attr("content") || "") ||
        slugOf(novelPath) ||
        "Untitled";
      const cover = clean($('meta[property="og:image"]').attr("content") || "");

      let summaryEl = $(".summary_content .post-content").first();
      if (!summaryEl.length) summaryEl = $(".summary_content").first();
      const description = summaryEl.length ? clean(summaryEl.text()).slice(0, 2000) : "";

      const chapters = [];
      const seen = new Set();
      $("li.wp-manga-chapter").each(function () {
        const li = $(this);
        const anchor = li.find("a[href]").first();
        if (!anchor.length) return;
        const chapterPath = toSitePath(anchor.attr("href"), url);
        if (!chapterPath || seen.has(chapterPath)) return;
        seen.add(chapterPath);
        const name = clean(anchor.text()) || slugOf(chapterPath) || chapterPath;
        const date = parseDmy(li.find(".chapter-release-date").first().text());
        chapters.push({
          name: name,
          path: chapterPath,
          number: chapterNumber(name),
          time: date.ms,
          iso: date.iso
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
      throw new Error("webnoveloku parseNovel: " + (e && e.message ? e.message : String(e)));
    }
  }

  async parseChapter(chapterPath) {
    try {
      const url = SITE + String(chapterPath == null ? "" : chapterPath).replace(/^\/+/, "");
      const res = await fetchApi(url);
      if (!res.ok) throw new Error("chapter HTTP " + res.status + " for " + url);
      const html = await res.text();
      const $ = cheerio.load(html);
      const content = $("div.entry-content").first();
      if (!content.length) throw new Error("chapter content not found at " + url);
      const out = cleanContent($, content, url, []);
      if (!out) throw new Error("empty chapter content at " + url);
      return out;
    } catch (e) {
      throw new Error("webnoveloku parseChapter: " + (e && e.message ? e.message : String(e)));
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
  if (host !== "webnoveloku.com") return null;
  const rawPath = url.pathname;
  if (!rawPath || rawPath === "/") return null;
  let path = rawPath.replace(/^\/+/, "");
  if (!path.endsWith("/")) path += "/";
  return path;
}

function isMangaPath(path) {
  if (!path) return false;
  const parts = path.split("/").filter(function (part) { return part.length > 0; });
  return parts.length === 2 && parts[0] === "manga";
}

function coverOf($, block, baseUrl) {
  if (!block || !block.length) return "";
  const img = block.find("img").first();
  if (!img.length) return "";
  let raw = img.attr("src") || "";
  if (!raw.trim()) raw = img.attr("data-src") || "";
  if (!raw.trim()) raw = img.attr("data-lazy-src") || "";
  if (!raw.trim()) return "";
  try {
    return new URL(raw.trim(), baseUrl || SITE).href;
  } catch (e) {
    return raw.trim();
  }
}

function parseDmy(text) {
  const match = String(text == null ? "" : text)
    .trim()
    .match(/(\d{1,2})\/(\d{1,2})\/(\d{4})/);
  if (!match) return { ms: 0, iso: undefined };
  const day = parseInt(match[1], 10);
  const month = parseInt(match[2], 10);
  const year = parseInt(match[3], 10);
  const ms = Date.UTC(year, month - 1, day);
  const check = new Date(ms);
  if (
    !Number.isFinite(ms) ||
    check.getUTCFullYear() !== year ||
    check.getUTCMonth() !== month - 1 ||
    check.getUTCDate() !== day
  ) {
    return { ms: 0, iso: undefined };
  }
  return { ms: ms, iso: year + "-" + pad2(month) + "-" + pad2(day) };
}

function chapterNumber(name) {
  const match = String(name == null ? "" : name).match(/(\d+(?:[.,]\d+)?)/);
  if (!match) return 0;
  const num = parseFloat(match[1].replace(",", "."));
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

exports.default = new WebnovelOku();
