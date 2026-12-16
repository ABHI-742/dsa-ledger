// Minimal client for the dsa-ledger API. All server text goes in through textContent, never innerHTML.
// Tokens are never stored where page script can read them later: the 15-minute access token lives in memory
// only, and the refresh token is an httpOnly cookie the server sets (X-Token-Transport: cookie). A reload
// gets a new access token from the cookie.
const state = { token: null, user: null, page: 0 };
// Older versions kept tokens in localStorage: move that session to the cookie once, then wipe the copies.
let legacyRefresh = localStorage.getItem('refresh');
for (const k of ['token', 'refresh', 'user']) localStorage.removeItem(k);
const $ = (sel) => document.querySelector(sel);

// Only http(s) links reach an href or src; anything else (javascript:, data:, ...) is dropped, so a bad URL
// from the server can never run script when clicked. The server refuses such URLs too.
function safeUrl(u) {
  try { const url = new URL(String(u), location.href); return url.protocol === 'http:' || url.protocol === 'https:' ? url.href : null; }
  catch { return null; }
}

function el(tag, attrs = {}, ...children) {
  const e = document.createElement(tag);
  for (const [k, v] of Object.entries(attrs)) {
    if (k === 'href' || k === 'src') { const u = safeUrl(v); if (u) e.setAttribute(k, u); }
    else if (k === 'class') e.className = v; else if (k.startsWith('on')) e.addEventListener(k.slice(2), v); else e.setAttribute(k, v);
  }
  for (const c of children) e.append(c instanceof Node ? c : document.createTextNode(c ?? ''));
  return e;
}

function say(msg) { $('#status').textContent = msg; }

const JSON_COOKIE = { 'Content-Type': 'application/json', 'X-Token-Transport': 'cookie' };

// Get a new access token from the refresh cookie. Each refresh token works once, so concurrent calls share one
// request, and tabs take turns through a Web Lock: the next tab then sends the cookie the last one received
// instead of a used token (which the server would treat as theft and end the session).
let refreshing = null;
function renew() {
  const call = () => fetch('/api/auth/refresh', { method: 'POST', headers: JSON_COOKIE,
    body: JSON.stringify(legacyRefresh ? { refreshToken: legacyRefresh } : {}) });
  refreshing ??= (navigator.locks ? navigator.locks.request('dsaledger-refresh', call) : call())
    .then(async (r) => { legacyRefresh = null; if (!r.ok) return false; const t = await r.json(); setUser(t.token, t.username); return true; })
    .catch(() => false)
    .finally(() => { refreshing = null; });
  return refreshing;
}

async function api(path, { method = 'GET', body, retried = false } = {}) {
  const headers = { ...JSON_COOKIE };
  if (state.token) headers.Authorization = 'Bearer ' + state.token;
  const res = await fetch(path, { method, headers, body: body === undefined ? undefined : JSON.stringify(body) });
  if (res.status === 401 && state.token) {
    if (!retried && await renew()) return api(path, { method, body, retried: true });
    logout(); throw new Error('Session expired, log in again');
  }
  const text = await res.text();
  const data = text ? JSON.parse(text) : null;
  if (!res.ok) throw new Error((data && (data.detail || data.title)) || res.statusText);
  return data;
}

function setUser(token, user) {
  state.token = token; state.user = user;
  $('#who').textContent = user ? 'Signed in as ' + user : 'Not signed in';
}
// Ends the session on the server and removes the cookie (it is httpOnly, so only the server can).
function logout() {
  fetch('/api/auth/logout', { method: 'POST', headers: JSON_COOKIE, body: '{}' }).catch(() => {});
  setUser(null, null);
}

// Tabs
document.querySelectorAll('#tabs button').forEach((b) => b.addEventListener('click', () => {
  document.querySelectorAll('#tabs button, .tab').forEach((x) => x.classList.remove('active'));
  b.classList.add('active');
  $('#' + b.dataset.tab).classList.add('active');
  say('');
  ({ problems: loadProblems, insights: loadInsights, leaderboard: loadBoard, cohorts: loadCohorts,
     lectures: loadLectures, account: loadProfile })[b.dataset.tab]?.();
}));

