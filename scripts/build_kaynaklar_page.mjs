#!/usr/bin/env node
// Pulsar Manga Hub — v3 kaynak dizini (Pulsar Dark).
// Girdi: manga/v3/source_map.json (kök düz nesne; gerekirse .sources)
// Çıktı: site/kaynaklar.html + site/kaynaklar.json
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const SRC_FILE = path.join(ROOT, 'manga', 'v3', 'source_map.json');
const OUT_DIR = path.join(ROOT, 'site');
const OUT_HTML = path.join(OUT_DIR, 'kaynaklar.html');
const OUT_JSON = path.join(OUT_DIR, 'kaynaklar.json');

const LANG_NAMES = {
  all: 'Çok dilli',
  ar: 'Arapça',
  de: 'Almanca',
  en: 'İngilizce',
  es: 'İspanyolca',
  fr: 'Fransızca',
  id: 'Endonezce',
  it: 'İtalyanca',
  ja: 'Japonca',
  ko: 'Korece',
  pl: 'Lehçe',
  pt: 'Portekizce',
  ru: 'Rusça',
  th: 'Tayca',
  tr: 'Türkçe',
  uk: 'Ukraynaca',
  vi: 'Vietnamca',
  zh: 'Çince',
};

function fail(message) {
  console.error(`build_kaynaklar_page: ${message}`);
  process.exit(1);
}

function readJson(file) {
  try {
    return JSON.parse(fs.readFileSync(file, 'utf8'));
  } catch (error) {
    fail(`${path.relative(ROOT, file)} okunamadı: ${error.message}`);
  }
}

function esc(value) {
  return String(value ?? '').replace(/[&<>"']/g, (c) => ({
    '&': '&amp;',
    '<': '&lt;',
    '>': '&gt;',
    '"': '&quot;',
    "'": '&#39;',
  }[c]));
}

function normalize(raw) {
  if (Array.isArray(raw)) {
    return raw.map((item) => ({
      id: String(item?.id ?? item?.source_key ?? ''),
      name: String(item?.name ?? item?.id ?? ''),
      lang: String(item?.lang ?? '').toLowerCase(),
      baseUrl: String(item?.baseUrl ?? item?.base_url ?? ''),
    }));
  }
  if (!raw || typeof raw !== 'object') {
    fail('source_map.json nesne değil');
  }
  if (raw.sources && typeof raw.sources === 'object' && !Array.isArray(raw.sources)) {
    return normalize(raw.sources);
  }
  return Object.entries(raw).map(([id, value]) => ({
    id,
    name: String(value?.name ?? id),
    lang: String(value?.lang ?? '').toLowerCase(),
    baseUrl: String(value?.baseUrl ?? value?.base_url ?? ''),
  }));
}

const entries = normalize(readJson(SRC_FILE))
  .filter((item) => item.id)
  .sort((a, b) => a.name.localeCompare(b.name, 'tr'));

if (entries.length === 0) {
  fail('kaynak kaydı bulunamadı');
}

const total = entries.length;
const languages = [...new Set(entries.map((item) => item.lang).filter(Boolean))]
  .sort((a, b) => a.localeCompare(b, 'tr'));

const langMap = {};
for (const code of languages) langMap[code] = LANG_NAMES[code] || code.toUpperCase();

const dataJson = JSON.stringify(entries)
  .replace(/</g, '\\u003c')
  .replace(/\u2028/g, '\\u2028')
  .replace(/\u2029/g, '\\u2029');

