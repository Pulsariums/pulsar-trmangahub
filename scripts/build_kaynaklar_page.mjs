#!/usr/bin/env node
// Pulsar Manga Hub — v3 kaynak tablosu.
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
      id: String(item.id ?? item.source_key ?? ''),
      name: String(item.name ?? item.id ?? ''),
      lang: String(item.lang ?? ''),
      baseUrl: String(item.baseUrl ?? item.base_url ?? ''),
    }));
  }
  if (!raw || typeof raw !== 'object') {
    fail('source_map.json nesne değil');
  }
  if (raw.sources && typeof raw.sources === 'object') {
    return normalize(raw.sources);
  }
  return Object.entries(raw).map(([id, value]) => ({
    id,
    name: String(value?.name ?? id),
    lang: String(value?.lang ?? ''),
    baseUrl: String(value?.baseUrl ?? value?.base_url ?? ''),
  }));
}

const entries = normalize(readJson(SRC_FILE))
  .filter((item) => item.id)
  .sort((a, b) => a.name.localeCompare(b.name, 'tr'));

if (entries.length === 0) {
  fail('kaynak kaydı bulunamadı');
}

const languages = [...new Set(entries.map((item) => item.lang).filter(Boolean))].sort((a, b) => a.localeCompare(b));
const langOptions = languages
  .map((lang) => `    <option value="${esc(lang)}">${esc(lang.toUpperCase())}</option>`)
  .join('\n');

const dataJson = JSON.stringify(entries).replace(/</g, '\\u003c');

const html = `<!doctype html>
<html lang="tr">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>Pulsar Manga Hub - Kaynaklar</title>
<style>
  :root { --bg:#f6f7f9; --card:#ffffff; --line:#d9dde3; --fg:#1d2330; --mut:#5d6677; --pri:#2f6fed; }
  * { box-sizing:border-box; margin:0; padding:0; }
  body { background:var(--bg); color:var(--fg); font-family:"Nunito","Segoe UI",Roboto,sans-serif; line-height:1.45; padding:20px 14px 60px; }
  .w { max-width:1200px; margin:0 auto; }
  h1 { font-size:1.5rem; margin-bottom:4px; }
  .alt { color:var(--mut); margin-bottom:16px; }
  .bar { display:flex; flex-wrap:wrap; gap:8px; margin-bottom:12px; }
  input,select { border:1px solid var(--line); border-radius:12px; padding:9px 12px; font:inherit; background:var(--card); color:var(--fg); }
  input { flex:1 1 220px; }
  .sayac { color:var(--mut); margin:6px 0 10px; }
  table { width:100%; border-collapse:separate; border-spacing:0; background:var(--card); border:1px solid var(--line); border-radius:14px; overflow:hidden; }
  th,td { text-align:left; padding:9px 12px; border-bottom:1px solid var(--line); vertical-align:top; font-size:.92rem; }
  th { background:#eef0f4; font-weight:700; }
  tr:last-child td { border-bottom:none; }
  .e { display:inline-block; padding:2px 10px; border-radius:99px; font-size:.8rem; font-weight:700; border:1px solid var(--line); background:#eef0f4; }
  .m { color:var(--mut); font-size:.85rem; }
  .tabwrap { overflow-x:auto; }
  .bos { padding:18px 12px; color:var(--mut); }
  a { color:var(--pri); }
</style>
</head>
<body>
<div class="w">
  <h1>Kaynaklar</h1>
  <p class="alt">v3 veri modelindeki kaynak kayıtları. <a href="index.html">Kurulum sayfası</a> · ham veri: <a href="kaynaklar.json">kaynaklar.json</a></p>
  <div class="bar">
    <input id="q" placeholder="Ad, alan adı veya ID ara">
    <select id="flang">
      <option value="">Dil: hepsi</option>
${langOptions}
    </select>
  </div>
  <div class="sayac" id="s"></div>
  <div class="tabwrap"><table>
    <thead><tr><th>Ad</th><th>Dil</th><th>Base URL</th><th>ID</th></tr></thead>
    <tbody id="t"></tbody>
  </table></div>
</div>
<script>
const K = ${dataJson};
const $ = (id) => document.getElementById(id);
const esc = (v) => String(v == null ? '' : v).replace(/[&<>"]/g, (c) => ({ '&':'&amp;', '<':'&lt;', '>':'&gt;', '"':'&quot;' }[c]));
const tr = (v) => String(v == null ? '' : v).toLocaleLowerCase('tr');

function ciz() {
  const q = tr($('q').value.trim());
  const lang = $('flang').value;
  const rows = K.filter((k) => {
    if (lang && k.lang !== lang) return false;
    if (!q) return true;
    return tr(k.name).includes(q) || tr(k.baseUrl).includes(q) || tr(k.id).includes(q);
  });
  $('s').textContent = rows.length + ' / ' + K.length + ' kaynak';
  $('t').innerHTML = rows.length
    ? rows.map((k) => '<tr><td>' + esc(k.name) + '</td><td><span class="e">' + esc(k.lang.toUpperCase()) + '</span></td><td class="m">' + esc(k.baseUrl) + '</td><td class="m">' + esc(k.id) + '</td></tr>').join('')
    : '<tr><td colspan="4" class="bos">Eşleşen kaynak yok.</td></tr>';
}

$('q').addEventListener('input', ciz);
$('flang').addEventListener('change', ciz);
ciz();
</script>
</body>
</html>
`;

fs.mkdirSync(OUT_DIR, { recursive: true });
fs.writeFileSync(OUT_JSON, JSON.stringify(entries, null, 2), 'utf8');
fs.writeFileSync(OUT_HTML, html, 'utf8');
console.log(`build_kaynaklar_page: ${entries.length} kaynak -> ${path.relative(ROOT, OUT_HTML)}, ${path.relative(ROOT, OUT_JSON)}`);
