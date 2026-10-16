// ── constants ──────────────────────────────────────────────
// Fallback when DB has no operators yet (first boot). DB is authoritative after.
const FALLBACK_OPERATORS = [
  { id: "general", name_fa: "عمومی", enabled: 1, sort: 0, death_threshold: 3 },
  { id: "mci", name_fa: "همراه اول", enabled: 1, sort: 1, death_threshold: 3 },
  { id: "mtn", name_fa: "ایرانسل", enabled: 1, sort: 2, death_threshold: 3 },
  { id: "mkh", name_fa: "مخابرات", enabled: 1, sort: 3, death_threshold: 3 },
  { id: "sht", name_fa: "شاتل موبایل", enabled: 1, sort: 4, death_threshold: 3 },
  { id: "sam", name_fa: "سامانتل", enabled: 1, sort: 5, death_threshold: 3 },
];
// ══ section: config (single place for tunables; settings table overrides) ══
const REPORT_LIMIT_PER_HOUR = 20;
const SCORE_WINDOW_MS = 24 * 3600 * 1000;   // crowd score over last 24h
const MAX_CONFIGS_PER_LIST = 300;
const DEFAULT_QUOTA_BYTES = 20 * 1024 * 1024 * 1024;  // 20 GB
const DEFAULT_PERIOD_DAYS = 30;                       // rolling cycle
const WARN_AT = 0.8;                                  // 80% -> warn (no cut)
// ── W2 distribution contract (bump POLICY_REV on any policy change) ──
const POLICY_REV = 1;
const MIX_FETCH_DEFAULT = 10;
const PROVEN_WINDOW_MS = 7 * 24 * 3600 * 1000;  // proven eligibility window (= reports retention)
const ASSIGN_CAP_PER_HOUR = 50;                 // max devices served one config per hour
const REPORTS_BATCH_MAX = 50;                   // /api/reports cap (one RTT)
const REPORTS_PER_HOUR = 200;                   // batch-aware fraud cap per device
const STALE_NO_SUCCESS_MS = 7 * 24 * 3600 * 1000;  // 7d without success -> stale
const ARCHIVE_UNSEEN_MS = 21 * 24 * 3600 * 1000;   // 21d unseen -> archive

// ══ section: rules — distribution & health tunables (admin-editable) ══
// These used to be frozen consts. They decide WHICH config reaches WHICH
// device, when a config counts as healthy, and when it is dead. A row in
// `settings` (key = 'rule:<name>') overrides the default; every value is
// clamped on read AND on write, so a bad edit can never wedge serving.
// `grp` groups fields in the admin tab; `fa` is the label; `hint` the help.
const RULE_SPEC = {
  mix_fetch_default:       { def: 10,   min: 1,    max: 300,  step: 1,    grp: "serve",  fa: "تعداد پیش‌فرض کانفیگ در هر «دریافت»", hint: "وقتی اپ limit نمی‌فرستد، این تعداد برمی‌گردد." },
  max_configs_per_list:    { def: 300,  min: 10,   max: 1000, step: 10,   grp: "serve",  fa: "سقف کانفیگ در هر لیست", hint: "هر پاسخ هرگز از این بیشتر برنمی‌گرداند." },
  assign_cap_per_hour:     { def: 50,   min: 1,    max: 1000, step: 1,    grp: "serve",  fa: "سقف سروِ یک کانفیگ در ساعت", hint: "یک کانفیگ حداکثر به این تعداد دستگاه در ساعت داده می‌شود؛ بعدش نوبت به بقیه می‌رسد." },
  explore_k_cold:          { def: 5,    min: 0,    max: 20,   step: 1,    grp: "serve",  fa: "سهم تست‌نشده وقتی کانفیگ سالم کم است", hint: "وقتی کانفیگ سالم کمتر از نصف است، این‌قدر «تست‌نشده» قاطی می‌شود." },
  explore_k_proven:        { def: 3,    min: 0,    max: 20,   step: 1,    grp: "serve",  fa: "سهم تست‌نشده وقتی کانفیگ سالم زیاد است", hint: "وقتی کانفیگ سالم کافی داریم، فقط چند تای تست‌نشده برای اکتشاف می‌رود." },
  proven_sufficient_ratio: { def: 0.5,  min: 0,    max: 1,    step: 0.05, grp: "serve",  fa: "آستانهٔ «سالم کافی»", hint: "اگر تعداد سالم ≥ این نسبتِ total باشد، حالت «زیاد» انتخاب می‌شود." },
  explore_window_extra:    { def: 20,   min: 0,    max: 200,  step: 5,    grp: "serve",  fa: "پنجرهٔ اضافهٔ کاندید تست‌نشده", hint: "برای پرکردن سهم تست‌نشده، این‌قدر کاندید بیشتر از سهم حاضرمی‌کنیم." },

  proven_score_min:        { def: 0.15, min: 0,    max: 1,    step: 0.01, grp: "proven", fa: "حداقل امتیاز برای «سالم»", hint: "امتیاز پنجره‌ای هر اپراتور. پایین‌ترش «تست‌شدهٔ بد» است." },
  proven_window_days:      { def: 7,    min: 1,    max: 30,   step: 1,    grp: "proven", fa: "پنجرهٔ امتیاز/سالم (روز)", hint: "فقط گزارش‌های این بازه شمرده می‌شوند؛ قدیمی‌ترها پاک می‌شوند." },
  score_window_hours:      { def: 24,   min: 1,    max: 168,  step: 1,    grp: "proven", fa: "پنجرهٔ آمار crowd (ساعت)", hint: "بازهٔ نمایش گزارش‌ها/دستگاه‌ها در داشبورد." },
  device_weight_cap:       { def: 0.2,  min: 0.05, max: 1,    step: 0.05, grp: "proven", fa: "سقف سهم هر دستگاه در امتیاز", hint: "ضدتقلب: یک دستگاه نمی‌تواند بیشتر از این سهم از امتیاز را بسازد." },
  score_halflife_days:     { def: 7,    min: 0.5,  max: 30,   step: 0.5,  grp: "proven", fa: "نیمه‌عمر وزن‌دهی زمانی (روز)", hint: "گزارش قدیمی‌تر، کم‌وزن‌تر؛ هر نیمه‌عمر، وزن نصف می‌شود." },

  default_death_threshold: { def: 3,    min: 1,    max: 10,   step: 1,    grp: "death",  fa: "آستانهٔ پیش‌فرض مرگ (اپراتور تازه)", hint: "هر اپراتور آستانهٔ خودش را در تب اپراتورها دارد؛ این فقط پیش‌فرض اولیه است." },
  crowd_min_devices:       { def: 3,    min: 1,    max: 20,   step: 1,    grp: "death",  fa: "حداقل دستگاه برای فعال‌شدن گارد موج", hint: "زیر این تعداد دستگاه، گارد «موج تازه» اعمال نمی‌شود (تستر تنها)." },
  wave_grace_hours:        { def: 1,    min: 0,    max: 24,   step: 1,    grp: "death",  fa: "پنجرهٔ «تازه‌بودن» موج (ساعت)", hint: "موجی که اولین گزارشش داخل این بازه است، تازه حساب می‌شود." },
  wave_min_devices:        { def: 3,    min: 1,    max: 20,   step: 1,    grp: "death",  fa: "حداقل دستگاه برای موج تازه", hint: "موج تازه تا وقتی این تعداد دستگاه تأیید نکند، «سالم» اعلام نمی‌شود." },
  stale_no_success_days:   { def: 7,    min: 1,    max: 60,   step: 1,    grp: "death",  fa: "بی‌موفقیتی چند روز ⇒ مرگ TTL (روز)", hint: "اپراتوری که این مدت تلاش کرد و هیچ موفقیتی نگرفت، کانفیگ برای همان اپراتور مرده می‌شود." },
  archive_unseen_days:     { def: 21,   min: 1,    max: 180,  step: 1,    grp: "death",  fa: "دیده‌نشده چند روز ⇒ آرشیو (روز)", hint: "کانفیگ غیردستی که این مدت در هیچ سابی دیده نشد، آرشیو می‌شود." },

  reports_per_hour:        { def: 200,  min: 10,   max: 2000, step: 10,   grp: "rate",   fa: "سقف گزارش تجمعی در ساعت (هر دستگاه)", hint: "سقف کل گزارش‌های یک دستگاه در ساعت (مسیر batch)." },
  report_limit_per_hour:   { def: 20,   min: 1,    max: 500,  step: 1,    grp: "rate",   fa: "سقف گزارش تکی در ساعت (هر دستگاه)", hint: "سقف گزارش تک‌تک (/api/report)." },
};
const RULE_GROUP_FA = { serve: "پخش و سرو", proven: "تشخیص سالم و امتیاز", death: "مرگ و چرخهٔ عمر", rate: "نرخ و محدودیت" };
function ruleClamp(name, v) {
  const s = RULE_SPEC[name];
  if (!s) return null;
  const n = Number(v);
  if (!isFinite(n)) return null;
  const c = Math.min(s.max, Math.max(s.min, n));
  return s.step >= 1 ? Math.round(c) : Math.round(c * 1000) / 1000;
}
let rulesCache = { at: 0, val: null };
async function getRules(db) {
  const t = nowMs();
  if (rulesCache.val && t - rulesCache.at < 15000) return rulesCache.val;
  const out = {};
  for (const [k, s] of Object.entries(RULE_SPEC)) out[k] = s.def;
  try {
    await ensureSettingsTable(db);
    const rows = (await db.prepare(`SELECT key, value FROM settings WHERE key LIKE 'rule:%'`).all()).results || [];
    for (const r of rows) {
      const name = r.key.slice(5);
      const v = ruleClamp(name, r.value);
      if (v !== null) out[name] = v;
    }
  } catch (_) { /* defaults */ }
  rulesCache = { at: t, val: out };
  return out;
}
async function setRule(db, name, value) {
  const v = ruleClamp(name, value);
  if (v === null) return null;
  await ensureSettingsTable(db);
  await db.prepare(`INSERT INTO settings (key, value) VALUES (?, ?)
    ON CONFLICT(key) DO UPDATE SET value=excluded.value`).bind("rule:" + name, String(v)).run();
  rulesCache = { at: 0, val: null };
  return v;
}
const SEED_UPSTREAMS = [
  { url: "https://cdn.jsdelivr.net/gh/Epodonios/v2ray-configs@main/Splitted-By-Protocol/vless.txt", protocol: "vless" },
  { url: "https://cdn.jsdelivr.net/gh/Epodonios/v2ray-configs@main/Splitted-By-Protocol/ss.txt", protocol: "ss" },
];

// ── helpers ────────────────────────────────────────────────
const nowMs = () => Date.now();
const dayUTC = () => new Date().toISOString().slice(0, 10);

async function sha256hex(s) {
  const d = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(s));
  return [...new Uint8Array(d)].map((b) => b.toString(16).padStart(2, "0")).join("");
}
// identity = uri without #fragment (fragment is just a label, changes often)
function identityOf(uri) { const i = uri.indexOf("#"); return (i >= 0 ? uri.slice(0, i) : uri).trim(); }
function protocolOf(uri) { const i = uri.indexOf("://"); return i > 0 ? uri.slice(0, i).toLowerCase() : ""; }

function splitLinks(text) {
  return String(text || "").split(/[\r\n]+/).map((l) => l.trim()).filter((l) => l && !l.startsWith("#") && l.includes("://"));
}
function tryB64Decode(t) {
  // upstream files are whole-file base64 (verified: vless.txt 5870 links)
  const s = t.trim().replace(/\s+/g, "");
  if (!/^[A-Za-z0-9+/=]+$/.test(s) || s.length < 100) return null;
  try {
    const bin = atob(s);
    const bytes = Uint8Array.from(bin, (c) => c.charCodeAt(0));
    const dec = new TextDecoder().decode(bytes);
    return dec.includes("://") ? dec : null;
  } catch { return null; }
}
function parseInput(text) {
  const dec = tryB64Decode(text);
  return splitLinks(dec || text);
}
function json(data, status = 200) {
  return new Response(JSON.stringify(data), { status, headers: { "content-type": "application/json; charset=utf-8" } });
}
function b64encode(s) {
  const bytes = new TextEncoder().encode(s);
  let bin = "";
  for (let i = 0; i < bytes.length; i++) bin += String.fromCharCode(bytes[i]);
  return btoa(bin);
}
async function fetchT(url, timeoutMs = 15000) {
  const c = new AbortController();
  const t = setTimeout(() => c.abort(), timeoutMs);
  try { return await fetch(url, { signal: c.signal, headers: { "User-Agent": "zenmax-config/1.0" } }); }
  finally { clearTimeout(t); }
}