// Problems
async function loadTopics() {
  const topics = await api('/api/topics');
  const select = $('#problem-filter [name=topic]');
  for (const t of topics) select.append(el('option', { value: t.topic }, `${t.topic} (${t.problems})`));
}
async function loadProblems() {
  const f = new FormData($('#problem-filter'));
  const params = new URLSearchParams({ page: state.page, size: 20 });
  for (const k of ['q', 'difficulty', 'topic']) if (f.get(k)) params.set(k, f.get(k));
  try {
    const data = await api('/api/problems?' + params);
    const rows = $('#problem-rows'); rows.replaceChildren();
    for (const p of data.items) {
      const solved = el('input', { type: 'checkbox' });
      solved.checked = !!p.solved; solved.disabled = !state.token;
      solved.addEventListener('change', async () => {
        try { await api('/api/me/solved/' + p.slug, { method: solved.checked ? 'POST' : 'DELETE' }); say('Saved'); }
        catch (e) { solved.checked = !solved.checked; say(e.message); }
      });
      rows.append(el('tr', {},
        el('td', {}, safeUrl(p.url) ? el('a', { href: p.url, target: '_blank', rel: 'noopener' }, p.title) : p.title),
        el('td', { class: p.difficulty }, p.difficulty),
        el('td', {}, ...p.topics.map((t) => el('span', { class: 'tag' }, t))),
        el('td', {}, solved)));
    }
    const pages = Math.max(1, Math.ceil(data.total / data.size));
    $('#page-info').textContent = `Page ${data.page + 1} of ${pages} (${data.total} problems)`;
    $('#prev').disabled = data.page === 0; $('#next').disabled = data.page + 1 >= pages;
  } catch (e) { say(e.message); }
}
$('#problem-filter').addEventListener('submit', (e) => { e.preventDefault(); state.page = 0; loadProblems(); });
$('#prev').addEventListener('click', () => { state.page--; loadProblems(); });
$('#next').addEventListener('click', () => { state.page++; loadProblems(); });

// Insights
async function loadInsights() {
  const body = $('#insights-body'); body.replaceChildren();
  if (!state.token) return;
  try {
    const v = await api('/api/me/insights?narrative=' + $('#want-narrative').checked);
    const r = v.report;
    body.append(el('div', { class: 'card' },
      el('strong', {}, `${r.solved} of ${r.catalogSize} solved, score ${r.score}`),
      el('div', {}, ...Object.entries(r.byDifficulty).map(([d, c]) => el('span', { class: 'tag ' + d }, `${d} ${c.solved}/${c.total}`))),
      el('div', {}, `Streak: ${r.streaks.current} day(s) now, longest ${r.streaks.longest}, active ${r.streaks.activeDaysLast30} of the last 30 days`)));
    if (v.narrative) body.append(el('div', { class: 'card' }, el('em', {}, `Summary (${v.narrativeProvider}): `), v.narrative));
    body.append(el('div', { class: 'card' }, el('strong', {}, 'Weakest topics: '), r.weakestTopics.join(', ') || 'none',
      el('ul', {}, ...r.nextProblems.map((p) => el('li', {}, el('span', { class: p.difficulty }, p.difficulty), ' ', p.title)))));
    if (v.lectures.length) body.append(el('div', { class: 'card' }, el('strong', {}, 'Lectures for those topics'),
      el('ul', {}, ...v.lectures.map((l) => el('li', {}, l.title)))));
    const table = el('table', {}, el('thead', {}, el('tr', {}, el('th', {}, 'Topic'), el('th', {}, 'Coverage'), el('th', {}, 'Solved'))));
    const tbody = el('tbody');
    for (const t of [...r.topics].sort((a, b) => a.topic.localeCompare(b.topic))) {
      const bar = el('span', { class: 'bar' }, el('span', { style: `width:${Math.round(t.coverage * 100)}%` }));
      tbody.append(el('tr', {}, el('td', {}, t.topic), el('td', {}, bar), el('td', {}, `${t.solved}/${t.total}`)));
    }
    table.append(tbody); body.append(table);
  } catch (e) { say(e.message); }
}
$('#load-insights').addEventListener('click', loadInsights);

