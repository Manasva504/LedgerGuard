// LedgerGuard live dashboard. Plain JavaScript, no dependencies. Data: GET /admin/stats on load, then server-sent
// events from GET /admin/events: "payments" (batched every 250 ms), "stats" (every second) and "reviews" (the review
// desk changed). The desk (GET /admin/reviews, /admin/analysts, /admin/assignments/recent and the acting analyst's
// /admin/analysts/{id}/cases) is loaded on start, on every "reviews" event and every 10 s.
'use strict';

const $ = (id) => document.getElementById(id);
const inr = new Intl.NumberFormat('en-IN', { style: 'currency', currency: 'INR', minimumFractionDigits: 2 });
const count = new Intl.NumberFormat('en-IN');
const rupees = (paise) => inr.format(paise / 100);
const ms = (v) => (v == null ? '–' : v < 10 ? v.toFixed(2) : v < 100 ? v.toFixed(1) : Math.round(v).toString());
const time = (epochMs) => new Date(epochMs).toLocaleTimeString('en-GB', { hour12: false });
const text = (tag, value, cls) => {
  const el = document.createElement(tag);
  el.textContent = value;
  if (cls) el.className = cls;
  return el;
};

const duration = (seconds) => {
  if (seconds == null) return '–';
  const s = Math.max(0, Math.round(seconds));
  if (s < 60) return `${s}s`;
  if (s < 3600) return `${Math.floor(s / 60)}m ${String(s % 60).padStart(2, '0')}s`;
  return `${Math.floor(s / 3600)}h ${String(Math.floor((s % 3600) / 60)).padStart(2, '0')}m`;
};
const clock = (iso) => time(Date.parse(iso));
const post = async (url, body) => {
  const response = await fetch(url, {
    method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body),
  });
  let json = {};
  try { json = await response.json(); } catch (e) { json = { message: `HTTP ${response.status}` }; }
  return { ok: response.ok, status: response.status, body: json };
};
const say = (id, message, ok) => $(id).replaceChildren(text('span', message, ok ? 'ok' : 'bad'));

// --- risk status and tiles -----------------------------------------------------------------------------------
function renderStats(s) {
  const c = s.counts;
  $('t-rate').textContent = s.paymentsPerSecond.toFixed(1);
  $('t-posted').textContent = count.format(c.POSTED);
  $('t-review').textContent = count.format(s.reviewQueue.count);
  $('t-declined-risk').textContent = count.format(c.DECLINED_RISK);
  $('t-declined-funds').textContent = count.format(c.DECLINED_FUNDS);
  const scored = c.MODEL + c.FALLBACK;
  $('t-fallback').textContent = scored ? `${(100 * c.FALLBACK / scored).toFixed(1)}%` : '–';
  const reasons = Object.entries(s.fallbackReasons).filter(([, n]) => n > 0)
    .map(([r, n]) => `${r.toLowerCase().replace('_', ' ')} ${count.format(n)}`);
  $('t-fallback-reasons').textContent = reasons.join(' · ');
  $('t-risk-lat').textContent = `${ms(s.latency.riskP50Ms)} / ${ms(s.latency.riskP99Ms)} ms`;
  $('t-pay-lat').textContent = `${ms(s.latency.paymentP50Ms)} / ${ms(s.latency.paymentP99Ms)} ms`;
  if (s.desk) renderDeskTiles(s.desk);
  renderRisk(s.risk);
  renderSuspense(s.reviewQueue);
  renderChart(s.series);
}

function renderDeskTiles(d) {
  $('t-on-duty').textContent = `${count.format(d.onDuty)} / ${count.format(d.analysts)}`;
  $('t-capacity').textContent = `${count.format(d.openCases)} / ${count.format(d.capacity)}`;
  $('t-assigned').textContent = count.format(d.assigned);
  $('t-queued').textContent = count.format(d.queued);
  $('t-oldest').textContent = duration(d.oldestQueuedSeconds);
}