const ADMIN_HTML = "<!DOCTYPE html>\n<html lang=\"fa\" dir=\"rtl\">\n<head>\n<meta charset=\"utf-8\">\n<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n<title>پنل مدیریت ZenMax</title>\n<style>\n:root{\n  --bg:#0b0f16; --bg2:#0f1520; --card:#141c2b; --card2:#182234;\n  --line:#26334a; --line-soft:#1d2940;\n  --txt:#edf2f9; --mut:#8fa0b8; --mut2:#6b7d96;\n  --acc:#4da3ff; --acc-dim:#234a7c; --acc-soft:rgba(77,163,255,.12);\n  --ok:#3ecf6f; --ok-soft:rgba(62,207,111,.12);\n  --warn:#ffd84d; --warn-soft:rgba(255,216,77,.10);\n  --bad:#ff6b6b; --bad-soft:rgba(255,107,107,.12);\n  --radius:14px; --radius-s:9px;\n  --shadow:0 8px 28px rgba(0,0,0,.35);\n}\n*{box-sizing:border-box}\nbody{margin:0;background:radial-gradient(1200px 500px at 80% -10%,#16233a 0%,var(--bg) 55%) fixed,var(--bg);color:var(--txt);font-family:Tahoma,\"Segoe UI\",sans-serif;font-size:15px;line-height:1.7;-webkit-font-smoothing:antialiased}\n/* ── header ── */\nheader{position:sticky;top:0;z-index:5;background:rgba(20,28,43,.92);backdrop-filter:blur(10px);border-bottom:1px solid var(--line);padding:12px 18px;display:flex;gap:10px;align-items:center}\nheader h1{font-size:17px;margin:0;flex:1;display:flex;align-items:center;gap:10px}\nheader h1::before{content:\"\";width:10px;height:10px;border-radius:50%;background:var(--ok);box-shadow:0 0 10px var(--ok);flex:0 0 auto}\nmain{padding:16px 14px 60px;max-width:1024px;margin:0 auto}\n/* ── tabs ── */\n.tabs{display:flex;gap:8px;margin-bottom:16px;overflow-x:auto;position:sticky;top:57px;z-index:4;background:rgba(11,15,22,.9);backdrop-filter:blur(10px);padding:10px 2px}\n.tabs button{white-space:nowrap;background:var(--card);border:1px solid var(--line);color:var(--mut);border-radius:999px;padding:8px 16px;font-size:13.5px}\n.tabs button.on{background:linear-gradient(135deg,#2f7fe0,#4da3ff);border-color:transparent;color:#fff;box-shadow:0 4px 14px rgba(77,163,255,.35)}\n.tabs button:not(.on):hover{color:var(--txt);border-color:var(--acc-dim)}\n/* ── cards ── */\n.card{background:linear-gradient(180deg,var(--card2),var(--card));border:1px solid var(--line);border-radius:var(--radius);padding:16px;margin-bottom:14px;box-shadow:var(--shadow)}\n.card h2{font-size:15px;margin:0 0 12px;display:flex;align-items:center;gap:8px}\n.card h2::after{content:\"\";flex:1;height:1px;background:var(--line-soft)}\n.card p.msg{margin:0 0 10px}\n/* ── stat grid ── */\n.grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(128px,1fr));gap:10px}\n.stat{background:var(--bg2);border:1px solid var(--line);border-radius:var(--radius-s);padding:12px 8px;text-align:center;position:relative;overflow:hidden}\n.stat::before{content:\"\";position:absolute;top:0;right:0;left:0;height:3px;background:var(--line)}\n.stat b{font-size:22px;display:block;line-height:1.3}\n.stat span{font-size:12px;color:var(--mut)}\n.stat.good{border-color:rgba(62,207,111,.45)} .stat.good::before{background:var(--ok)} .stat.good b{color:var(--ok)}\n.stat.warn{border-color:rgba(255,216,77,.4)} .stat.warn::before{background:var(--warn)}\n.stat.bad{border-color:rgba(255,107,107,.5)} .stat.bad::before{background:var(--bad)} .stat.bad b{color:var(--bad)}\n/* ── tables ── */\ntable{width:100%;border-collapse:separate;border-spacing:0;font-size:13px}\nthead th{position:sticky;top:0;background:var(--card2)}\nth,td{padding:9px 8px;border-bottom:1px solid var(--line-soft);text-align:right;vertical-align:middle}\nth{color:var(--mut);font-weight:normal;font-size:12px;white-space:nowrap}\ntbody tr{transition:background .15s}\ntbody tr:hover{background:rgba(77,163,255,.06)}\ntbody tr:last-child td{border-bottom:0}\ntd{max-width:280px;overflow:hidden;text-overflow:ellipsis}\n/* ── forms ── */\ninput,textarea,select{width:100%;background:var(--bg2);border:1px solid var(--line);color:var(--txt);border-radius:var(--radius-s);padding:10px 12px;font-family:inherit;font-size:14px;margin-bottom:8px;transition:border-color .15s,box-shadow .15s}\ninput:focus,textarea:focus,select:focus{outline:none;border-color:var(--acc);box-shadow:0 0 0 3px var(--acc-soft)}\ntextarea{min-height:120px;direction:ltr;text-align:left;font-family:Consolas,monospace;font-size:13px}\nselect{cursor:pointer}\nbutton{background:linear-gradient(135deg,#2f7fe0,#4da3ff);border:0;color:#fff;font-weight:bold;border-radius:var(--radius-s);padding:10px 18px;font-family:inherit;font-size:14px;cursor:pointer;transition:transform .1s,box-shadow .15s,filter .15s;box-shadow:0 4px 14px rgba(77,163,255,.25)}\nbutton:hover{filter:brightness(1.1)}\nbutton:active{transform:scale(.97)}\nbutton.ghost{background:rgba(77,163,255,.08);border:1px solid var(--line);color:var(--txt);box-shadow:none}\nbutton.ghost:hover{border-color:var(--acc);background:var(--acc-soft)}\nbutton.danger{background:rgba(255,107,107,.08);border:1px solid rgba(255,107,107,.5);color:var(--bad);box-shadow:none}\nbutton.danger:hover{background:var(--bad-soft)}\nbutton:disabled{opacity:.45;cursor:default;transform:none}\nbutton.fit{padding:8px 14px;font-size:13px}\n/* ── layout helpers ── */\n.row{display:flex;gap:8px;align-items:center;flex-wrap:wrap}\n.row>*{flex:1}.row .fit{flex:0 0 auto}\n/* ── pills, scores, rows ── */\n.score{display:inline-block;min-width:46px;text-align:center;border-radius:7px;padding:3px 8px;font-weight:bold;font-size:12.5px}\n.s-hi{background:var(--ok-soft);color:var(--ok);border:1px solid rgba(62,207,111,.4)}\n.s-mid{background:var(--warn-soft);color:var(--warn);border:1px solid rgba(255,216,77,.35)}\n.s-lo{background:var(--bad-soft);color:var(--bad);border:1px solid rgba(255,107,107,.35)}\n.pill{font-size:11px;background:var(--bg2);border:1px solid var(--line);border-radius:20px;padding:3px 10px;color:var(--mut);white-space:nowrap}\n#login{max-width:420px;margin:70px auto;text-align:center}\n#login h2{justify-content:center} #login h2::after{display:none}\n.hidden{display:none!important}\n.msg{font-size:13px;color:var(--mut);margin-top:8px;min-height:20px}\n.msg.err{color:var(--bad);background:var(--bad-soft);border:1px solid rgba(255,107,107,.35);border-radius:var(--radius-s);padding:8px 12px}\n.msg.ok{color:var(--ok);background:var(--ok-soft);border:1px solid rgba(62,207,111,.35);border-radius:var(--radius-s);padding:8px 12px}\n.oprow{display:flex;gap:8px;align-items:center;padding:10px 4px;border-bottom:1px solid var(--line-soft)}\n.oprow:last-child{border-bottom:0}\n.oprow .nm{flex:1;min-width:0;overflow:hidden;text-overflow:ellipsis}\n.oprow small{color:var(--mut)}\n/* ── rules tab ── */\n.ruleRow{padding:10px 2px;border-bottom:1px solid var(--line-soft)}\n.ruleRow:last-child{border-bottom:0}\n.ruleTop{display:flex;justify-content:space-between;gap:8px;align-items:baseline}\n.ruleFa{font-size:14px;font-weight:600}\n.ruleDef{font-size:11.5px;color:var(--mut2);white-space:nowrap}\n.ruleHint{font-size:12px;color:var(--mut);margin-top:3px}\n.ruleRange{color:var(--mut2);direction:ltr;display:inline-block;white-space:nowrap}\n.ruleRow .row{margin-top:6px}\n.ruleRow .row input[type=number]{max-width:110px;text-align:center;direction:ltr;margin-bottom:0}\n.ruleRow .row button{min-width:44px}\n/* ── scrollbars / responsive ── */\n::-webkit-scrollbar{height:8px;width:8px}::-webkit-scrollbar-thumb{background:var(--line);border-radius:4px}::-webkit-scrollbar-track{background:transparent}\n@media (max-width:640px){\n  main{padding:12px 10px 60px}\n  .card{padding:13px}\n  .grid{grid-template-columns:repeat(auto-fit,minmax(104px,1fr))}\n  .stat b{font-size:18px}\n  table{font-size:12px}\n  th:nth-child(n+6),td:nth-child(n+6){display:none}\n}\n</style>\n</head>\n<body>\n<header><h1>🛠 پنل ZenMax</h1><button id=\"logoutBtn\" class=\"ghost fit hidden\" onclick=\"logout()\">خروج</button></header>\n<main>\n<div id=\"login\" class=\"card\">\n  <h2>ورود مدیر</h2>\n  <input id=\"tokenIn\" type=\"password\" placeholder=\"توکن ادمین (x-admin-token)\">\n  <button onclick=\"login()\">ورود</button>\n  <div id=\"loginMsg\" class=\"msg\"></div>\n</div>\n<div id=\"app\" class=\"hidden\">\n  <div class=\"tabs\">\n    <button id=\"t-dash\" class=\"on\" onclick=\"tab('dash')\">📊 داشبورد</button>\n    <button id=\"t-add\" onclick=\"tab('add')\">➕ افزودن کانفیگ</button>\n    <button id=\"t-sub\" onclick=\"tab('sub')\">🔗 ساب‌ها</button>\n    <button id=\"t-dev\" onclick=\"tab('dev')\">📱 دستگاه‌ها</button>\n    <button id=\"t-ops\" onclick=\"tab('ops')\">📡 اپراتورها</button>\n    <button id=\"t-rule\" onclick=\"tab('rule')\">⚙️ قوانین پخش</button>\n  </div>\n\n  <div id=\"p-dash\">\n    <div class=\"card\"><h2>تحلیل اپراتورها</h2>\n  <div class=\"row\"><select id=\"opPick\" class=\"fit\" style=\"max-width:200px\"></select>\n    <button class=\"ghost fit\" onclick=\"pickOp('')\">همه</button></div>\n  <div class=\"grid\" id=\"insightCards\" style=\"margin-top:10px\"></div>\n  <div id=\"opTable\" style=\"margin-top:10px\"></div>\n</div>\n<div class=\"card\"><h2>مسیر واقعی ترافیک (۲۴ ساعت)</h2>\n  <p class=\"msg\">اپراتور یعنی سیم‌کارت؛ این یعنی بِت‌ها واقعاً از کدام شبکه رد شدند.</p>\n  <div class=\"grid\" id=\"pathBox\"></div>\n</div>\n<div class=\"card\"><h2>کانفیگ‌ها</h2>\n  <div id=\"cfgBox\"></div>\n</div>\n    <div class=\"card\"><h2>وضعیت کلی</h2><div class=\"grid\" id=\"statsGrid\"></div><div class=\"msg\" id=\"dashMsg\"></div>\n    <div class=\"card\"><h2>🧨 ریست crowd</h2>\n  <div class=\"row\"><select id=\"resetOp\" class=\"fit\" style=\"max-width:180px\"></select>\n  <button class=\"danger fit\" onclick=\"resetOpCrowd()\">ریست اپراتور</button>\n  <button class=\"danger\" onclick=\"resetAllCrowd()\">ریست کل</button>\n  <button class=\"danger\" onclick=\"nukeConfigs()\">🧨 حذف همه کانفیگ‌ها</button></div>\n  <div class=\"msg\" id=\"resetMsg\"></div></div>\n</div>\n    <div class=\"card\"><h2>برترین‌های هر اپراتور</h2>\n      <div class=\"row\"><select id=\"topOp\" class=\"fit\" style=\"max-width:180px\"></select>\n      <button class=\"ghost fit\" onclick=\"loadTop()\">نمایش</button></div>\n      <table><thead><tr><th>امتیاز</th><th>پروتکل</th><th>✅/❌</th><th>پینگ</th><th></th></tr></thead>\n      <tbody id=\"topBody\"></tbody></table>\n    </div>\n  </div>\n\n  <div id=\"p-add\" class=\"hidden\">\n    <div class=\"card\"><h2>➕ تکی / گروهی (لینک مستقیم)</h2>\n      <textarea id=\"linksIn\" placeholder=\"vless://...&#10;ss://...&#10;(هر خط یک لینک، یا متن ساب base64)\"></textarea>\n      <button onclick=\"addLinks()\">افزودن</button><div class=\"msg\" id=\"addMsg\"></div>\n    </div>\n  </div>\n\n  <div id=\"p-sub\" class=\"hidden\">\n    <div class=\"card\"><h2>🔗 ثبت ساب جدید</h2>\n      <input id=\"subUrl\" dir=\"ltr\" placeholder=\"https://... (vless.txt / ss.txt / ...) \">\n      <div class=\"row\"><input id=\"subProto\" dir=\"ltr\" placeholder=\"protocol hint (اختیاری: vless/ss/...)\"><button class=\"fit\" onclick=\"addSource()\">ثبت</button></div>\n      <div class=\"msg\" id=\"subMsg\"></div>\n    </div>\n    <div class=\"card\"><h2>ساب‌های ثبت‌شده</h2><div id=\"srcList\"></div>\n      <div class=\"row\" style=\"margin-top:8px\"><button class=\"ghost\" onclick=\"refreshAll()\">🔄 پول همه (تکه‌تکه)</button></div>\n      <div class=\"msg\" id=\"refMsg\"></div>\n    </div>\n  </div>\n\n  <div id=\"p-dev\" class=\"hidden\">\n    <div class=\"card\"><h2>📱 دستگاه‌ها</h2><div class=\"row\"><button class=\"ghost fit\" onclick=\"loadDevs()\">🔄</button></div>\n      <table><thead><tr><th>دستگاه</th><th>model</th><th>مصرف</th><th>سهمیه</th><th>روز</th><th>اپراتور</th><th>نسخه</th><th>آخرین بازدید</th><th>وضعیت</th><th></th></tr></thead>\n      <tbody id=\"devBody\"></tbody></table><div class=\"msg\" id=\"devMsg\"></div></div>\n  </div>\n  <div id=\"p-ops\" class=\"hidden\">\n    <div class=\"card\"><h2>📡 اپراتورها</h2><div id=\"opsList\"></div></div>\n    <div class=\"card\"><h2>افزودن / ویرایش اپراتور</h2>\n      <div class=\"row\"><input id=\"opId\" dir=\"ltr\" placeholder=\"id (مثل: rtl)\"><input id=\"opFa\" placeholder=\"نام فارسی\"></div>\n      <div class=\"row\"><input id=\"opSort\" type=\"number\" placeholder=\"ترتیب\"><button class=\"fit\" onclick=\"saveOp()\">ذخیره</button></div>\n      <div class=\"msg\" id=\"opsMsg\"></div>\n    </div>\n  </div>\n\n  <div id=\"p-rule\" class=\"hidden\">\n    <div class=\"card\"><h2>⚙️ قوانین پخش و سلامت</h2>\n      <p class=\"msg\">همهٔ اعداد موتور پخش اینجاست: چه کانفیگی به کدام دستگاه برسد، کِی «سالم» حساب شود، کِی بمیرد و چه محدودیتی روی نرخ باشد. هر تغییر بلافاصله ذخیره می‌شود و از درخواست بعدی اپ اعمال می‌گردد.</p>\n      <div id=\"ruleGroups\"></div>\n      <div class=\"row\" style=\"margin-top:12px\">\n        <button class=\"fit\" onclick=\"saveRules()\">💾 ذخیرهٔ تغییرات</button>\n        <button class=\"ghost fit\" onclick=\"loadRules()\">↩️ بازگشت به مقادیر ذخیره‌شده</button>\n        <button class=\"ghost fit\" onclick=\"resetRules()\">♻️ همه پیش‌فرض</button>\n      </div>\n      <div class=\"msg\" id=\"ruleMsg\"></div>\n    </div>\n  </div>\n</div>\n</main>\n<script>\nlet TOK = localStorage.getItem('zm_admin') || '';\nasync function api(path, opt={}) {\n  const r = await fetch(path, {...opt, headers: {'x-admin-token': TOK, 'Content-Type': 'application/json', ...(opt.headers||{})}});\n  if (r.status === 401) throw new Error('توکن اشتباه است');\n  const t = await r.text();\n  try { return JSON.parse(t); } catch { return {raw: t}; }\n}\nfunction msg(id, t, ok) { const e = document.getElementById(id); e.textContent = t; e.className = 'msg' + (ok===true?' ok':ok===false?' err':''); }\nasync function login() {\n  TOK = document.getElementById('tokenIn').value.trim();\n  if (!TOK) return;\n  try {\n    await api('/admin/stats');\n    localStorage.setItem('zm_admin', TOK);\n    showApp();\n  } catch(e) { msg('loginMsg', e.message, false); }\n}\nfunction logout() { localStorage.removeItem('zm_admin'); TOK=''; location.reload(); }\nfunction showApp() {\n  document.getElementById('login').classList.add('hidden');\n  document.getElementById('app').classList.remove('hidden');\n  document.getElementById('logoutBtn').classList.remove('hidden');\n  loadDash();\n}\nfunction tab(n) {\n  for (const t of ['dash','add','sub','ops','dev','rule']) {\n    document.getElementById('p-'+t).classList.toggle('hidden', t!==n);\n    document.getElementById('t-'+t).classList.toggle('on', t===n);\n  }\n  if (n==='dash') { loadDash(); renderInsights(); renderCfgTable(); }\n  if (n==='ops') loadOps();\n  if (n==='dev') loadDevs();\n  if (n==='sub') loadSrcs();\n  if (n==='rule') loadRules();\n}\nfunction scoreCls(s){ return s>=0.6?'s-hi':s>=0.35?'s-mid':'s-lo'; }\n// ── dashboard: operator picker + stat cards + config table ──────────────\n// state.op     : '' = all operators, otherwise an operator id\n// state.filter : all | proven | untested | dead\n// state.sort   : score | median | served | runs | last_seen\nlet OP_PICK = '';\nlet CFG_FILTER = 'all';\nlet CFG_SORT = 'score';\nlet CFG_DIR = 'desc';\nlet CFG_Q = '';\n\nfunction renderInsights() {\n  var box = document.getElementById('insightCards');\n  var sel = document.getElementById('opPick');\n  var pathBox = document.getElementById('pathBox');\n  if (!box) return;\n  api('/admin/insights' + (OP_PICK ? '?op=' + OP_PICK : '')).then(function (d) {\n    var h = '';\n    h += '<div class=\"stat\"><b>' + d.total + '</b><span>کانفیگ فعال</span></div>';\n    h += '<div class=\"stat\"><b>' + d.proven + '</b><span>تست‌شده</span></div>';\n    var healthyCls = d.proven === 0 ? '' : (d.healthy / d.proven >= 0.5 ? ' good' : (d.healthy / d.proven >= 0.2 ? ' warn' : ' bad'));\n    h += '<div class=\"stat' + healthyCls + '\"><b>' + d.healthy + '</b><span>سالم (امتیاز≥۰.۵)</span></div>';\n    h += '<div class=\"stat warn\"><b>' + d.weak + '</b><span>ضعیف (۰.۱۵-۰.۵)</span></div>';\n    if (d.tested_bad !== undefined) { h += '<div class=\"stat warn\"><b>' + d.tested_bad + '</b><span>تست‌شدهِ بد</span></div>'; }\n    if (d.near_death > 0) { h += '<div class=\"stat warn\"><b>' + d.near_death + '</b><span>در آستانهٔ مرگ</span></div>'; }\n    if (d.dead_for_op !== null && d.dead_for_op !== undefined) { h += '<div class=\"stat\"><b>' + d.dead_for_op + '</b><span>مرده (این اپراتور)</span></div>'; }\n    h += '<div class=\"stat\"><b>' + d.untested + '</b><span>تست‌نشده</span></div>';\n    h += '<div class=\"stat\"><b>' + (d.avg_score === null ? '—' : d.avg_score) + '</b><span>میانگین امتیاز</span></div>';\n    h += '<div class=\"stat\"><b>' + (d.avg_median_ms === null ? '—' : d.avg_median_ms) + '</b><span>میانه پینگ (ms)</span></div>';\n    h += '<div class=\"stat\"><b>' + (d.worst_median_ms === null ? '—' : d.worst_median_ms) + '</b><span>بدترین پینگ</span></div>';\n    h += '<div class=\"stat\"><b>' + d.devices_24h + '</b><span>دستگاه ۲۴س</span></div>';\n    h += '<div class=\"stat\"><b>' + d.reports_24h + '</b><span>گزارش ۲۴س</span></div>';\n    box.innerHTML = h;\n    // per-operator table (only meaningful in the global view)\n    var tbl = document.getElementById('opTable');\n    if (tbl) {\n      var t = '<table><thead><tr><th>اپراتور</th><th>فعال</th><th>سالم</th><th>تست‌نشده</th><th>بد</th><th>مرده</th><th>آستانه</th><th>دستگاه۲۴س</th><th></th></tr></thead><tbody>';\n      for (var i = 0; i < d.operators.length; i++) {\n        var o = d.operators[i];\n        t += '<tr><td>' + o.name_fa + '</td><td>' + o.live + '</td><td>' + o.proven +\n             '</td><td>' + o.untested + '</td><td>' + (o.tested_bad || 0) + '</td><td>' + (o.dead || 0) + '</td><td>' + (o.threshold || 3) + '</td><td>' + o.devices_24h + '</td>' +\n             '<td><button class=\"ghost fit\" onclick=\"pickOp(\\'' + o.id + '\\')\">انتخاب</button></td></tr>';\n      }\n      t += '</tbody></table>';\n      tbl.innerHTML = t;\n    }\n    if (pathBox) {\n      var p = '';\n      if (!d.paths_24h || !d.paths_24h.length) {\n        p = '<div class=\"msg\">هنوز مسیر ترافیکی ثبت نشده — گزارش‌ها با path_as_org می‌آیند.</div>';\n      } else {\n        for (var j = 0; j < d.paths_24h.length; j++) {\n          var r = d.paths_24h[j];\n          p += '<div class=\"stat\"><b>' + r.n + '</b><span>' + esc(r.org) + '</span></div>';\n        }\n      }\n      pathBox.innerHTML = p;\n    }\n  }).catch(function (e) { box.innerHTML = '<div class=\"msg\">' + e.message + '</div>'; });\n}\n\nfunction pickOp(id) { OP_PICK = (id === OP_PICK) ? '' : id; if (OP_PICK === '') OP_PICK = id === 'all' ? '' : id; refreshOpSelect(); renderInsights(); renderCfgTable(); }\n\nfunction refreshOpSelect() {\n  var sel = document.getElementById('opPick');\n  if (!sel) return;\n  if (!sel.dataset.filled) {\n    api('/admin/operators').then(function (d) {\n      var h = '<option value=\"\">همهٔ اپراتورها</option>';\n      for (var i = 0; i < d.operators.length; i++) {\n        h += '<option value=\"' + d.operators[i].id + '\">' + d.operators[i].name_fa + '</option>';\n      }\n      sel.innerHTML = h;\n      sel.dataset.filled = '1';\n      sel.value = OP_PICK;\n      sel.onchange = function () { OP_PICK = sel.value; renderInsights(); renderCfgTable(); };\n    });\n  } else {\n    sel.value = OP_PICK;\n  }\n}\n\nfunction fmtMs(v) { return (v === null || v === undefined) ? '—' : v + 'ms'; }\nfunction ago(ts) {\n  if (!ts) return '—';\n  var s = Math.floor((Date.now() - ts) / 1000);\n  if (s < 60) return s + 'ث';\n  if (s < 3600) return Math.floor(s / 60) + 'د';\n  if (s < 86400) return Math.floor(s / 3600) + 'س';\n  return Math.floor(s / 86400) + 'ر';\n}\n\nfunction cfgQuery() {\n  var q = '?filter=' + CFG_FILTER + '&sort=' + CFG_SORT + '&dir=' + CFG_DIR + '&limit=100';\n  if (OP_PICK) q += '&op=' + OP_PICK;\n  if (CFG_Q) q += '&q=' + encodeURIComponent(CFG_Q);\n  return q;\n}\n\nfunction renderCfgTable() {\n  var box = document.getElementById('cfgBox');\n  if (!box) return;\n  api('/admin/configs/list' + cfgQuery()).then(function (d) {\n    var head = '<div class=\"row\" style=\"margin-bottom:8px\">' +\n      '<input id=\"cfgQ\" dir=\"ltr\" placeholder=\"جست‌وجوی نشانی…\" value=\"' + esc(CFG_Q) + '\" style=\"flex:1;margin:0\">' +\n      '<select id=\"cfgF\" class=\"fit\" style=\"max-width:120px\">' +\n        ['all:همه', 'proven:سالمِ تست‌شده', 'untested:تست‌نشده', 'dead:مرده', 'live:سالم و تازه']\n          .map(function (o) { var p = o.split(':'); return '<option value=\"' + p[0] + '\"' + (CFG_FILTER === p[0] ? ' selected' : '') + '>' + p[1] + '</option>'; }).join('') +\n      '</select>' +\n      '<select id=\"cfgS\" class=\"fit\" style=\"max-width:130px\">' +\n        [['score', 'امتیاز'], ['median', 'پینگ'], ['runs', 'تعداد اجرا'], ['served', 'تعداد سرو'], ['last_seen', 'آخرین سرو']]\n          .map(function (o) { return '<option value=\"' + o[0] + '\"' + (CFG_SORT === o[0] ? ' selected' : '') + '>' + o[1] + '</option>'; }).join('') +\n      '</select>' +\n      '<button class=\"ghost fit\" onclick=\"toggleDir()\">' + (CFG_DIR === 'desc' ? '▼' : '▲') + '</button>' +\n      '</div>';\n    var t = '<table><thead><tr><th>سورس</th><th>پروتکل</th><th>امتیاز</th><th>پینگ</th><th>اجرا</th><th>دستگاه</th><th>سرو</th><th>وضعیت</th></tr></thead><tbody>';\n    for (var i = 0; i < d.rows.length; i++) {\n      var r = d.rows[i];\n      var tag = (r.health === 'dead') ? '💀 مرده (این اپراتور)' : ((r.stale || r.archived) ? '❌ مرده' : (r.score > 0.15 ? '✅ سالم' : '🧪 تست‌نشده'));\n      var sc = (r.score === null || r.score === undefined) ? '—' : r.score;\n      t += '<tr>' +\n        '<td>' + esc(r.source) + '</td><td>' + esc(r.protocol || '—') + '</td>' +\n        '<td>' + sc + '</td><td>' + fmtMs(r.median_ms) + '</td>' +\n        '<td>' + (r.ok || 0) + '/' + (r.fail || 0) + '</td>' +\n        '<td>' + (r.devices === null ? '—' : r.devices) + '</td>' +\n        '<td>' + r.served_count + ' · ' + ago(r.last_seen) + '</td>' +\n        '<td>' + tag + '</td></tr>';\n    }\n    t += '</tbody></table>';\n    t += '<div class=\"msg\">' + d.matched + ' مورد یافت شد' + (OP_PICK ? ' برای «' + opName(OP_PICK) + '»' : '') + '</div>';\n    box.innerHTML = head + t;\n    var f = document.getElementById('cfgF'); if (f) f.onchange = function () { CFG_FILTER = f.value; renderCfgTable(); };\n    var s = document.getElementById('cfgS'); if (s) s.onchange = function () { CFG_SORT = s.value; renderCfgTable(); };\n    var qi = document.getElementById('cfgQ');\n    if (qi) qi.oninput = function () { CFG_Q = qi.value; clearTimeout(qi._t); qi._t = setTimeout(renderCfgTable, 350); };\n  }).catch(function (e) { box.innerHTML = '<div class=\"msg\">' + e.message + '</div>'; });\n}\n\nfunction toggleDir() { CFG_DIR = CFG_DIR === 'desc' ? 'asc' : 'desc'; renderCfgTable(); }\n\nfunction opName(id) {\n  var sel = document.getElementById('opPick');\n  if (sel && sel.options) {\n    for (var i = 0; i < sel.options.length; i++) if (sel.options[i].value === id) return sel.options[i].text;\n  }\n  return id;\n}\n\nfunction esc(s) {\n  return String(s === null || s === undefined ? '' : s)\n    .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');\n}async function loadDash() {\n  try {\n    const [stats, ops] = await Promise.all([api('/admin/stats'), api('/admin/operators')]);\n    const g = document.getElementById('statsGrid');\n    let h = `<div class=\"stat\"><b>${stats.pool}</b><span>کل پول</span></div><div class=\"stat\"><b>${stats.devices}</b><span>دستگاه</span></div>`;\n    h += `<div class=\"stat\"><b>${stats.disabled_configs||0}</b><span>غیرفعال</span></div>`;\n    for (const o of ops.operators) {\n      const c = (stats.healthy_by_operator||{})[o.id] || 0;\n      h += `<div class=\"stat\"><b>${c}</b><span>${o.name_fa}${o.enabled?'':' (خاموش)'}</span></div>`;\n    }\n    g.innerHTML = h;\n    refreshOpSelect();\n    renderInsights();\n    renderCfgTable();\n    const sel = document.getElementById('topOp');\n    sel.innerHTML = ops.operators.map(o=>`<option value=\"${o.id}\">${o.name_fa}</option>`).join('');\n    loadTop();\n  } catch(e) { msg('dashMsg', e.message, false); }\n}\nasync function loadResetOps() {\n  try {\n    const d = await api('/admin/operators');\n    var h = '';\n    for (var k = 0; k < d.operators.length; k++) { h += '<option value=\"' + d.operators[k].id + '\">' + d.operators[k].name_fa + '</option>'; }\n    document.getElementById('resetOp').innerHTML = h;\n  } catch(e) {}\n}\nasync function resetOpCrowd() {\n  const op = document.getElementById('resetOp').value;\n  if (!op || !confirm('ریست آمار «'+op+'»؟ (reports+stats پاک می‌شود)')) return;\n  try {\n    const d = await api('/admin/crowd/reset', {method:'POST', body: JSON.stringify({operator: op})});\n    msg('resetMsg', ('✅ '+d.deleted_reports+' reports, '+d.cleared_stats+' stats (audited)'), true);\n    loadDash();\n  } catch(e) { msg('resetMsg', e.message, false); }\n}\nasync function nukeConfigs() {\n  const w = prompt('⚠️ آخرین chance: همه کانفیگ‌ها، آمار و گزارش‌ها پاک می‌شود.\\nبرای تایید کلمه زیر را بنویسید:\\n\\nDELETE ALL', '');\n  if (!w || w.trim() !== 'DELETE ALL') { msg('resetMsg', 'لغو شد (کلمه تایید مطابقت نداشت).', false); return; }\n  if (!confirm('⚠️ مطمئنی؟ پول خالی می‌شود تا رفرش بعدی ساب‌ها.')) return;\n  msg('resetMsg', 'در حال پاک‌سازی…');\n  try {\n    const d = await api('/admin/configs/nuke', {method:'POST', body: JSON.stringify({confirm:'DELETE ALL'})});\n    msg('resetMsg', ('🧨 ' + d.deleted_configs + ' کانفیگ، ' + d.cleared_stats + ' آمار، ' + d.deleted_reports + ' گزارش حذف شد (audited)'), true);\n    loadDash();\n  } catch(e) { msg('resetMsg', e.message, false); }\n}\nasync function resetAllCrowd() {\n  if (!confirm('ریست کل crowd؟ (همه reports+stats پاک می‌شود!)')) return;\n  if (!confirm('مطمئنی؟ این عمل قابل بازگشت نیست.')) return;\n  try {\n    const d = await api('/admin/crowd/reset', {method:'POST', body: JSON.stringify({})});\n    msg('resetMsg', ('✅ '+d.deleted_reports+' reports, '+d.cleared_stats+' stats (audited)'), true);\n    loadDash();\n  } catch(e) { msg('resetMsg', e.message, false); }\n}\n\nasync function loadTop() {\n  try { loadResetOps(); } catch(e) {}\n  const op = document.getElementById('topOp').value || 'general';\n  try {\n    const d = await api('/admin/configs/top?op='+encodeURIComponent(op)+'&limit=50');\n    const tb = document.getElementById('topBody');\n    if (!d.configs.length) { tb.innerHTML = '<tr><td colspan=5 style=\"color:var(--mut)\">هنوز ریپورتی برای این اپراتور نیست</td></tr>'; return; }\n    tb.innerHTML = d.configs.map(c=>`<tr><td><span class=\"score ${scoreCls(c.score)}\">${c.score.toFixed(2)}</span></td><td><span class=\"pill\">${c.protocol}</span></td><td>${c.success}/${c.fail}</td><td>${c.avg_delay}ms</td><td><button class=\"danger\" onclick=\"disCfg('${c.hash}')\">حذف</button></td></tr>`).join('');\n  } catch(e) { msg('dashMsg', e.message, false); }\n}\nasync function disCfg(hash) {\n  if (!confirm('این کانفیگ مخفی شود؟')) return;\n  await api('/admin/configs/disable', {method:'POST', body: JSON.stringify({hash})});\n  loadTop(); loadDash();\n}\nasync function addLinks() {\n  const t = document.getElementById('linksIn').value.trim();\n  if (!t) return;\n  msg('addMsg', 'در حال ارسال…');\n  try {\n    const d = await api('/admin/configs/add', {method:'POST', body: JSON.stringify({text: t})});\n    msg('addMsg', `✅ ${d.added} کانفیگ اضافه شد`, true);\n    document.getElementById('linksIn').value='';\n    loadDash();\n  } catch(e) { msg('addMsg', e.message, false); }\n}\nasync function addSource() {\n  const url = document.getElementById('subUrl').value.trim();\n  if (!url) return;\n  const protocol = document.getElementById('subProto').value.trim();\n  try {\n    await api('/admin/sources/add', {method:'POST', body: JSON.stringify({url, protocol})});\n    msg('subMsg', '✅ ثبت شد — حالا «پول» را بزن', true);\n    document.getElementById('subUrl').value='';\n    loadSrcs();\n  } catch(e) { msg('subMsg', e.message, false); }\n}\nasync function loadSettings() {\n  try {\n    var s = await api('/admin/settings');\n    document.getElementById('setQuota').value = Math.round(s.quota_bytes / 1073741824);\n    document.getElementById('setPeriod').value = s.period_days;\n    msg('setMsg', 'defaults for new devices: GB / days', null);\n  } catch(e) { msg('setMsg', e.message, false); }\n}\nasync function saveSettings() {\n  var q = parseFloat(document.getElementById('setQuota').value);\n  var p = parseInt(document.getElementById('setPeriod').value, 10);\n  try {\n    await api('/admin/settings', {method:'POST', body: JSON.stringify({quota_bytes: Math.round(q * 1073741824), period_days: p})});\n    msg('setMsg', 'saved', true);\n  } catch(e) { msg('setMsg', e.message, false); }\n}\nasync function setQuota(id) {\n  var q = prompt('quota GB for this device (empty = global default):');\n  if (q === null) return;\n  var qb = q.trim() === '' ? null : Math.round(parseFloat(q) * 1073741824);\n  if (qb !== null && !(qb > 0)) return;\n  await api('/admin/devices/quota', {method:'POST', body: JSON.stringify({device_id: id, quota_bytes: qb})});\n  loadDevs();\n}\nasync function resetUsage(id) {\n  if (!confirm('restart cycle for this device now?')) return;\n  await api('/admin/devices/reset-usage', {method:'POST', body: JSON.stringify({device_id: id})});\n  loadDevs();\n}\nasync function loadSrcs() {\n  try {\n    var d = await api('/admin/sources');\n    var el = document.getElementById('srcList');\n    if (!d.sources.length) { el.innerHTML = 'none'; return; }\n    var h = '';\n    for (var i = 0; i < d.sources.length; i++) {\n      var s = d.sources[i];\n      var short = String(s.url).length > 48 ? String(s.url).slice(0, 48) + '...' : s.url;\n      h += '<div class=oprow><div class=nm>' + short + ' <small>' + s.id + ' | ' + (s.protocol || 'auto') + ' | got ' + (s.last_count || 0) + '</small></div>';\n      h += '<button data-s=' + (s.enabled ? 'off' : 'on') + ' data-id=' + s.id + '>' + (s.enabled ? 'ON' : 'OFF') + '</button> ';\n      h += '<button data-a=pull data-id=' + s.id + '>⟳</button> ' + '<button data-a=edit data-id=' + s.id + '>✎</button> ' + '<button data-s=del data-id=' + s.id + '>X</button></div>';\n    }\n    el.innerHTML = h;\n    var btns = el.querySelectorAll('button[data-s],button[data-a]');\n    for (var j = 0; j < btns.length; j++) {\n      (function(x) {\n        var act = x.getAttribute('data-s') || x.getAttribute('data-a');\n        var sid = x.getAttribute('data-id');\n        x.addEventListener('click', function() {\n          if (act === 'del') delSrc(sid);\n          else if (act === 'pull') pullSrc(sid);\n          else if (act === 'edit') editSrc(sid);\n          else toggleSrc(sid, act === 'on');\n        });\n      })(btns[j]);\n    }\n  } catch(e) { msg('refMsg', e.message, false); }\n}\nasync function pullSrc(id) {\n  msg('refMsg', 'در حال پول…');\n  try {\n    const d = await api('/admin/sources/refresh?id='+id, {method:'POST'});\n    const r = (d.sources||[])[0];\n    msg('refMsg', r && r.count ? ('✅ ساب '+r.id+': '+r.count.imported+'/'+r.count.total) : ('⚠️ '+(r?r.error:'?')), !!(r && r.count));\n    loadSrcs();\n  } catch(e) { msg('refMsg', e.message, false); }\n}\nasync function editSrc(id) {\n  try {\n    const all = await api('/admin/sources');\n    const cur = (all.sources||[]).find(x=>String(x.id)===String(id));\n    if (!cur) return;\n    const url = prompt('آدرس جدید ساب:', cur.url);\n    if (!url || url.trim() === cur.url) return;\n    await api('/admin/sources/update', {method:'POST', body: JSON.stringify({id: parseInt(id, 10), url: url.trim()})});\n    loadSrcs();\n  } catch(e) { msg('refMsg', e.message, false); }\n}\n\nasync function toggleSrc(id, en) {\n  await api('/admin/sources/toggle', {method:'POST', body: JSON.stringify({id: parseInt(id, 10), enabled: en})});\n  loadSrcs();\n}\nasync function delSrc(id) {\n  if (!confirm('remove this source? (its configs stay)')) return;\n  await api('/admin/sources/delete', {method:'POST', body: JSON.stringify({id: parseInt(id, 10)})});\n  loadSrcs();\n}\nasync function refreshAll() {\n  msg('refMsg', 'در حال پول… (کمی طول می‌کشد)');\n  try {\n    const d = await api('/admin/sources/refresh', {method:'POST'});\n    msg('refMsg', '✅ ' + d.sources.map(s=>`ساب ${s.id}: ${s.count? s.count.imported+'/'+s.count.total : s.error}`).join(' | '), true);\n    loadDash();\n  } catch(e) { msg('refMsg', e.message, false); }\n}\nasync function loadOps() {\n  try {\n    const d = await api('/admin/operators');\n    document.getElementById('opsList').innerHTML = d.operators.map(o=>\n      `<div class=\"oprow\"><div class=\"nm\">${o.name_fa} <small>${o.id} • ترتیب ${o.sort}</small></div>\n       <button class=\"ghost fit\" onclick=\"toggleOp('${o.id}',${o.enabled?0:1})\">${o.enabled?'خاموش':'روشن'}</button>\n       <button class=\"ghost fit\" onclick=\"thrOp('${o.id}',${o.death_threshold ?? 3},-1)\">−</button><span class=\"pill\">آستانه ${o.death_threshold ?? 3}</span><button class=\"ghost fit\" onclick=\"thrOp('${o.id}',${o.death_threshold ?? 3},1)\">+</button></div>`).join('');\n  } catch(e) { msg('opsMsg', e.message, false); }\n}\nasync function toggleOp(id, en) {\n  await api('/admin/operators', {method:'POST', body: JSON.stringify({id, enabled: !!en})});\n  loadOps(); loadDash();\n}\nasync function thrOp(id, cur, d) {\n  const v = Math.min(10, Math.max(1, (parseInt(cur, 10) || 3) + d));\n  try {\n    await api('/admin/operators', {method:'POST', body: JSON.stringify({id, death_threshold: v})});\n    loadOps(); loadDash();\n  } catch(e) { msg('opsMsg', e.message, false); }\n}\nasync function saveOp() {\n  const id = document.getElementById('opId').value.trim().toLowerCase();\n  const name_fa = document.getElementById('opFa').value.trim();\n  const sort = parseInt(document.getElementById('opSort').value, 10);\n  if (!id) { msg('opsMsg', 'id لازم است', false); return; }\n  const body = {id};\n  if (name_fa) body.name_fa = name_fa;\n  if (!isNaN(sort)) body.sort = sort;\n  try {\n    const d = await api('/admin/operators', {method:'POST', body: JSON.stringify(body)});\n    msg('opsMsg', `✅ ذخیره شد: ${d.operator.name_fa}`, true);\n    loadOps();\n  } catch(e) { msg('opsMsg', e.message, false); }\n}\nasync function loadDevs() {\n  try {\n    var d = await api('/admin/devices');\n    var tb = document.getElementById('devBody');\n    if (!d.devices.length) { tb.innerHTML = '<tr><td colspan=10>none</td></tr>'; return; }\n    var h = '';\n    for (var i = 0; i < d.devices.length; i++) {\n      var v = d.devices[i];\n      var id = String(v.device_id);\n      var sh = id.length > 24 ? id.slice(0, 24) + '...' : id;\n      var when = v.last_seen ? new Date(v.last_seen).toLocaleString() : '';\n      var b1 = v.blocked ? 'unblock' : 'block';\n      var i1 = v.blocked ? '&#9654;' : '&#10074;&#10074;';\n      h += '<tr><td>' + sh + '</td><td>' + (v.phone_model || '') + '</td><td>' + (v.operator || '') + '</td><td>' + (v.app_version || '') + '</td><td>' + when + '</td><td>' + (v.blocked ? 'paused' : 'active') + '</td><td>';\n      h += '<button data-a=' + b1 + ' data-id=' + id + '>' + i1 + '</button> ';\n      h += '<button data-a=del data-id=' + id + '>&#128465;</button>';\n      h += '</td></tr>';\n    }\n    tb.innerHTML = h;\n    var btns = tb.querySelectorAll('button[data-a]');\n    for (var j = 0; j < btns.length; j++) {\n      (function(el) {\n        var act = el.getAttribute('data-a');\n        var did = el.getAttribute('data-id');\n        el.addEventListener('click', function() {\n          if (act === 'block') blockDev(did);\n          else if (act === 'unblock') unblockDev(did);\n          else if (act === 'del') delDev(did);\n        });\n      })(btns[j]);\n    }\n  } catch(e) { msg('devMsg', e.message, false); }\n}\nasync function blockDev(id) {\n  if (!confirm('pause this device? (cuts configs, reports, usage)')) return;\n  await api('/admin/devices/block', {method:'POST', body: JSON.stringify({device_id: id})});\n  loadDevs();\n}\nasync function unblockDev(id) {\n  await api('/admin/devices/unblock', {method:'POST', body: JSON.stringify({device_id: id})});\n  loadDevs();\n}\nasync function delDev(id) {\n  if (!confirm('delete this device data? (does NOT block it)')) return;\n  await api('/admin/devices/delete', {method:'POST', body: JSON.stringify({device_id: id})});\n  loadDevs();\n}\n// ── rules tab: everything the serve/health engine reads ───────────────────\nvar RULE_SPEC = null, RULE_GROUPS = null, RULE_VALS = null;\nasync function loadRules() {\n  try {\n    var d = await api('/admin/rules');\n    RULE_SPEC = d.spec; RULE_GROUPS = d.groups || {}; RULE_VALS = d.rules;\n    renderRules();\n  } catch(e) { msg('ruleMsg', e.message, false); }\n}\nfunction renderRules() {\n  var box = document.getElementById('ruleGroups');\n  var order = ['serve','proven','death','rate'];\n  var h = '';\n  for (var gi = 0; gi < order.length; gi++) {\n    var g = order[gi];\n    var has = false;\n    var body = '';\n    for (var name in RULE_SPEC) {\n      var s = RULE_SPEC[name];\n      if (s.grp !== g) continue;\n      has = true;\n      var v = RULE_VALS[name] != null ? RULE_VALS[name] : s.def;\n      body += '<div class=\"ruleRow\">'\n        + '<div class=\"ruleTop\"><span class=\"ruleFa\">' + s.fa + '</span>'\n        + '<span class=\"ruleDef\">پیش‌فرض ' + s.def + '</span></div>'\n        + '<div class=\"row\">'\n        + '<button class=\"ghost fit\" onclick=\"bumpRule(\\'' + name + '\\',-1)\">−</button>'\n        + '<input id=\"r_' + name + '\" type=\"number\" step=\"' + s.step + '\" min=\"' + s.min + '\" max=\"' + s.max + '\" value=\"' + v + '\">'\n        + '<button class=\"ghost fit\" onclick=\"bumpRule(\\'' + name + '\\',1)\">+</button>'\n        + '</div>'\n        + '<div class=\"ruleHint\">' + (s.hint || '') + ' <span class=\"ruleRange\">[' + s.min + '..' + s.max + ']</span></div>'\n        + '</div>';\n    }\n    if (has) h += '<div class=\"card\" style=\"margin-top:12px\"><h2>' + (RULE_GROUPS[g] || g) + '</h2>' + body + '</div>';\n  }\n  box.innerHTML = h;\n}\nfunction bumpRule(name, dir) {\n  var el = document.getElementById('r_' + name), s = RULE_SPEC[name];\n  var cur = parseFloat(el.value); if (isNaN(cur)) cur = s.def;\n  var dp = s.step >= 1 ? 0 : String(s.step).split('.')[1].length;\n  var next = Math.round((cur + dir * s.step) * Math.pow(10, dp)) / Math.pow(10, dp);\n  next = Math.min(s.max, Math.max(s.min, next));\n  el.value = next;\n}\nasync function saveRules() {\n  var patch = {};\n  for (var name in RULE_SPEC) {\n    var el = document.getElementById('r_' + name);\n    if (el) patch[name] = el.value;\n  }\n  try {\n    var d = await api('/admin/rules', {method:'POST', body: JSON.stringify({rules: patch})});\n    if (d.rejected && d.rejected.length) msg('ruleMsg', 'ذخیره شد؛ رد‌شده‌ها: ' + JSON.stringify(d.rejected), false);\n    else msg('ruleMsg', '✓ ذخیره شد و روی درخواست‌های بعدی اپ اعمال می‌شود', true);\n    if (d.rules) { RULE_VALS = d.rules; renderRules(); }\n  } catch(e) { msg('ruleMsg', e.message, false); }\n}\nasync function resetRules() {\n  if (!confirm('همهٔ قوانین به مقدار پیش‌فرض برگردد؟')) return;\n  var patch = {};\n  for (var name in RULE_SPEC) patch[name] = RULE_SPEC[name].def;\n  try {\n    var d = await api('/admin/rules', {method:'POST', body: JSON.stringify({rules: patch})});\n    if (d.rules) { RULE_VALS = d.rules; renderRules(); }\n    msg('ruleMsg', '♻️ همه به پیش‌فرض برگشت', true);\n  } catch(e) { msg('ruleMsg', e.message, false); }\n}\nif (TOK) { document.getElementById('tokenIn').value = TOK; login(); }\n</script>\n</body>\n</html>\n";