const html = `<!doctype html>
<html lang="tr">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<meta name="color-scheme" content="dark">
<meta name="theme-color" content="#0b0f14">
<title>Kaynaklar · Pulsar Manga Hub</title>
<meta name="description" content="Pulsar Manga Hub v3 kaynak dizini: ${total} kayıt, ${languages.length} dil. Ada, alan adına veya kimliğe göre ara; dile göre filtrele.">
<link rel="icon" href="data:image/svg+xml,%3Csvg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 24 24'%3E%3Crect width='24' height='24' rx='6' fill='%230b0f14'/%3E%3Cpath d='M4 12h3l2-5 4 10 2-5h5' fill='none' stroke='%234d9dff' stroke-width='2' stroke-linecap='round' stroke-linejoin='round'/%3E%3C/svg%3E">
<style>
  :root {
    --bg: #0b0f14;
    --bg-2: #0e141b;
    --card: #111922;
    --card-2: #15202b;
    --line: #1f2c3a;
    --line-2: #2c3d4f;
    --fg: #e8eff7;
    --fg-2: #c4d1df;
    --mut: #90a1b3;
    --acc: #4d9dff;
    --acc-2: #7cb7ff;
    --acc-soft: rgba(77, 157, 255, 0.12);
    --acc-line: rgba(77, 157, 255, 0.4);
    --shadow: 0 1px 0 rgba(255, 255, 255, 0.03), 0 10px 30px rgba(0, 0, 0, 0.32);
    --font: -apple-system, BlinkMacSystemFont, "Segoe UI", system-ui, Roboto, "Helvetica Neue", Arial, sans-serif;
    --mono: ui-monospace, SFMono-Regular, "SF Mono", Menlo, Consolas, "Liberation Mono", monospace;
  }
  *, *::before, *::after { box-sizing: border-box; }
  body {
    margin: 0;
    background:
      radial-gradient(1100px 460px at 50% -12%, rgba(77, 157, 255, 0.1), transparent 70%),
      var(--bg);
    color: var(--fg);
    font-family: var(--font);
    font-size: 16px;
    line-height: 1.55;
    -webkit-font-smoothing: antialiased;
    text-rendering: optimizeLegibility;
  }
  a { color: var(--acc-2); text-decoration: none; }
  a:hover { text-decoration: underline; }
  svg { display: block; }
  button, input, select { font: inherit; }
  .wrap { width: 100%; max-width: 1120px; margin: 0 auto; padding: 0 20px; }
  .mono { font-family: var(--mono); }
  .faint { color: var(--mut); }
  .sr-only {
    position: absolute; width: 1px; height: 1px; padding: 0; margin: -1px;
    overflow: hidden; clip: rect(0 0 0 0); white-space: nowrap; border: 0;
  }
  .skip {
    position: absolute; left: 12px; top: -56px; z-index: 30;
    background: var(--acc); color: #04121f; padding: 10px 14px;
    border-radius: 10px; font-weight: 700;
  }
  .skip:focus { top: 12px; text-decoration: none; }
  :focus-visible { outline: 2px solid var(--acc-2); outline-offset: 2px; }

  .topbar {
    position: sticky; top: 0; z-index: 10;
    background: rgba(11, 15, 20, 0.82);
    backdrop-filter: blur(12px);
    border-bottom: 1px solid var(--line);
  }
  .topbar-in { display: flex; align-items: center; justify-content: space-between; gap: 12px; min-height: 64px; }
  .brand { display: flex; align-items: center; gap: 10px; color: var(--fg); font-weight: 700; letter-spacing: -0.01em; }
  .brand:hover { text-decoration: none; }
  .brand-mark {
    width: 34px; height: 34px; flex: none; display: grid; place-items: center;
    border-radius: 10px; color: var(--acc-2);
    background: var(--acc-soft); border: 1px solid var(--acc-line);
  }
  .brand-mark svg { width: 19px; height: 19px; }
  .brand-name { font-size: 0.98rem; white-space: nowrap; }
  .brand-name b { font-weight: 800; }
  .btn {
    display: inline-flex; align-items: center; justify-content: center; gap: 8px;
    min-height: 40px; padding: 9px 14px; border-radius: 12px;
    border: 1px solid transparent; background: transparent; color: var(--fg);
    font-size: 0.88rem; font-weight: 600; line-height: 1; cursor: pointer;
    text-decoration: none; white-space: nowrap;
    transition: background 0.15s ease, border-color 0.15s ease, color 0.15s ease;
  }
  .btn:hover { text-decoration: none; }
  .btn svg { width: 16px; height: 16px; flex: none; }
  .btn-ghost { background: var(--card); border-color: var(--line); color: var(--fg-2); }
  .btn-ghost:hover { background: var(--card-2); border-color: var(--line-2); color: var(--fg); }

  .page-head { padding-top: clamp(30px, 5vw, 48px); }
  .eyebrow {
    display: inline-flex; align-items: center; gap: 8px;
    margin: 0 0 12px; font-size: 0.72rem; font-weight: 700;
    letter-spacing: 0.13em; text-transform: uppercase; color: var(--acc-2);
  }
  .dot { width: 6px; height: 6px; border-radius: 50%; background: var(--acc); box-shadow: 0 0 0 4px var(--acc-soft); }
  h1 { margin: 0 0 8px; font-size: clamp(2rem, 5.5vw, 3rem); line-height: 1.06; letter-spacing: -0.03em; font-weight: 800; }
  .lede { margin: 0 0 6px; color: var(--fg-2); font-size: clamp(0.98rem, 2.2vw, 1.1rem); font-weight: 500; font-variant-numeric: tabular-nums; }
  .sub { margin: 0; max-width: 68ch; color: var(--mut); font-size: 0.9rem; }

  .toolbar {
    display: grid; grid-template-columns: minmax(0, 1fr) 250px auto;
    gap: 10px; align-items: stretch;
    margin: 22px 0 10px;
  }
  .field { position: relative; display: flex; align-items: center; min-width: 0; }
  .field > svg {
    position: absolute; left: 13px; width: 16px; height: 16px;
    color: var(--mut); pointer-events: none;
  }
  .field input {
    width: 100%; min-height: 44px; padding: 10px 13px 10px 37px;
    border-radius: 12px; border: 1px solid var(--line);
    background: var(--card); color: var(--fg); font-size: 0.92rem;
  }
  .field input::placeholder { color: var(--mut); }
  .field input:hover { border-color: var(--line-2); }
  .field input:focus { outline: none; border-color: var(--acc); box-shadow: 0 0 0 3px var(--acc-soft); }
  .select { position: relative; }
  .select select {
    width: 100%; min-height: 44px; padding: 10px 38px 10px 13px;
    border-radius: 12px; border: 1px solid var(--line);
    background: var(--card); color: var(--fg); font-size: 0.89rem;
    appearance: none; -webkit-appearance: none;
  }
  .select select:hover { border-color: var(--line-2); }
  .select select:focus { outline: none; border-color: var(--acc); box-shadow: 0 0 0 3px var(--acc-soft); }
  .select::after {
    content: ""; position: absolute; right: 16px; top: 50%;
    width: 7px; height: 7px; pointer-events: none;
    border-right: 2px solid var(--mut); border-bottom: 2px solid var(--mut);
    transform: translateY(-70%) rotate(45deg);
  }
  #temizle { align-self: stretch; }
  #temizle[hidden] { display: none; }

  .meta-row { display: flex; flex-wrap: wrap; justify-content: space-between; gap: 8px 16px; margin: 0 0 12px; }
  .sayac { margin: 0; color: var(--fg-2); font-size: 0.84rem; font-variant-numeric: tabular-nums; }
  .sayac-note { margin: 0; color: var(--mut); font-size: 0.78rem; }

  .tablecard {
    background: var(--card); border: 1px solid var(--line);
    border-radius: 16px; overflow: hidden; box-shadow: var(--shadow);
  }
  table { width: 100%; min-width: 680px; border-collapse: collapse; font-size: 0.88rem; }
  caption { text-align: left; }
  thead th {
    padding: 11px 14px; text-align: left;
    background: var(--bg-2); border-bottom: 1px solid var(--line);
    color: var(--mut); font-size: 0.68rem; font-weight: 700;
    letter-spacing: 0.08em; text-transform: uppercase;
  }
  thead th:nth-child(2) { width: 78px; }
  tbody td { padding: 11px 14px; border-bottom: 1px solid var(--line); vertical-align: top; }
  tbody tr:last-child td { border-bottom: 0; }
  tbody tr:hover { background: rgba(77, 157, 255, 0.045); }
  td:nth-child(1) { font-weight: 600; }
  .tag {
    display: inline-block; justify-self: start; padding: 2px 8px; border-radius: 999px;
    background: var(--acc-soft); border: 1px solid var(--acc-line);
    color: var(--acc-2); font-size: 0.65rem; font-weight: 800; letter-spacing: 0.05em;
  }
  .cell-url a, .cell-url span { font-family: var(--mono); font-size: 0.76rem; overflow-wrap: anywhere; word-break: break-all; }
  .cell-id code { font-family: var(--mono); font-size: 0.74rem; color: var(--fg-2); overflow-wrap: anywhere; word-break: break-all; }

  .empty { margin: 0; padding: 26px 16px; text-align: center; color: var(--mut); font-size: 0.9rem; }
  .empty[hidden] { display: none; }

  .footer { margin-top: 34px; padding-top: 18px; padding-bottom: 40px; border-top: 1px solid var(--line); }
  .footer p { margin: 0 0 6px; color: var(--mut); font-size: 0.78rem; }
  .footer p:last-child { margin-bottom: 0; }

  @media (max-width: 820px) {
    .toolbar { grid-template-columns: minmax(0, 1fr) 220px; }
    #temizle { grid-column: 1 / -1; min-height: 38px; }
  }
  @media (max-width: 760px) {
    .tablecard { background: transparent; border: 0; border-radius: 0; overflow: visible; box-shadow: none; }
    table { min-width: 0; display: block; font-size: 0.9rem; }
    thead { display: none; }
    tbody { display: flex; flex-direction: column; gap: 10px; padding: 0 0 4px; }
    tbody tr {
      display: flex; flex-direction: column; gap: 7px;
      padding: 13px 14px; background: var(--card);
      border: 1px solid var(--line); border-radius: 12px;
    }
    tbody tr:hover { background: var(--card); }
    tbody td { display: grid; grid-template-columns: 76px minmax(0, 1fr); gap: 10px; padding: 0; border: 0; }
    tbody td::before {
      content: attr(data-label); color: var(--mut);
      font-size: 0.64rem; font-weight: 700; letter-spacing: 0.08em;
      text-transform: uppercase; padding-top: 2px;
    }
    tbody td[data-label="Ad"] { display: block; font-size: 1rem; font-weight: 700; }
    tbody td[data-label="Ad"]::before { display: none; }
    tbody td[data-label="Dil"] { align-items: center; }
    .cell-url a, .cell-url span { font-size: 0.78rem; }
    .cell-id code { font-size: 0.75rem; }
    .empty { border: 1px solid var(--line); border-radius: 12px; background: var(--card); margin-top: 10px; }
  }
  @media (max-width: 560px) {
    .wrap { padding: 0 16px; }
    .topbar-in { min-height: 60px; }
    .brand-name { font-size: 0.92rem; }
    .toolbar { grid-template-columns: 1fr; }
    #temizle { grid-column: auto; }
    .sayac-note { display: none; }
    .footer { margin-top: 26px; }
  }
  @media (max-width: 380px) {
    .hide-xs { display: none; }
  }
  @media (prefers-reduced-motion: reduce) {
    *, *::before, *::after { animation: none !important; transition: none !important; }
  }
</style>
</head>
<body>
<a class="skip" href="#icerik">İçeriğe geç</a>

<header class="topbar">
  <div class="wrap topbar-in">
    <a class="brand" href="index.html" aria-label="Pulsar Manga Hub ana sayfa">
      <span class="brand-mark" aria-hidden="true">
        <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M2 12h4l2.5-6 4 12 2.5-6H22"></path></svg>
      </span>
      <span class="brand-name">Pulsar <b class="hide-xs">Manga Hub</b></span>
    </a>
    <a class="btn btn-ghost" href="index.html">
      <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M19 12H5M11 18l-6-6 6-6"></path></svg>
      <span>Panoya dön</span>
    </a>
  </div>
</header>

<main id="icerik" class="wrap">
  <div class="page-head">
    <p class="eyebrow"><span class="dot" aria-hidden="true"></span> v3 · kayıt dizini</p>
    <h1>Kaynaklar</h1>
    <p class="lede">${total} kayıt · ${languages.length} dil</p>
    <p class="sub">Paketlerdeki tüm kaynaklar tek tabloda. Ad, alan adı veya kimlikle ara; dili seçerek daralt. Ham veri: <a href="kaynaklar.json">kaynaklar.json</a></p>
  </div>

  <div class="toolbar" role="search">
    <div class="field">
      <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><circle cx="11" cy="11" r="7"></circle><path d="m20 20-3.2-3.2"></path></svg>
      <label class="sr-only" for="q">Kaynak ara</label>
      <input id="q" type="search" placeholder="Ad, alan adı veya ID ara" autocomplete="off" spellcheck="false" enterkeyhint="search">
    </div>
    <div class="field select">
      <label class="sr-only" for="flang">Dile göre filtrele</label>
      <select id="flang">
        <option value="">Tüm diller · ${total}</option>
      </select>
    </div>
    <button id="temizle" class="btn btn-ghost" type="button" hidden>Temizle</button>
  </div>

  <div class="meta-row">
    <p class="sayac" id="sayac" role="status" aria-live="polite">${total} kayıt</p>
    <p class="sayac-note">Ad, alan adı ve kimlikte arar.</p>
  </div>

  <div class="tablecard">
    <table>
      <caption class="sr-only">Pulsar Manga Hub v3 kaynak listesi: ad, dil, base URL ve kimlik.</caption>
      <thead>
        <tr><th scope="col">Ad</th><th scope="col">Dil</th><th scope="col">Base URL</th><th scope="col">ID</th></tr>
      </thead>
      <tbody id="rows"></tbody>
    </table>
    <p class="empty" id="bos" hidden>Eşleşen kaynak yok. Arama terimini veya dili değiştir.</p>
    <noscript><p class="empty">Arama ve tablo için JavaScript gerekir. Ham veri: <a href="kaynaklar.json">kaynaklar.json</a></p></noscript>
  </div>
</main>

<footer class="wrap footer">
  <p>Pulsar Manga Hub · <a href="index.html">Kurulum</a> · <a href="kaynaklar.json">kaynaklar.json</a></p>
  <p>Kaynak içerik üçüncü taraf sitelere aittir; Pulsar bu içeriği barındırmaz.</p>
</footer>

<script type="application/json" id="veri">${dataJson}</script>
<script>
(function () {
  var LANG = ${JSON.stringify(langMap)};
  var seed = document.getElementById('veri');
  var rowsEl = document.getElementById('rows');
  var qEl = document.getElementById('q');
  var langEl = document.getElementById('flang');
  var sayacEl = document.getElementById('sayac');
  var bosEl = document.getElementById('bos');
  var temizleEl = document.getElementById('temizle');

  var ALL = [];
  try {
    var parsed = JSON.parse(seed.textContent);
    if (Array.isArray(parsed)) ALL = parsed;
  } catch (error) {
    ALL = [];
  }
  var total = ALL.length;

  function esc(value) {
    return String(value == null ? '' : value).replace(/[&<>"']/g, function (c) {
      return { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c];
    });
  }

  function norm(value) {
    return String(value == null ? '' : value).toLocaleLowerCase('tr');
  }

  function langLabel(code) {
    return LANG[code] || String(code || '').toUpperCase();
  }

  function sortAll() {
    ALL.sort(function (a, b) {
      return String(a.name || '').localeCompare(String(b.name || ''), 'tr');
    });
  }

  function renderLangOptions() {
    var counts = {};
    for (var i = 0; i < ALL.length; i += 1) {
      var lang = String(ALL[i].lang || '').toLowerCase();
      if (lang) counts[lang] = (counts[lang] || 0) + 1;
    }
    var codes = Object.keys(counts).sort(function (a, b) {
      return counts[b] - counts[a] || langLabel(a).localeCompare(langLabel(b), 'tr');
    });
    var keep = langEl.value;
    var html = '<option value="">Tüm diller · ' + total + '</option>';
    for (var j = 0; j < codes.length; j += 1) {
      var code = codes[j];
      html += '<option value="' + esc(code) + '">' + esc(langLabel(code)) + ' (' + esc(code.toUpperCase()) + ') · ' + counts[code] + '</option>';
    }
    langEl.innerHTML = html;
    if (keep && counts[keep]) langEl.value = keep;
  }

  function render() {
    var term = norm(qEl.value.trim());
    var lang = langEl.value;
    var html = '';
    var shown = 0;

    for (var i = 0; i < ALL.length; i += 1) {
      var item = ALL[i];
      var itemLang = String(item.lang || '').toLowerCase();
      if (lang && itemLang !== lang) continue;
      if (term) {
        var haystack = norm(item.name) + ' ' + norm(item.baseUrl) + ' ' + norm(item.id);
        if (haystack.indexOf(term) === -1) continue;
      }
      shown += 1;

      var url = String(item.baseUrl || '');
      var urlCell = /^https?:\\/\\//i.test(url)
        ? '<a href="' + esc(url) + '" target="_blank" rel="noopener noreferrer">' + esc(url) + '</a>'
        : (url ? esc(url) : '<span class="faint">—</span>');

      html += '<tr>' +
        '<td data-label="Ad">' + esc(item.name) + '</td>' +
        '<td data-label="Dil"><span class="tag">' + esc(itemLang ? itemLang.toUpperCase() : '—') + '</span></td>' +
        '<td data-label="Base URL" class="cell-url">' + urlCell + '</td>' +
        '<td data-label="ID" class="cell-id"><code>' + esc(item.id) + '</code></td>' +
        '</tr>';
    }

    rowsEl.innerHTML = html;
    sayacEl.textContent = shown === total ? total + ' kayıt' : shown + ' / ' + total + ' kayıt';
    bosEl.hidden = shown !== 0;
    temizleEl.hidden = !(term || lang);
  }

  qEl.addEventListener('input', render);
  langEl.addEventListener('change', render);
  temizleEl.addEventListener('click', function () {
    qEl.value = '';
    langEl.value = '';
    render();
    qEl.focus();
  });

  sortAll();
  total = ALL.length;
  renderLangOptions();
  render();

  if (window.fetch) {
    fetch('kaynaklar.json', { cache: 'no-cache' })
      .then(function (response) { return response.ok ? response.json() : null; })
      .then(function (data) {
        if (Array.isArray(data) && data.length && data.length !== total) {
          ALL = data;
          sortAll();
          total = ALL.length;
          renderLangOptions();
          render();
        }
      })
      .catch(function () { /* çevrimdışı: gömülü kopya kullanılır */ });
  }
})();
</script>
</body>
</html>
`;

fs.mkdirSync(OUT_DIR, { recursive: true });
fs.writeFileSync(OUT_JSON, JSON.stringify(entries, null, 2), 'utf8');
fs.writeFileSync(OUT_HTML, html, 'utf8');
console.log(`build_kaynaklar_page: ${entries.length} kaynak, ${languages.length} dil -> ${path.relative(ROOT, OUT_HTML)}, ${path.relative(ROOT, OUT_JSON)}`);
