"use strict";
Object.defineProperty(exports, "__esModule", { value: true });
const cheerio = require("cheerio");
const { fetchApi } = require("@libs/fetch");

const BASE = "https://lnmakineceviri.blogspot.com";
const SERIES_LABEL = "Seri";

class LNMakineCeviri {
  constructor() {
    this.id = "lnmakineceviri";
    this.name = "Türkçe Novel Makine Çeviri";
    this.site = "https://lnmakineceviri.blogspot.com/";
    this.version = "1.0.3";
    this.lang = "Türkçe";
    this.icon = "";
    this.filters = {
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

  async loadAll(options) {
    const feed = await fetchFeed(SERIES_LABEL, 1);
    let items = feed.cards
      .filter(function (card) { return card.labels.indexOf(SERIES_LABEL) !== -1; })
      .map(cardToNovel);
    const sortValue =
      options && options.filters && options.filters.sort
        ? String(options.filters.sort.value || "").toLowerCase()
        : "";
    if (sortValue === "az" || sortValue === "za") {
      const dir = sortValue === "az" ? 1 : -1;
      items = items.slice().sort(function (a, b) {
        return dir * String(a.name).localeCompare(String(b.name), "tr");
      });
    } else if (options && options.showLatestNovels) {
      items = items.slice().reverse();
    }
    return items;
  }

  async popularNovels(page, options) {
    try {
      const items = await this.loadAll(options || {});
      return pageSlice(items, page);
    } catch (e) {
      throw new Error("lnmakineceviri popularNovels: " + (e && e.message ? e.message : String(e)));
    }
  }

  async searchNovels(searchTerm, page) {
    try {
      const query = normalizeKey(searchTerm);
      const items = await this.loadAll({});
      const filtered = query
        ? items.filter(function (item) { return normalizeKey(item.name).indexOf(query) !== -1; })
        : items;
      return pageSlice(filtered, page);
    } catch (e) {
      throw new Error("lnmakineceviri searchNovels: " + (e && e.message ? e.message : String(e)));
    }
  }

  async parseNovel(path) {
    try {
      const url = absoluteUrl(path);
      const res = await fetchApi(url);
      if (!res.ok) throw new Error("detail HTTP " + res.status + " for " + url);
      const html = await res.text();
      const $ = cheerio.load(html);

      const title =
        clean($("h1.post-title, h3.post-title, .post-title").first().text()) ||
        clean($('meta[property="og:title"]').attr("content") || "") ||
        String(path);

      let cover = "";
      const coverImg = $("#ceviri1 img").first();
      if (coverImg.length) {
        cover = resolveNovelImageUrl(coverImg.attr("src") || "", url);
      }
      if (!cover) cover = clean($('meta[property="og:image"]').attr("content") || "");

      const summary = clean($("#syn_bod").first().text());

      let author = clean($("#tauther").first().text());
      if (/^n\/a$/i.test(author)) author = "";

      const seriesLabel =
        clean($(".chapter_get").first().attr("data-labelchapter") || "") ||
        seriesTitle(title) ||
        title;

      const feed = await fetchFeed(seriesLabel, 1);
      const chapters = feed.cards
        .filter(function (card) {
          return card.path !== path && card.labels.indexOf(SERIES_LABEL) === -1;
        })
        .map(function (card) {
          return { card: card, time: parseMillis(card.published), num: chapterNumberOf(card.name) };
        })
        .sort(function (a, b) {
          return a.time - b.time || a.num - b.num;
        })
        .map(function (entry) {
          const chapter = { name: entry.card.name, path: entry.card.path };
          if (entry.card.published) chapter.releaseTime = entry.card.published;
          return chapter;
        });

      return {
        path: path,
        name: seriesTitle(title) || "Untitled",
        cover: cover,
        author: author,
        summary: summary,
        genres: "",
        status: "Unknown",
        totalPages: 1,
        chapters: chapters
      };
    } catch (e) {
      throw new Error("lnmakineceviri parseNovel: " + (e && e.message ? e.message : String(e)));
    }
  }

  async parseChapter(chapterPath) {
    try {
      const url = absoluteUrl(chapterPath);
      const res = await fetchApi(url);
      if (!res.ok) throw new Error("chapter HTTP " + res.status + " for " + url);
      const html = await res.text();
      const $ = cheerio.load(html);

      let content = $("#ceviri").first();
      if (!content.length) content = $(".post-body").first();
      if (!content.length) throw new Error("chapter content not found at " + url);

      const out = cleanContent($, content, url, ["a[name=more]", ".post-share-buttons"]);
      if (!out) throw new Error("empty chapter content at " + url);
      return out;
    } catch (e) {
      throw new Error("lnmakineceviri parseChapter: " + (e && e.message ? e.message : String(e)));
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

function normalizeKey(value) {
  return String(value == null ? "" : value)
    .toLowerCase()
    .replace(/[^0-9A-Za-zÇĞİÖŞÜçğıöşü]+/g, "");
}

function seriesTitle(title) {
  return String(title == null ? "" : title)
    .replace(/\s*[-–]\s*Tan[ıi]t[ıi]m\s*$/i, "")
    .trim();
}

function absoluteUrl(path) {
  const raw = String(path == null ? "" : path).trim();
  if (/^https?:\/\//i.test(raw)) return raw;
  if (raw.charAt(0) === "/") return BASE + raw;
  return BASE + "/" + raw;
}

function feedUrl(label, startIndex) {
  return (
    BASE +
    "/feeds/posts/default/-/" +
    encodeURIComponent(label) +
    "?alt=json&max-results=150&start-index=" +
    startIndex
  );
}

async function fetchFeed(label, startIndex) {
  const res = await fetchApi(feedUrl(label, startIndex));
  if (!res.ok) throw new Error("Blogger feed HTTP " + res.status);
  const text = await res.text();
  let data;
  try {
    data = JSON.parse(text);
  } catch (e) {
    throw new Error("Blogger feed is not valid JSON");
  }
  const feed = data && data.feed;
  if (!feed) return { cards: [], total: 0 };
  const totalField = feed["openSearch$totalResults"];
  const total = totalField && totalField["$t"] ? parseInt(totalField["$t"], 10) || 0 : 0;
  const rawEntries = feed.entry;
  const entries = Array.isArray(rawEntries) ? rawEntries : rawEntries ? [rawEntries] : [];
  const cards = [];
  for (const entry of entries) {
    if (!entry) continue;
    const title = clean(entry.title && entry.title["$t"]);
    if (!title) continue;
    const rawLinks = entry.link;
    const links = Array.isArray(rawLinks) ? rawLinks : rawLinks ? [rawLinks] : [];
    let href = "";
    for (const link of links) {
      if (link && link.rel === "alternate" && link.href) {
        href = link.href;
        break;
      }
    }
    if (!href) continue;
    let pagePath = "";
    try {
      pagePath = new URL(href).pathname;
    } catch (e) {
      continue;
    }
    if (!pagePath || pagePath === "/") continue;
    const thumbnail = entry["media$thumbnail"];
    let cover = "";
    if (thumbnail && thumbnail.url && thumbnail.url.indexOf("U2hvZWJveA") === -1) {
      cover = String(thumbnail.url).replace("/s72-c/", "/s1600/");
    }
    const rawCategories = entry.category;
    const categories = Array.isArray(rawCategories) ? rawCategories : rawCategories ? [rawCategories] : [];
    const labels = categories
      .map(function (category) { return category && category.term ? String(category.term) : ""; })
      .filter(function (term) { return term.length > 0; });
    const published = entry.published && entry.published["$t"] ? String(entry.published["$t"]) : undefined;
    cards.push({
      name: title,
      path: pagePath,
      href: href,
      cover: cover,
      published: published,
      labels: labels
    });
  }
  return { cards: cards, total: total };
}

function cardToNovel(card) {
  return {
    name: seriesTitle(card.name) || "Untitled",
    path: card.path,
    cover: card.cover || ""
  };
}

function parseMillis(value) {
  if (!value) return 0;
  const time = Date.parse(value);
  return Number.isFinite(time) ? time : 0;
}

function chapterNumberOf(title) {
  const match = String(title == null ? "" : title).match(
    /(?:B[öo]l[üu]m|Fas[ıi]l|Chapter|Ch\.?)\s*(\d+(?:\.\d+)?)/i
  );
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

exports.default = new LNMakineCeviri();
