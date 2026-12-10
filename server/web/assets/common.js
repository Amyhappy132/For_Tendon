/* TendonAI 医护平台公共脚本：会话校验、数据请求、图表渲染。
 * 不依赖任何第三方库，离线可用。
 */
'use strict';

const CHART_COLORS = ['#2f8468', '#7cb79f', '#b6802a', '#8b9a92', '#17563f'];

async function api(path, options = {}) {
  const res = await fetch(path, Object.assign({ credentials: 'same-origin' }, options));
  let data = {};
  try { data = await res.json(); } catch (e) { /* ignore */ }
  return { status: res.status, data };
}

async function guard(role) {
  const r = await api('/api/auth/me');
  if (r.status !== 200) {
    location.replace('/login?next=' + encodeURIComponent(location.pathname));
    return null;
  }
  if (role === 'ADMIN' && r.data.role !== 'ADMIN') {
    location.replace('/doctor');
    return null;
  }
  if (role === 'DOCTOR' && !['ADMIN', 'DOCTOR'].includes(r.data.role)) {
    location.replace('/login');
    return null;
  }
  return r.data;
}

function escapeHtml(value) {
  return String(value == null ? '' : value).replace(/[&<>"']/g, ch => ({
    '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'
  })[ch]);
}

function fmt(value) {
  return typeof value === 'number' ? value.toLocaleString('zh-CN') : escapeHtml(value);
}

function initials(name) {
  const s = String(name || '').trim();
  return s ? s.slice(0, 1) : '·';
}

function deltaClass(text, downIsBad = true) {
  const s = String(text || '');
  if (!s) return 'flat';
  if (/^\+/.test(s)) return 'up';
  if (/^-/.test(s)) return downIsBad ? 'down' : 'up';
  return 'flat';
}

function numberOr(value) {
  const n = Number(value);
  return Number.isFinite(n) ? n : 0;
}

/** 取整到 1/2/5×10^n 的刻度，避免出现 99 / 74 / 50 这种别扭的轴标签。 */
function niceScale(min, max, ticks = 4) {
  const range = (max - min) || Math.abs(max) || 1;
  const raw = range / ticks;
  const mag = Math.pow(10, Math.floor(Math.log10(raw)));
  const norm = raw / mag;
  const step = (norm <= 1 ? 1 : norm <= 2 ? 2 : norm <= 5 ? 5 : 10) * mag;
  const top = Math.ceil((max + range * 0.06) / step) * step;
  const bottom = min > 0 ? Math.max(0, Math.floor((min - range * 0.12) / step) * step) : 0;
  return { top, bottom, step };
}

/* ------------------------------------------------------------
 * 折线图：SVG 平滑曲线 + 渐变面积 + 末点标记
 * series: [{label, value}]
 * ---------------------------------------------------------- */