// ── operators (server-driven) ──────────────────────────────
async function getOperators(db) {
  const dthr = await (async () => { try { return (await getRules(db)).default_death_threshold || 3; } catch (_) { return 3; } })();
  try {
    let rows;
    try {
      rows = (await db.prepare(`SELECT id, name_fa, enabled, sort, mncs, death_threshold FROM operators ORDER BY sort ASC`).all()).results || [];
    } catch (_) {
      // Pre-threshold DB: column missing — same rows, default threshold.
      rows = (await db.prepare(`SELECT id, name_fa, enabled, sort, mncs FROM operators ORDER BY sort ASC`).all()).results || [];
      for (const r of rows) r.death_threshold = dthr;
    }
    if (rows.length > 0) {
      // W2: operators carry mncs[] (server-driven map; app E TODO consumes it).
      for (const r of rows) {
        try { r.mncs = JSON.parse(r.mncs || "[]"); } catch { r.mncs = []; }
        const t = parseInt(r.death_threshold, 10);
        r.death_threshold = (t >= 1 && t <= 10) ? t : dthr;
      }
      return rows;
    }
  } catch (_) { /* table missing on old DB — seed below */ }
  return FALLBACK_OPERATORS.map((o) => ({ ...o, mncs: [] }));
}

/** Per-operator death thresholds {id: n}, default from rules. One cheap query. */
async function getThresholds(db) {
  const map = {};
  let dflt = 3;
  try { dflt = (await getRules(db)).default_death_threshold || 3; } catch (_) {}
  try {
    for (const o of await getOperators(db)) map[o.id] = o.death_threshold || dflt;
  } catch (_) {}
  return map;
}
async function ensureOperators(db) {
  await db.prepare(`CREATE TABLE IF NOT EXISTS operators (
    id TEXT PRIMARY KEY, name_fa TEXT NOT NULL, enabled INTEGER NOT NULL DEFAULT 1, sort INTEGER NOT NULL DEFAULT 99,
    mncs TEXT NOT NULL DEFAULT '[]'
  )`).run();
  for (const o of FALLBACK_OPERATORS) {
    await db.prepare(`INSERT OR IGNORE INTO operators (id, name_fa, enabled, sort) VALUES (?, ?, ?, ?)`)
      .bind(o.id, o.name_fa, o.enabled, o.sort).run();
  }
  // W2: backfill MNC hints (same seed as ensureCrowdTables; both are
  // blank-only so neither clobbers admin edits).
  const mncSeed = { mci: '["11"]', mtn: '["35"]', sht: '["08"]', sam: '["10"]' };
  for (const [id, mncs] of Object.entries(mncSeed)) {
    try {
      await db.prepare(`UPDATE operators SET mncs=? WHERE id=? AND (mncs IS NULL OR mncs='[]')`)
        .bind(mncs, id).run();
    } catch (_) {}
  }
  // Per-operator death threshold (consecutive misses before 'dead').
  // Admin-tunable 1..10, default 3. Blank-only fill, never clobbers edits.
  try { await db.prepare(`ALTER TABLE operators ADD COLUMN death_threshold INTEGER NOT NULL DEFAULT 3`).run(); } catch (_) {}
}
async function isKnownOperator(db, op) {
  const ops = await getOperators(db);
  return ops.some((o) => o.id === op);
}

