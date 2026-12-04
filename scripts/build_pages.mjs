#!/usr/bin/env node
// Pulsar Manga Hub — v3 panosu (Pulsar Dark).
// Girdi: manga/v3/index.min.json, manga/v3/repo.json, manga/v3/source_map.json
// Çıktı: site/index.html
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const V3_DIR = path.join(ROOT, 'manga', 'v3');
const INDEX_FILE = path.join(V3_DIR, 'index.min.json');
const REPO_FILE = path.join(V3_DIR, 'repo.json');
const SOURCE_MAP_FILE = path.join(V3_DIR, 'source_map.json');
const OUT_DIR = path.join(ROOT, 'site');
const OUT_FILE = path.join(OUT_DIR, 'index.html');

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
  console.error(`build_pages: ${message}`);
  process.exit(1);
}

function readJson(file) {
  try {
    return JSON.parse(fs.readFileSync(file, 'utf8'));
  } catch (error) {
    fail(`${path.relative(ROOT, file)} okunamadı: ${error.message}`);
  }
}

function tryReadJson(file) {
  try {
    return JSON.parse(fs.readFileSync(file, 'utf8'));
  } catch {
    return null;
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

function langName(code) {
  return LANG_NAMES[code] || String(code || '').toUpperCase();
}

function sourceLangCounts(raw) {
  if (!raw || typeof raw !== 'object') return {};
  let base = raw;
  if (!Array.isArray(raw) && raw.sources && typeof raw.sources === 'object' && !Array.isArray(raw.sources)) {
    base = raw.sources;
  }
  const values = Array.isArray(base) ? base : Object.values(base);
  const counts = {};
  for (const value of values) {
    const lang = String(value?.lang ?? '').trim().toLowerCase();
    if (lang) counts[lang] = (counts[lang] || 0) + 1;
  }
  return counts;
}

const packages = readJson(INDEX_FILE);
const repo = readJson(REPO_FILE);

if (!Array.isArray(packages) || packages.length === 0) {
  fail('manga/v3/index.min.json boş ya da dizi değil');
}

const totalSources = packages.reduce((sum, pkg) => sum + (Array.isArray(pkg.sources) ? pkg.sources.length : 0), 0);
const versions = [...new Set(packages.map((pkg) => String(pkg.version ?? '').trim()).filter(Boolean))];
const versionLabel = versions.length ? versions.join(' / ') : 'bilinmiyor';
const fingerprint = String(repo?.meta?.signingKeyFingerprint ?? '').trim();
const shortFingerprint = fingerprint ? `${fingerprint.slice(0, 8)}…` : '—';

const website = String(repo?.meta?.website ?? '').trim();
const githubMatch = website.match(/^https?:\/\/github\.com\/([^/]+)\/([^/#?]+)/i);
const owner = githubMatch ? githubMatch[1] : 'Pulsariums';
const repoName = githubMatch ? githubMatch[2].replace(/\.git$/i, '') : 'pulsar-trmangahub';
const GITHUB_URL = `https://github.com/${owner}/${repoName}`;
const RAW_BASE = `https://raw.githubusercontent.com/${owner}/${repoName}/main`;
const REPO_URL = `${RAW_BASE}/manga/v3/index.min.json`;
const REPO_JSON_URL = `${RAW_BASE}/manga/v3/repo.json`;
const SOURCE_MAP_URL = `${RAW_BASE}/manga/v3/source_map.json`;
const PAGES_URL = `https://${owner.toLowerCase()}.github.io/${repoName}/`;

let langCounts = sourceLangCounts(tryReadJson(SOURCE_MAP_FILE));
const langSum = Object.values(langCounts).reduce((sum, count) => sum + count, 0);
if (!langSum || langSum !== totalSources) {
  const fallback = {};
  for (const pkg of packages) {
    for (const source of Array.isArray(pkg.sources) ? pkg.sources : []) {
      const lang = String(source?.lang ?? pkg.lang ?? '').trim().toLowerCase();
      if (lang) fallback[lang] = (fallback[lang] || 0) + 1;
    }
  }
  if (Object.values(fallback).some((count) => count > 0)) langCounts = fallback;
}
const langStats = Object.entries(langCounts)
  .sort((a, b) => b[1] - a[1] || a[0].localeCompare(b[0]));
const langTotal = langStats.reduce((sum, [, count]) => sum + count, 0) || 1;

const pkgCards = packages.map((pkg) => {
  const sources = Array.isArray(pkg.sources) ? pkg.sources.length : 0;
  const nsfw = Number(pkg.nsfw) === 1;
  const pkgId = String(pkg.pkg ?? '');
  return `        <article class="pkg">
          <div class="pkg-head">
            <h3>${esc(pkg.name)}</h3>
            ${nsfw ? '<span class="tag tag-nsfw">18+</span>' : '<span class="tag tag-sfw">SFW</span>'}
          </div>
          <code class="pkg-id">${esc(pkgId)}</code>
          <dl class="pkg-meta">
            <div><dt>Sürüm</dt><dd>${esc(pkg.version)} <span class="faint">(${esc(pkg.code)})</span></dd></div>
            <div><dt>Kaynak</dt><dd>${sources}</dd></div>
          </dl>
          <button class="btn btn-copy" type="button" data-copy="${esc(pkgId)}" data-label="${esc(pkg.name)} paket kimliği">
            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><rect x="9" y="9" width="11" height="11" rx="2"></rect><path d="M5 15V5a2 2 0 0 1 2-2h8"></path></svg>
            <span>Kimliği kopyala</span>
          </button>
        </article>`;
}).join('\n');

const langChips = langStats.length
  ? langStats.map(([code, count]) => `          <span class="chip" title="${esc(langName(code))}"><b>${esc(code.toUpperCase())}</b> ${count}</span>`).join('\n')
  : '          <span class="chip"><b>—</b> 0</span>';

const langSegments = langStats.map(([, count], index) => {
  const width = Math.max((count / langTotal) * 100, 0.7);
  const opacity = Math.max(1 - index * 0.05, 0.2);
  return `<span style="width:${width.toFixed(2)}%;opacity:${opacity.toFixed(2)}"></span>`;
}).join('');

const html = `<!doctype html>
<html lang="tr">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<meta name="color-scheme" content="dark">
<meta name="theme-color" content="#0b0f14">
<title>Pulsar Manga Hub · Mihon / Kototoro v3 deposu</title>
<meta name="description" content="Mihon ve Kototoro için v3 manga kaynak deposu: ${totalSources} kaynak, ${packages.length} paket, sürüm ${esc(versionLabel)}. Depo adresi ve kaynak dizini.">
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
    --warn: #ff9a86;
    --warn-soft: rgba(255, 154, 134, 0.12);
    --warn-line: rgba(255, 154, 134, 0.38);
    --shadow: 0 1px 0 rgba(255, 255, 255, 0.03), 0 10px 30px rgba(0, 0, 0, 0.32);
    --font: -apple-system, BlinkMacSystemFont, "Segoe UI", system-ui, Roboto, "Helvetica Neue", Arial, sans-serif;
    --mono: ui-monospace, SFMono-Regular, "SF Mono", Menlo, Consolas, "Liberation Mono", monospace;
  }
  *, *::before, *::after { box-sizing: border-box; }
  html { scroll-behavior: smooth; }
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
  button { font: inherit; }
  .wrap { width: 100%; max-width: 1120px; margin: 0 auto; padding: 0 20px; }
  .mono { font-family: var(--mono); }
  .faint { color: var(--mut); font-weight: 400; }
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
  .actions { display: flex; align-items: center; gap: 8px; }

  .btn {
    display: inline-flex; align-items: center; justify-content: center; gap: 8px;
    min-height: 40px; padding: 9px 14px; border-radius: 12px;
    border: 1px solid transparent; background: transparent; color: var(--fg);
    font-size: 0.9rem; font-weight: 600; line-height: 1; cursor: pointer;
    text-decoration: none; white-space: nowrap;
    transition: background 0.15s ease, border-color 0.15s ease, color 0.15s ease, transform 0.15s ease;
  }
  .btn:hover { text-decoration: none; }
  .btn svg { width: 16px; height: 16px; flex: none; }
  .btn-primary { background: var(--acc); border-color: var(--acc); color: #04121f; }
  .btn-primary:hover { background: var(--acc-2); border-color: var(--acc-2); }
  .btn-ghost { background: var(--card); border-color: var(--line); color: var(--fg-2); }
  .btn-ghost:hover { background: var(--card-2); border-color: var(--line-2); color: var(--fg); }
  .btn-copy { width: 100%; min-height: 38px; margin-top: auto; font-size: 0.82rem; background: var(--bg-2); border-color: var(--line); color: var(--fg-2); }
  .btn-copy:hover { border-color: var(--acc-line); color: var(--fg); background: var(--card-2); }

  .hero {
    display: grid;
    grid-template-columns: minmax(0, 1.35fr) minmax(300px, 1fr);
    gap: clamp(24px, 4vw, 48px);
    align-items: center;
    padding-top: clamp(34px, 6vw, 62px);
    padding-bottom: clamp(10px, 2vw, 18px);
  }
  .eyebrow {
    display: inline-flex; align-items: center; gap: 8px;
    margin: 0 0 14px; font-size: 0.74rem; font-weight: 700;
    letter-spacing: 0.13em; text-transform: uppercase; color: var(--acc-2);
  }
  .dot { width: 6px; height: 6px; border-radius: 50%; background: var(--acc); box-shadow: 0 0 0 4px var(--acc-soft); }
  h1 { margin: 0 0 10px; font-size: clamp(2.1rem, 6vw, 3.5rem); line-height: 1.04; letter-spacing: -0.035em; font-weight: 800; }
  .lede { margin: 0 0 8px; font-size: clamp(1.02rem, 2.4vw, 1.18rem); font-weight: 500; color: var(--fg-2); }
  .sub { margin: 0; max-width: 54ch; color: var(--mut); font-size: 0.94rem; }

  .stats { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 10px; margin: 0; }
  .stat {
    background: linear-gradient(180deg, var(--card-2), var(--card));
    border: 1px solid var(--line); border-radius: 14px;
    padding: 13px 15px; box-shadow: var(--shadow); min-width: 0;
  }
  .stat dt { font-size: 0.68rem; font-weight: 700; letter-spacing: 0.08em; text-transform: uppercase; color: var(--mut); }
  .stat dd { margin: 4px 0 0; font-size: 1.5rem; font-weight: 800; line-height: 1.12; letter-spacing: -0.02em; }
  .stat dd.sm { font-size: 0.92rem; line-height: 1.35; padding-top: 4px; overflow-wrap: anywhere; }

  .section { margin-top: clamp(26px, 4.5vw, 40px); }
  .section-head { display: flex; align-items: baseline; justify-content: space-between; gap: 12px; flex-wrap: wrap; margin-bottom: 13px; }
  h2 { margin: 0; font-size: clamp(1.16rem, 2.6vw, 1.38rem); letter-spacing: -0.02em; }
  .hint { color: var(--mut); font-size: 0.84rem; font-variant-numeric: tabular-nums; }

  .pkg-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(248px, 1fr)); gap: 12px; }
  .pkg {
    display: flex; flex-direction: column; gap: 12px;
    background: var(--card); border: 1px solid var(--line); border-radius: 14px;
    padding: 16px; box-shadow: var(--shadow);
    transition: border-color 0.15s ease, transform 0.15s ease;
  }
  .pkg:hover { border-color: var(--line-2); }
  .pkg-head { display: flex; align-items: flex-start; justify-content: space-between; gap: 10px; }
  .pkg h3 { margin: 0; font-size: 1rem; line-height: 1.3; letter-spacing: -0.01em; }
  .tag {
    flex: none; padding: 3px 8px; border-radius: 999px;
    font-size: 0.66rem; font-weight: 800; letter-spacing: 0.06em;
    border: 1px solid var(--line); background: var(--bg-2); color: var(--fg-2);
  }
  .tag-sfw { color: var(--acc-2); border-color: var(--acc-line); background: var(--acc-soft); }
  .tag-nsfw { color: var(--warn); border-color: var(--warn-line); background: var(--warn-soft); }
  .pkg-id {
    display: flex; align-items: center; min-height: 46px;
    padding: 8px 10px; border-radius: 10px;
    background: var(--bg-2); border: 1px solid var(--line);
    color: var(--mut); font-family: var(--mono); font-size: 0.7rem; line-height: 1.5;
    overflow-wrap: anywhere;
  }
  .pkg-meta { display: flex; flex-wrap: wrap; gap: 8px 20px; margin: 0; }
  .pkg-meta div { display: flex; flex-direction: column; gap: 1px; }
  .pkg-meta dt { font-size: 0.68rem; font-weight: 700; letter-spacing: 0.07em; text-transform: uppercase; color: var(--mut); }
  .pkg-meta dd { margin: 0; font-size: 0.9rem; font-weight: 600; color: var(--fg-2); font-variant-numeric: tabular-nums; }

  .install { display: grid; grid-template-columns: minmax(0, 1fr) minmax(0, 1.05fr); gap: 12px; }
  .steps {
    list-style: none; margin: 0; padding: 16px;
    display: flex; flex-direction: column; gap: 14px;
    background: var(--card); border: 1px solid var(--line); border-radius: 14px;
  }
  .steps li { display: flex; align-items: flex-start; gap: 12px; }
  .num {
    flex: none; width: 26px; height: 26px; display: grid; place-items: center;
    border-radius: 8px; font-size: 0.78rem; font-weight: 800;
    color: var(--acc-2); background: var(--acc-soft); border: 1px solid var(--acc-line);
  }
  .steps h3 { margin: 0 0 2px; font-size: 0.92rem; }
  .steps p { margin: 0; color: var(--mut); font-size: 0.85rem; line-height: 1.5; }
  .steps b { color: var(--fg-2); font-weight: 600; }
  .urlbox {
    display: flex; flex-direction: column; gap: 10px;
    background: var(--card); border: 1px solid var(--line); border-radius: 14px; padding: 16px;
  }
  .urlbox-head {
    display: flex; align-items: center; justify-content: space-between; gap: 10px;
    font-size: 0.72rem; font-weight: 700; letter-spacing: 0.08em; text-transform: uppercase; color: var(--mut);
  }
  .urlbox-head .mono { text-transform: none; letter-spacing: 0; font-weight: 500; font-size: 0.7rem; }
  .urlrow { display: flex; align-items: stretch; gap: 8px; }
  .urlrow code {
    flex: 1; min-width: 0; display: flex; align-items: center;
    padding: 10px 12px; border-radius: 10px;
    background: var(--bg-2); border: 1px solid var(--line);
    color: var(--fg-2); font-family: var(--mono); font-size: 0.76rem; line-height: 1.5;
    overflow-wrap: anywhere; word-break: break-all;
  }
  .url-note { margin: 0; color: var(--mut); font-size: 0.79rem; }

  .sources-card {
    display: grid; grid-template-columns: minmax(0, 1.5fr) minmax(210px, 0.7fr);
    gap: 20px; padding: clamp(18px, 3vw, 26px);
    background: linear-gradient(135deg, rgba(77, 157, 255, 0.1), transparent 55%), var(--card);
    border: 1px solid var(--line); border-radius: 16px; box-shadow: var(--shadow);
  }
  .sources-card h2 { margin-bottom: 6px; }
  .sources-card p { margin: 0 0 14px; color: var(--mut); font-size: 0.91rem; max-width: 56ch; }
  .lang-chips { display: flex; flex-wrap: wrap; gap: 6px; margin-bottom: 16px; }
  .chip {
    display: inline-flex; align-items: baseline; gap: 6px;
    padding: 4px 9px; border-radius: 999px;
    background: var(--bg-2); border: 1px solid var(--line);
    color: var(--fg-2); font-size: 0.72rem; font-variant-numeric: tabular-nums;
  }
  .chip b { color: var(--fg); font-weight: 700; }
  .sources-side {
    display: flex; flex-direction: column; justify-content: center; gap: 7px;
    border-left: 1px solid var(--line); padding-left: 20px; min-width: 0;
  }
  .big { font-size: clamp(2rem, 5vw, 2.7rem); font-weight: 800; line-height: 1; letter-spacing: -0.03em; }
  .big-k { color: var(--mut); font-size: 0.8rem; }
  .bar {
    display: flex; gap: 2px; height: 8px; margin-top: 4px;
    border-radius: 999px; overflow: hidden;
    background: var(--bg-2); border: 1px solid var(--line);
  }
  .bar span { display: block; height: 100%; background: var(--acc); }

  .footer { margin-top: clamp(36px, 6vw, 58px); padding-top: 22px; padding-bottom: 40px; border-top: 1px solid var(--line); }
  .foot-top { display: flex; flex-wrap: wrap; justify-content: space-between; gap: 18px; margin-bottom: 18px; }
  .brand-foot { font-weight: 800; letter-spacing: -0.01em; margin-bottom: 3px; }
  .foot-top p { margin: 0; }
  .foot-links { display: flex; flex-wrap: wrap; gap: 8px 16px; font-size: 0.85rem; }
  .foot-bottom { display: flex; flex-direction: column; gap: 8px; color: var(--mut); font-size: 0.77rem; }
  .foot-bottom p { margin: 0; }
  .fingerprint .mono { color: var(--fg-2); overflow-wrap: anywhere; font-size: 0.71rem; }

  .toast {
    position: fixed; left: 50%; bottom: 22px; z-index: 30;
    max-width: calc(100vw - 32px); padding: 10px 16px;
    border-radius: 999px; background: var(--card-2);
    border: 1px solid var(--acc-line); color: var(--fg);
    font-size: 0.85rem; font-weight: 600; text-align: center;
    box-shadow: var(--shadow); opacity: 0; pointer-events: none;
    transform: translate(-50%, 14px);
    transition: opacity 0.18s ease, transform 0.18s ease;
  }
  .toast.show { opacity: 1; transform: translate(-50%, 0); }

  @media (hover: hover) {
    .pkg:hover { transform: translateY(-1px); }
  }
  @media (max-width: 840px) {
    .hero { grid-template-columns: 1fr; }
    .install { grid-template-columns: 1fr; }
    .sources-card { grid-template-columns: 1fr; }
    .sources-side { border-left: 0; padding-left: 0; border-top: 1px solid var(--line); padding-top: 16px; }
  }
  @media (max-width: 560px) {
    .wrap { padding: 0 16px; }
    .brand-name { font-size: 0.92rem; }
    .actions { gap: 6px; }
    .btn { padding: 9px 12px; }
    .hide-sm { display: none; }
    .stats { gap: 8px; }
    .stat dd { font-size: 1.32rem; }
    .urlrow { flex-direction: column; }
    .urlrow .btn { width: 100%; }
    .foot-links { gap: 8px 14px; }
  }
  @media (prefers-reduced-motion: reduce) {
    html { scroll-behavior: auto; }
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
      <span class="brand-name">Pulsar <b>Manga Hub</b></span>
    </a>
    <nav class="actions" aria-label="Hızlı bağlantılar">
      <a class="btn btn-ghost" href="${esc(GITHUB_URL)}" target="_blank" rel="noopener noreferrer">
        <svg viewBox="0 0 24 24" fill="currentColor" aria-hidden="true"><path d="M12 .5C5.73.5.5 5.73.5 12c0 5.08 3.29 9.39 7.86 10.91.58.11.79-.25.79-.56 0-.28-.01-1.02-.02-2-3.2.7-3.88-1.54-3.88-1.54-.53-1.34-1.29-1.7-1.29-1.7-1.05-.72.08-.71.08-.71 1.16.08 1.77 1.19 1.77 1.19 1.03 1.77 2.7 1.26 3.36.96.1-.75.4-1.26.73-1.55-2.55-.29-5.23-1.28-5.23-5.68 0-1.25.45-2.28 1.19-3.08-.12-.29-.52-1.46.11-3.05 0 0 .96-.31 3.15 1.18a10.9 10.9 0 0 1 5.74 0c2.19-1.49 3.15-1.18 3.15-1.18.63 1.59.23 2.76.11 3.05.74.8 1.19 1.83 1.19 3.08 0 4.41-2.69 5.38-5.25 5.67.41.36.78 1.06.78 2.14 0 1.55-.01 2.8-.01 3.18 0 .31.21.68.8.56A10.52 10.52 0 0 0 23.5 12C23.5 5.73 18.27.5 12 .5z"></path></svg>
        <span class="hide-sm">GitHub</span>
      </a>
      <a class="btn btn-primary" href="#kurulum">Depoyu ekle</a>
    </nav>
  </div>
</header>

<main id="icerik">
  <section class="wrap hero" aria-labelledby="baslik">
    <div>
      <p class="eyebrow"><span class="dot" aria-hidden="true"></span> v3 · Mihon / Kototoro</p>
      <h1 id="baslik">Pulsar Manga Hub</h1>
      <p class="lede">Mihon / Kototoro için v3 kaynak deposu.</p>
      <p class="sub">Tek depo adresi, dört paket ve tek dizinde toplanmış kaynaklar. Güncellemeler uygulama içinden alınır.</p>
    </div>
    <dl class="stats" aria-label="Depo özeti">
      <div class="stat"><dt>Toplam kaynak</dt><dd>${totalSources}</dd></div>
      <div class="stat"><dt>Paket</dt><dd>${packages.length}</dd></div>
      <div class="stat"><dt>Sürüm</dt><dd class="sm">${esc(versionLabel)}</dd></div>
      <div class="stat"><dt>İmza</dt><dd class="sm mono" title="${esc(fingerprint || 'imza bulunamadı')}">${esc(shortFingerprint)}</dd></div>
    </dl>
  </section>

  <section class="wrap section" aria-labelledby="paketler">
    <div class="section-head">
      <h2 id="paketler">Paketler</h2>
      <span class="hint">${packages.length} paket · sürüm ${esc(versionLabel)}</span>
    </div>
    <div class="pkg-grid">
${pkgCards}
    </div>
  </section>

  <section id="kurulum" class="wrap section" aria-labelledby="kurulum-baslik">
    <div class="section-head">
      <h2 id="kurulum-baslik">Kurulum</h2>
      <span class="hint">3 adım</span>
    </div>
    <div class="install">
      <ol class="steps">
        <li>
          <span class="num" aria-hidden="true">1</span>
          <div><h3>Depolar</h3><p>Mihon veya Kototoro'da <b>Ayarlar</b> → <b>Eklentiler</b> → <b>Depolar</b> bölümünü aç.</p></div>
        </li>
        <li>
          <span class="num" aria-hidden="true">2</span>
          <div><h3>Depo ekle</h3><p>Sağ üstteki <b>Depo ekle</b> düğmesine dokun.</p></div>
        </li>
        <li>
          <span class="num" aria-hidden="true">3</span>
          <div><h3>URL yapıştır</h3><p>Aşağıdaki adresi yapıştır ve onayla. Paketler listede görünür.</p></div>
        </li>
      </ol>
      <div class="urlbox">
        <div class="urlbox-head"><span>Depo adresi</span><span class="mono">index.min.json</span></div>
        <div class="urlrow">
          <code id="repo-url">${esc(REPO_URL)}</code>
          <button class="btn btn-primary" type="button" data-copy="${esc(REPO_URL)}" data-label="Depo adresi">
            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><rect x="9" y="9" width="11" height="11" rx="2"></rect><path d="M5 15V5a2 2 0 0 1 2-2h8"></path></svg>
            <span>Kopyala</span>
          </button>
        </div>
        <p class="url-note">Adres, depo kökündeki <span class="mono">index.min.json</span> dosyasını gösterir; güncellemeler otomatik gelir.</p>
      </div>
    </div>
  </section>

  <section class="wrap section" aria-labelledby="kaynaklar-baslik">
    <div class="sources-card">
      <div>
        <h2 id="kaynaklar-baslik">Kaynaklar</h2>
        <p>${totalSources} kaynak kaydı, ${langStats.length} dil grubu. Ara, dile göre filtrele; ad, base URL ve kimlikleri tek tabloda gör.</p>
        <div class="lang-chips">
${langChips}
        </div>
        <a class="btn btn-primary" href="kaynaklar.html">
          <span>Kaynakları görüntüle</span>
          <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M5 12h14M13 6l6 6-6 6"></path></svg>
        </a>
      </div>
      <div class="sources-side">
        <div class="big">${totalSources}</div>
        <div class="big-k">kaynak · ${langStats.length} dil</div>
        <div class="bar" aria-hidden="true">${langSegments}</div>
        <p class="faint">Dil dağılımı</p>
      </div>
    </div>
  </section>
</main>

<footer class="wrap footer">
  <div class="foot-top">
    <div>
      <div class="brand-foot">Pulsar Manga Hub</div>
      <p class="faint">Mihon / Kototoro için v3 kaynak deposu.</p>
    </div>
    <nav class="foot-links" aria-label="Alt bilgi bağlantıları">
      <a href="kaynaklar.html">Kaynaklar</a>
      <a href="${esc(GITHUB_URL)}" target="_blank" rel="noopener noreferrer">GitHub</a>
      <a href="${esc(PAGES_URL)}" target="_blank" rel="noopener noreferrer">Pages</a>
      <a href="${esc(REPO_URL)}" target="_blank" rel="noopener noreferrer">index.min.json</a>
      <a href="${esc(REPO_JSON_URL)}" target="_blank" rel="noopener noreferrer">repo.json</a>
      <a href="${esc(SOURCE_MAP_URL)}" target="_blank" rel="noopener noreferrer">source_map.json</a>
    </nav>
  </div>
  <div class="foot-bottom">
    <p class="fingerprint">İmza parmak izi: <span class="mono">${esc(fingerprint || 'bulunamadı')}</span></p>
    <p>Eklenti kodları bu depoda yayımlanır; okunan içerik üçüncü taraf sitelere aittir ve Pulsar'da barındırılmaz.</p>
  </div>
</footer>

<div id="toast" class="toast" role="status" aria-live="polite"></div>

<script>
(function () {
  var toast = document.getElementById('toast');
  var timer = null;

  function showToast(message) {
    if (!toast) return;
    toast.textContent = message;
    toast.classList.add('show');
    clearTimeout(timer);
    timer = setTimeout(function () {
      toast.classList.remove('show');
    }, 2200);
  }

  function fallbackCopy(text) {
    var area = document.createElement('textarea');
    area.value = text;
    area.setAttribute('readonly', '');
    area.style.position = 'fixed';
    area.style.top = '-1000px';
    area.style.opacity = '0';
    document.body.appendChild(area);
    area.select();
    var ok = false;
    try { ok = document.execCommand('copy'); } catch (error) { ok = false; }
    document.body.removeChild(area);
    return ok;
  }

  function copyText(text, label) {
    var done = function () { showToast(label + ' kopyalandı'); };
    var failed = function () { showToast('Kopyalanamadı; adresi elle seçebilirsin.'); };
    if (navigator.clipboard && window.isSecureContext) {
      navigator.clipboard.writeText(text).then(done).catch(function () {
        if (fallbackCopy(text)) done(); else failed();
      });
    } else if (fallbackCopy(text)) {
      done();
    } else {
      failed();
    }
  }

  document.querySelectorAll('[data-copy]').forEach(function (button) {
    button.addEventListener('click', function () {
      copyText(button.getAttribute('data-copy') || '', button.getAttribute('data-label') || 'Bağlantı');
    });
  });
})();
</script>
</body>
</html>
`;

fs.mkdirSync(OUT_DIR, { recursive: true });
fs.writeFileSync(OUT_FILE, html, 'utf8');
console.log(`build_pages: ${packages.length} paket, ${totalSources} kaynak -> ${path.relative(ROOT, OUT_FILE)}`);