function renderRisk(r) {
  const pill = $('risk-pill');
  const states = {
    MODEL: ['pill-model', '✓', 'Model'],
    FALLBACK: ['pill-fallback', '!', 'Fallback rules'],
    CIRCUIT_OPEN: ['pill-open', '✕', 'Circuit open'],
  };
  const [cls, icon, label] = states[r.state] || ['pill-unknown', '?', r.state];
  pill.className = `pill ${cls}`;
  pill.querySelector('.pill-icon').textContent = icon;
  $('risk-label').textContent = label;
  const parts = [];
  if (r.health && r.health.modelVersion) parts.push(`model ${r.health.modelVersion}`);
  parts.push(`breaker ${r.breaker.state.toLowerCase().replace('_', '-')}`);
  if (r.breaker.openUntil) parts.push(`until ${time(Date.parse(r.breaker.openUntil))}`);
  parts.push(`timeout ${r.timeoutMs} ms`);
  if (r.lastCall && r.lastCall.failure) parts.push(`last call: ${r.lastCall.failure} (${r.lastCall.detail})`);
  if (r.health && !r.health.up) parts.push(`health: ${r.health.error || 'down'}`);
  $('risk-detail').textContent = parts.join(' · ');
}

function renderSuspense(q) {
  const el = $('suspense');
  el.replaceChildren();
  const ok = q.suspenseBalancePaise === q.totalPaise;
  el.append(`SUSPENSE ${rupees(q.suspenseBalancePaise)} ${ok ? '=' : '≠'} total in review ${rupees(q.totalPaise)} `,
    text('span', ok ? '✓ reconciled' : '✕ mismatch', ok ? 'ok' : 'bad'));
}

// --- live payments ----------------------------------------------------------------------------------------
function outcome(p) {
  if (p.status === 'POSTED') return ['POSTED', 'o-posted'];
  if (p.status === 'REVIEW') return ['REVIEW', 'o-review'];
  const why = p.declineReason === 'INSUFFICIENT_FUNDS' ? 'funds' : p.declineReason === 'REVIEW_DECLINED' ? 'analyst' : 'risk';
  return [`DECLINED (${why})`, 'o-declined'];
}

function addPayments(batch) {
  const body = $('stream');
  for (const p of batch.payments) {
    const tr = document.createElement('tr');
    tr.className = 'fresh';
    const [label, cls] = outcome(p);
    const decided = p.reviewedBy ? `analyst ${p.reviewedBy}`
      : p.decidedBy === 'FALLBACK' ? `fallback: ${p.fallbackReason}` : (p.decidedBy || '–');
    tr.append(
      text('td', time(p.at)),
      text('td', p.id, 'num'),
      text('td', `${p.fromAccountId} → ${p.toAccountId}`),
      text('td', rupees(p.amountPaise), 'num'),
      text('td', label, `outcome ${cls}`),
      text('td', decided, p.decidedBy === 'FALLBACK' ? 'fallback' : ''),
      text('td', p.score == null ? '–' : p.score.toPrecision(3), 'num'),
      text('td', (p.reasons || []).join(', '), 'reasons'),
      text('td', ms(p.serviceMs), 'num'));
    body.prepend(tr);
  }
  while (body.rows.length > MAX_ROWS) body.deleteRow(body.rows.length - 1);
  $('left-out').textContent = batch.leftOut > 0 ? `(showing the newest; ${count.format(batch.leftOut)} not shown in the last push)` : '';
}

// --- review desk ---------------------------------------------------------------------------------------------
const MAX_EXTENSIONS = 2;
const REASONS = {
  AUTO: 'assigned', TIMEOUT: 'lease expired', OFF_DUTY: 'analyst went off duty', MANUAL: 'reassigned by a supervisor',
};
const errorText = (b) => {
  const fields = b.details && Array.isArray(b.details.fields) ? b.details.fields : [];
  return fields.length ? `${b.message} ${fields.map((f) => `${f.field} ${f.issue}`).join('; ')}.` : b.message;
};

// Countdowns and waiting times tick on the server's clock: the asOf of the last load against the browser's.
let skewMs = 0;
const serverNow = () => Date.now() + skewMs;
// A time, with the day too when it is not today (a deadline can be days old).
const when = (iso) => {
  const d = new Date(Date.parse(iso));
  const sameDay = d.toDateString() === new Date(serverNow()).toDateString();
  return sameDay ? time(d) : `${d.toLocaleDateString('en-GB', { day: 'numeric', month: 'short' })} ${time(d)}`;
};
let analysts = [];
let actingName = localStorage.getItem('ledgerguard.analyst') || '';
const acting = $('acting-as');
const supervisor = $('supervisor');
supervisor.value = localStorage.getItem('ledgerguard.supervisor') || '';
supervisor.addEventListener('input', () => localStorage.setItem('ledgerguard.supervisor', supervisor.value.trim()));
acting.addEventListener('change', () => {
  actingName = acting.value;
  localStorage.setItem('ledgerguard.analyst', actingName);
  $('review-message').replaceChildren();
  loadDesk();
});

