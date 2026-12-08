// LedgerGuard live dashboard. Plain JavaScript, no dependencies. Data: GET /admin/stats and /admin/reviews on load,
// then server-sent events from GET /admin/events: "payments" (batched every 250 ms), "stats" (every second) and
// "reviews" (the queue changed).
'use strict';

const MAX_ROWS = 50;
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

// --- analyst name, kept in this browser --------------------------------------------------------------------
const analyst = $('analyst');
analyst.value = localStorage.getItem('ledgerguard.analyst') || '';
analyst.addEventListener('input', () => localStorage.setItem('ledgerguard.analyst', analyst.value.trim()));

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
  renderRisk(s.risk);
  renderSuspense(s.reviewQueue);
  renderChart(s.series);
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
  el.append(`SUSPENSE ${rupees(q.suspenseBalancePaise)} ${ok ? '=' : '≠'} queue total ${rupees(q.totalPaise)} `,
    text('span', ok ? '✓ reconciled' : '✕ mismatch', ok ? 'ok' : 'bad'));
  $('queue-count').textContent = `${count.format(q.count)} waiting`;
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

// --- review queue -------------------------------------------------------------------------------------------
async function loadQueue() {
  const response = await fetch('/admin/reviews');
  const q = await response.json();
  renderSuspense(q);
  const body = $('queue');
  body.replaceChildren();
  for (const p of q.reviews) {
    const tr = document.createElement('tr');
    const why = (p.risk.reasonCodes || []).map((r) => r.code).join(', ');
    const by = p.risk.decidedBy === 'MODEL' ? `score ${p.risk.score.toPrecision(3)}` : `fallback (${p.risk.fallbackReason})`;
    const actions = document.createElement('td');
    const approve = text('button', 'Approve', 'approve');
    const decline = text('button', 'Decline', 'decline');
    approve.onclick = () => decide(p.id, 'approve', [approve, decline]);
    decline.onclick = () => decide(p.id, 'decline', [approve, decline]);
    actions.append(approve, decline);
    tr.append(text('td', p.id, 'num'), text('td', `${p.fromAccountId} → ${p.toAccountId}`),
      text('td', rupees(p.amountPaise), 'num'), text('td', `${by}; ${why}`, 'reasons'), actions);
    body.append(tr);
  }
}

async function decide(id, action, buttons) {
  const message = $('review-message');
  const name = analyst.value.trim();
  if (!name) {
    message.replaceChildren(text('span', 'Enter your name as analyst first.', 'bad'));
    analyst.focus();
    return;
  }
  buttons.forEach((b) => { b.disabled = true; });
  const response = await fetch(`/admin/reviews/${id}/${action}`, {
    method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ analyst: name }),
  });
  const body = await response.json();
  if (response.ok) {
    message.replaceChildren(text('span', `#${id} ${body.status === 'POSTED' ? 'approved' : 'declined'} by ${name}.`, 'ok'));
  } else {
    message.replaceChildren(text('span', `#${id}: ${body.message}`, 'bad'));
  }
  loadQueue();
}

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
loadQueue();
const events = new EventSource('/admin/events');
events.addEventListener('payments', (e) => addPayments(JSON.parse(e.data)));
events.addEventListener('stats', (e) => renderStats(JSON.parse(e.data)));
events.addEventListener('reviews', () => loadQueue());
events.onerror = () => {
  $('risk-label').textContent = 'App unreachable';
  $('risk-pill').className = 'pill pill-unknown';
};