// Blocked devices kill-switch. Missing table (pre-migration) = not blocked.
async function ensureBlockedTable(db) {
  await db.prepare('CREATE TABLE IF NOT EXISTS blocked_devices (device_id TEXT PRIMARY KEY, reason TEXT NOT NULL DEFAULT ' + "''" + ', created_at INTEGER NOT NULL)').run();
}
async function isBlocked(db, id) {
  if (!id) return false;
  try {
    const r = await db.prepare('SELECT 1 FROM blocked_devices WHERE device_id=? LIMIT 1').bind(String(id)).first();
    return !!r;
  } catch { return false; }
}

// W1: crowd/distribution tables. Idempotent (IF NOT EXISTS / try-catch
// ALTER) — safe to call on every scheduled run and admin mutation.
async function ensureCrowdTables(db) {
  await db.prepare(`CREATE TABLE IF NOT EXISTS admin_audit (
    id INTEGER PRIMARY KEY AUTOINCREMENT, action TEXT NOT NULL,
    target TEXT NOT NULL DEFAULT '', detail TEXT NOT NULL DEFAULT '',
    created_at INTEGER NOT NULL)`).run();
  await db.prepare(`CREATE TABLE IF NOT EXISTS assignments (
    config_hash TEXT NOT NULL, device_id TEXT NOT NULL, hour INTEGER NOT NULL,
    PRIMARY KEY (config_hash, device_id, hour))`).run();
  // W2-fix: the hourly cap counts SERVES per (config, hour), not distinct
  // devices — so assignments is one row per serve event (no uniqueness).
  // Rebuild once if the old device-keyed shape exists (hourly data only).
  try {
    const sch = await db.prepare(`SELECT sql FROM sqlite_master WHERE name='assignments'`).first();
    if (sch && String(sch.sql || "").includes("PRIMARY KEY")) {
      await db.prepare(`DROP TABLE assignments`).run();
      await db.prepare(`CREATE TABLE assignments (
        config_hash TEXT NOT NULL, device_id TEXT NOT NULL DEFAULT '', hour INTEGER NOT NULL)`).run();
      await db.prepare(`CREATE INDEX IF NOT EXISTS idx_assign_cfg_hour ON assignments(config_hash, hour)`).run();
    }
  } catch (_) {}
  for (const col of [
    "stale INTEGER NOT NULL DEFAULT 0",
    "archived INTEGER NOT NULL DEFAULT 0",
    "miss_count INTEGER NOT NULL DEFAULT 0",
    "served_count INTEGER NOT NULL DEFAULT 0",
  ]) {
    try { await db.prepare(`ALTER TABLE configs ADD COLUMN ${col}`).run(); } catch (_) {}
  }
  try { await db.prepare(`ALTER TABLE operators ADD COLUMN mncs TEXT NOT NULL DEFAULT '[]'`).run(); } catch (_) {}
  // Path attribution: the operator column is the SIM/network identity, these
  // two are the REAL egress path seen at the edge. Recorded together so a
  // later analysis can ask "how do config X configs perform on RighTel's
  // path" without changing which operator a verdict was credited to.
  for (const col of [
    "path_as_org TEXT NOT NULL DEFAULT ''",
    "path_asn INTEGER",
  ]) {
    try { await db.prepare(`ALTER TABLE reports ADD COLUMN ${col}`).run(); } catch (_) {}
  }
  // W2: MNC-hint backfill for the known Iranian SIMs (admin can override;
  // only fills blanks so operator edits are never clobbered). Lives here —
  // not only in ensureOperators — so it applies without waiting for cron.
  try {
    const mncSeed = { mci: '["11"]', mtn: '["35"]', sht: '["08"]', sam: '["10"]' };
    for (const [id, mncs] of Object.entries(mncSeed)) {
      await db.prepare(`UPDATE operators SET mncs=? WHERE id=? AND (mncs IS NULL OR mncs='[]')`)
        .bind(mncs, id).run();
    }
  } catch (_) {}
  // W2: per-config crowd depth for the serve-time quality gates.
  try { await db.prepare(`ALTER TABLE config_stats ADD COLUMN devices INTEGER NOT NULL DEFAULT 0`).run(); } catch (_) {}
  try { await db.prepare(`ALTER TABLE config_stats ADD COLUMN median_delay INTEGER NOT NULL DEFAULT 0`).run(); } catch (_) {}
  await db.prepare(`CREATE INDEX IF NOT EXISTS idx_reports_hash_op_time ON reports(config_hash, operator, created_at)`).run();
  await db.prepare(`CREATE INDEX IF NOT EXISTS idx_reports_device_time ON reports(device_id, created_at)`).run();
}

// Once-per-isolate gate: every serving path needs the W1/W2 columns and
// tables, but cron may not have run yet on a fresh/old DB. Idempotent, so
// concurrent first-requests racing it are harmless.
// NOTE: the flag is set only on success — a failed ensure must retry next
// request instead of skipping forever on a warm isolate.
let crowdReady = false;
async function ensureCrowd(db) {
  if (crowdReady) return;
  try { await ensureCrowdTables(db); crowdReady = true; } catch (_) {}
}

let operatorsReady = false;
async function ensureOperatorsCached(db) {
  if (operatorsReady) return;
  try { await ensureOperators(db); operatorsReady = true; } catch (_) {}
}

// ══ section: db — settings / quota / usage-cycle ══
async function ensureSettingsTable(db) {
  await db.prepare(`CREATE TABLE IF NOT EXISTS settings (key TEXT PRIMARY KEY, value TEXT NOT NULL)`).run();
  await db.prepare(`CREATE TABLE IF NOT EXISTS device_quota (
    device_id TEXT PRIMARY KEY, quota_bytes INTEGER, period_days INTEGER, cycle_start INTEGER NOT NULL DEFAULT 0
  )`).run();
}
async function getSettings(db) {
  let quota = DEFAULT_QUOTA_BYTES, period = DEFAULT_PERIOD_DAYS;
  try {
    await ensureSettingsTable(db);
    const rows = (await db.prepare(`SELECT key, value FROM settings WHERE key IN ('quota_bytes','period_days')`).all()).results || [];
    for (const r of rows) {
      if (r.key === 'quota_bytes') quota = Math.max(1, parseInt(r.value, 10) || DEFAULT_QUOTA_BYTES);
      if (r.key === 'period_days') period = Math.min(365, Math.max(1, parseInt(r.value, 10) || DEFAULT_PERIOD_DAYS));
    }
  } catch (_) { /* defaults */ }
  return { quota_bytes: quota, period_days: period };
}
// Effective quota for one device: per-device override else global defaults.
async function getDeviceQuota(db, deviceId, settings) {
  const s = settings || await getSettings(db);
  try {
    await ensureSettingsTable(db);
    const r = await db.prepare(`SELECT quota_bytes, period_days, cycle_start FROM device_quota WHERE device_id=?`)
      .bind(String(deviceId)).first();
    if (!r) return { quota_bytes: s.quota_bytes, period_days: s.period_days, cycle_start: 0, custom: false };
    return {
      quota_bytes: r.quota_bytes || s.quota_bytes,
      period_days: r.period_days || s.period_days,
      cycle_start: r.cycle_start || 0,
      custom: !!(r.quota_bytes || r.period_days),
    };
  } catch (_) { return { quota_bytes: s.quota_bytes, period_days: s.period_days, cycle_start: 0, custom: false }; }
}
// Usage bytes since cycle_start (0 = since forever / first record). Rolls the
// cycle forward when period elapsed: returns {used, cycle_start, days_left}.
async function getCycleUsage(db, deviceId, q) {
  const t = nowMs();
  const periodMs = q.period_days * 24 * 3600 * 1000;
  let start = q.cycle_start || 0;
  if (!start) {
    try {
      const f = await db.prepare(`SELECT MIN(updated_at) m FROM usage_daily WHERE device_id=?`).bind(String(deviceId)).first();
      start = f?.m || t;
    } catch (_) { start = t; }
    try {
      await ensureSettingsTable(db);
      await db.prepare(`INSERT INTO device_quota (device_id, cycle_start) VALUES (?, ?)
        ON CONFLICT(device_id) DO UPDATE SET cycle_start=excluded.cycle_start`)
        .bind(String(deviceId), start).run();
    } catch (_) {}
  } else if (t - start >= periodMs) {
    start = t; // new cycle: old rows stay for history, window just moves
    try {
      await db.prepare(`UPDATE device_quota SET cycle_start=? WHERE device_id=?`).bind(start, String(deviceId)).run();
    } catch (_) {}
  }
  let used = 0;
  try {
    const r = await db.prepare(`SELECT COALESCE(SUM(bytes_up + bytes_down), 0) u FROM usage_daily
      WHERE device_id=? AND updated_at>=?`).bind(String(deviceId), start).first();
    used = r?.u || 0;
  } catch (_) {}
  const daysLeft = Math.max(0, Math.ceil((start + periodMs - t) / (24 * 3600 * 1000)));
  return { used, cycle_start: start, days_left: daysLeft };
}

// A config serves/displays only if it is manual or its upstream source is
// ENABLED. Disabled subs AND deleted subs (orphan rows) are hidden from every
// query and counted only as the aggregate "غیرفعال". `a` is the configs alias
// in the calling query.
const visibleSrc = (a) => `('manual'=${a}.source OR EXISTS (SELECT 1 FROM upstream_sources u WHERE ('sub:'||u.id)=${a}.source AND u.enabled=1))`;
const hiddenSrc = (a) => `(${a}.source LIKE 'sub:%' AND NOT EXISTS (SELECT 1 FROM upstream_sources u WHERE ('sub:'||u.id)=${a}.source AND u.enabled=1))`;

// ── Per-operator health (the list of healthy configs, per operator) ────
//
// configs.stale is GLOBAL: it means "dead everywhere" (mass death of the
// config itself). A config that fails on MCI can be perfectly healthy on
// Irancell, so that verdict must NOT touch the global flag. This table is
// the per-operator bucket the mix contract reads from:
//
//   config_health(config_hash, operator, miss_count, verdict, updated_at)
//     verdict    : 'ok' | 'dead'      (null = no opinion yet)
//     miss_count : consecutive failed runs; the delete guard (how many, over
//                  what window) is applied here when it is defined
//     PRIMARY KEY (config_hash, operator)
//
// A dead row removes the config from THAT operator's bucket only; the config
// itself stays in configs and keeps serving every other operator. The
// serving queries exclude it with notDeadFor(op, alias).
async function ensureOperatorHealth(db) {
  await db.prepare(`CREATE TABLE IF NOT EXISTS config_health (
    config_hash TEXT NOT NULL,
    operator TEXT NOT NULL,
    miss_count INTEGER NOT NULL DEFAULT 0,
    verdict TEXT NOT NULL DEFAULT '',
    updated_at INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (config_hash, operator))`).run();
  try { await db.prepare(`CREATE INDEX IF NOT EXISTS idx_health_op ON config_health(operator, verdict)`).run(); } catch (_) {}
  try {
    await db.prepare(`CREATE INDEX IF NOT EXISTS idx_health_op_upd ON config_health(operator, updated_at)`).run();
  } catch (_) {}
  // One-time backfill from the existing per-operator aggregates: a bucket
  // with >= that operator's threshold of windowed failures starts dead.
  // ON CONFLICT DO NOTHING so live verdicts recorded after the backfill
  // always win.
  try {
    const thr = await getThresholds(db);
    const ops = await db.prepare(`SELECT DISTINCT operator o FROM config_stats`).all();
    for (const r of ((ops.results || []))) {
      const t = thr[r.o] || DEFAULT_DEATH_THRESHOLD;
      try {
        await db.prepare(
          `INSERT INTO config_health (config_hash, operator, miss_count, verdict, updated_at)
           SELECT config_hash, operator, fail, 'dead', ? FROM config_stats WHERE operator = ? AND fail >= ?
           ON CONFLICT(config_hash, operator) DO NOTHING`
        ).bind(nowMs(), r.o, t).run();
      } catch (_) {}
    }
  } catch (_) {}
}

/** SQL: TRUE when this config has no 'dead' verdict for THIS operator. */
const notDeadFor = (op, a) => `NOT EXISTS (
  SELECT 1 FROM config_health h WHERE h.config_hash = ${a}.hash AND h.operator = '${op}' AND h.verdict = 'dead')`;

/**
 * Death threshold: consecutive misses before a config is marked dead for one
 * operator. Per-operator, admin-tunable 1..10 (default 3): a quiet operator
 * and a busy one need different patience. A single flaky test must never
 * hide a config; success always resets the run to 'ok'.
 */
const DEFAULT_DEATH_THRESHOLD = 3;

/**
 * Record one verdict for one operator. Success clears the miss run and marks
 * 'ok'; a failure bumps the miss run and marks 'dead' ONLY for this
 * operator once the run hits that operator's threshold.
 */
async function recordHealth(db, hash, op, ok, threshold = DEFAULT_DEATH_THRESHOLD) {
  await ensureOperatorHealth(db);
  const thr = (threshold >= 1 && threshold <= 10) ? threshold : DEFAULT_DEATH_THRESHOLD;
  const t = nowMs();
  const row = (await db.prepare(
    `SELECT miss_count, verdict FROM config_health WHERE config_hash=? AND operator=?`
  ).bind(String(hash), op).first()) || { miss_count: 0, verdict: "" };
  const miss = ok ? 0 : (row.miss_count || 0) + 1;
  const verdict = ok ? "ok" : (miss >= thr ? "dead" : row.verdict || "");
  const died = !ok && verdict === "dead" && row.verdict !== "dead";
  await db.prepare(
    `INSERT INTO config_health (config_hash, operator, miss_count, verdict, updated_at)
     VALUES (?, ?, ?, ?, ?)
     ON CONFLICT(config_hash, operator) DO UPDATE SET miss_count=excluded.miss_count,
       verdict=excluded.verdict, updated_at=excluded.updated_at`
  ).bind(String(hash), op, miss, verdict, t).run();
  return died;
}

let healthTableReady = false;
/** Cached ensure for the hot serving paths: one CREATE per isolate lifetime,
 * then a boolean check. The table persists in D1; the flag only skips the
 * repeat DDL (a write op) on every mix/configs request. */
async function ensureOperatorHealthCached(db) {
  if (healthTableReady) return;
  await ensureOperatorHealth(db);
  healthTableReady = true;
}

async function isDeadFor(db, hash, op) {
  try {
    await ensureOperatorHealth(db);
    const r = await db.prepare(
      `SELECT verdict FROM config_health WHERE config_hash=? AND operator=? AND verdict='dead'`
    ).bind(String(hash), op).first();
    return !!r;
  } catch (_) { return false; }
}

// ── DB ops ─────────────────────────────────────────────────
async function upsertConfig(db, uri, source) {
  const ident = identityOf(uri);
  const hash = await sha256hex(ident);
  const proto = protocolOf(uri);
  const t = nowMs();
  // identity=config_hash dedupe at ingest: same config twice collapses to
  // one row (the caller logs collapsed counts).
  const ex = await db.prepare(`SELECT 1 FROM configs WHERE hash=? LIMIT 1`).bind(hash).first();
  await db.prepare(
    `INSERT INTO configs (hash, uri, protocol, source, enabled, created_at, last_seen)
     VALUES (?, ?, ?, ?, 1, ?, ?)
     ON CONFLICT(hash) DO UPDATE SET uri=excluded.uri, last_seen=excluded.last_seen,
       archived=0, miss_count=0,
       enabled = CASE WHEN configs.source='manual' THEN configs.enabled ELSE 1 END`
  ).bind(hash, uri.trim(), proto, source, t, t).run();
  return { hash, isNew: !ex };
}