// An element with data-until counts down to that moment, one with data-since counts up from it (epoch ms).
function tick() {
  const now = serverNow();
  for (const el of document.querySelectorAll('[data-until]')) {
    const left = (Number(el.dataset.until) - now) / 1000;
    el.textContent = left > 0 ? duration(left) : '✕ expired';
    el.classList.toggle('bad', left <= 0);
  }
  for (const el of document.querySelectorAll('[data-since]')) {
    el.textContent = duration((now - Number(el.dataset.since)) / 1000);
  }
}
setInterval(tick, 1000);

const countdown = (iso) => {
  const el = text('span', '', 'countdown');
  el.dataset.until = Date.parse(iso);
  return el;
};
const since = (epochMs) => {
  const el = text('span', '', 'since');
  el.dataset.since = epochMs;
  return el;
};
const cell = (child, cls) => {
  const td = document.createElement('td');
  if (cls) td.className = cls;
  td.append(child);
  return td;
};
const emptyRow = (body, columns, message) => {
  const td = text('td', message, 'muted empty');
  td.colSpan = columns;
  const tr = document.createElement('tr');
  tr.append(td);
  body.append(tr);
};
function why(p) {
  const r = p.risk;
  if (!r) return '';
  const by = r.decidedBy === 'MODEL' ? `score ${r.score.toPrecision(3)}` : `fallback (${r.fallbackReason})`;
  const codes = (r.reasonCodes || []).map((c) => c.code).join(', ');
  return codes ? `${by}; ${codes}` : by;
}
// Rebuilds a select only when its options change, so one that is open or focused is not closed by a reload.
function setOptions(select, options, placeholder) {
  const key = JSON.stringify([placeholder, options]);
  if (select.dataset.key === key) return;
  const keep = select.value;
  select.replaceChildren(new Option(placeholder, ''), ...options.map(([label, value]) => new Option(label, value)));
  select.value = options.some(([, value]) => value === keep) ? keep : '';
  select.dataset.key = key;
}

// Loads are coalesced: one at a time, and one more if a change arrived meanwhile. A render waits while a pointer
// is pressed, so a button is never replaced between its mousedown and its click.
let loading = false;
let loadAgain = false;
let pressed = false;
let pending = null;
async function loadDesk() {
  if (loading) { loadAgain = true; return; }
  loading = true;
  try {
    const get = (url) => fetch(url).then((r) => {
      if (!r.ok) throw new Error(`${url}: HTTP ${r.status}`);
      return r.json();
    });
    const [rv, an, recent] = await Promise.all(
      [get('/admin/reviews'), get('/admin/analysts'), get('/admin/assignments/recent?limit=30')]);
    const me = an.analysts.find((a) => a.name === actingName);
    const mine = me ? await get(`/admin/analysts/${me.id}/cases`) : null;
    pending = { rv, an, recent, mine };
    if (!pressed) renderDesk();
  } catch (e) {
    $('desk-as-of').textContent = `desk unreachable (${e.message})`;
  } finally {
    loading = false;
    if (loadAgain) { loadAgain = false; loadDesk(); }
  }
}
document.addEventListener('pointerdown', () => { pressed = true; }, true);
document.addEventListener('pointerup', () => {
  pressed = false;
  setTimeout(() => { if (!pressed) renderDesk(); }, 0);
}, true);
document.addEventListener('pointercancel', () => { pressed = false; }, true);

function renderDesk() {
  if (!pending) return;
  const { rv, an, recent, mine } = pending;
  pending = null;
  skewMs = Date.parse(rv.asOf) - Date.now();
  $('desk-as-of').textContent = `as of ${clock(rv.asOf)}`;
  renderAnalysts(an, rv.reviews);
  renderMine(mine);
  renderQueue(rv);
  renderLog(recent);
  tick();
}