// Leaderboard
function boardTable(entries) {
  const tbody = el('tbody');
  for (const e of entries) tbody.append(el('tr', {}, el('td', {}, e.rank), el('td', {}, e.username), el('td', {}, e.score),
    el('td', {}, e.easy), el('td', {}, e.medium), el('td', {}, e.hard)));
  return tbody;
}
async function loadBoard() {
  try { $('#board-rows').replaceWith(Object.assign(boardTable(await api('/api/leaderboard')), { id: 'board-rows' })); }
  catch (e) { say(e.message); }
}

// Cohorts
async function loadCohorts() {
  const list = $('#cohort-list'); list.replaceChildren();
  if (!state.token) { say('Log in to use cohorts'); return; }
  try {
    for (const c of await api('/api/cohorts')) {
      list.append(el('li', {}, `${c.name} - ${c.members} member(s) - join code `, el('code', {}, c.joinCode), ' ',
        el('button', { onclick: () => showCohortBoard(c) }, 'Leaderboard')));
    }
  } catch (e) { say(e.message); }
}
async function showCohortBoard(c) {
  try {
    const table = el('table', {}, el('thead', {}, el('tr', {}, ...['#', 'User', 'Score', 'Easy', 'Medium', 'Hard'].map((h) => el('th', {}, h)))),
      boardTable(await api(`/api/cohorts/${c.id}/leaderboard`)));
    $('#cohort-board').replaceChildren(el('h3', {}, c.name), table);
  } catch (e) { say(e.message); }
}
$('#create-cohort').addEventListener('submit', async (e) => {
  e.preventDefault();
  try { await api('/api/cohorts', { method: 'POST', body: { name: new FormData(e.target).get('name') } }); e.target.reset(); loadCohorts(); }
  catch (err) { say(err.message); }
});
$('#join-cohort').addEventListener('submit', async (e) => {
  e.preventDefault();
  try { await api('/api/cohorts/join', { method: 'POST', body: { code: new FormData(e.target).get('code') } }); e.target.reset(); loadCohorts(); }
  catch (err) { say(err.message); }
});

// Lectures
async function loadLectures() {
  try {
    const list = $('#lecture-list'); list.replaceChildren();
    for (const l of await api('/api/lectures')) list.append(el('li', {}, `${l.title} (${l.status === 'READY' ? l.chunks + ' chunks' : l.status.toLowerCase()}) `, ...l.topics.map((t) => el('span', { class: 'tag' }, t))));
  } catch (e) { say(e.message); }
}
// What the server checked about an answer: how sure retrieval was, whether the citations exist, and how much of
// a written answer the passages support. Built with el(), so nothing from the answer is parsed as HTML.
function answerChecks(a) {
  const tags = [];
  const c = a.confidence;
  if (c && c.score != null) tags.push(c.basis === 'reranker' ? `confidence: ${c.level} (${c.score})` : `best similarity: ${c.score}`);
  if (a.citations && a.citations.outcome !== 'ok') {
    tags.push(a.citations.outcome === 'none' ? 'no citations' : `cites missing sources: ${a.citations.unknown.map((n) => 'S' + n).join(', ')}`);
  }
  const g = a.groundedness;
  if (g && g.score != null) tags.push(`supported by the passages: ${Math.round(g.score * 100)}% of ${g.claims} claims`);
  if (a.fallback) tags.push(`quoted instead: ${a.fallback}`);
  if (a.truncated) tags.push('cut off at the length limit');
  const out = tags.length ? [el('p', {}, ...tags.map((t) => el('span', { class: 'tag' }, t)))] : [];
  if (g && g.unsupported && g.unsupported.length) {
    out.push(el('p', { class: 'hint' }, 'Not found in the passages: ', ...g.unsupported.map((u) => el('q', {}, u))));
  }
  return out;
}

