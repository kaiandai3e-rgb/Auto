/* زن معلوماتك — النسخة المتقدمة. كل المحتوى من data.json (مضمّن في data.js) */
'use strict';

const DATA = window.DATA;
const DL = { easy: 'سهل', medium: 'متوسط', hard: 'صعب' };
const LL = { normal: 'عادي', strange: 'غريب', 'very-strange': 'غريب جداً' };
const esc = s => String(s).replace(/[&<>"]/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' }[c]));
const $ = (s, r = document) => r.querySelector(s);
const $$ = (s, r = document) => Array.from(r.querySelectorAll(s));
const store = {
  get(k, def) { try { const v = localStorage.getItem(k); return v === null ? def : JSON.parse(v); } catch (e) { return def; } },
  set(k, v) { try { localStorage.setItem(k, JSON.stringify(v)); } catch (e) {} }
};
const plug = n => (window.Capacitor && window.Capacitor.Plugins && window.Capacitor.Plugins[n]) || null;
const tick = () => { try { const H = plug('Haptics'); if (H) H.impact({ style: 'LIGHT' }); else if (navigator.vibrate) navigator.vibrate(25); } catch (e) {} };
const norm = s => String(s).replace(/[ً-ْـ]/g, '').replace(/[أإآ]/g, 'ا').replace(/ى/g, 'ي').replace(/ة/g, 'ه').toLowerCase();
async function shareText(text) {
  try {
    const S = plug('Share');
    if (S) { await S.share({ title: 'زن معلوماتك', text, dialogTitle: 'مشاركة' }); return; }
    if (navigator.share) { await navigator.share({ title: 'زن معلوماتك', text }); return; }
    await navigator.clipboard.writeText(text);
    toast('تم نسخ النص');
  } catch (e) {}
}
function toast(m) {
  const t = document.createElement('div'); t.className = 'toast'; t.textContent = m;
  document.body.appendChild(t); setTimeout(() => t.remove(), 1800);
}
const dayKey = (d = new Date()) => d.getFullYear() + '-' + String(d.getMonth() + 1).padStart(2, '0') + '-' + String(d.getDate()).padStart(2, '0');

/* ---------- التنقّل ---------- */
$$('.nav-btn').forEach(btn => btn.addEventListener('click', () => {
  $$('.nav-btn').forEach(b => b.classList.remove('active'));
  $$('.tab').forEach(t => t.classList.remove('active'));
  btn.classList.add('active');
  $('#tab-' + btn.dataset.tab).classList.add('active');
  if (btn.dataset.tab === 'settings') renderStats();
  window.scrollTo(0, 0);
}));
function bindChips(sel, cb) {
  $$(sel + ' .chip').forEach(ch => ch.addEventListener('click', () => {
    $$(sel + ' .chip').forEach(c => c.classList.remove('active'));
    ch.classList.add('active'); cb(ch);
  }));
}

/* ---------- الحالة المحفوظة ---------- */
const TOTAL = DATA.riddles.length;
let solved = new Set(store.get('zm_solved_v1', []));
let favR = new Set(store.get('zm_fav_r', []));
let favF = new Set(store.get('zm_fav_f', []));
let spotDone = new Set(store.get('zm_spot_done', []));
let streak = store.get('zm_streak', { last: '', count: 0, best: 0 });
const saveSet = (k, s) => store.set(k, Array.from(s));

/* ---------- الألغاز ---------- */
let rFilter = 'all', rCat = 'all', rQuery = '', rHide = false;
const cats = Array.from(new Set(DATA.riddles.map(r => r.cat))).filter(Boolean);
cats.forEach(c => { const o = document.createElement('option'); o.value = c; o.textContent = c; $('#riddle-cat').appendChild(o); });

function updateCounter() { $('#riddle-counter').textContent = `حللتَ ${solved.size} من ${TOTAL}`; }
const solutionHtml = r => `<span class="answer">الحل: ${esc(r.a)}</span><br>${esc(r.e)}`;

function renderRiddles(focusN) {
  const list = $('#riddle-list'); list.innerHTML = '';
  const q = norm(rQuery.trim());
  const items = DATA.riddles.filter(r =>
    (rFilter === 'all' || (rFilter === 'fav' ? favR.has(r.n) : r.d === rFilter)) &&
    (rCat === 'all' || r.cat === rCat) &&
    (!rHide || !solved.has(r.n) || r.n === focusN) &&
    (!q || norm(r.q).includes(q) || norm(r.a).includes(q) || String(r.n) === q));
  items.forEach(r => {
    const el = document.createElement('div');
    el.className = 'card' + (solved.has(r.n) ? ' solved' : '');
    el.dataset.n = r.n;
    el.innerHTML = `<p class="question">${r.n}. ${esc(r.q)}<span class="badge">${DL[r.d] || r.d}</span><span class="badge">${esc(r.cat || '')}</span></p>
      <div class="card-actions">
        <button class="btn primary show" type="button">إظهار الحل</button>
        <button class="icon-btn fav${favR.has(r.n) ? ' on' : ''}" type="button" aria-label="مفضلة">⭐</button>
        <button class="icon-btn share" type="button" aria-label="مشاركة">📤</button>
      </div>
      <div class="solution hidden">${solutionHtml(r)}</div>`;
    const btn = $('.show', el), box = $('.solution', el);
    btn.addEventListener('click', () => {
      const hide = !box.classList.contains('hidden');
      box.classList.toggle('hidden', hide);
      btn.textContent = hide ? 'إظهار الحل' : 'إخفاء الحل';
      if (!hide && !solved.has(r.n)) {
        solved.add(r.n); saveSet('zm_solved_v1', solved);
        el.classList.add('solved'); updateCounter(); tick();
      }
    });
    $('.fav', el).addEventListener('click', e => {
      if (favR.has(r.n)) favR.delete(r.n); else favR.add(r.n);
      saveSet('zm_fav_r', favR); e.currentTarget.classList.toggle('on', favR.has(r.n)); tick();
      if (rFilter === 'fav') renderRiddles();
    });
    $('.share', el).addEventListener('click', () => shareText(`لغز من «زن معلوماتك»:\n${r.q}\nهل تعرف الجواب؟`));
    list.appendChild(el);
  });
  if (!items.length) list.innerHTML = '<p>لا توجد ألغاز مطابقة.</p>';
  $('#riddle-shown').textContent = `المعروض: ${items.length} من ${TOTAL}`;
  if (focusN) {
    const t = $(`[data-n="${focusN}"]`, list);
    if (t) { t.scrollIntoView({ block: 'center', behavior: 'smooth' }); t.classList.add('flash'); }
  }
}
bindChips('#riddle-filters', ch => { rFilter = ch.dataset.diff; renderRiddles(); });
$('#riddle-cat').addEventListener('change', e => { rCat = e.target.value; renderRiddles(); });
$('#hide-solved').addEventListener('change', e => { rHide = e.target.checked; renderRiddles(); });
$('#riddle-search').addEventListener('input', e => { rQuery = e.target.value; renderRiddles(); });
$('#riddle-random').addEventListener('click', () => {
  const pool = DATA.riddles.filter(r => !solved.has(r.n));
  const src = pool.length ? pool : DATA.riddles;
  const r = src[Math.floor(Math.random() * src.length)];
  rFilter = 'all'; rCat = 'all'; rQuery = '';
  $('#riddle-search').value = ''; $('#riddle-cat').value = 'all';
  $$('#riddle-filters .chip').forEach(c => c.classList.toggle('active', c.dataset.diff === 'all'));
  renderRiddles(r.n); tick();
});

/* لغز اليوم = رقم اليوم في السنة % 151 + سلسلة الأيام */
function dailyRiddle() {
  const now = new Date();
  const doy = Math.floor((now - new Date(now.getFullYear(), 0, 0)) / 86400000);
  const r = DATA.riddles[doy % TOTAL];
  $('#daily-question').textContent = r.q;
  $('#daily-solution').innerHTML = solutionHtml(r);
  $('#daily-btn').addEventListener('click', () => {
    const box = $('#daily-solution');
    box.classList.toggle('hidden');
    const open = !box.classList.contains('hidden');
    $('#daily-btn').textContent = open ? 'إخفاء الحل' : 'إظهار الحل';
    if (open) markDaily();
  });
}
function markDaily() {
  const today = dayKey();
  if (streak.last === today) return;
  const y = new Date(); y.setDate(y.getDate() - 1);
  streak.count = streak.last === dayKey(y) ? streak.count + 1 : 1;
  streak.best = Math.max(streak.best || 0, streak.count);
  streak.last = today; store.set('zm_streak', streak);
}
function currentStreak() {
  const y = new Date(); y.setDate(y.getDate() - 1);
  return (streak.last === dayKey() || streak.last === dayKey(y)) ? streak.count : 0;
}

/* ---------- أوجد الاختلاف ---------- */
const spotDiff = s => (s.diffs.length <= 5 ? 'easy' : s.diffs.length === 6 ? 'medium' : 'hard');
function renderSpots(filter) {
  const wrap = $('#spot-list'); wrap.innerHTML = '';
  DATA.spotChallenges.filter(s => filter === 'all' || spotDiff(s) === filter).forEach(s => {
    const N = s.diffs.length;
    const card = document.createElement('div'); card.className = 'card';
    card.innerHTML = `<h3>${esc(s.title)} <span class="badge">${DL[spotDiff(s)]}</span>${spotDone.has(s.id) ? '<span class="badge done-badge">✓ أُنجز</span>' : ''}</h3>
      <p class="spot-status">وجدت 0 من ${N}</p>
      <p class="spot-label">الصورة الأولى</p>
      <div class="spot-scene"><img src="spot/${s.id}-a.png" alt="الصورة الأولى" draggable="false"></div>
      <p class="spot-label">الصورة الثانية</p>
      <div class="spot-scene"><img src="spot/${s.id}-b.png" alt="الصورة الثانية" draggable="false"></div>
      <div class="card-actions"><button class="btn primary reveal" type="button">إظهار الحل</button>
      <button class="btn restart" type="button">إعادة المحاولة</button></div>
      <ol class="reveal-list hidden"></ol>`;
    const status = $('.spot-status', card), scenes = $$('.spot-scene', card);
    let found = new Set(), revealed = false;
    const mark = (i, num) => scenes.forEach(sc => {
      if (sc.querySelector(`.mark[data-i="${i}"]`)) return;
      const m = document.createElement('div'); m.className = 'mark'; m.dataset.i = i;
      m.style.left = s.diffs[i].x + '%'; m.style.top = s.diffs[i].y + '%';
      if (num) m.textContent = i + 1; sc.appendChild(m);
    });
    scenes.forEach(sc => sc.addEventListener('click', e => {
      if (revealed) return;
      const rect = $('img', sc).getBoundingClientRect();
      const px = e.clientX - rect.left, py = e.clientY - rect.top, R = Math.max(30, rect.width * 0.07);
      let hit = -1, best = Infinity;
      s.diffs.forEach((d, i) => { const dist = Math.hypot(px - d.x / 100 * rect.width, py - d.y / 100 * rect.height); if (dist <= R && dist < best) { best = dist; hit = i; } });
      if (hit < 0) { sc.classList.remove('shake'); void sc.offsetWidth; sc.classList.add('shake'); try { navigator.vibrate && navigator.vibrate(40); } catch (x) {} return; }
      if (found.has(hit)) return;
      found.add(hit); mark(hit, false); tick();
      if (found.size === N) {
        status.textContent = `أحسنت! وجدت كل الاختلافات (${N} من ${N})`;
        if (!spotDone.has(s.id)) { spotDone.add(s.id); saveSet('zm_spot_done', spotDone); toast('🎉 أحسنت!');
          if (!$('.done-badge', card)) $('h3', card).insertAdjacentHTML('beforeend', '<span class="badge done-badge">✓ أُنجز</span>'); }
      } else status.textContent = `وجدت ${found.size} من ${N}`;
    }));
    const btn = $('.reveal', card), ol = $('.reveal-list', card);
    btn.addEventListener('click', () => {
      revealed = !revealed;
      if (revealed) {
        $$('.mark', card).forEach(m => m.remove());
        s.diffs.forEach((d, i) => mark(i, true));
        ol.innerHTML = s.diffs.map(d => `<li>${esc(d.label)}</li>`).join(''); ol.classList.remove('hidden');
        status.textContent = `الحل: الاختلافات الـ ${N}`; btn.textContent = 'إخفاء الحل';
      } else {
        $$('.mark', card).forEach(m => m.remove()); ol.classList.add('hidden');
        found.forEach(i => mark(i, false)); status.textContent = `وجدت ${found.size} من ${N}`; btn.textContent = 'إظهار الحل';
      }
    });
    $('.restart', card).addEventListener('click', () => {
      found = new Set(); revealed = false; $$('.mark', card).forEach(m => m.remove());
      ol.classList.add('hidden'); btn.textContent = 'إظهار الحل'; status.textContent = `وجدت 0 من ${N}`;
    });
    wrap.appendChild(card);
  });
  if (!wrap.children.length) wrap.innerHTML = '<p>لا توجد تحديات في هذا المستوى.</p>';
}
bindChips('#spot-filters', ch => renderSpots(ch.dataset.diff));

/* ---------- هل تعلم ---------- */
let fLevel = 'all', fQuery = '';
function renderFacts() {
  const list = $('#fact-list'); list.innerHTML = '';
  const q = norm(fQuery.trim());
  DATA.facts.map((f, i) => [f, i]).filter(([f, i]) =>
    (fLevel === 'all' || (fLevel === 'fav' ? favF.has(i) : f.level === fLevel)) &&
    (!q || norm(f.title).includes(q) || norm(f.t).includes(q))).forEach(([f, i]) => {
    const el = document.createElement('div'); el.className = 'card';
    el.innerHTML = `<h3>${esc(f.title)}</h3><p>${esc(f.t)}</p>
      <div class="card-actions"><span class="badge level-${f.level}">${LL[f.level] || f.level}</span>
      <button class="icon-btn fav${favF.has(i) ? ' on' : ''}" type="button" aria-label="مفضلة">⭐</button>
      <button class="icon-btn share" type="button" aria-label="مشاركة">📤</button></div>`;
    $('.fav', el).addEventListener('click', e => {
      if (favF.has(i)) favF.delete(i); else favF.add(i);
      saveSet('zm_fav_f', favF); e.currentTarget.classList.toggle('on', favF.has(i)); tick();
      if (fLevel === 'fav') renderFacts();
    });
    $('.share', el).addEventListener('click', () => shareText(`${f.t}\n— زن معلوماتك`));
    list.appendChild(el);
  });
  if (!list.children.length) list.innerHTML = '<p>لا توجد معلومات مطابقة.</p>';
}
bindChips('#fact-filters', ch => { fLevel = ch.dataset.level; renderFacts(); });
$('#fact-search').addEventListener('input', e => { fQuery = e.target.value; renderFacts(); });

/* ---------- يوتيوب ---------- */
function renderYouTube() {
  const wrap = $('#yt-list');
  const add = (title, url, label, primary) => {
    const el = document.createElement('div'); el.className = 'card';
    el.innerHTML = `<h3>${esc(title)}</h3><a class="btn${primary ? ' primary' : ''}" href="${esc(url)}" target="_blank" rel="noopener">${label}</a>`;
    wrap.appendChild(el);
  };
  DATA.playlists.forEach(p => add(p.title, p.url, 'فتح في يوتيوب', true));
  DATA.videos.filter(v => v.kind !== 'channel' && v.kind !== 'playlist').forEach(v => add(v.title, v.url, 'مشاهدة الفيديو', false));
}

/* ---------- الإنجازات ---------- */
function renderStats() {
  const by = d => DATA.riddles.filter(r => r.d === d);
  const row = d => { const all = by(d), n = all.filter(r => solved.has(r.n)).length;
    return `<div>${DL[d]}: ${n} من ${all.length}</div><div class="bar"><i style="width:${all.length ? n / all.length * 100 : 0}%"></i></div>`; };
  $('#stats').innerHTML = `<h3>إنجازاتي</h3>
    <div class="grid">
      <div class="stat"><b>${solved.size}</b>ألغاز محلولة من ${TOTAL}</div>
      <div class="stat"><b>${currentStreak()}</b>أيام متتالية (أفضل: ${streak.best || 0})</div>
      <div class="stat"><b>${spotDone.size}</b>تحديات اختلاف من ${DATA.spotChallenges.length}</div>
      <div class="stat"><b>${favR.size + favF.size}</b>عناصر مفضلة</div>
    </div>${row('easy')}${row('medium')}${row('hard')}`;
}

/* ---------- الإعدادات ---------- */
const KEY = 'zm_settings_v2';
const DEFAULTS = { fontSize: 100, bg: '#ffffff', fg: '#2b3a4a' };
const BG = ['#ffffff', '#fff0f3', '#e9f8ef', '#e8f2ff', '#fff8e6', '#1b2433'];
const FG = ['#2b3a4a', '#000000', '#7a2a44', '#1f5a45', '#0f4c81', '#f2f4f8'];
const PRESETS = { light: { bg: '#ffffff', fg: '#2b3a4a' }, night: { bg: '#1b2433', fg: '#f2f4f8' }, pastel: { bg: '#fff0f3', fg: '#7a2a44' } };
let settings = Object.assign({}, DEFAULTS, store.get(KEY, {}));
const mix = (a, b, t) => { const p = h => [1, 3, 5].map(i => parseInt(h.slice(i, i + 2), 16)); const x = p(a), y = p(b);
  return '#' + x.map((v, i) => Math.round(v * (1 - t) + y[i] * t).toString(16).padStart(2, '0')).join(''); };
function applySettings(save) {
  const r = document.documentElement.style;
  r.fontSize = settings.fontSize + '%';
  r.setProperty('--bg', settings.bg); r.setProperty('--fg', settings.fg);
  r.setProperty('--card', mix(settings.bg, settings.fg, 0.06)); r.setProperty('--border', mix(settings.bg, settings.fg, 0.18));
  $('#font-size').value = settings.fontSize; $('#font-size-value').textContent = settings.fontSize + '%';
  $('#bg-custom').value = settings.bg; $('#fg-custom').value = settings.fg;
  $$('#bg-swatches .swatch').forEach(s => s.classList.toggle('selected', s.dataset.c === settings.bg));
  $$('#fg-swatches .swatch').forEach(s => s.classList.toggle('selected', s.dataset.c === settings.fg));
  if (save) store.set(KEY, settings);
}
function swatches(id, list, key, label) {
  list.forEach(c => { const b = document.createElement('button');
    b.type = 'button'; b.className = 'swatch'; b.style.background = c; b.dataset.c = c; b.setAttribute('aria-label', label);
    b.addEventListener('click', () => { settings[key] = c; applySettings(true); }); $(id).appendChild(b); });
}
swatches('#bg-swatches', BG, 'bg', 'لون الخلفية'); swatches('#fg-swatches', FG, 'fg', 'لون الخط');
$('#font-size').addEventListener('input', e => { settings.fontSize = +e.target.value; applySettings(true); });
$('#bg-custom').addEventListener('input', e => { settings.bg = e.target.value; applySettings(true); });
$('#fg-custom').addEventListener('input', e => { settings.fg = e.target.value; applySettings(true); });
$$('[data-preset]').forEach(b => b.addEventListener('click', () => { Object.assign(settings, PRESETS[b.dataset.preset]); applySettings(true); }));
$('#reset-settings').addEventListener('click', () => { settings = Object.assign({}, DEFAULTS); applySettings(true); });
$('#reset-solved').addEventListener('click', () => {
  if (!confirm('سيتم مسح الألغاز المحلولة. هل أنت متأكد؟')) return;
  solved = new Set(); saveSet('zm_solved_v1', solved); updateCounter(); renderRiddles(); renderStats();
});

/* ---------- التذكير اليومي (يعمل داخل التطبيق فقط) ---------- */
const nCfg = Object.assign({ on: false, time: '19:00' }, store.get('zm_notif', {}));
$('#notif-on').checked = nCfg.on; $('#notif-time').value = nCfg.time;
async function syncNotif(userAction) {
  const LN = plug('LocalNotifications'), msg = $('#notif-msg');
  if (!LN) { msg.textContent = userAction ? 'التذكير متاح داخل تطبيق أندرويد فقط.' : ''; return; }
  try {
    await LN.cancel({ notifications: [{ id: 1 }] });
    if (!nCfg.on) { msg.textContent = ''; return; }
    const p = await LN.requestPermissions();
    if (p.display !== 'granted') { nCfg.on = false; $('#notif-on').checked = false; store.set('zm_notif', nCfg); msg.textContent = 'لم يُسمح بالإشعارات من إعدادات الهاتف.'; return; }
    const [h, m] = nCfg.time.split(':').map(Number);
    await LN.schedule({ notifications: [{ id: 1, title: 'زن معلوماتك', body: 'لغز اليوم بانتظارك. هل تستطيع حله؟',
      schedule: { on: { hour: h, minute: m }, allowWhileIdle: true } }] });
    msg.textContent = `سيصلك التذكير يومياً عند ${nCfg.time}.`;
  } catch (e) { msg.textContent = 'تعذّر ضبط التذكير.'; }
}
$('#notif-on').addEventListener('change', e => { nCfg.on = e.target.checked; store.set('zm_notif', nCfg); syncNotif(true); });
$('#notif-time').addEventListener('change', e => { nCfg.time = e.target.value || '19:00'; store.set('zm_notif', nCfg); if (nCfg.on) syncNotif(true); });

/* ---------- بدء ---------- */
applySettings(false);
dailyRiddle(); updateCounter(); renderRiddles(); renderSpots('all'); renderFacts(); renderYouTube(); renderStats();