function renderAnalysts(a, reviews) {
  analysts = a.analysts;
  setOptions(acting, analysts.map((x) => [x.onDuty ? x.name : `${x.name} (off duty)`, x.name]), 'choose an analyst');
  if (analysts.some((x) => x.name === actingName)) acting.value = actingName;
  else actingName = acting.value = '';
  setOptions($('reassign-to'), analysts.filter((x) => x.onDuty).map((x) => [x.name, x.name]), 'an analyst on duty');

  const list = $('analysts');
  list.replaceChildren();
  if (!analysts.length) {
    list.append(text('li', 'No analysts yet: add one below, or start the app with --ledgerguard.analysts=Asha,Ravi,Neha.',
      'muted small'));
  }
  const asOf = Date.parse(a.asOf);
  for (const x of analysts) {
    const li = text('li', '', `analyst-card${x.onDuty ? '' : ' off'}`);
    const head = text('div', '', 'analyst-head');
    const toggle = text('button', x.onDuty ? 'Go off duty' : 'Go on duty');
    toggle.onclick = () => setDuty(x, !x.onDuty, toggle);
    head.append(text('span', x.name, 'analyst-name'),
      text('span', x.onDuty ? '✓ On duty' : '⏸ Off duty', `duty ${x.onDuty ? 'on' : 'off'}`), toggle);

    // Meter: open cases against the cap. The fill turns to the warning color at the cap; the figure says so too.
    const atCap = x.openCases >= x.maxOpenCases;
    const meter = text('div', '', `meter${atCap ? ' at-cap' : ''}`);
    meter.setAttribute('role', 'meter');
    meter.setAttribute('aria-valuemin', '0');
    meter.setAttribute('aria-valuemax', String(x.maxOpenCases));
    meter.setAttribute('aria-valuenow', String(x.openCases));
    meter.setAttribute('aria-label', `${x.name}: ${x.openCases} open cases of ${x.maxOpenCases}`);
    const fill = text('div', '', 'meter-fill');
    fill.style.width = `${(100 * x.openCases) / x.maxOpenCases}%`;
    meter.append(fill);
    const row = text('div', '', 'meter-row');
    row.append(meter, text('span', `${x.openCases} / ${x.maxOpenCases}${atCap ? ' ⚠ at cap' : ''}`, 'meter-figure'));

    const facts = text('div', '', 'muted small');
    facts.append(`cleared today ${count.format(x.clearedToday)}`);
    if (x.oldestOpenCaseAgeSeconds != null) {
      facts.append(' · oldest open case in review for ', since(asOf - x.oldestOpenCaseAgeSeconds * 1000));
    }
    li.append(head, row, facts);

    const theirs = reviews.filter((r) => r.assignment && r.assignment.analystId === x.id);
    if (theirs.length) {
      const leases = text('div', '', 'leases');
      for (const r of theirs) {
        const chip = text('span', `#${r.id} `, 'lease');
        chip.title = `Lease on payment ${r.id} ends at ${clock(r.assignment.leaseExpiresAt)}`
          + (r.assignment.extensions ? `, extended ${r.assignment.extensions}×` : '');
        chip.append(countdown(r.assignment.leaseExpiresAt));
        leases.append(chip);
      }
      if (theirs.length < x.openCases) leases.append(text('span', `+${x.openCases - theirs.length} more`, 'muted small'));
      li.append(leases);
    }
    list.append(li);
  }
}

function renderMine(c) {
  const body = $('mine');
  body.replaceChildren();
  if (!c) {
    $('my-summary').textContent = 'Choose who you are acting as to see their cases.';
    return;
  }
  const x = c.analyst;
  $('my-summary').textContent = `${x.name}: ${x.onDuty ? 'on duty' : 'off duty'}, ${x.openCases} of ${x.maxOpenCases} `
    + `open, ${count.format(x.clearedToday)} cleared today. Cases arrive by themselves; decide each before its lease `
    + `runs out, or extend the lease (at most ${MAX_EXTENSIONS} times).`;
  if (!c.cases.length) emptyRow(body, 7, x.onDuty ? 'No open cases.' : 'Off duty: no cases.');
  for (const p of c.cases) {
    const a = p.assignment;
    const approve = text('button', 'Approve', 'approve');
    const decline = text('button', 'Decline', 'decline');
    const extend = text('button', 'Extend', 'extend');
    const all = [approve, decline, extend];
    approve.onclick = () => decide(p.id, 'approve', all);
    decline.onclick = () => decide(p.id, 'decline', all);
    extend.onclick = () => extendLease(p.id, all);
    extend.disabled = a.extensions >= MAX_EXTENSIONS;
    extend.title = extend.disabled ? `Already extended ${MAX_EXTENSIONS} times` : 'Add one more lease period';
    const actions = document.createElement('td');
    actions.className = 'actions';
    actions.append(approve, decline, extend);
    const tr = document.createElement('tr');
    tr.append(text('td', p.id, 'num'), text('td', `${p.fromAccountId} → ${p.toAccountId}`),
      text('td', rupees(p.amountPaise), 'num'), text('td', why(p), 'reasons'), cell(countdown(a.leaseExpiresAt), 'num'),
      text('td', `${a.extensions} / ${MAX_EXTENSIONS}`, 'num'), actions);
    body.append(tr);
  }
}