function lineChart(el, series, opts = {}) {
  if (!el || !series || !series.length) return;
  const W = 680, H = opts.height || 240;
  const padL = 34, padR = 26, padT = 26, padB = 26;
  const values = series.map(x => numberOr(x.value));
  const max = Math.max(...values, 1);
  const min = Math.min(...values, 0);
  const scale = niceScale(min, max, 4);
  const top = scale.top;
  const bottom = scale.bottom;
  const yOf = v => padT + (H - padT - padB) * (1 - (v - bottom) / ((top - bottom) || 1));
  const innerW = W - padL - padR;
  const step = series.length > 1 ? innerW / (series.length - 1) : 0;
  const pts = values.map((v, i) => [padL + step * i, yOf(v)]);

  // 平滑曲线（Catmull-Rom 转贝塞尔）
  let d = `M ${pts[0][0].toFixed(1)} ${pts[0][1].toFixed(1)}`;
  for (let i = 0; i < pts.length - 1; i++) {
    const p0 = pts[i - 1] || pts[i];
    const p1 = pts[i];
    const p2 = pts[i + 1];
    const p3 = pts[i + 2] || p2;
    const c1x = p1[0] + (p2[0] - p0[0]) / 6;
    const c1y = p1[1] + (p2[1] - p0[1]) / 6;
    const c2x = p2[0] - (p3[0] - p1[0]) / 6;
    const c2y = p2[1] - (p3[1] - p1[1]) / 6;
    d += ` C ${c1x.toFixed(1)} ${c1y.toFixed(1)}, ${c2x.toFixed(1)} ${c2y.toFixed(1)}, ` +
      `${p2[0].toFixed(1)} ${p2[1].toFixed(1)}`;
  }

  const areaD = `${d} L ${pts[pts.length - 1][0].toFixed(1)} ${H - padB} L ${pts[0][0].toFixed(1)} ${H - padB} Z`;
  const gid = 'grad-' + Math.random().toString(36).slice(2, 8);
  const unit = opts.unit || '';
  const last = pts[pts.length - 1];
  const lastVal = values[values.length - 1];

  const ticks = 4;
  let grid = '';
  for (let i = 0; i <= ticks; i++) {
    const v = bottom + (top - bottom) * (i / ticks);
    const y = yOf(v);
    grid += `<line class="grid-line" x1="${padL}" y1="${y.toFixed(1)}" x2="${W - padR}" y2="${y.toFixed(1)}"` +
      (i === 0 ? ' stroke-opacity="0"' : '') + '/>';
    grid += `<text class="axis-text" x="${padL - 8}" y="${(y + 3).toFixed(1)}" text-anchor="end">` +
      `${Math.round(v).toLocaleString('zh-CN')}</text>`;
  }
  const labels = series.map((x, i) => {
    const skip = series.length > 8 && i % 2 === 1 && i !== series.length - 1;
    if (skip) return '';
    return `<text class="axis-text" x="${pts[i][0].toFixed(1)}" y="${H - 8}" text-anchor="middle">` +
      `${escapeHtml(x.label)}</text>`;
  }).join('');

  const dots = pts.map((p, i) => i === pts.length - 1 ? '' :
    `<circle cx="${p[0].toFixed(1)}" cy="${p[1].toFixed(1)}" r="3" fill="#fff" stroke="#2f8468" stroke-width="1.8"/>`
  ).join('');

  el.innerHTML = `<svg class="line-chart" viewBox="0 0 ${W} ${H}" preserveAspectRatio="none" role="img">
    <defs>
      <linearGradient id="${gid}" x1="0" y1="0" x2="0" y2="1">
        <stop offset="0%" stop-color="#2f8468" stop-opacity=".22"/>
        <stop offset="100%" stop-color="#2f8468" stop-opacity="0"/>
      </linearGradient>
    </defs>
    ${grid}
    <path d="${areaD}" fill="url(#${gid})"/>
    <path class="series-line" d="${d}"/>
    ${dots}
    <circle class="dot-last" cx="${last[0].toFixed(1)}" cy="${last[1].toFixed(1)}" r="4.6"/>
    <text class="last-label" x="${last[0].toFixed(1)}" y="${(last[1] - 12).toFixed(1)}"
      text-anchor="middle">${lastVal.toLocaleString('zh-CN')}${unit}</text>
    ${labels}
  </svg>`;
}

/* ------------------------------------------------------------
 * 柱状图（保留：适合离散日/小时数据）
 * ---------------------------------------------------------- */
function bars(el, series) {
  if (!el || !series || !series.length) return;
  const max = Math.max(...series.map(x => numberOr(x.value)), 1);
  el.innerHTML = series.map(x => {
    const v = numberOr(x.value);
    const h = Math.max(4, Math.round(v / max * 100));
    return `<div class="bar-item"><span class="bar-value">${fmt(x.value)}</span>` +
      `<div class="bar" style="height:${h}%"></div>` +
      `<span class="bar-label">${escapeHtml(x.label)}</span></div>`;
  }).join('');
}

/* ------------------------------------------------------------
 * 环形图：conic-gradient + 图例
 * ---------------------------------------------------------- */
function donut(el, stages, centerLabel) {
  if (!el) return;
  const total = stages.reduce((s, x) => s + numberOr(x.value), 0) || 1;
  let acc = 0;
  const stops = stages.map((x, i) => {
    const from = acc / total * 100;
    acc += numberOr(x.value);
    const to = acc / total * 100;
    return `${CHART_COLORS[i % CHART_COLORS.length]} ${from.toFixed(2)}% ${to.toFixed(2)}%`;
  }).join(', ');
  const box = el.querySelector('.donut');
  if (box) box.style.background = `conic-gradient(${stops})`;
  const center = el.querySelector('.donut-center');
  if (center) center.innerHTML = `<div><b>${fmt(total)}</b><span>${escapeHtml(centerLabel)}</span></div>`;
  const legend = el.querySelector('.legend');
  if (legend) legend.innerHTML = stages.map((x, i) => {
    const pct = (numberOr(x.value) / total * 100).toFixed(1);
    return `<div class="legend-row"><span class="dot" style="background:${CHART_COLORS[i % CHART_COLORS.length]}"></span>` +
      `${escapeHtml(x.label)}<span class="pct">${pct}%</span><b>${fmt(x.value)}</b></div>`;
  }).join('');
}

async function logout() {
  await api('/api/auth/logout', { method: 'POST' });
  location.replace('/login');
}

function sourceNote(source) {
  return source === 'mysql+demo'
    ? '核心计数来自 MySQL，图表明细为页面原始演示数据'
    : '演示数据（来自需求页面），连接 MySQL 后核心计数自动切换为真实值';
}