$('#ask').addEventListener('submit', async (e) => {
  e.preventDefault();
  const out = $('#answer'); out.replaceChildren(el('p', { class: 'hint' }, 'Searching...'));
  try {
    const a = await api('/api/lectures/ask', { method: 'POST', body: { question: new FormData(e.target).get('question') } });
    out.replaceChildren(el('div', { class: 'card' }, el('p', {}, a.answer), el('p', { class: 'hint' }, `mode: ${a.mode}, provider: ${a.provider}`),
      ...answerChecks(a),
      ...a.sources.map((s) => el('div', {},
        el('strong', {}, `[S${s.n}] ${s.title} @ `), safeUrl(s.link) ? el('a', { href: s.link, target: '_blank', rel: 'noopener' }, s.timestamp) : s.timestamp,
        ` (score ${s.score}${s.rerankScore == null ? '' : `, rerank ${s.rerankScore}`})`, el('blockquote', {}, s.excerpt)))));
  } catch (err) { out.replaceChildren(); say(err.message); }
});

// Account
$('#login').addEventListener('submit', async (e) => {
  e.preventDefault();
  const f = new FormData(e.target);
  const action = e.submitter?.value === 'register' ? 'register' : 'login';
  try {
    const body = { username: f.get('username'), password: f.get('password') };
    if (action === 'register' && f.get('email')) body.email = f.get('email');
    const r = await api('/api/auth/' + action, { method: 'POST', body });
    setUser(r.token, r.username); e.target.reset();
    say(r.passwordChangeRequired ? 'Choose a new password before doing anything else'
      : action === 'register' ? (body.email ? 'Account created; check your email to confirm the address' : 'Account created') : 'Logged in');
    loadProfile();
  } catch (err) { say(err.message); }
});
async function loadProfile() {
  const box = $('#profile'); box.replaceChildren();
  if (!state.token) return;
  try {
    const p = await api('/api/me');
    box.append(el('div', { class: 'card' }, `${p.username} (${p.role}), ${p.solved} solved. LeetCode: ${p.leetcodeUsername || 'not linked'}, sync ${p.syncStatus}`,
      p.lastSyncedAt ? `, last at ${new Date(p.lastSyncedAt).toLocaleString()}` : '', p.syncError ? ` - ${p.syncError}` : '',
      `. Email: ${p.email ? p.email + (p.emailVerified ? ' (verified)' : ' (not verified yet)') : 'none'}`));
    if (p.passwordChangeRequired) box.append(el('div', { class: 'card' }, 'Your password must be changed before you can continue.'));
    $('#security').hidden = false;
    if (!p.passwordChangeRequired) loadSecurity();
  } catch (e) { say(e.message); }
}
async function loadSecurity() {
  const sessions = await api('/api/me/sessions');
  $('#session-list').replaceChildren(...sessions.map((s) => el('li', {},
    `${s.userAgent || 'unknown client'} from ${s.ip || '?'}, since ${new Date(s.startedAt).toLocaleString()}, last used ${new Date(s.lastUsedAt).toLocaleString()}, ends by ${new Date(s.expiresAt).toLocaleDateString()} `,
    s.current ? el('strong', {}, '(this device)') : el('button', { type: 'button', onclick: async () => {
      try { await api('/api/me/sessions/' + s.id, { method: 'DELETE' }); loadSecurity(); say('Session ended'); } catch (e) { say(e.message); }
    } }, 'End'))));
  const events = await api('/api/me/security-events?limit=15');
  $('#activity-list').replaceChildren(...events.map((ev) => el('li', {},
    `${new Date(ev.occurredAt).toLocaleString()} ${ev.type.toLowerCase().replaceAll('_', ' ')} from ${ev.ip || '?'}`)));
  loadNotifications();
  loadInbox();
}
async function loadInbox() {
  try {
    const [items, count, usage] = await Promise.all([api('/api/me/inbox?limit=20'),
      api('/api/me/inbox/unread-count'), api('/api/me/llm-usage?days=1')]);
    $('#inbox-unread').textContent = count.unread ? `(${count.unread} unread)` : '';
    $('#inbox-list').replaceChildren(...items.map((n) => el('li', {},
      el(n.readAt ? 'span' : 'strong', {}, n.title), ` ${new Date(n.createdAt).toLocaleString()}`,
      n.body ? el('div', {}, n.body) : '',
      n.readAt ? '' : el('button', { type: 'button', onclick: async () => {
        try { await api(`/api/me/inbox/${n.id}/read`, { method: 'POST' }); loadInbox(); } catch (e) { say(e.message); }
      } }, 'Mark read'))));
    $('#llm-usage').textContent = `${usage.usedToday.toLocaleString()} of ${usage.dailyTokens.toLocaleString()} tokens used`
      + (usage.remainingToday ? '' : ': answers quote lecture passages until midnight UTC');
  } catch (e) { say(e.message); }
}
$('#inbox-read-all').addEventListener('click', async () => {
  try { await api('/api/me/inbox/read-all', { method: 'POST' }); loadInbox(); } catch (e) { say(e.message); }
});
async function loadNotifications() {
  try {
    const s = await api('/api/me/notification-settings');
    $('#notification-settings').elements.timeZone.value = s.timeZone;
    $('#notification-kinds').replaceChildren(...s.kinds.map((k) => el('label', {},
      el('input', { type: 'checkbox', name: k.type, ...(k.enabled ? { checked: '' } : {}), ...(k.required ? { disabled: '' } : {}) }),
      ` ${k.description}${k.required ? ' (always sent)' : ''}`)));
    if (!s.emailVerified) $('#notification-kinds').prepend(el('p', {}, 'Emails go only to a verified address: set and confirm one above.'));
    const sent = await api('/api/me/notifications?limit=10');
    $('#notification-list').replaceChildren(...sent.map((n) => el('li', {},
      `${new Date(n.createdAt).toLocaleString()} ${n.type.toLowerCase().replaceAll('_', ' ')}: ${n.status.toLowerCase()}${n.reason ? ' (' + n.reason + ')' : ''}`)));
  } catch (e) { say(e.message); }
}
$('#notification-settings').addEventListener('submit', async (e) => {
  e.preventDefault();
  const enabled = {};
  for (const box of $('#notification-kinds').querySelectorAll('input[type=checkbox]:not([disabled])')) enabled[box.name] = box.checked;
  try {
    await api('/api/me/notification-settings', { method: 'PUT', body: { timeZone: e.target.elements.timeZone.value.trim() || null, enabled } });
    say('Notification settings saved'); loadNotifications();
  } catch (err) { say(err.message); }
});
$('#change-password').addEventListener('submit', async (e) => {
  e.preventDefault();
  const f = new FormData(e.target);
  try {
    const r = await api('/api/me/password', { method: 'POST', body: { currentPassword: f.get('currentPassword'), newPassword: f.get('newPassword') } });
    setUser(r.token, r.username); e.target.reset(); say('Password changed; every other session was logged out'); loadProfile();
  } catch (err) { say(err.message); }
});
$('#change-email').addEventListener('submit', async (e) => {
  e.preventDefault();
  const f = new FormData(e.target);
  try { await api('/api/me/email', { method: 'PUT', body: { email: f.get('email'), currentPassword: f.get('currentPassword') } }); e.target.reset(); say('Check that inbox for a confirmation link'); loadProfile(); }
  catch (err) { say(err.message); }
});
$('#end-others').addEventListener('click', async () => {
  try { const r = await api('/api/me/sessions', { method: 'DELETE' }); say(`Logged out ${r.endedSessions} other session(s)`); loadSecurity(); } catch (e) { say(e.message); }
});
$('#end-all').addEventListener('click', async () => {
  try { await api('/api/me/sessions?all=true', { method: 'DELETE' }); } catch (e) { /* this session ends too */ }
  logout(); loadProfile(); $('#security').hidden = true; say('Logged out everywhere');
});
$('#forgot').addEventListener('submit', async (e) => {
  e.preventDefault();
  try { const r = await api('/api/auth/password-reset', { method: 'POST', body: { email: new FormData(e.target).get('email') } }); e.target.reset(); say(r.message); }
  catch (err) { say(err.message); }
});
// Links in account emails carry their token in the URL fragment, which browsers never send to servers.
let resetToken = null;
async function handleEmailLink() {
  if (location.hash === '#notifications') {
    document.querySelector('#tabs button[data-tab="account"]')?.click();
    $('#notifications-heading').scrollIntoView();
    if (!state.token) say('Log in to choose which emails you get');
    return;
  }
  const u = location.hash.match(/^#unsubscribe=([0-9A-Za-z_.-]+)$/);
  if (u) {
    history.replaceState(null, '', location.pathname);
    document.querySelector('#tabs button[data-tab="account"]')?.click();
    // Ask first: mail scanners open links, and only a person should unsubscribe.
    const parts = u[1].split('.');
    const kind = (parts[0] === 'v2' ? parts[2] : parts[1]) || '';
    $('#unsubscribe-text').textContent = `Stop emails of the kind "${kind.toLowerCase().replaceAll('_', ' ')}"?`;
    $('#unsubscribe').hidden = false;
    $('#unsubscribe-confirm').onclick = async () => {
      try {
        // In the body, not the URL, so proxy access logs never record the token.
        const res = await fetch('/api/notifications/unsubscribe', { method: 'POST',
          headers: { 'Content-Type': 'application/x-www-form-urlencoded' }, body: new URLSearchParams({ token: u[1] }) });
        const r = await res.json();
        if (!res.ok) throw new Error(r.detail || r.title || res.statusText);
        $('#unsubscribe').hidden = true; say(`Unsubscribed: ${r.description}. You can turn it back on under Account.`);
      } catch (e) { say(e.message); }
    };
    return;
  }
  const m = location.hash.match(/^#(reset-password|verify-email|revert-email)=([A-Za-z0-9_-]+)$/);
  if (!m) return;
  history.replaceState(null, '', location.pathname);
  document.querySelector('#tabs button[data-tab="account"]')?.click();
  if (m[1] === 'revert-email') {
    if (!confirm('Put this email address back on your account? Every session is logged out, and a link to choose a new password is sent to this address.')) return;
    try { await api('/api/auth/email/revert', { method: 'POST', body: { token: m[2] } }); logout(); say('Address restored. Check this inbox for a link to set a new password.'); }
    catch (e) { say(e.message); }
  } else if (m[1] === 'verify-email') {
    try { await api('/api/auth/email/verify', { method: 'POST', body: { token: m[2] } }); say('Email confirmed'); loadProfile(); }
    catch (e) { say(e.message); }
  } else {
    resetToken = m[2]; $('#reset').hidden = false; say('Choose a new password');
  }
}
$('#reset').addEventListener('submit', async (e) => {
  e.preventDefault();
  try {
    await api('/api/auth/password-reset/confirm', { method: 'POST', body: { token: resetToken, newPassword: new FormData(e.target).get('newPassword') } });
    e.target.reset(); e.target.hidden = true; resetToken = null; say('Password set. Log in with it.');
  } catch (err) { say(err.message); }
});
$('#link-leetcode').addEventListener('submit', async (e) => {
  e.preventDefault();
  try { await api('/api/me/leetcode', { method: 'PUT', body: { username: new FormData(e.target).get('username') } }); loadProfile(); say('Linked'); }
  catch (err) { say(err.message); }
});
$('#sync-now').addEventListener('click', async () => {
  try {
    const { jobId } = await api('/api/me/sync', { method: 'POST' });
    say('Sync queued...'); loadProfile();
    // The sync runs as a background job; poll it (retries with backoff can take a while).
    for (let i = 0; i < 60; i++) {
      await new Promise((r) => setTimeout(r, 1000));
      const job = await api('/api/jobs/' + jobId);
      if (job.status === 'DONE') { const r = job.result; say(`Sync done: ${r.fetched} fetched, ${r.matched} in catalog, ${r.newlySolved} new`); break; }
      if (job.status === 'DEAD') { say('Sync failed: ' + job.lastError); break; }
      if (job.lastError) say(`Sync retrying (attempt ${job.attempts}): ${job.lastError}`);
    }
    loadProfile();
  } catch (e) { say(e.message); }
});
$('#logout').addEventListener('click', () => { logout(); loadProfile(); $('#security').hidden = true; say('Logged out'); });

setUser(null, null);
loadTopics().catch((e) => say(e.message));
// Resume the session from the refresh cookie, if there is one, before showing what depends on who is signed in.
renew().finally(() => { loadProblems(); handleEmailLink(); });