function renderQueue(rv) {
  const shown = rv.reviews.length < rv.count ? ` · showing the ${rv.reviews.length} most urgent` : '';
  $('queue-count').textContent = `${count.format(rv.count)} in review · ${count.format(rv.assignedCount)} with an `
    + `analyst · ${count.format(rv.queuedCount)} in the shared queue${shown}`;
  renderSuspense(rv);
  const body = $('queue');
  body.replaceChildren();
  if (!rv.reviews.length) emptyRow(body, 8, 'Nothing in review.');
  for (const p of rv.reviews) {
    const a = p.assignment;
    const who = document.createElement('td');
    if (a) who.append(`${a.analyst} · `, countdown(a.leaseExpiresAt));
    else who.append(text('span', 'shared queue', 'muted'));
    const deadline = document.createElement('td');
    deadline.append(when(p.deadline));
    if (p.overdue) deadline.append(' ', text('span', '✕ overdue', 'bad'));
    const pick = text('button', 'Reassign…');
    pick.onclick = () => {
      $('reassign-id').value = p.id;
      $('reassign-to').focus();
    };
    const tr = document.createElement('tr');
    tr.append(text('td', p.queuePosition == null ? '–' : p.queuePosition, 'num'), text('td', p.id, 'num'), who,
      deadline, text('td', rupees(p.amountPaise), 'num'), text('td', why(p), 'reasons'),
      cell(since(Date.parse(p.createdAt)), 'num'), cell(pick));
    body.append(tr);
  }
}

function renderLog(recent) {
  const body = $('log');
  body.replaceChildren();
  if (!recent.events.length) emptyRow(body, 3, 'No assignments yet.');
  for (const e of recent.events) {
    let what;
    if (e.kind === 'DECIDED') what = `decided by ${e.from}`;
    else if (e.kind === 'QUEUED') what = `${e.from} → shared queue (${REASONS[e.reason] || e.reason})`;
    else what = `${e.from || 'shared queue'} → ${e.to}${e.reason === 'AUTO' ? '' : ` (${REASONS[e.reason] || e.reason})`}`;
    const tr = document.createElement('tr');
    tr.append(text('td', clock(e.at)), text('td', e.paymentId, 'num'), text('td', what, `event e-${e.kind.toLowerCase()}`));
    body.append(tr);
  }
}

async function decide(id, action, buttons) {
  if (!actingName) {
    say('review-message', 'Choose who you are acting as first.', false);
    acting.focus();
    return;
  }
  buttons.forEach((b) => { b.disabled = true; });
  const r = await post(`/admin/reviews/${id}/${action}`, { analyst: actingName });
  if (r.ok) say('review-message', `#${id} ${r.body.status === 'POSTED' ? 'approved' : 'declined'} by ${actingName}.`, true);
  else say('review-message', `#${id}: ${errorText(r.body)}`, false);
  loadDesk();
}

async function extendLease(id, buttons) {
  buttons.forEach((b) => { b.disabled = true; });
  const r = await post(`/admin/reviews/${id}/extend`, { analyst: actingName });
  if (r.ok) {
    say('review-message', `#${id}: lease extended to ${clock(r.body.leaseExpiresAt)} `
      + `(extension ${r.body.extensions} of ${MAX_EXTENSIONS}).`, true);
  } else {
    say('review-message', `#${id}: ${errorText(r.body)}`, false);
  }
  loadDesk();
}