// W2 scoring: recency-weighted win-rate (7d half-life) then median delay.
// success/fail stay raw windowed counts (admin compat); devices + median
// feed the serve-time quality gates. n=0 keeps the 0.5 neutral.
// Per-device cap 20%: no single device contributes more than a fifth of
// the scoring weight (Sybil farmers demote themselves).
async function recomputeScore(db, hash, operator) {
  const R = await getRules(db);
  const since = nowMs() - R.proven_window_days * 24 * 3600 * 1000;
  const rows = (await db.prepare(
    `SELECT success, delay_ms, device_id, created_at FROM reports
     WHERE config_hash=? AND operator=? AND created_at>? ORDER BY created_at DESC LIMIT 2000`
  ).bind(hash, operator, since).all()).results || [];
  const n = rows.length;
  const devs = new Set(rows.map((r) => r.device_id));
  let score, med = 0, ok = 0, mean = 0;
  if (n === 0) { score = 0.5; }
  else {
    const t = nowMs();
    const hl = Math.max(0.5, R.score_halflife_days);
    const items = rows.map((r) => {
      const ageD = Math.max(0, (t - r.created_at) / 86400000);
      return { r, w: Math.pow(0.5, ageD / hl) };
    });
    const totW = items.reduce((a, x) => a + x.w, 0);
    const cap = R.device_weight_cap * totW;
    const used = new Map();
    let wSum = 0, wOk = 0;
    const delays = [];
    let dSum = 0;
    for (const x of items) {
      const cur = used.get(x.r.device_id) || 0;
      const take = Math.max(0, Math.min(x.w, cap - cur));
      used.set(x.r.device_id, cur + take);
      wSum += take;
      if (x.r.success === 1) {
        wOk += take; ok++;
        if (take > 0) { delays.push(x.r.delay_ms || 0); dSum += (x.r.delay_ms || 0); }
      }
    }
    score = wSum > 0 ? wOk / wSum : 0.5;
    if (delays.length) {
      delays.sort((a, b) => a - b);
      med = delays[Math.floor(delays.length / 2)];
      mean = Math.round(dSum / delays.length);
    }
  }
  await db.prepare(
    `INSERT INTO config_stats (config_hash, operator, success, fail, avg_delay, score, updated_at, devices, median_delay)
     VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
     ON CONFLICT(config_hash, operator) DO UPDATE SET success=excluded.success, fail=excluded.fail,
       avg_delay=excluded.avg_delay, score=excluded.score, updated_at=excluded.updated_at,
       devices=excluded.devices, median_delay=excluded.median_delay`
  ).bind(hash, operator, ok, n - ok, mean, score, nowMs(), devs.size, med).run();
}

// W2: mass-death (>=3 devices FAIL in 1h) used to mark the config stale
// GLOBALLY — killing it for every operator on one operator's evidence. Now
// it only feeds this operator's bucket (recordHealth); the global stale flag
// is reserved for configs that are dead in EVERY operator that has an
// opinion (see sweepGlobalDeath, cron). Per-operator evidence must never
// take down other operators' lists.
async function checkMassDeath(db, hash, operator) {
  const t = nowMs();
  const r = await db.prepare(
    `SELECT COUNT(DISTINCT device_id) d FROM reports
     WHERE config_hash=? AND operator=? AND success=0 AND created_at>?`
  ).bind(hash, operator, t - 3600 * 1000).first();
  if ((r?.d || 0) >= 3) {
    // 3 INDEPENDENT devices failed within the hour: corroborated death for
    // this operator, forced regardless of the consecutive-miss run. Forced
    // WITHOUT bumping miss_count — the ingest path already counted this
    // verdict, and double counting would trip the threshold early.
    await ensureOperatorHealth(db);
    const cur = await db.prepare(
      `SELECT verdict FROM config_health WHERE config_hash=? AND operator=?`
    ).bind(hash, operator).first();
    if (!cur || cur.verdict !== "dead") {
      await db.prepare(
        `INSERT INTO config_health (config_hash, operator, miss_count, verdict, updated_at)
         VALUES (?, ?, ?, 'dead', ?)
         ON CONFLICT(config_hash, operator) DO UPDATE SET verdict='dead', updated_at=excluded.updated_at`
      ).bind(hash, operator, cur?.miss_count ?? 0, t).run();
      return true;
    }
  }
  return false;
}

/**
 * Global death sweep (hourly cron + /admin/sweep): a config becomes stale=1
 * only when EVERY enabled operator has tested it and every one of them calls
 * it dead. A config that even one enabled operator never tested stays in the
 * pool as untested for that operator — one operator's evidence (or a
 * half-finished test run) must never kill a config for the others.
 *
 * The same pass REVIVES (stale=0) any stale row that no longer meets the
 * condition, so stale is always a pure function of the current health table
 * instead of a write-once scar. Best-effort: never throws.
 */
async function sweepGlobalDeath(db) {
  try {
    await ensureOperatorHealth(db);
    let enabledCount = 0;
    try {
      const en = await db.prepare(`SELECT COUNT(*) c FROM operators WHERE enabled=1`).first();
      enabledCount = en?.c || 0;
    } catch (_) {}
    // Without an operators table yet, fall back to "all opinions agree".
    const need = enabledCount > 0 ? enabledCount : 1;
    const rows = (await db.prepare(
      `SELECT config_hash,
        SUM(CASE WHEN verdict = 'dead' THEN 1 ELSE 0 END) dead_ops,
        COUNT(*) ops
       FROM config_health GROUP BY config_hash`
    ).all()).results || [];
    const dead = new Set();
    for (const r of rows) {
      if ((r.ops || 0) >= need && (r.dead_ops || 0) === (r.ops || 0)) dead.add(r.config_hash);
    }
    let killed = 0, revived = 0;
    for (const h of dead) {
      try {
        const res = await db.prepare(`UPDATE configs SET stale=1 WHERE hash=? AND stale=0`).bind(h).run();
        killed += res?.meta?.changes || 0;
      } catch (_) {}
    }
    // Only the stale set is scanned (it stays small), so no huge NOT IN list.
    const staleRows = (await db.prepare(`SELECT hash FROM configs WHERE stale=1`).all()).results || [];
    for (const r of staleRows) {
      if (dead.has(r.hash)) continue;
      try {
        const res = await db.prepare(`UPDATE configs SET stale=0 WHERE hash=? AND stale=1`).bind(r.hash).run();
        revived += res?.meta?.changes || 0;
      } catch (_) {}
    }
    if (killed > 0 || revived > 0) {
      try {
        await db.prepare(`INSERT INTO admin_audit (action, target, detail, created_at) VALUES (?, ?, ?, ?)`)
          .bind("global_death_sweep", "cron", JSON.stringify({ killed, revived }), nowMs()).run();
      } catch (_) {}
    }
    return { killed, revived };
  } catch (_) { return { killed: 0, revived: 0 }; }
}

/**
 * The REAL egress path of the caller, as Cloudflare sees it at the edge.
 * Recorded next to (never instead of) the operator: the operator is what the
 * SIM/network identity says, this is where the bytes actually went. A
 * Samantel SIM routinely egresses over another carrier's core (shared
 * core/transit/CGNAT), which is invisible in the SIM but decisive for
 * "which configs can reach me".
 */
function edgePath(req) {
  const cf = (req && req.cf) || {};
  if (!cf.asOrganization && !cf.asn) return null;
  return { as_org: String(cf.asOrganization || ""), asn: cf.asn ?? null };
}

// W2: shared verdict ingest (single + batch): 5-min dupes collapse,
// score recomputes, mass-death trips. Returns 'inserted' | 'duplicate'.
// `path` = the REAL traffic path seen at the Cloudflare edge
// ({as_org, asn}) or null. It is recorded ALONGSIDE the operator, never
// instead of it: the operator is what the SIM/network says, the path is
// where the bytes actually went (a Samantel SIM can egress over RighTel's
// core — shared core/transit — and that is exactly the kind of question
// per-path analysis needs answered later.
async function ingestReport(db, hash, op, ok, delay, device, path, threshold = DEFAULT_DEATH_THRESHOLD) {
  const t = nowMs();
  const dup = await db.prepare(
    `SELECT 1 FROM reports WHERE device_id=? AND config_hash=? AND operator=? AND created_at>? LIMIT 1`
  ).bind(String(device), String(hash), op, t - 5 * 60 * 1000).first();
  if (dup) return "duplicate";
  const pOrg = String((path && path.as_org) || "").slice(0, 96);
  const pAsn = path && Number.isFinite(path.asn) ? Number(path.asn) : null;
  await db.prepare(
    `INSERT INTO reports (config_hash, operator, success, delay_ms, device_id, app_version, created_at, path_as_org, path_asn)
     VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)`
  ).bind(String(hash), op, ok, Math.max(0, delay | 0), String(device), "", t, pOrg, pAsn).run();
  await recomputeScore(db, String(hash), op);
  await recordHealth(db, String(hash), op, !!ok, threshold);
  await checkMassDeath(db, String(hash), op);
  return "inserted";
}

async function refreshUpstream(db, src) {
  // Paginated refresh: each run imports one BATCH of links, rotating the
  // offset, so a huge upstream (6k links) never exceeds the per-invocation
  // D1 write limit. Full rotation converges over successive cron runs.
  const BATCH = 400;
  const res = await fetchT(src.url);
  if (!res.ok) throw new Error(`HTTP ${res.status}`);
  const text = await res.text();
  const links = parseInput(text);
  const total = links.length;
  if (total === 0) throw new Error("empty upstream");
  const start = (src.fetch_offset || 0) % total;
  const slice = [];
  for (let i = 0; i < Math.min(BATCH, total); i++) slice.push(links[(start + i) % total]);
  let added = 0, dupes = 0;
  for (const link of slice) {
    const r = await upsertConfig(db, link, `sub:${src.id}`);
    if (r.isNew) added++; else dupes++;
  }
  const next = (start + slice.length) % total;
  await db.prepare(`UPDATE upstream_sources SET last_fetch=?, last_count=?, fetch_offset=? WHERE id=?`)
    .bind(nowMs(), total, next, src.id).run();
  // W2 vanish tracking: on rotation wrap the full upstream set is known —
  // DB rows of this source missing from it earn a miss; 3 misses archive.
  // (Present rows clear their miss count; re-seen rows un-archive in upsert.)
  let vanished = 0;
  if (next < start || total <= BATCH) {
    try {
      const want = new Set();
      for (const link of links) want.add(await sha256hex(identityOf(link)));
      const have = (await db.prepare(`SELECT hash FROM configs WHERE source=?`).bind(`sub:${src.id}`).all()).results || [];
      const ops = [];
      for (const r of have) {
        if (want.has(r.hash)) {
          ops.push(db.prepare(`UPDATE configs SET miss_count=0 WHERE hash=?`).bind(r.hash));
        } else {
          vanished++;
          ops.push(db.prepare(`UPDATE configs SET miss_count=miss_count+1, archived=CASE WHEN miss_count+1>=3 THEN 1 ELSE archived END WHERE hash=?`).bind(r.hash));
        }
      }
      for (let i = 0; i < ops.length; i += 100) await db.batch(ops.slice(i, i + 100));
      try {
        await db.prepare(`INSERT INTO admin_audit (action, target, detail, created_at) VALUES (?, ?, ?, ?)`)
          .bind("vanish_sweep", `sub:${src.id}`, JSON.stringify({ vanished, total }), nowMs()).run();
      } catch (_) {}
    } catch (_) { /* vanish accounting is best-effort */ }
  }
  return { imported: slice.length, added, duplicates: dupes, total, next_offset: next, vanished };
}

// ── route handlers ─────────────────────────────────────────
async function handleLists(db) {
  await ensureCrowd(db);
  try { await ensureOperatorHealthCached(db); } catch (_) {}
  const ops = await getOperators(db);
  const out = {};
  for (const o of ops) {
    const op = o.id;
    const row = await db.prepare(
      `SELECT COUNT(*) c, MAX(s.updated_at) u FROM config_stats s
       JOIN configs c ON c.hash=s.config_hash
       WHERE s.operator=? AND s.score>0.15 AND c.enabled=1 AND c.stale=0 AND c.archived=0 AND ${visibleSrc('c')} AND ${notDeadFor(op, 'c')}`
    ).bind(op).first();
    const gen = op === "general" ? await db.prepare(
      `SELECT COUNT(*) c FROM configs WHERE enabled=1 AND stale=0 AND archived=0 AND ${visibleSrc('configs')}`
    ).first() : null;
    out[op] = {
      name_fa: o.name_fa,
      enabled: !!o.enabled,
      healthy: row?.c || 0,
      manual: op === "general" ? (gen?.c || 0) : undefined,
      updated_at: row?.u || null,
    };
  }
  return json({ operators: out, time: nowMs() });
}

async function handleConfigs(db, url) {
  const op = (url.searchParams.get("op") || "general").toLowerCase();
  // Unknown op codes accepted (forward-compat): score table is keyed by
  // free-form operator string, so a new operator just starts empty + fallback.
  if (!/^[a-z0-9]{2,12}$/.test(op)) return json({ error: "unknown operator" }, 400);
  await ensureCrowd(db);
  try { await ensureOperatorHealthCached(db); } catch (_) {}
  const devParam = url.searchParams.get("device") || "";
  if (devParam && await isBlocked(db, devParam)) return json({ error: "device blocked" }, 403);
  if (devParam) {
    try {
      const t = nowMs();
      const av = url.searchParams.get("appv") || "";
      await db.prepare(`INSERT INTO devices (device_id, operator, app_version, phone_model, first_seen, last_seen)
        VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT(device_id) DO UPDATE SET operator=excluded.operator,
        app_version=excluded.app_version, last_seen=excluded.last_seen`)
        .bind(String(devParam), op, String(av).slice(0, 32), "", t, t).run();
    } catch (_) { /* never break list download */ }
  }
  const limit = Math.min(parseInt(url.searchParams.get("limit") || "300", 10) || 300, (await getRules(db)).max_configs_per_list);

  let rows;
  if (op === "general") {
    // general = whole healthy pool (manual + upstream): newest-seen first,
    // crowd-boosted when scores exist. Never empty while pool is non-empty.
    // W2: stale/archived never serve (TTL-gated).
    rows = (await db.prepare(
      `SELECT c.uri, COALESCE(s.score, 0.5) score FROM configs c
       LEFT JOIN config_stats s ON s.config_hash=c.hash AND s.operator='general'
       WHERE c.enabled=1 AND c.stale=0 AND c.archived=0 AND ${visibleSrc('c')} AND ${notDeadFor(op, 'c')}
       ORDER BY score DESC, c.last_seen DESC LIMIT ?`
    ).bind(limit).all()).results || [];
  } else {
    rows = (await db.prepare(
      `SELECT c.uri, s.score FROM config_stats s
       JOIN configs c ON c.hash=s.config_hash
       WHERE s.operator=? AND c.enabled=1 AND c.stale=0 AND c.archived=0 AND s.score>0.15 AND ${visibleSrc('c')} AND ${notDeadFor(op, 'c')}
       ORDER BY s.score DESC LIMIT ?`
    ).bind(op, limit).all()).results || [];
    // top-up: scored rows first, then freshest pool configs to fill the list.
    // A new operator (1 scored) must still serve a full list, not 1 row.
    if (rows.length < limit) {
      const have = new Set(rows.map((r) => r.uri));
      const extra = (await db.prepare(
        `SELECT uri, 0.5 score FROM configs WHERE enabled=1 AND stale=0 AND archived=0 AND ${visibleSrc('configs')} AND ${notDeadFor(op, 'configs')} ORDER BY last_seen DESC LIMIT ?`
      ).bind(limit * 2).all()).results || [];
      for (const r of extra) {
        if (rows.length >= limit) break;
        if (!have.has(r.uri)) { rows.push(r); have.add(r.uri); }
      }
    }
    // absolute fallback (empty pool edge): whatever is enabled
    if (rows.length === 0) {
      rows = (await db.prepare(
        `SELECT uri, 0.5 score FROM configs WHERE enabled=1 AND stale=0 AND archived=0 AND ${visibleSrc('configs')} AND ${notDeadFor(op, 'configs')} ORDER BY last_seen DESC LIMIT ?`
      ).bind(limit).all()).results || [];
    }
  }
  const text = rows.map((r) => r.uri).join("\n");
  return new Response(b64encode(text), {
    headers: {
      "content-type": "text/plain; charset=utf-8",
      "x-config-count": String(rows.length),
      "x-operator": op,
      // W3: distribution contract version on EVERY configs response
      // (body stays byte-identical subscription text for old clients).
      "x-policy-rev": String(POLICY_REV),
    },
  });
}

async function handleReport(db, req) {
  let b;
  try { b = await req.json(); } catch { return json({ error: "bad json" }, 400); }
  const { config_hash, operator, success, delay_ms, device_id, app_version } = b || {};
  if (!config_hash || !/^[a-z0-9]{2,12}$/.test(operator || "") || (success !== 0 && success !== 1 && success !== true && success !== false) || !device_id)
    return json({ error: "missing fields" }, 400);
  const ok = success === 1 || success === true ? 1 : 0;
  const t = nowMs();
  if (await isBlocked(db, device_id)) return json({ error: "device blocked" }, 403);
  // anti-fraud: max N reports/hour per device (rule: report_limit_per_hour)
  const R = await getRules(db);
  const cnt = await db.prepare(`SELECT COUNT(*) c FROM reports WHERE device_id=? AND created_at>?`)
    .bind(String(device_id), t - 3600 * 1000).first();
  if ((cnt?.c || 0) >= R.report_limit_per_hour) return json({ error: "rate limited" }, 429);
  // ignore exact duplicates within 5 min (same device+config+operator);
  // scoring + mass-death share one ingest path with the batch endpoint.
  // Thresholds are read once per request (admin changes apply next request).
  const thrMap = await getThresholds(db);
  const res = await ingestReport(db, String(config_hash), operator, ok, parseInt(delay_ms, 10) || 0, String(device_id), edgePath(req), thrMap[operator] || DEFAULT_DEATH_THRESHOLD);
  if (res === "duplicate") return json({ ok: true, duplicate: true });
  try {
    await db.prepare(`ALTER TABLE devices ADD COLUMN phone_model TEXT NOT NULL DEFAULT ''`).run();
  } catch (_) {}
  await db.prepare(
    `INSERT INTO devices (device_id, operator, app_version, phone_model, first_seen, last_seen)
     VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT(device_id) DO UPDATE SET operator=excluded.operator,
     app_version=excluded.app_version, phone_model=excluded.phone_model, last_seen=excluded.last_seen`
  ).bind(String(device_id), operator, String(app_version || ""), String(b?.phone_model || "").slice(0, 48), t, t).run();
  return json({ ok: true });
}

// W2: batched crowd reports — one RTT for up to 50 verdicts. Same ingest
// semantics per verdict (dupes collapse, scores recompute, mass-death
// trips); batch-aware fraud cap (200 reports/hour/device).
async function handleReports(db, req) {
  let b;
  try { b = await req.json(); } catch { return json({ error: "bad json" }, 400); }
  const op = String(b?.operator || "");
  const dev = String(b?.device_id || "");
  const reps = Array.isArray(b?.reports) ? b.reports.slice(0, REPORTS_BATCH_MAX) : null;
  if (!/^[a-z0-9]{2,12}$/.test(op) || !dev || !reps || reps.length === 0)
    return json({ error: "missing fields" }, 400);
  if (await isBlocked(db, dev)) return json({ error: "device blocked" }, 403);
  const t = nowMs();
  const R = await getRules(db);
  const cnt = await db.prepare(`SELECT COUNT(*) c FROM reports WHERE device_id=? AND created_at>?`)
    .bind(dev, t - 3600 * 1000).first();
  if ((cnt?.c || 0) + reps.length > R.reports_per_hour) return json({ error: "rate limited" }, 429);
  const thrMap = await getThresholds(db);
  let accepted = 0, duplicates = 0;
  for (const r of reps) {
    const h = String(r?.config_hash || "");
    const s = r?.success;
    if (!h || (s !== 0 && s !== 1 && s !== true && s !== false)) continue;
    const res = await ingestReport(db, h, op, (s === 1 || s === true) ? 1 : 0, parseInt(r?.delay_ms, 10) || 0, dev, edgePath(req), thrMap[op] || DEFAULT_DEATH_THRESHOLD);
    if (res === "inserted") accepted++; else duplicates++;
  }
  try {
    await db.prepare(
      `INSERT INTO devices (device_id, operator, app_version, phone_model, first_seen, last_seen)
       VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT(device_id) DO UPDATE SET operator=excluded.operator,
       last_seen=excluded.last_seen`
    ).bind(dev, op, "", "", t, t).run();
  } catch (_) {}
  return json({ ok: true, accepted, duplicates });
}

