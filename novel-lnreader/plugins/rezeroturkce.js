"use strict";
Object.defineProperty(exports, "__esModule", { value: true });
const cheerio = require("cheerio");
const { fetchApi } = require("@libs/fetch");

const SITE = "https://www.rezeroturkce.com/";
const DIZIN_URL = "https://www.rezeroturkce.com/wp-content/uploads/rezero-ara/dizin.json";
const STORY_SECTIONS = ["ana-hikaye", "if-hikayeleri", "ex-romanlari", "yan-hikayeler"];
const CHALLENGE_TITLES = [
  "bot verification",
  "you are being redirected...",
  "just a moment...",
  "bir dakika lütfen...",
  "redirecting..."
];
const MONTHS = [
  "ocak", "şubat", "mart", "nisan", "mayıs", "haziran",
  "temmuz", "ağustos", "eylül", "ekim", "kasım", "aralık"
];

class ReZeroTurkce {
  constructor() {
    this.id = "rezeroturkce";
    this.name = "Re:Zero Türkçe";
    this.site = "https://www.rezeroturkce.com/";
    this.version = "1.0.3";
    this.lang = "Türkçe";
    this.icon = "";
    this.imageRequestInit = { headers: { Referer: SITE } };
    this.filters = {
      section: {
        label: "Bölüm Grubu",
        type: "picker",
        value: "",
        options: [
          { label: "Tümü", value: "" },
          { label: "Ana Hikâye", value: "ana-hikaye" },
          { label: "IF Hikâyeleri", value: "if-hikayeleri" },
          { label: "EX Romanları", value: "ex-romanlari" },
          { label: "Yan Hikâyeler", value: "yan-hikayeler" }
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

  async getCheerio(url) {
    const res = await fetchApi(url);
    const text = await res.text();
    const titleMatch = text.match(/<title[^>]*>([^<]*)<\/title>/i);
    if (titleMatch) {
      const pageTitle = clean(titleMatch[1]).toLowerCase();
      if (CHALLENGE_TITLES.indexOf(pageTitle) !== -1) {
        throw new Error("Captcha error, please open in webview");
      }
    }
    if (!res.ok) throw new Error("HTTP " + res.status + " for " + url);
    return cheerio.load(text);
  }

  parseSection($, section, baseUrl, out, seen) {
    if (section === "yan-hikayeler") {
      const path = "yan-hikayeler/";
      if (!seen.has(path)) {
        seen.add(path);
        const title = clean($("main h1, h1").first().text()) || "Yan Hikâyeler";
        const cover = clean($('meta[property="og:image"]').attr("content") || "");
        out.push({ name: title, path: path, cover: cover });
      }
      return;
    }
    const self = this;
    $("article").each(function () {
      const article = $(this);
      let chosen = null;
      article.find("a[href]").each(function () {
        if (chosen) return;
        const candidate = toSitePath($(this).attr("href"), baseUrl);
        if (isStoryPath(candidate)) chosen = { anchor: $(this), path: candidate };
      });
      if (!chosen) return;
      if (seen.has(chosen.path)) return;
      seen.add(chosen.path);
      const title =
        clean(article.find("h2, h3, .wp-block-post-title").first().text()) ||
        clean(chosen.anchor.text()) ||
        slugOf(chosen.path);
      out.push({
        name: title || "Untitled",
        path: chosen.path,
        cover: coverOf($, article, baseUrl)
      });
    });
    $("a[href]").each(function () {
      const anchor = $(this);
      const path = toSitePath(anchor.attr("href"), baseUrl);
      if (!isStoryPath(path) || seen.has(path)) return;
      seen.add(path);
      let block = anchor.closest("article");
      if (!block.length) block = anchor.closest(".wp-block-columns");
      if (!block.length) block = anchor;
      const title =
        clean(block.find("h2, h3, .wp-block-post-title").first().text()) ||
        clean(anchor.text()) ||
        slugOf(path);
      out.push({
        name: title || "Untitled",
        path: path,
        cover: coverOf($, block, baseUrl)
      });
    });
  }

  async popularNovels(page, options) {
    try {
      if (page > 1) return [];
      const filters = (options && options.filters) || {};
      const selectedSection = filters.section
        ? String(filters.section.value || "").trim()
        : "";
      const sortValue = filters.sort
        ? String(filters.sort.value || "").toLowerCase()
        : "";
      const out = [];
      const seen = new Set();
      const sections =
        selectedSection && STORY_SECTIONS.indexOf(selectedSection) !== -1
          ? [selectedSection]
          : STORY_SECTIONS;
      for (const section of sections) {
        const url = SITE + section + "/";
        const $ = await this.getCheerio(url);
        this.parseSection($, section, url, out, seen);
      }

      let indexedPaths = [];
      try {
        const indexRes = await fetchApi(DIZIN_URL);
        if (indexRes.ok) {
          const root = JSON.parse(await indexRes.text());
          indexedPaths = (Array.isArray(root && root.b) ? root.b : [])
            .filter(function (item) { return Array.isArray(item) && item[7]; })
            .map(function (item) {
              let p = String(item[7]).trim().replace(/^\/+/, "");
              if (p && !p.endsWith("/")) p += "/";
              return p;
            });
        }
      } catch (e) {
        indexedPaths = [];
      }

      const hasIndexedChapter = function (path) {
        return indexedPaths.some(function (p) {
          return p !== path && p.indexOf(path) === 0;
        });
      };

      let items = out.filter(function (item) {
        if (
          (item.path.indexOf("ana-hikaye/") === 0 ||
            item.path.indexOf("if-hikayeleri/") === 0) &&
          indexedPaths.length &&
          !hasIndexedChapter(item.path)
        ) {
          return false;
        }
        return !out.some(function (other) {
          return other.path !== item.path && item.path.indexOf(other.path.replace(/\/+$/, "") + "-") === 0;
        });
      });
      if (selectedSection) {
        items = items.filter(function (item) {
          return item.path === selectedSection + "/" || item.path.indexOf(selectedSection + "/") === 0;
        });
      }
      if (sortValue === "az" || sortValue === "za") {
        const dir = sortValue === "az" ? 1 : -1;
        items = items.slice().sort(function (a, b) {
          return dir * String(a.name).localeCompare(String(b.name), "tr");
        });
      } else if (options && options.showLatestNovels) {
        items = items.slice().reverse();
      }
      return items;
    } catch (e) {
      throw new Error("rezeroturkce popularNovels: " + (e && e.message ? e.message : String(e)));
    }
  }

  async searchNovels(searchTerm, page) {
    try {
      const query = normalizeKey(searchTerm);
      const list = await this.popularNovels(1, {});
      const filtered = query
        ? list.filter(function (item) { return normalizeKey(item.name).indexOf(query) !== -1; })
        : list;
      return pageSlice(filtered, page);
    } catch (e) {
      throw new Error("rezeroturkce searchNovels: " + (e && e.message ? e.message : String(e)));
    }
  }

  async parseNovel(path) {
    try {
      const novelPath = normalizeNovelPath(path);
      const url = SITE + novelPath;
      const $ = await this.getCheerio(url);
      let article = $("main article").first();
      if (!article.length) article = $("article").first();
      if (!article.length) article = $("body");

      const title =
        clean($("main h1, h1").first().text()) ||
        slugOf(novelPath) ||
        "Untitled";
      const cover = clean($('meta[property="og:image"]').attr("content") || "");
      const siblingPrefix = novelPath.replace(/\/+$/, "") + "-";

      const dates = {};
      article.find("tr").each(function () {
        const row = $(this);
        const anchor = row.find("a[href]").first();
        if (!anchor.length) return;
        const chapterPath = toSitePath(anchor.attr("href"), url);
        if (!chapterPath) return;
        const date = parseDate(row.find("td").last().text());
        if (date) dates[chapterPath] = date;
      });

      let chapters = [];
      const seen = new Set();
      article.find("a[href]").each(function () {
        const anchor = $(this);
        const chapterPath = toSitePath(anchor.attr("href"), url);
        if (!chapterPath) return;
        if (chapterPath === novelPath || chapterPath.indexOf("/feed/") !== -1) return;
        if (
          chapterPath.indexOf(novelPath) !== 0 &&
          chapterPath.indexOf(siblingPrefix) !== 0
        ) {
          return;
        }
        if (seen.has(chapterPath)) return;
        const li = anchor.closest("li");
        let name;
        if (li.length && li.find("a[href]").length > 1) {
          const anchors = li.find("a[href]");
          if (anchors.last().get(0) !== anchor.get(0)) return;
          name = clean(li.text());
        } else {
          name = clean(anchor.text()).replace(/:$/, "");
        }
        if (!name) name = slugOf(chapterPath) || chapterPath;
        seen.add(chapterPath);
        const chapter = { name: name, path: chapterPath };
        if (dates[chapterPath]) chapter.releaseTime = dates[chapterPath];
        chapters.push(chapter);
      });

      let indexUrl = $("[data-dizin]").first().attr("data-dizin");
      if (indexUrl && indexUrl.trim()) {
        indexUrl = indexUrl.trim();
        if (!/^https?:\/\//i.test(indexUrl)) {
          indexUrl = SITE + indexUrl.replace(/^\/+/, "");
        }
      } else {
        indexUrl = DIZIN_URL;
      }
      try {
        const indexRes = await fetchApi(indexUrl);
        if (indexRes.ok) {
          const indexText = await indexRes.text();
          const root = JSON.parse(indexText);
          const entries = Array.isArray(root && root.b) ? root.b : [];
          const indexed = [];
          for (const item of entries) {
            if (!Array.isArray(item)) continue;
            const rawPath = String(item[7] == null ? "" : item[7]).trim();
            if (!rawPath) continue;
            let chapterPath = rawPath.replace(/^\/+/, "");
            if (!chapterPath.endsWith("/")) chapterPath += "/";
            if (chapterPath === novelPath || chapterPath.indexOf("/feed/") !== -1) continue;
            if (
              chapterPath.indexOf(novelPath) !== 0 &&
              chapterPath.indexOf(siblingPrefix) !== 0
            ) {
              continue;
            }
            const baseTitle = String(item[4] == null ? "" : item[4]).trim();
            const subTitle = String(item[5] == null ? "" : item[5]).trim();
            let name;
            if (!baseTitle) {
              name = subTitle || slugOf(chapterPath) || chapterPath;
            } else if (!subTitle) {
              name = baseTitle;
            } else {
              name = baseTitle + " – " + subTitle;
            }
            const rawNumber = String(item[3] == null ? "" : item[3]).trim();
            const parsedNumber = parseFloat(rawNumber);
            const number = Number.isFinite(parsedNumber) ? parsedNumber : chapterNumber(name);
            indexed.push({ name: name, path: chapterPath, chapterNumber: number });
          }
          if (indexed.length) {
            chapters = indexed;
          }
        }
      } catch (e) {
        // index is optional; DOM links remain the fallback
      }

      if (!chapters.length) {
        const entry = $("article.entry-content, .entry-content").first();
        if (entry.length && clean(entry.text()).length > 200) {
          chapters = [{ name: title, path: novelPath }];
        }
      }

      const summaryParts = [];
      article.find("h2, p").each(function () {
        const t = clean($(this).text());
        if (t && normalizeKey(t).indexOf("bolumler") !== 0) summaryParts.push(t);
      });
      const summary = summaryParts.slice(0, 8).join("\n\n");

      return {
        path: novelPath,
        name: title,
        cover: cover,
        author: "",
        summary: summary,
        genres: "",
        status: "Unknown",
        totalPages: 1,
        chapters: chapters.map(function (chapter) {
          const out = { name: chapter.name, path: chapter.path };
          if (chapter.releaseTime) out.releaseTime = chapter.releaseTime;
          if (typeof chapter.chapterNumber === "number" && Number.isFinite(chapter.chapterNumber)) {
            out.chapterNumber = chapter.chapterNumber;
          }
          return out;
        })
      };
    } catch (e) {
      throw new Error("rezeroturkce parseNovel: " + (e && e.message ? e.message : String(e)));
    }
  }

  async parseChapter(chapterPath) {
    try {
      const url = SITE + String(chapterPath == null ? "" : chapterPath).replace(/^\/+/, "");
      const $ = await this.getCheerio(url);
      let content = $("article.entry-content").first();
      if (!content.length) content = $(".entry-content").first();
      if (!content.length) content = $("article").first();
      if (!content.length) throw new Error("chapter content not found at " + url);
      const out = cleanContent($, content, url, [".wp-block-buttons"]);
      if (!out) throw new Error("empty chapter content at " + url);
      return out;
    } catch (e) {
      throw new Error("rezeroturkce parseChapter: " + (e && e.message ? e.message : String(e)));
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

function normalizeNovelPath(path) {
  let value = String(path == null ? "" : path).trim().replace(/^\/+/, "");
  if (!value.endsWith("/")) value += "/";
  return value;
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
  if (host !== "rezeroturkce.com") return null;
  const rawPath = url.pathname;
  if (!rawPath || rawPath === "/") return null;
  let path = rawPath.replace(/^\/+/, "");
  if (!path.endsWith("/")) path += "/";
  return path;
}

function isStoryPath(path) {
  if (!path) return false;
  const parts = path.split("/").filter(function (part) { return part.length > 0; });
  return parts.length === 2 && STORY_SECTIONS.indexOf(parts[0]) !== -1;
}

function coverOf($, block, baseUrl) {
  if (!block || !block.length) return "";
  const img = block.find("img").first();
  if (!img.length) return "";
  let raw = img.attr("src") || "";
  if (!raw.trim()) raw = img.attr("data-src") || "";
  if (!raw.trim()) raw = img.attr("data-lazy-src") || "";
  if (!raw.trim()) return "";
  let absolute;
  try {
    absolute = new URL(raw.trim(), baseUrl || SITE).href;
  } catch (e) {
    absolute = raw.trim();
  }
  return absolute.replace("https://rezeroturkce.com/", "https://www.rezeroturkce.com/");
}

function parseDate(text) {
  const match = String(text == null ? "" : text)
    .trim()
    .match(/^(\d{1,2})\s+(\S+)\s+(\d{4})$/);
  if (!match) return undefined;
  const month = MONTHS.indexOf(match[2].toLowerCase());
  if (month < 0) return undefined;
  return match[3] + "-" + pad2(month + 1) + "-" + pad2(parseInt(match[1], 10));
}

function chapterNumber(name) {
  const match = String(name == null ? "" : name).match(
    /(?:B[öo]l[üu]m|K[ıi]s[ıi]m|Ek|Chapter)\s*(\d+(?:[.,]\d+)?)/i
  );
  if (!match) return 0;
  const num = parseFloat(match[1].replace(",", "."));
  return Number.isFinite(num) ? num : 0;
}

function resolveNovelImageUrl(raw, baseUrl) {
  let src = String(raw == null ? "" : raw).trim();
  if (!src) return "";
  if (src.indexOf("//") === 0) src = "https:" + src;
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

exports.default = new ReZeroTurkce();