async function setDuty(x, onDuty, button) {
  button.disabled = true;
  const r = await post(`/admin/analysts/${x.id}/duty`, { onDuty });
  if (r.ok) {
    const moves = r.body.moves;
    const n = `${moves.length} case${moves.length === 1 ? '' : 's'}`;
    let message = `${x.name} is ${onDuty ? 'on' : 'off'} duty.`;
    if (moves.length && onDuty) message += ` Picked up ${n} from the shared queue: ${moves.map((m) => `#${m.paymentId}`).join(', ')}.`;
    if (moves.length && !onDuty) message += ` ${n} moved: ${moves.map((m) => `#${m.paymentId} → ${m.to || 'shared queue'}`).join(', ')}.`;
    say('analyst-message', message, true);
  } else {
    say('analyst-message', `${x.name}: ${errorText(r.body)}`, false);
  }
  loadDesk();
}

$('add-analyst').addEventListener('submit', async (e) => {
  e.preventDefault();
  const r = await post('/admin/analysts', {
    name: $('new-name').value.trim(), maxOpenCases: Number($('new-cap').value), onDuty: $('new-duty').checked,
  });
  if (r.ok) {
    const x = r.body.analyst;
    const picked = r.body.moves.length ? `; picked up ${r.body.moves.length} from the shared queue` : '';
    say('analyst-message', `Added ${x.name}, cap ${x.maxOpenCases}, ${x.onDuty ? 'on' : 'off'} duty${picked}.`, true);
    $('new-name').value = '';
  } else {
    say('analyst-message', errorText(r.body), false);
  }
  loadDesk();
});

$('reassign').addEventListener('submit', async (e) => {
  e.preventDefault();
  const id = $('reassign-id').value;
  const to = $('reassign-to').value;
  const by = supervisor.value.trim();
  const r = await post(`/admin/reviews/${id}/reassign`, { to, supervisor: by });
  if (r.ok) {
    say('reassign-message', `#${id} moved from ${r.body.from || 'the shared queue'} to ${r.body.assignment.analyst} by ${by}.`, true);
  } else {
    say('reassign-message', `#${id}: ${errorText(r.body)}`, false);
  }
  loadDesk();
});

// --- latency chart: one axis (ms), two series, p99 solid and p50 dashed -------------------------------------
const chart = $('chart');
let lastSeries = [];
const SERIES = [
  { key: 'risk', cls: 's1', name: 'Risk call' },
  { key: 'payment', cls: 's2', name: 'Whole payment' },
];

function niceMax(v) {
  if (!(v > 0)) return 10;
  const pow = Math.pow(10, Math.floor(Math.log10(v)));
  for (const m of [1, 2, 2.5, 5, 10]) if (m * pow >= v) return m * pow;
  return 10 * pow;
}

function svg(tag, attrs, parent) {
  const el = document.createElementNS('http://www.w3.org/2000/svg', tag);
  for (const [k, v] of Object.entries(attrs)) el.setAttribute(k, v);
  if (parent) parent.append(el);
  return el;
}