// Seeded shuffle: same device+hour sees a stable order, different devices
// (or hours) see different orders — no identical fleet-wide sequences.
function saltedShuffle(arr, salt) {
  let h = 2166136261;
  for (let i = 0; i < salt.length; i++) { h ^= salt.charCodeAt(i); h = Math.imul(h, 16777619); }
  const rnd = () => {
    h = Math.imul(h ^ (h >>> 15), 2246822519);
    h = Math.imul(h ^ (h >>> 13), 3266489917);
    h ^= h >>> 16;
    return (h >>> 0) / 4294967296;
  };
  const a = arr.slice();
  for (let i = a.length - 1; i > 0; i--) {
    const j = Math.floor(rnd() * (i + 1));
    [a[i], a[j]] = [a[j], a[i]];
  }
  return a;
}

// W2 distribution MIX (exact contract): server-ranked proven +
// server-sampled explore, policy-driven K. Proven = windowed runs>=3 from
// >=2 devices (20% per-device cap lives in the score); unknown
// mass-success waves need >=3-device corroboration. Explore =
// least-served-first untested. Cold op: least-served enabled rows fill
// proven slots. Hourly per-config assignment cap + served_count
// accounting. Response:
// {configs[] desc, explore[], policy{explore_K, fetch_default, policy_rev},
//  pool{proven, untested}}.
async function handleMix(db, url, req) {
  const op = (url.searchParams.get("op") || "general").toLowerCase();
  if (!/^[a-z0-9]{2,12}$/.test(op)) return json({ error: "unknown operator" }, 400);
  const devParam = url.searchParams.get("device") || "";
  if (devParam && await isBlocked(db, devParam)) return json({ error: "device blocked" }, 403);
  await ensureCrowd(db);
  try { await ensureOperatorHealthCached(db); } catch (_) {}
  const t = nowMs();
  if (devParam) {
    try {
      const av = url.searchParams.get("appv") || "";
      await db.prepare(`INSERT INTO devices (device_id, operator, app_version, phone_model, first_seen, last_seen)
        VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT(device_id) DO UPDATE SET operator=excluded.operator,
        app_version=excluded.app_version, last_seen=excluded.last_seen`)
        .bind(String(devParam), op, String(av).slice(0, 32), "", t, t).run();
    } catch (_) { /* never break serving */ }
  }
  const R = await getRules(db);
  const limit = Math.min(Math.max(parseInt(url.searchParams.get("limit") || String(R.mix_fetch_default), 10) || R.mix_fetch_default, 1), R.max_configs_per_list);
  const since = t - R.proven_window_days * 24 * 3600 * 1000;
  const hourAgo = t - R.wave_grace_hours * 3600 * 1000;
  const hour = Math.floor(t / 3600000);

  // PROVEN ELIGIBILITY (live bug: fetch served nothing). The old rule demanded
  // >=3 windowed runs from >=2 distinct DEVICES per config. A carrier whose
  // crowd is effectively one tester can never satisfy it — its configs have one
  // run on one device each — so nothing was ever proven, the operator could
  // only drain its untested pool, and once that emptied every fetch returned
  // empty while its own scores said dozens of configs worked. Proven now keys
  // off the PER-OPERATOR windowed score (rules.proven_score_min), exactly the
  // number the admin panel shows: that score already carries the per-device
  // weight cap and recordHealth excludes anything dead for this operator. The
  // fresh-wave guard stays, but only where a real crowd exists to be gamed.
  const crowdDevs = (await db.prepare(
    `SELECT COUNT(DISTINCT device_id) c FROM reports WHERE operator=? AND created_at>?`
  ).bind(op, since).first())?.c || 0;
  const hasCrowd = crowdDevs >= R.crowd_min_devices;

  // Proven candidates: windowed aggregates, score-ordered window.
  const cands = (await db.prepare(
    `SELECT c.hash, c.uri, c.protocol, c.served_count, COUNT(*) n, COUNT(DISTINCT r.device_id) d,
      MIN(r.created_at) first_seen, MAX(s.score) score, MAX(s.median_delay) med
     FROM reports r
     JOIN configs c ON c.hash = r.config_hash
     LEFT JOIN config_stats s ON s.config_hash = c.hash AND s.operator = ?
     WHERE r.operator = ? AND r.created_at > ? AND c.enabled = 1 AND c.stale = 0 AND c.archived = 0 AND ${visibleSrc('c')} AND ${notDeadFor(op, 'c')}
     GROUP BY c.hash
     HAVING MAX(s.score) > ?
     ORDER BY score DESC LIMIT 300`
  ).bind(op, op, since, R.proven_score_min).all()).results || [];
  // A fresh single-device success burst is only suspect where there IS a crowd:
  // then it must be corroborated before it is trusted. With no crowd to
  // corroborate against, the score stands on its own.
  const qualified = cands.filter((c) => {
    if (hasCrowd && c.first_seen >= hourAgo && c.d < R.wave_min_devices) return false;
    return true;
  });
  qualified.sort((a, b) => ((b.score || 0.5) - (a.score || 0.5)) || ((a.med || 0) - (b.med || 0)) ||
    ((a.served_count || 0) - (b.served_count || 0)) || (a.hash < b.hash ? -1 : 1));
  const provenAvail = qualified.length;
  const K = provenAvail >= limit * R.proven_sufficient_ratio ? R.explore_k_proven : R.explore_k_cold;
  const provenTarget = Math.min(Math.max(0, limit - K), provenAvail);

  // Explore pool. "Untested" means untested FOR THIS OPERATOR (no windowed
// verdict from anyone on `op`) - not untested on earth. With the global
// reading, one user testing a config on MCI hid it from Irancell, Samantel
// and everyone else forever, so operators with few reporters could never
// explore at all. Cross-operator reuse of a verdict is safe precisely
// BECAUSE they are the same Iranian mobile networks: a config that answered
// on MCI's core answers on Irancell's far more often than not, and a wrong
// guess costs one sample, not a wrong "healthy" label.
  const [untestedRows, untestedAvail] = await Promise.all([
    db.prepare(
      `SELECT c.hash, c.uri, c.protocol, c.served_count FROM configs c
       WHERE c.enabled=1 AND c.stale=0 AND c.archived=0 AND ${visibleSrc('c')} AND ${notDeadFor(op, 'c')}
       AND NOT EXISTS (SELECT 1 FROM reports r WHERE r.config_hash=c.hash AND r.operator=? AND r.created_at>?)
       ORDER BY c.served_count ASC, c.last_seen DESC LIMIT ?`
    ).bind(op, since, K * 4 + R.explore_window_extra).all(),
    db.prepare(
      `SELECT COUNT(*) c FROM configs c
       WHERE c.enabled=1 AND c.stale=0 AND c.archived=0 AND ${visibleSrc('c')} AND ${notDeadFor(op, 'c')}
       AND NOT EXISTS (SELECT 1 FROM reports r WHERE r.config_hash=c.hash AND r.operator=? AND r.created_at>?)`
    ).bind(op, since).first(),
  ]).then(([rows, avail]) => [(rows.results || []), avail?.c || 0]);
  const exploreTarget = Math.min(K, untestedAvail);

  // Hourly per-config assignment cap (skip capped, take next in order).
  // ONE grouped query for all candidates — the old per-row SELECT loop cost
  // a D1 round-trip per candidate (up to 40 sequential trips on every mix).
  const takeCapped = async (ordered, want) => {
    if (want <= 0 || ordered.length === 0) return [];
    let served = {};
    try {
      const hashes = ordered.map((c) => c.hash);
      const rows = (await db.prepare(
        `SELECT config_hash h, COUNT(*) c FROM assignments WHERE hour = ? GROUP BY config_hash`
      ).bind(hour).all()).results || [];
      // The hour partition is small (one hour of serves); filter in JS.
      const want_ = new Set(hashes);
      for (const r of rows) if (want_.has(r.h)) served[r.h] = r.c;
    } catch (_) {}
    const out = [];
    for (const c of ordered) {
      if (out.length >= want) break;
      if ((served[c.hash] || 0) >= R.assign_cap_per_hour) continue;
      out.push(c);
    }
    return out;
  };
  let provenList, exploreList;
  if (provenAvail === 0) {
    // Cold operator: it has NO proven config at all. Filling the "proven"
    // slots with untested rows used to be reported as x-proven-count, which
    // told the app "these are healthy" - the app then sent POSITIVE verdicts
    // for configs nobody ever tested, so the crowd data was manufacturing
    // its own "healthy" set. Honest split instead: EVERYTHING goes out as
    // untested (explore), labelled as such, so the user's own verdicts are
    // the first real signal for this operator.
    provenList = [];
    exploreList = await takeCapped(untestedRows, limit);
  } else {
    provenList = await takeCapped(qualified, provenTarget);
    exploreList = await takeCapped(untestedRows, exploreTarget);
  }
  // Never hand back an EMPTY fetch while the pool still has something
  // servable: the hourly per-config cap is a spread hint, not a wall. The
  // old code could return zero configs the moment the proven set was empty
  // and explore had been capped out — the app then reported "no servers".
  if (provenList.length === 0 && exploreList.length === 0) {
    if (qualified.length > 0) provenList = qualified.slice(0, limit);
    else if (untestedRows.length > 0) exploreList = untestedRows.slice(0, limit);
  }

  // Served accounting (one batch): assignments + served_count bumps.
  try {
    const ops = [];
    for (const c of [...provenList, ...exploreList]) {
      ops.push(db.prepare(`INSERT OR IGNORE INTO assignments (config_hash, device_id, hour) VALUES (?, ?, ?)`)
        .bind(c.hash, String(devParam || "anon"), hour));
      ops.push(db.prepare(`UPDATE configs SET served_count=served_count+1 WHERE hash=?`).bind(c.hash));
    }
    for (let i = 0; i < ops.length; i += 100) await db.batch(ops.slice(i, i + 100));
  } catch (_) { /* accounting is best-effort */ }

  // Shuffle in-band with the device salt (stable within the hour).
  const salt = `${devParam || "anon"}:${hour}`;
  const shape = (r) => ({ uri: r.uri, hash: r.hash, protocol: r.protocol, score: r.score ?? 0.5 });
  const proven = saltedShuffle(provenList.map(shape), salt + ":p");
  const explore = saltedShuffle(exploreList.map(shape), salt + ":e");
  // format=text: same distribution (proven healthy + untested explore) as a
  // plain subscription body, so the app's normal sync path consumes the mix
  // contract instead of a second HTTP code path.
  if ((url.searchParams.get("format") || "") === "text") {
    const uris = [...proven, ...explore].map((c) => c.uri);
    return new Response(b64encode(uris.join("\n")), {
      headers: {
        "content-type": "text/plain; charset=utf-8",
        "x-config-count": String(uris.length),
        "x-proven-count": String(proven.length),
        "x-explore-count": String(explore.length),
        "x-operator": op,
        "x-policy-rev": String(POLICY_REV),
      },
    });
  }
  return json({
    configs: proven,
    explore,
    policy: { explore_K: K, fetch_default: R.mix_fetch_default, policy_rev: POLICY_REV },
    rules: R,
    pool: { proven: provenAvail, untested: untestedAvail },
  });
}

// W2: operator hint by request IP (carrier AS name). General on anything
// unknown — the app chain falls through to general anyway.
//
// ORDER + WORDING MATTER, proven against live AS org names (2026-10):
//   "Mobile Communication Company of Iran PLC"     (AS 197207)  = MCI
//   "Mobile Telecommunication Company of Iran PLC" (Irancell)  = MTN
//   "Telecommunication Company of Iran"            (TCI)        = MCI's parent
// One word separates MCI from Irancell, and the previous table mapped BOTH
// to mci — the Communication one to nothing (general) and the
// Telecommunication one to the wrong carrier.
//
// ASN FIRST, because carriers RENAME their org strings and the tables then
// silently rot: Irancell's own AS 44244 now announces as "Iran Cell Service
// and Communication Company" (no "Mobile Telecommunication…", no "irancell"
// without a space) — live-observed as a hotspot that resolved to "general".
// AS numbers are stable, so the numeric identity decides whenever we know
// it, and the name table is the fallback for everything else.
// Every entry verified against the RIR registry (RIPE Stat as-overview,
// 2026-10) so the numeric identity cannot drift:
//   44244  IranCell-AS "Iran Cell Service and Communication Company"
//   197207 "MCCI-AS Mobile Communication Company of Iran PLC"
//   57218  RighTel "Rightel Communication Service Company PJS"
//   31549  "RASANA Aria Shatel PJSC"              (Shatel / Shatel Mobile)
//   43754  "ASIATECH Asiatech Data Transmission company"
//   16322  "PARSONLINE Parsan Lin Co. PJS"
//   60976  "POL Parsan Lin Co. PJS"               (same company, 2nd AS)
//   50810  "Mobinnet-AS Mobin Net Communication Company (PJS)"
// Unconfirmed carriers are deliberately absent (HiWEB, Pishgaman, مخابرات):
// a wrong number mislabels an entire network, so the name table below stays
// their authority until the real ASN shows up in a live hint.
const ASN_OPERATOR = {
  44244: "mtn",
  197207: "mci",
  57218: "rightel",
  31549: "sht",
  43754: "asiatech",
  16322: "parsonline",
  60976: "parsonline",
  50810: "mobinnet",
};

function hintFromAsOrg(asOrg, asn) {
  const a = parseInt(asn, 10);
  if (Number.isFinite(a) && ASN_OPERATOR[a]) return ASN_OPERATOR[a];
  const s = String(asOrg || "").toLowerCase();
  if (!s) return "general";
  // Irancell's brand — "irancell", and the spaced "Iran Cell" its legal
  // entity now uses — then MTN's legal entity (needs "mobile" + "tele").
  if (/irancell|iran ?cell|\bmtn\b/.test(s)) return "mtn";
  if (/mobile telecommunication/.test(s)) return "mtn";
  // MCI: legal entity name (Communication, no "tele"), brand, abbreviations.
  if (/mobile communication company|mcci|mci|hamrah/.test(s)) return "mci";
  // TCI is MCI's parent company, not Mokhabarat Telecom.
  if (/telecommunication company of iran|\btci\b/.test(s)) return "mci";
  if (/rightel/.test(s)) return "rightel";
  if (/shatel|\bsht\b/.test(s)) return "sht";
  if (/saman|samantel/.test(s)) return "sam";
  if (/mokhaberat/.test(s)) return "mkh";
  if (/mobinnet|mobin/.test(s)) return "mobinnet";
  if (/asiatech/.test(s)) return "asiatech";
  if (/hiweb|hi web/.test(s)) return "hiweb";
  if (/pars.?online|parsonline/.test(s)) return "parsonline";
  if (/pishgaman/.test(s)) return "pishgaman";
  return "general";
}

async function handleOperatorHint(db, req) {
  const cf = req.cf || {};
  // as_org is echoed so the app can show WHY a detection resolved the way
  // it did: an empty/foreign as_org means Cloudflare cannot name this line's
  // ISP (typical for CGNAT/transit), which is a different failure from a
  // naming table that lacks the carrier. Not sensitive: it describes the
  // caller's own connection and is available from any IP-info site.
  return json({
    operator: hintFromAsOrg(cf.asOrganization, cf.asn),
    country: cf.country || null,
    as_org: cf.asOrganization || "",
    asn: cf.asn ?? null,
  });
}

async function handleUsage(db, req) {
  let b;
  try { b = await req.json(); } catch { return json({ error: "bad json" }, 400); }
  const { device_id, bytes_up, bytes_down } = b || {};
  if (!device_id) return json({ error: "missing device_id" }, 400);
  if (await isBlocked(db, device_id)) return json({ error: "device blocked" }, 403);
  const up = Math.max(0, parseInt(bytes_up, 10) || 0), down = Math.max(0, parseInt(bytes_down, 10) || 0);
  const d = dayUTC(), t = nowMs();
  await db.prepare(
    `INSERT INTO usage_daily (device_id, day, bytes_up, bytes_down, updated_at)
     VALUES (?, ?, ?, ?, ?)
     ON CONFLICT(device_id, day) DO UPDATE SET bytes_up=bytes_up+excluded.bytes_up,
       bytes_down=bytes_down+excluded.bytes_down, updated_at=excluded.updated_at`
  ).bind(String(device_id), d, up, down, t).run();
  return json({ ok: true });
}

// ══ section: api — pre-connect brain check ══
// Request:  {device_id, app_version?, operator?}
// Response: {allow, reason, quota_used, quota_max, days_left, warn}
// reason: ok | blocked | over_quota (warn-only: allow stays true)
// Fail-open by design: any error here must NEVER be read as deny —
// the app treats transport failure as allow.
async function handleBrain(db, req) {
  let b;
  try { b = await req.json(); } catch { return json({ error: "bad json" }, 400); }
  const { device_id, app_version, operator } = b || {};
  if (!device_id) return json({ error: "missing device_id" }, 400);
  try {
    await db.prepare(`ALTER TABLE devices ADD COLUMN phone_model TEXT NOT NULL DEFAULT ''`).run();
  } catch (_) {}
  const id = String(device_id);
  if (await isBlocked(db, id)) {
    const q = await getDeviceQuota(db, id);
    const c = await getCycleUsage(db, id, q);
    return json({ allow: false, reason: "blocked", quota_used: c.used, quota_max: q.quota_bytes, days_left: c.days_left, warn: false });
  }
  const q = await getDeviceQuota(db, id);
  const c = await getCycleUsage(db, id, q);
  // register/refresh the device row (same as list download)
  try {
    const t = nowMs();
    await db.prepare(`INSERT INTO devices (device_id, operator, app_version, phone_model, first_seen, last_seen)
      VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT(device_id) DO UPDATE SET operator=excluded.operator,
      app_version=excluded.app_version, phone_model=excluded.phone_model, last_seen=excluded.last_seen`)
      .bind(id, String(operator || "general").slice(0, 12), String(app_version || "").slice(0, 32), String(b?.phone_model || "").slice(0, 48), t, t).run();
  } catch (_) {}
  const warn = c.used >= q.quota_bytes * WARN_AT;
  return json({
    allow: true, reason: c.used >= q.quota_bytes ? "over_quota" : "ok",
    quota_used: c.used, quota_max: q.quota_bytes, days_left: c.days_left, warn,
  });
}

function needAdmin(req, env) {
  return req.headers.get("x-admin-token") === env.ADMIN_TOKEN;
}

async function handleAdminAdd(db, req) {
  let b;
  try { b = await req.json(); } catch { return json({ error: "bad json" }, 400); }
  const links = Array.isArray(b?.links) ? b.links : parseInput(b?.text || "");
  if (!links.length) return json({ error: "no links" }, 400);
  let added = 0, duplicates = 0;
  for (const l of links.slice(0, 2000)) {
    const r = await upsertConfig(db, l, "manual");
    if (r.isNew) added++; else duplicates++;
  }
  return json({ ok: true, added, duplicates });
}

