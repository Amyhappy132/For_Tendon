/* TendonAI 看板公共脚本：会话校验、数据请求、轻量图表渲染。 */
'use strict';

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

function bars(el, series) {
  if (!el || !series || !series.length) return;
  const max = Math.max(...series.map(x => Number(x.value) || 0), 1);
  el.innerHTML = series.map(x => {
    const v = Number(x.value) || 0;
    const h = Math.max(3, Math.round(v / max * 100));
    return `<div class="bar-item"><span class="bar-value">${fmt(x.value)}</span>` +
      `<div class="bar" style="height:${h}%"></div>` +
      `<span class="bar-label">${escapeHtml(x.label)}</span></div>`;
  }).join('');
}

function donut(el, stages, centerLabel) {
  if (!el) return;
  const colors = ['#3b82f6', '#0d9488', '#f59e0b', '#8b5cf6'];
  const total = stages.reduce((s, x) => s + (Number(x.value) || 0), 0) || 1;
  let acc = 0;
  const stops = stages.map((x, i) => {
    const from = acc / total * 100;
    acc += Number(x.value) || 0;
    const to = acc / total * 100;
    return `${colors[i % colors.length]} ${from.toFixed(2)}% ${to.toFixed(2)}%`;
  }).join(', ');
  const box = el.querySelector('.donut');
  box.style.background = `conic-gradient(${stops})`;
  el.querySelector('.donut-center').innerHTML =
    `<div><b>${fmt(total)}</b><span>${escapeHtml(centerLabel)}</span></div>`;
  el.querySelector('.legend').innerHTML = stages.map((x, i) =>
    `<div class="legend-row"><span><i class="dot" style="background:${colors[i % colors.length]}"></i>` +
    `${escapeHtml(x.label)}</span><b>${fmt(x.value)}</b></div>`).join('');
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