function renderChart(series) {
  lastSeries = series;
  const w = chart.clientWidth;
  const h = chart.clientHeight;
  const m = { top: 10, right: 110, bottom: 22, left: 44 };
  const values = series.flatMap((p) => [p.riskP99Ms, p.paymentP99Ms]).filter((v) => v != null);
  const yMax = niceMax(Math.max(0, ...values));
  const x = (i) => m.left + (i / (series.length - 1)) * (w - m.left - m.right);
  const y = (v) => m.top + (1 - v / yMax) * (h - m.top - m.bottom);

  const root = svg('svg', { viewBox: `0 0 ${w} ${h}`, role: 'img',
    'aria-label': 'Latency per second over the last two minutes: risk call and whole payment, p50 and p99' });
  for (let t = 0; t <= 4; t++) {
    const v = (yMax * t) / 4;
    svg('line', { x1: m.left, x2: w - m.right, y1: y(v), y2: y(v), class: t === 0 ? 'axis' : 'gridline' }, root);
    svg('text', { x: m.left - 6, y: y(v) + 4, 'text-anchor': 'end' }, root).textContent = `${ms(v)} ms`;
  }
  for (const s of [-120, -90, -60, -30, 0]) {
    const i = series.length - 1 + s;
    if (i < 0) continue;
    svg('text', { x: x(Math.min(i, series.length - 1)), y: h - 6, 'text-anchor': 'middle' }, root)
      .textContent = s === 0 ? 'now' : `${s} s`;
  }
  // Lines break where a second had no data.
  for (const s of SERIES) {
    for (const pct of ['P50', 'P99']) {
      let d = '';
      let pen = false;
      series.forEach((p, i) => {
        const v = p[`${s.key}${pct}Ms`];
        if (v == null) { pen = false; return; }
        d += `${pen ? 'L' : 'M'}${x(i).toFixed(1)},${y(v).toFixed(1)}`;
        pen = true;
      });
      if (d) svg('path', { d, class: `line ${s.cls} ${pct === 'P50' ? 'p50' : ''}` }, root);
    }
    // Direct label at the last p99 point with data.
    for (let i = series.length - 1; i >= 0; i--) {
      const v = series[i][`${s.key}P99Ms`];
      if (v != null) {
        svg('text', { x: x(i) + 8, y: y(v) + 4, class: 'label' }, root).textContent = `${s.name} ${ms(v)} ms`;
        break;
      }
    }
  }
  const hover = svg('g', {}, root);
  root.addEventListener('pointermove', (e) => showHover(e, root, hover, x, y, m, w, h));
  root.addEventListener('pointerleave', () => { hover.replaceChildren(); tooltip.hidden = true; });
  chart.replaceChildren(root, tooltip);
  renderLatencyTable(series);
}

const tooltip = document.createElement('div');
tooltip.className = 'tooltip';
tooltip.hidden = true;

function showHover(e, root, hover, x, y, m, w, h) {
  const box = root.getBoundingClientRect();
  const px = e.clientX - box.left;
  const n = lastSeries.length;
  const i = Math.max(0, Math.min(n - 1, Math.round(((px - m.left) / (w - m.left - m.right)) * (n - 1))));
  const p = lastSeries[i];
  hover.replaceChildren();
  svg('line', { x1: x(i), x2: x(i), y1: m.top, y2: h - m.bottom, class: 'crosshair' }, hover);
  for (const s of SERIES) {
    const v = p[`${s.key}P99Ms`];
    if (v != null) svg('circle', { cx: x(i), cy: y(v), r: 4, class: `marker`, fill: `var(--series-${s.cls[1]})` }, hover);
  }
  tooltip.replaceChildren(text('div', `${time(p.t)} · ${p.payments} payments`, 'muted'));
  for (const s of SERIES) {
    const row = text('div', '', 'row');
    row.append(text('span', `${s.name} p50 / p99`), text('span', `${ms(p[`${s.key}P50Ms`])} / ${ms(p[`${s.key}P99Ms`])} ms`, 'v'));
    tooltip.append(row);
  }
  tooltip.hidden = false;
  const left = Math.min(x(i) + 12, w - 220);
  tooltip.style.left = `${left}px`;
  tooltip.style.top = `${m.top}px`;
}

function renderLatencyTable(series) {
  const body = $('latency-table');
  body.replaceChildren();
  for (const p of series.slice(-20).reverse()) {
    const tr = document.createElement('tr');
    tr.append(text('td', time(p.t)), text('td', p.payments, 'num'), text('td', ms(p.riskP50Ms), 'num'),
      text('td', ms(p.riskP99Ms), 'num'), text('td', ms(p.paymentP50Ms), 'num'), text('td', ms(p.paymentP99Ms), 'num'));
    body.append(tr);
  }
}

new ResizeObserver(() => { if (lastSeries.length) renderChart(lastSeries); }).observe(chart);

// --- wiring -----------------------------------------------------------------------------------------------
fetch('/admin/stats').then((r) => r.json()).then(renderStats);
fetch('/info').then((r) => r.json()).then((info) => { $('app-version').textContent = 'v' + info.app.version; })
  .catch(() => {});
loadDesk();
setInterval(loadDesk, 10000);
const events = new EventSource('/admin/events');
events.addEventListener('payments', (e) => addPayments(JSON.parse(e.data)));
events.addEventListener('stats', (e) => renderStats(JSON.parse(e.data)));
events.addEventListener('reviews', () => loadDesk());
events.onerror = () => {
  $('risk-label').textContent = 'App unreachable';
  $('risk-pill').className = 'pill pill-unknown';
};