// ── entry ──────────────────────────────────────────────────
export default {
  async fetch(req, env) {
    const url = new URL(req.url);
    const db = env.DB;
    try {
      await ensureCrowd(db);
      if (url.pathname === "/health") return json({ ok: true, time: nowMs() });
      if (url.pathname === "/api/operators" && req.method === "GET")
        return json({ operators: await getOperators(db) });
      if (url.pathname === "/api/operator-hint" && req.method === "GET")
        return handleOperatorHint(db, req);
      if (url.pathname === "/api/lists" && req.method === "GET") return handleLists(db);
      if (url.pathname === "/api/configs" && req.method === "GET") return handleConfigs(db, url);
      if (url.pathname === "/api/mix" && req.method === "GET") return handleMix(db, url, req);
      if (url.pathname === "/api/report" && req.method === "POST") return handleReport(db, req);
      if (url.pathname === "/api/reports" && req.method === "POST") return handleReports(db, req);
      if (url.pathname === "/api/usage" && req.method === "POST") return handleUsage(db, req);
      if (url.pathname === "/api/brain" && req.method === "POST") return handleBrain(db, req);

      if (url.pathname.startsWith("/admin/")) {
        if (!needAdmin(req, env)) {
          // Browser opening /admin/ without token -> login page (token in field, saved to localStorage)
          if (url.pathname === "/admin/" && req.method === "GET" && (req.headers.get("accept") || "").includes("text/html"))
            return new Response(ADMIN_HTML, { headers: { "content-type": "text/html; charset=utf-8" } });
          return json({ error: "unauthorized" }, 401);
        }
        if (url.pathname === "/admin/" && req.method === "GET")
          return new Response(ADMIN_HTML, { headers: { "content-type": "text/html; charset=utf-8" } });
        if (url.pathname === "/admin/operators" && req.method === "GET")
          return json({ operators: await getOperators(db) });
        if (url.pathname === "/admin/operators" && req.method === "POST") {
          // upsert: {id, name_fa?, enabled?, sort?, mncs?, death_threshold?} — id required, rest optional
          let b; try { b = await req.json(); } catch { return json({ error: "bad json" }, 400); }
          if (!b?.id || !/^[a-z0-9]{2,12}$/.test(b.id)) return json({ error: "bad id (a-z0-9, 2-12 chars)" }, 400);
          await ensureOperatorsCached(db);
          await ensureCrowd(db);
          try { await ensureOperatorHealthCached(db); } catch (_) {}
          let thr = null;
          if (b.death_threshold !== undefined) {
            thr = parseInt(b.death_threshold, 10);
            if (!(thr >= 1 && thr <= 10)) return json({ error: "bad death_threshold (1..10)" }, 400);
          }
          const cur = await db.prepare(`SELECT * FROM operators WHERE id=?`).bind(b.id).first();
          let mncs = null;
          try {
            mncs = cur?.mncs ?? "[]";
            if (b.mncs !== undefined) {
              if (!Array.isArray(b.mncs) || !b.mncs.every((m) => /^[0-9]{2,3}$/.test(String(m)))) {
                return json({ error: "bad mncs (array of 2-3 digit strings)" }, 400);
              }
              mncs = JSON.stringify(b.mncs.map(String));
            }
          } catch { return json({ error: "bad mncs" }, 400); }
          const row = {
            name_fa: b.name_fa ?? cur?.name_fa ?? b.id,
            enabled: b.enabled === undefined ? (cur?.enabled ?? 1) : (b.enabled ? 1 : 0),
            sort: b.sort ?? cur?.sort ?? 99,
            death_threshold: thr ?? cur?.death_threshold ?? 3,
          };
          await db.prepare(`INSERT INTO operators (id, name_fa, enabled, sort, mncs, death_threshold) VALUES (?, ?, ?, ?, ?, ?)
            ON CONFLICT(id) DO UPDATE SET name_fa=excluded.name_fa, enabled=excluded.enabled, sort=excluded.sort, mncs=excluded.mncs, death_threshold=excluded.death_threshold`)
            .bind(b.id, row.name_fa, row.enabled, row.sort, mncs, row.death_threshold).run();
          let mncsOut = [];
          try { mncsOut = JSON.parse(mncs); } catch {}
          return json({ ok: true, operator: { id: b.id, ...row, mncs: mncsOut } });
        }
        if (url.pathname === "/admin/sweep" && req.method === "POST") {
          // Recompute global death on demand using the exact same rule as the
          // hourly cron (stale=1 only where EVERY enabled operator says dead;
          // revive the rest). Handy right after a big manual test run.
          try { await ensureOperatorHealth(db); } catch (_) {}
          const res = await sweepGlobalDeath(db);
          return json({ ok: true, killed: res.killed, revived: res.revived });
        }
        if (url.pathname === "/admin/configs/top" && req.method === "GET") {
          const op = (url.searchParams.get("op") || "general").toLowerCase();
          if (!/^[a-z0-9]{2,12}$/.test(op)) return json({ error: "bad operator" }, 400);
          await ensureCrowd(db);
          try { await ensureOperatorHealthCached(db); } catch (_) {}
          const limit = Math.min(parseInt(url.searchParams.get("limit") || "50", 10) || 50, 200);
          const rows = (await db.prepare(
            `SELECT c.hash, c.protocol, c.source, c.last_seen, s.success, s.fail, s.avg_delay, s.score,
              s.devices, s.median_delay
             FROM config_stats s JOIN configs c ON c.hash=s.config_hash
             WHERE s.operator=? AND c.enabled=1 AND c.stale=0 AND c.archived=0 AND ${visibleSrc('c')} AND ${notDeadFor(op, 'c')} ORDER BY s.score DESC LIMIT ?`
          ).bind(op, limit).all()).results || [];
          return json({ operator: op, configs: rows });
        }
        if (url.pathname === "/admin/configs/add" && req.method === "POST") return handleAdminAdd(db, req);
        if (url.pathname === "/admin/sources/add" && req.method === "POST") {
          let b; try { b = await req.json(); } catch { return json({ error: "bad json" }, 400); }
          if (!b?.url) return json({ error: "missing url" }, 400);
          await db.prepare(`INSERT OR IGNORE INTO upstream_sources (url, protocol, enabled, created_at)
            VALUES (?, ?, 1, ?)`).bind(b.url, b.protocol || "", nowMs()).run();
          return json({ ok: true });
        }
        if (url.pathname === "/admin/sources/refresh" && req.method === "POST") {
          // One source per call by default (?id=) — avoids the per-invocation
          // D1 write cap. Without id, refreshes all (each still paginated).
          const only = url.searchParams.get("id");
          const srcs = only
            ? (await db.prepare(`SELECT * FROM upstream_sources WHERE id=?`).bind(only).all()).results || []
            : (await db.prepare(`SELECT * FROM upstream_sources WHERE enabled=1`).all()).results || [];
          const res = [];
          for (const s of srcs) {
            try { res.push({ id: s.id, count: await refreshUpstream(db, s) }); }
            catch (e) { res.push({ id: s.id, error: String(e.message || e) }); }
          }
          return json({ ok: true, sources: res });
        }
        if (url.pathname === "/admin/stats" && req.method === "GET") {
          const ops = await getOperators(db);
          await ensureCrowd(db);
          try { await ensureOperatorHealthCached(db); } catch (_) {}
          // Parallel: these five reads are independent.
          const [pool, dis, healthyRows, healthyDead, dev, blockedRow] = await Promise.all([
            db.prepare(`SELECT COUNT(*) c FROM configs WHERE enabled=1 AND archived=0 AND ${visibleSrc('configs')}`).first(),
            db.prepare(`SELECT COUNT(*) c FROM configs WHERE ${hiddenSrc('configs')}`).first(),
            db.prepare(
              `SELECT s.operator o, COUNT(*) c FROM config_stats s JOIN configs c ON c.hash=s.config_hash
               WHERE s.score>0.15 AND c.enabled=1 AND c.stale=0 AND c.archived=0 AND ${visibleSrc('c')}
               GROUP BY s.operator`
            ).all(),
            db.prepare(
              `SELECT h.operator o, COUNT(*) c FROM config_health h JOIN configs c ON c.hash=h.config_hash
               WHERE h.verdict='dead' AND c.enabled=1 AND c.stale=0 AND c.archived=0 AND ${visibleSrc('c')}
               GROUP BY h.operator`
            ).all(),
            db.prepare(`SELECT COUNT(*) c FROM devices`).first(),
            db.prepare(`SELECT COUNT(*) c FROM blocked_devices`).first().catch(() => null),
          ]);
          const deadMap = {};
          for (const r of (healthyDead.results || [])) deadMap[r.o] = r.c;
          const byOp = {};
          for (const r of (healthyRows.results || [])) byOp[r.o] = Math.max(0, (r.c || 0) - (deadMap[r.o] || 0));
          for (const o of ops) if (!(o.id in byOp)) byOp[o.id] = 0;
          const blocked = blockedRow?.c || 0;
          return json({ pool: pool?.c || 0, disabled_configs: dis?.c || 0, healthy_by_operator: byOp, devices: dev?.c || 0, blocked });
        }
        if (url.pathname === "/admin/insights" && req.method === "GET") {
          // Per-operator analysis for the dashboard. ?op=<id> narrows every
          // count to one operator; without it the numbers are global.
          // All counting is done in ONE pass per group (D1 query budget),
          // and every config-facing count respects visibleSrc: disabled or
          // orphaned configs never inflate a bucket.
          const op = url.searchParams.get("op") || "";
          if (op && !/^[a-z0-9]{2,12}$/.test(op)) return json({ error: "bad operator" }, 400);
          await ensureOperatorsCached(db);
          await ensureCrowd(db);
          try { await ensureOperatorHealthCached(db); } catch (_) {}
          // The id is regex-validated above, so a literal is safe here and keeps the
          // binding count of every query below exact.
          const opFilter = op ? " AND operator = '" + op + "'" : "";
          const since = nowMs() - (await getRules(db)).score_window_hours * 3600 * 1000;
          const dayAgo = nowMs() - 24 * 3600 * 1000;
          const ops = await getOperators(db);

          // One row per config, joined to the (optional) operator stats, so
          // every bucket below is a WHERE over the same shape.
          const base = `FROM configs c
            LEFT JOIN config_stats s ON s.config_hash = c.hash ${op ? "AND s.operator = '" + op + "'" : ""}${op ? " LEFT JOIN config_health h ON h.config_hash = c.hash AND h.operator = '" + op + "'" : ""}`;
          const live = `c.enabled = 1 AND c.stale = 0 AND c.archived = 0 AND ${visibleSrc('c')}`;
          // A bucket is what THIS operator can actually be served: rows it
          // marked dead are out of every servable bucket and counted apart.
          const liveOp = live + (op ? ` AND (h.verdict IS NULL OR h.verdict != 'dead')` : "");

          // Speed: ONE configs scan for every main bucket (they all read the
          // same shape), plus grouped per-operator queries. No per-operator
          // loops: the old code ran 2 queries x N operators sequentially.
          const [main, devices, reports24, paths, deadAll, livePool, provenPerOp, devicesPerOp, testedBadPerOp, nearDeathPerOp] = await Promise.all([
            db.prepare(`SELECT
                COUNT(DISTINCT c.hash) n,
                COUNT(DISTINCT CASE WHEN s.score > 0.15 THEN c.hash END) proven,
                COUNT(DISTINCT CASE WHEN s.score > 0.15 AND s.score >= 0.5 THEN c.hash END) healthy,
                COUNT(DISTINCT CASE WHEN s.score > 0.15 AND s.score < 0.5 THEN c.hash END) weak,
                COUNT(DISTINCT CASE WHEN s.config_hash IS NULL THEN c.hash END) untested,
                COUNT(DISTINCT CASE WHEN s.config_hash IS NOT NULL AND (s.score IS NULL OR s.score <= 0.15) THEN c.hash END) tested_bad,
                ROUND(AVG(CASE WHEN s.score > 0.15 THEN s.score END), 3) avg_score,
                ROUND(AVG(CASE WHEN s.score > 0.15 THEN s.median_delay END), 0) avg_median,
                MAX(CASE WHEN s.score > 0.15 THEN s.median_delay END) worst_median
              ${base} WHERE ${op ? liveOp : live}`).all(),
            db.prepare(`SELECT COUNT(DISTINCT device_id) n FROM reports WHERE created_at > ?${opFilter}`)
              .bind(dayAgo).all(),
            db.prepare(`SELECT
                COUNT(*) n,
                SUM(CASE WHEN success = 1 THEN 1 ELSE 0 END) ok,
                COUNT(DISTINCT device_id) devices
              FROM reports WHERE created_at > ?${opFilter}`).bind(dayAgo).all(),
            db.prepare(`SELECT COALESCE(path_as_org, '') org, COUNT(*) n
              FROM reports WHERE created_at > ? AND COALESCE(path_as_org, '') <> ''${opFilter}
              GROUP BY org ORDER BY n DESC LIMIT 8`).bind(dayAgo).all(),
            db.prepare(`SELECT h.operator o, COUNT(*) n FROM config_health h JOIN configs c ON c.hash = h.config_hash
              WHERE h.verdict = 'dead' AND c.enabled = 1 AND c.stale = 0 AND c.archived = 0 AND ${visibleSrc('c')}
              GROUP BY h.operator`).all(),
            db.prepare(`SELECT COUNT(*) n FROM configs c WHERE ${live}`).all(),
            db.prepare(`SELECT s.operator o, COUNT(*) n FROM configs c
              JOIN config_stats s ON s.config_hash = c.hash
              WHERE ${live} AND s.score > 0.15 GROUP BY s.operator`).all(),
            db.prepare(`SELECT operator o, COUNT(DISTINCT device_id) n FROM reports
              WHERE created_at > ? GROUP BY operator`).bind(dayAgo).all(),
            // Tested-but-bad per operator (has a verdict, score low, not dead).
            db.prepare(`SELECT s.operator o, COUNT(*) n FROM configs c
              JOIN config_stats s ON s.config_hash = c.hash
              LEFT JOIN config_health h ON h.config_hash = c.hash AND h.operator = s.operator
              WHERE ${live} AND (s.score IS NULL OR s.score <= 0.15)
                AND (h.verdict IS NULL OR h.verdict != 'dead')
              GROUP BY s.operator`).all(),
            // On the death road per operator: misses piling up but below that
            // operator's own threshold (each operator reads its own patience
            // from the operators table).
            db.prepare(`SELECT h.operator o, COUNT(*) n FROM config_health h
              JOIN configs c ON c.hash = h.config_hash
              JOIN operators o2 ON o2.id = h.operator
              WHERE h.verdict != 'dead' AND h.miss_count >= MAX(1, COALESCE(o2.death_threshold, 3) - 1)
                AND c.enabled = 1 AND c.stale = 0 AND c.archived = 0 AND ${visibleSrc('c')}
              GROUP BY h.operator`).all(),
          ]);

          const m = (main.results || [])[0] || {};
          const rep = (reports24.results || [])[0] || {};
          const dev = (devices.results || [])[0] || {};
          const pool = (livePool.results || [])[0] || {};
          const provenMap = {};
          for (const r of (provenPerOp.results || [])) provenMap[r.o] = r.n;
          const deadByOp = {};
          for (const r of (deadAll.results || [])) deadByOp[r.o] = r.n;
          const devMap = {};
          for (const r of (devicesPerOp.results || [])) devMap[r.o] = r.n;
          const badMap = {};
          for (const r of (testedBadPerOp.results || [])) badMap[r.o] = r.n;
          const nearMap = {};
          for (const r of (nearDeathPerOp.results || [])) nearMap[r.o] = r.n;
          // Per-operator rows, derived arithmetically: the live pool is the
          // same configs for every operator; proven/bad/dead are grouped counts.
          const byOp = ops.map((o) => {
            const pv = provenMap[o.id] || 0;
            const dd = deadByOp[o.id] || 0;
            const tb = badMap[o.id] || 0;
            return {
              id: o.id, name_fa: o.name_fa,
              live: pool.n || 0, proven: pv,
              untested: Math.max(0, (pool.n || 0) - pv - tb - dd),
              tested_bad: tb, near_death: nearMap[o.id] || 0, dead: dd,
              threshold: o.death_threshold || 3,
              devices_24h: devMap[o.id] || 0,
            };
          });
          const dead_for_op = op ? (deadByOp[op] || 0) : null;

          return json({
            operator: op || null,
            operators: byOp,
            total: m.n || 0,
            proven: m.proven || 0,
            healthy: m.healthy || 0,
            weak: m.weak || 0,
            untested: m.untested || 0,
            tested_bad: m.tested_bad || 0,
            near_death: op ? (nearMap[op] || 0) : null,
            dead_for_op,
            avg_score: m.avg_score ?? null,
            avg_median_ms: m.avg_median ?? null,
            worst_median_ms: m.worst_median ?? null,
            devices_24h: dev.n || 0,
            reports_24h: rep.n || 0,
            reports_ok_24h: rep.ok || 0,
            paths_24h: (paths.results || []).map((p) => ({ org: p.org, n: p.n })),
          });
        }
        if (url.pathname === "/admin/configs/list" && req.method === "GET") {
          // Filterable, sortable config table for the dashboard.
          // ?op=<id>  -> only configs proven for that operator (untested rows
          //                are excluded there: they belong to no bucket yet)
          // ?filter=proven|untested|dead|all
          // ?q=<text> -> substring on the URI
          // ?sort=score|median|served|runs|last_seen  ?dir=asc|desc
          await ensureCrowd(db);
          const op = url.searchParams.get("op") || "";
          if (op && !/^[a-z0-9]{2,12}$/.test(op)) return json({ error: "bad operator" }, 400);
          const filter = url.searchParams.get("filter") || "all";
          const q = (url.searchParams.get("q") || "").trim();
          const limit = Math.min(parseInt(url.searchParams.get("limit") || "100", 10) || 100, 500);
          const sort = url.searchParams.get("sort") || "score";
          const dir = (url.searchParams.get("dir") || "desc").toLowerCase() === "asc" ? "ASC" : "DESC";

          const w = [];
          const binds = [];
          // Live/configured set: never show disabled-source or archived rows.
          w.push(`c.enabled = 1`, `${visibleSrc('c')}`);
          // The op id is regex-validated above, so it is a safe literal in
          // the JOIN (keeps placeholder counting exact); only free text and
          // the limit are ever bound.
          const opLit = op ? ` AND s.operator = '${op}'` : "";
          const hLit = op ? ` AND h.operator = '${op}'` : "";
          /* NOTE: no s.operator WHERE here — the JOIN scopes stats to this operator;
             a WHERE would hide every config without a stats row for it (i.e.
             all untested rows, and everything after a crowd reset). */
          const notDeadW = op ? `(h.verdict IS NULL OR h.verdict != 'dead')` : null;
          if (filter === "proven") w.push(`s.score > 0.15` + (notDeadW ? ` AND ${notDeadW}` : ""));
          else if (filter === "untested") w.push(`(s.score IS NULL OR s.score <= 0.15)` + (notDeadW ? ` AND ${notDeadW}` : ""));
          else if (filter === "dead") w.push(op ? `h.verdict = 'dead'` : `EXISTS (SELECT 1 FROM config_health hx WHERE hx.config_hash = c.hash AND hx.verdict = 'dead')`);
          else if (filter === "all") { if (notDeadW) { /* all shows everything incl. per-op dead */ } }
          else if (filter === "live") w.push(`c.stale = 0 AND c.archived = 0` + (notDeadW ? ` AND ${notDeadW}` : ""));
          if (q) { w.push(`c.uri LIKE ?`); binds.push(`%${q}%`); }

          const order = ({
            score: "s.score", median: "s.median_delay", served: "c.served_count",
            runs: "s.success + s.fail", last_seen: "c.last_seen",
          })[sort] || "s.score";

          // Rows + count run in parallel (they were sequential: 2x latency).
          const [rowsRes, cntRes] = await Promise.all([
            db.prepare(
              `SELECT c.hash, c.uri, c.source, c.protocol, c.enabled, c.stale, c.archived,
                      c.served_count, c.miss_count, c.last_seen,
                      s.score, s.median_delay, s.success, s.fail, s.devices${op ? ", h.verdict AS health" : ""}
               FROM configs c
               LEFT JOIN config_stats s ON s.config_hash = c.hash${opLit}${op ? " LEFT JOIN config_health h ON h.config_hash = c.hash" + hLit : ""}
               WHERE ${w.join(" AND ")}
               ORDER BY ${order} ${dir} NULLS LAST, c.last_seen DESC
               LIMIT ?`
            ).bind(...binds, limit).all(),
            db.prepare(
              `SELECT COUNT(*) n FROM configs c
               LEFT JOIN config_stats s ON s.config_hash = c.hash${opLit}${op ? " LEFT JOIN config_health h ON h.config_hash = c.hash" + hLit : ""}
               WHERE ${w.join(" AND ")}`
            ).bind(...binds).first(),
          ]);
          const rows = (rowsRes.results || []);
          const cnt = cntRes?.n || 0;

          return json({
            rows: rows.map((r) => ({
              hash: r.hash, uri: r.uri, source: r.source, protocol: r.protocol,
              stale: r.stale ? 1 : 0, archived: r.archived ? 1 : 0,
              served_count: r.served_count, miss_count: r.miss_count, health: r.health || null,
              last_seen: r.last_seen,
              score: r.score ?? null, median_ms: r.median_delay ?? null,
              ok: r.success ?? null, fail: r.fail ?? null, devices: r.devices ?? null,
            })),
            matched: cnt, shown: rows.length, operator: op || null, filter, sort, dir: dir.toLowerCase(),
          });
        }
        if (url.pathname === "/admin/configs/disable" && req.method === "POST") {
          let b; try { b = await req.json(); } catch { return json({ error: "bad json" }, 400); }
          if (!b?.hash) return json({ error: "missing hash" }, 400);
          await ensureCrowd(db);
          await db.prepare(`UPDATE configs SET enabled=0 WHERE hash=?`).bind(b.hash).run();
          // W1: disable==excluded, proven in the SAME request — the serving
          // paths must not see this hash anymore (no leakage).
          const still = await db.prepare(`SELECT 1 FROM configs WHERE hash=? AND enabled=1 LIMIT 1`).bind(b.hash).first();
          const pool = await db.prepare(`SELECT COUNT(*) c FROM configs WHERE enabled=1`).first();
          return json({ ok: true, hash: b.hash, excluded: !still, pool_enabled: pool?.c || 0 });
        }
        if (url.pathname === "/admin/crowd/reset" && req.method === "POST") {
          let b; try { b = await req.json(); } catch { return json({ error: "bad json" }, 400); }
          await ensureCrowd(db);
          const op = b?.operator ? String(b.operator).toLowerCase() : null;
          if (op && !/^[a-z0-9]{2,12}$/.test(op)) return json({ error: "bad operator" }, 400);
          let delRep, delStats;
          if (op) {
            delRep = await db.prepare(`DELETE FROM reports WHERE operator=?`).bind(op).run();
            delStats = await db.prepare(`DELETE FROM config_stats WHERE operator=?`).bind(op).run();
          } else {
            delRep = await db.prepare(`DELETE FROM reports`).run();
            delStats = await db.prepare(`DELETE FROM config_stats`).run();
          }
          const detail = JSON.stringify({
            reports: delRep?.meta?.changes ?? null,
            stats: delStats?.meta?.changes ?? null,
          });
          await db.prepare(`INSERT INTO admin_audit (action, target, detail, created_at) VALUES (?, ?, ?, ?)`)
            .bind("crowd_reset", op || "global", detail, nowMs()).run();
          return json({ ok: true, operator: op || "global",
            deleted_reports: delRep?.meta?.changes ?? 0,
            cleared_stats: delStats?.meta?.changes ?? 0, audited: true });
        }
        if (url.pathname === "/admin/configs/nuke" && req.method === "POST") {
          // Full pool wipe. Typed confirmation ("DELETE ALL") is mandatory:
          // one misclick would starve every user. Reports/config_stats/
          // assignments go too — keeping them would let old scores resurrect
          // when the same links are re-imported. AUDITED.
          let b; try { b = await req.json(); } catch { return json({ error: "bad json" }, 400); }
          if (String(b?.confirm || "") !== "DELETE ALL") {
            return json({ error: "confirm must be: DELETE ALL" }, 400);
          }
          await ensureCrowd(db);
          const keepReports = !!b.keep_reports;
          const delCfg = await db.prepare(`DELETE FROM configs`).run();
          const delStats = await db.prepare(`DELETE FROM config_stats`).run();
          const delAsg = await db.prepare(`DELETE FROM assignments`).run();
          let delRep = null;
          if (!keepReports) delRep = await db.prepare(`DELETE FROM reports`).run();
          const detail = JSON.stringify({
            configs: delCfg?.meta?.changes ?? 0,
            stats: delStats?.meta?.changes ?? 0,
            assignments: delAsg?.meta?.changes ?? 0,
            reports: keepReports ? null : (delRep?.meta?.changes ?? 0),
          });
          await db.prepare(`INSERT INTO admin_audit (action, target, detail, created_at) VALUES (?, ?, ?, ?)`)
            .bind("configs_nuke", "global", detail, nowMs()).run();
          return json({ ok: true, audited: true, keep_reports: keepReports,
            deleted_configs: delCfg?.meta?.changes ?? 0,
            cleared_stats: delStats?.meta?.changes ?? 0,
            cleared_assignments: delAsg?.meta?.changes ?? 0,
            deleted_reports: keepReports ? 0 : (delRep?.meta?.changes ?? 0) });
        }
        if (url.pathname === "/admin/devices" && req.method === "GET") {
          const since = nowMs() - (await getRules(db)).score_window_hours * 3600 * 1000;
          const settings = await getSettings(db);
          let rows;
          try {
            rows = (await db.prepare(
              `SELECT d.device_id, d.operator, d.app_version, d.phone_model, d.first_seen, d.last_seen,
                (SELECT COUNT(*) FROM reports r WHERE r.device_id=d.device_id AND r.created_at>?) reports_24h,
                CASE WHEN b.device_id IS NULL THEN 0 ELSE 1 END blocked,
                COALESCE(b.reason,'') blocked_reason
               FROM devices d LEFT JOIN blocked_devices b ON b.device_id=d.device_id
               ORDER BY d.last_seen DESC LIMIT 200`
            ).bind(since).all()).results || [];
          } catch {
            rows = (await db.prepare(
              `SELECT device_id, operator, app_version, '' phone_model, first_seen, last_seen FROM devices
               ORDER BY last_seen DESC LIMIT 200`
            ).all()).results || [];
            rows = rows.map((r) => ({ ...r, reports_24h: 0, blocked: 0, blocked_reason: "" }));
          }
          for (const r of rows) {
            try {
              const q = await getDeviceQuota(db, r.device_id, settings);
              const c = await getCycleUsage(db, r.device_id, q);
              r.quota_used = c.used; r.quota_max = q.quota_bytes;
              r.days_left = c.days_left; r.cycle_start = c.cycle_start;
              r.quota_custom = q.custom; r.period_days = q.period_days;
            } catch (_) { r.quota_used = 0; r.quota_max = settings.quota_bytes; r.days_left = settings.period_days; r.quota_custom = false; }
          }
          return json({ devices: rows, defaults: settings });
        }
        if (url.pathname === "/admin/devices/block" && req.method === "POST") {
          let b; try { b = await req.json(); } catch { return json({ error: "bad json" }, 400); }
          if (!b?.device_id) return json({ error: "missing device_id" }, 400);
          await ensureBlockedTable(db);
          await db.prepare(`INSERT INTO blocked_devices (device_id, reason, created_at)
            VALUES (?, ?, ?) ON CONFLICT(device_id) DO UPDATE SET reason=excluded.reason`)
            .bind(String(b.device_id), String(b.reason || ""), nowMs()).run();
          return json({ ok: true });
        }
        if (url.pathname === "/admin/devices/unblock" && req.method === "POST") {
          let b; try { b = await req.json(); } catch { return json({ error: "bad json" }, 400); }
          if (!b?.device_id) return json({ error: "missing device_id" }, 400);
          await ensureBlockedTable(db);
          await db.prepare(`DELETE FROM blocked_devices WHERE device_id=?`).bind(String(b.device_id)).run();
          return json({ ok: true });
        }
        if (url.pathname === "/admin/devices/delete" && req.method === "POST") {
          // wipe only — never blocks. A returning stable id comes back with zero history.
          let b; try { b = await req.json(); } catch { return json({ error: "bad json" }, 400); }
          if (!b?.device_id) return json({ error: "missing device_id" }, 400);
          const id = String(b.device_id);
          await db.prepare(`DELETE FROM reports WHERE device_id=?`).bind(id).run();
          await db.prepare(`DELETE FROM usage_daily WHERE device_id=?`).bind(id).run();
          await db.prepare(`DELETE FROM devices WHERE device_id=?`).bind(id).run();
          return json({ ok: true });
        }
        // ══ section: admin — quota & settings ══
        if (url.pathname === "/admin/settings" && req.method === "GET") {
          return json(await getSettings(db));
        }
        if (url.pathname === "/admin/settings" && req.method === "POST") {
          let b; try { b = await req.json(); } catch { return json({ error: "bad json" }, 400); }
          await ensureSettingsTable(db);
          if (b?.quota_bytes !== undefined) {
            const v = Math.max(1, parseInt(b.quota_bytes, 10) || DEFAULT_QUOTA_BYTES);
            await db.prepare(`INSERT INTO settings (key, value) VALUES ('quota_bytes', ?)
              ON CONFLICT(key) DO UPDATE SET value=excluded.value`).bind(String(v)).run();
          }
          if (b?.period_days !== undefined) {
            const v = Math.min(365, Math.max(1, parseInt(b.period_days, 10) || DEFAULT_PERIOD_DAYS));
            await db.prepare(`INSERT INTO settings (key, value) VALUES ('period_days', ?)
              ON CONFLICT(key) DO UPDATE SET value=excluded.value`).bind(String(v)).run();
          }
          return json(await getSettings(db));
        }
        // ── distribution rules: read spec + effective, or patch one/many ──
        if (url.pathname === "/admin/rules" && req.method === "GET") {
          return json({ ok: true, rules: await getRules(db), spec: RULE_SPEC, groups: RULE_GROUP_FA });
        }
        if (url.pathname === "/admin/rules" && req.method === "POST") {
          let b; try { b = await req.json(); } catch { return json({ error: "bad json" }, 400); }
          const patch = b?.rules && typeof b.rules === "object" ? b.rules : b;
          const applied = {}, rejected = [];
          for (const [k, v] of Object.entries(patch || {})) {
            if (k === "ok" || k === "rules") continue;
            if (!RULE_SPEC[k]) { rejected.push({ name: k, reason: "unknown" }); continue; }
            const got = await setRule(db, k, v);
            if (got === null) rejected.push({ name: k, reason: "invalid" });
            else applied[k] = got;
          }
          if (Object.keys(applied).length === 0 && rejected.length) return json({ ok: false, error: "no valid rule", rejected }, 400);
          try {
            await db.prepare(`INSERT INTO admin_audit (action, target, detail, created_at) VALUES (?, ?, ?, ?)`)
              .bind("rules_update", "rules", JSON.stringify(applied), nowMs()).run();
          } catch (_) {}
          return json({ ok: true, applied, rejected, rules: await getRules(db) });
        }
        if (url.pathname === "/admin/devices/quota" && req.method === "POST") {
          // per-device override; null/0 clears back to global default
          let b; try { b = await req.json(); } catch { return json({ error: "bad json" }, 400); }
          if (!b?.device_id) return json({ error: "missing device_id" }, 400);
          await ensureSettingsTable(db);
          const qb = b.quota_bytes ? Math.max(1, parseInt(b.quota_bytes, 10) || 0) : null;
          const pd = b.period_days ? Math.min(365, Math.max(1, parseInt(b.period_days, 10) || 0)) : null;
          const cur = await db.prepare(`SELECT cycle_start FROM device_quota WHERE device_id=?`)
            .bind(String(b.device_id)).first();
          await db.prepare(`INSERT INTO device_quota (device_id, quota_bytes, period_days, cycle_start)
            VALUES (?, ?, ?, ?) ON CONFLICT(device_id) DO UPDATE SET
            quota_bytes=excluded.quota_bytes, period_days=excluded.period_days`)
            .bind(String(b.device_id), qb, pd, cur?.cycle_start || 0).run();
          return json({ ok: true });
        }
        if (url.pathname === "/admin/devices/reset-usage" && req.method === "POST") {
          // restart current cycle now (usage history rows stay)
          let b; try { b = await req.json(); } catch { return json({ error: "bad json" }, 400); }
          if (!b?.device_id) return json({ error: "missing device_id" }, 400);
          await ensureSettingsTable(db);
          await db.prepare(`INSERT INTO device_quota (device_id, cycle_start) VALUES (?, ?)
            ON CONFLICT(device_id) DO UPDATE SET cycle_start=excluded.cycle_start`)
            .bind(String(b.device_id), nowMs()).run();
          return json({ ok: true });
        }
        // ══ section: admin — upstream sources (was hardcoded SEED_UPSTREAMS) ══
        if (url.pathname === "/admin/sources" && req.method === "GET") {
          const rows = (await db.prepare(`SELECT id, url, protocol, enabled, last_fetch, last_count, fetch_offset
            FROM upstream_sources ORDER BY id ASC`).all()).results || [];
          return json({ sources: rows });
        }
        if (url.pathname === "/admin/sources/toggle" && req.method === "POST") {
          let b; try { b = await req.json(); } catch { return json({ error: "bad json" }, 400); }
          if (!b?.id) return json({ error: "missing id" }, 400);
          await db.prepare(`UPDATE upstream_sources SET enabled=? WHERE id=?`)
            .bind(b.enabled ? 1 : 0, b.id).run();
          return json({ ok: true });
        }
        if (url.pathname === "/admin/sources/delete" && req.method === "POST") {
          let b; try { b = await req.json(); } catch { return json({ error: "bad json" }, 400); }
          if (!b?.id) return json({ error: "missing id" }, 400);
          await db.prepare(`DELETE FROM upstream_sources WHERE id=?`).bind(b.id).run();
          return json({ ok: true });
        }
        if (url.pathname === "/admin/sources/update" && req.method === "POST") {
          // Edit a sub: change url and/or protocol hint. Fetch state
          // (offset/counts) is kept — use reset to restart rotation.
          let b; try { b = await req.json(); } catch { return json({ error: "bad json" }, 400); }
          if (!b?.id) return json({ error: "missing id" }, 400);
          const patch = {};
          if (b.url !== undefined) {
            const u = String(b.url).trim();
            if (!/^https?:\/\//i.test(u)) return json({ error: "bad url (http(s) required)" }, 400);
            patch.url = u;
          }
          if (b.protocol !== undefined) patch.protocol = String(b.protocol || "");
          if (Object.keys(patch).length === 0) return json({ error: "nothing to update" }, 400);
          const sets = Object.keys(patch).map((k) => `${k}=?`).join(", ");
          await db.prepare(`UPDATE upstream_sources SET ${sets} WHERE id=?`)
            .bind(...Object.values(patch), b.id).run();
          const row = await db.prepare(`SELECT id, url, protocol, enabled, last_fetch, last_count, fetch_offset
            FROM upstream_sources WHERE id=?`).bind(b.id).first();
          return json({ ok: true, source: row || null });
        }
        if (url.pathname === "/admin/sources/reset" && req.method === "POST") {
          // Reset list rotation: restart offset at 0 (re-pull from scratch
          // on the next refresh). Miss counters untouched.
          let b; try { b = await req.json(); } catch { return json({ error: "bad json" }, 400); }
          if (b?.id) {
            await db.prepare(`UPDATE upstream_sources SET fetch_offset=0 WHERE id=?`).bind(b.id).run();
            return json({ ok: true, reset: [b.id] });
          }
          await db.prepare(`UPDATE upstream_sources SET fetch_offset=0 WHERE enabled=1`).run();
          const rows = (await db.prepare(`SELECT id FROM upstream_sources WHERE enabled=1`).all()).results || [];
          return json({ ok: true, reset: rows.map((r) => r.id) });
        }
        if (url.pathname === "/admin/devices/delete-block" && req.method === "POST") {
          // explicit combined action: wipe AND block (access stays cut).
          let b; try { b = await req.json(); } catch { return json({ error: "bad json" }, 400); }
          if (!b?.device_id) return json({ error: "missing device_id" }, 400);
          const id = String(b.device_id);
          await ensureBlockedTable(db);
          await db.prepare(`DELETE FROM reports WHERE device_id=?`).bind(id).run();
          await db.prepare(`DELETE FROM usage_daily WHERE device_id=?`).bind(id).run();
          await db.prepare(`DELETE FROM devices WHERE device_id=?`).bind(id).run();
          await db.prepare(`INSERT INTO blocked_devices (device_id, reason, created_at)
            VALUES (?, ?, ?) ON CONFLICT(device_id) DO UPDATE SET reason=excluded.reason`)
            .bind(id, "deleted", nowMs()).run();
          return json({ ok: true });
        }
        return json({ error: "unknown admin route" }, 404);
      }
      return json({ error: "not found" }, 404);
    } catch (e) {
      return json({ error: String(e.message || e) }, 500);
    }
  },

  async scheduled(_event, env) {
    const db = env.DB;
    await ensureOperators(db);
    // 1. seed upstream sources on first run
    let srcs = (await db.prepare(`SELECT * FROM upstream_sources WHERE enabled=1`).all()).results || [];
    if (srcs.length === 0) {
      for (const s of SEED_UPSTREAMS) {
        await db.prepare(`INSERT OR IGNORE INTO upstream_sources (url, protocol, enabled, created_at)
          VALUES (?, ?, 1, ?)`).bind(s.url, s.protocol, nowMs()).run();
      }
      srcs = (await db.prepare(`SELECT * FROM upstream_sources WHERE enabled=1`).all()).results || [];
    }
    // 2. pull upstreams
    for (const s of srcs) { try { await refreshUpstream(db, s); } catch (_) { /* next run */ } }
    try { await ensureBlockedTable(db); } catch (_) { /* next run */ }
    try { await ensureSettingsTable(db); } catch (_) { /* next run */ }
    try { await ensureCrowdTables(db); } catch (_) { /* next run */ }
    // Per-operator buckets live here too; the sweep below needs the table.
    try { await ensureOperatorHealth(db); } catch (_) { /* next run */ }
    // Global death is decided after the TTL pass below, so one cron firing is
    // internally consistent (see sweepGlobalDeath for the rule).
    const R = await getRules(db);
    // 3. purge reports older than the proven window (rule: proven_window_days)
    await db.prepare(`DELETE FROM reports WHERE created_at<?`).bind(nowMs() - R.proven_window_days * 24 * 3600 * 1000).run();
    // W2 TTL: an operator that kept trying a config for a week and never got a
    // single success out of it has that config dead FOR THAT OPERATOR only —
    // and only past that operator's own miss threshold. Every other operator
    // keeps it (untested for them, not dead). The global stale flag is never
    // written here any more: it is recomputed right below from the health
    // table. 21d unseen non-manual -> archive (rule: archive_unseen_days).
    const week = nowMs() - R.stale_no_success_days * 24 * 3600 * 1000;
    let ttlDead = 0;
    try {
      const thrMap = await getThresholds(db);
      for (const [opId, thrRaw] of Object.entries(thrMap)) {
        const thr = (thrRaw >= 1 && thrRaw <= 10) ? thrRaw : DEFAULT_DEATH_THRESHOLD;
        try {
          const res = await db.prepare(
            `INSERT INTO config_health (config_hash, operator, miss_count, verdict, updated_at)
             SELECT r.config_hash, r.operator, COUNT(*), 'dead', ?
              FROM reports r
              WHERE r.operator = ? AND r.created_at > ?
                AND NOT EXISTS (SELECT 1 FROM reports s
                                WHERE s.config_hash = r.config_hash AND s.operator = r.operator
                                  AND s.success = 1 AND s.created_at > ?)
              GROUP BY r.config_hash
              HAVING COUNT(*) >= ?
              ON CONFLICT(config_hash, operator) DO UPDATE SET
                verdict = 'dead',
                miss_count = MAX(config_health.miss_count, excluded.miss_count),
                updated_at = excluded.updated_at`
          ).bind(nowMs(), opId, week, week, thr).run();
          ttlDead += res?.meta?.changes || 0;
        } catch (_) {}
      }
    } catch (_) {}
    // 4. global death as a pure function of the health table.
    try { await sweepGlobalDeath(db); } catch (_) { /* next run */ }
    await db.prepare(`UPDATE configs SET archived=1 WHERE archived=0 AND last_seen<? AND source!='manual'`)
      .bind(nowMs() - R.archive_unseen_days * 24 * 3600 * 1000).run();
    const archRow = await db.prepare(`SELECT COUNT(*) c FROM configs WHERE archived=1`).first();
    try {
      await db.prepare(`INSERT INTO admin_audit (action, target, detail, created_at) VALUES (?, ?, ?, ?)`)
        .bind("ttl_sweep", "cron",
          JSON.stringify({ ttl_dead: ttlDead, archived_total: archRow?.c || 0 }),
          nowMs()).run();
    } catch (_) {}
    await db.prepare(`DELETE FROM config_stats WHERE config_hash NOT IN (SELECT hash FROM configs)`).run();
    // assignments hygiene: this hour + previous only.
    try {
      await db.prepare(`DELETE FROM assignments WHERE hour<?`).bind(Math.floor(nowMs() / 3600000) - 1).run();
    } catch (_) {}
  },
};