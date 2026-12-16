'use strict'
/**
 * 局域网客户端（Electron 主进程）。
 *
 * 能力：
 *  - UDP 8767 发现主机（与服务端 lan_service 的 Beacon 对应）
 *  - 配对码鉴权、账号登录/注册（X-Pair-Code + 会话 Cookie）
 *  - 会话令牌持久化、心跳、断线自动重连（指数退避）
 *  - 业务数据读取（患者/样本/告警）与告警确认
 *
 * 所有网络请求都在主进程发起，避免渲染进程的跨域/混合内容限制。
 */

const dgram = require('node:dgram')
const http = require('node:http')
const fs = require('node:fs')
const path = require('node:path')

const BEACON_PORT = 8767
const HOST_PORTS = []
for (let p = 8765; p <= 8785; p++) HOST_PORTS.push(p)

let cfgPath = null
const cfg = { host: null, port: null, code: null, token: null }
const state = { connected: false, lastError: null, lastSeen: 0, retry: 0 }
let heartbeatTimer = null
let reconnectTimer = null

function init (userDataDir) {
  cfgPath = path.join(userDataDir, 'lan-config.json')
  try {
    const s = JSON.parse(fs.readFileSync(cfgPath, 'utf8'))
    Object.assign(cfg, s || {})
  } catch (_) {}
  if (cfg.host && cfg.port) {
    tryConnect().catch(() => {})
  }
  startHeartbeat()
}

function persist () {
  try { fs.writeFileSync(cfgPath, JSON.stringify(cfg), 'utf8') } catch (_) {}
}

function base () {
  return cfg.host ? 'http://' + cfg.host + ':' + cfg.port : null
}

function request (method, urlPath, body, timeout = 4000) {
  return new Promise((resolve, reject) => {
    if (!cfg.host) return reject(new Error('尚未连接主机'))
    const data = body == null ? null : Buffer.from(JSON.stringify(body), 'utf8')
    const headers = { 'Content-Type': 'application/json' }
    if (data) headers['Content-Length'] = data.length
    if (cfg.code) headers['X-Pair-Code'] = cfg.code
    if (cfg.token) headers.Cookie = 'wg_session=' + encodeURIComponent(cfg.token)
    const req = http.request({ host: cfg.host, port: cfg.port, method, path: urlPath, timeout, headers }, (res) => {
      const chunks = []
      res.on('data', (c) => chunks.push(c))
      res.on('end', () => {
        let json = null
        try { json = JSON.parse(Buffer.concat(chunks).toString('utf8')) } catch (_) {}
        resolve({ status: res.statusCode, json, setCookie: res.headers['set-cookie'] })
      })
    })
    req.on('timeout', () => req.destroy(new Error('timeout')))
    req.on('error', reject)
    if (data) req.write(data)
    req.end()
  })
}

function pickToken (setCookie) {
  if (!setCookie) return null
  const arr = Array.isArray(setCookie) ? setCookie : [setCookie]
  for (const c of arr) {
    const m = /wg_session=([^;]+)/.exec(c)
    if (m) return decodeURIComponent(m[1])
  }
  return null
}

function discover (timeout = 2500) {
  return new Promise((resolve) => {
    const found = new Map()
    let sock
    try {
      sock = dgram.createSocket({ type: 'udp4', reuseAddr: true })
    } catch (_) { return resolve([]) }
    const done = () => {
      try { sock.close() } catch (_) {}
      resolve(Array.from(found.values()))
    }
    sock.on('message', (buf) => {
      try {
        const j = JSON.parse(buf.toString('utf8'))
        if (j && j.app === 'wristguard') found.set(j.ip + ':' + j.port, j)
      } catch (_) {}
    })
    sock.on('error', () => done())
    try {
      sock.bind(BEACON_PORT, () => {
        try { sock.setBroadcast(true) } catch (_) {}
      })
    } catch (_) { return done() }
    setTimeout(done, timeout)
  })
}

async function probe (host, port) {
  return new Promise((resolve) => {
    const req = http.request({ host, port, path: '/api/lan/info', method: 'GET', timeout: 1500 }, (res) => {
      const chunks = []
      res.on('data', (c) => chunks.push(c))
      res.on('end', () => {
        try { resolve(JSON.parse(Buffer.concat(chunks).toString('utf8'))) } catch (_) { resolve(null) }
      })
    })
    req.on('timeout', () => { req.destroy(); resolve(null) })
    req.on('error', () => resolve(null))
    req.end()
  })
}

async function connect (host, port, code) {
  const info = await probe(host, port)
  if (!info || info.app !== 'wristguard') {
    return { ok: false, msg: '该地址不是可用的 WristGuard 主机' }
  }
  cfg.host = host
  cfg.port = Number(port)
  cfg.code = code || null
  cfg.token = null
  persist()
  state.connected = true
  state.lastError = null
  if (info.pair_required) {
    const r = await request('POST', '/api/lan/pair', { code: cfg.code })
    if (!r.json || !r.json.ok) {
      state.connected = false
      return { ok: false, msg: (r.json && r.json.msg) || '配对码错误', pair_required: true }
    }
  }
  return { ok: true, server: info }
}

async function tryConnect () {
  if (!cfg.host) return { ok: false, msg: '未配置主机' }
  const info = await probe(cfg.host, cfg.port)
  if (!info) {
    state.connected = false
    state.lastError = '主机不可达'
    scheduleReconnect()
    return { ok: false, msg: '主机不可达' }
  }
  state.connected = true
  state.lastError = null
  state.retry = 0
  return { ok: true }
}

function scheduleReconnect () {
  if (reconnectTimer) return
  state.retry = Math.min(state.retry + 1, 6)
  const delay = Math.min(30000, 1000 * Math.pow(2, state.retry))
  reconnectTimer = setTimeout(() => {
    reconnectTimer = null
    tryConnect().catch(() => {})
  }, delay)
}

function startHeartbeat () {
  if (heartbeatTimer) return
  heartbeatTimer = setInterval(async () => {
    if (!cfg.host) return
    try {
      const r = await request('POST', '/api/lan/heartbeat',
        { device_id: cfg.host + ':' + process.pid, name: 'desktop-client' }, 3000)
      if (r.status === 200) {
        state.connected = true
        state.lastError = null
        state.lastSeen = Date.now()
      }
    } catch (_) {
      state.connected = false
      state.lastError = '连接已断开'
      scheduleReconnect()
    }
  }, 20000)
}

async function me () {
  if (!cfg.host) return { ok: false, offline: true, msg: '尚未连接主机' }
  try {
    const r = await request('GET', '/api/auth/me')
    if (r.status === 200 && r.json) {
      if (r.json.authenticated) return { ok: true, authenticated: true, user: r.json.user }
      return { ok: false, authenticated: false, hasUsers: !!r.json.has_users }
    }
    return { ok: false, authenticated: false, hasUsers: true }
  } catch (e) {
    state.connected = false
    state.lastError = '主机不可达'
    scheduleReconnect()
    return { ok: false, offline: true, msg: '主机不可达，正在重连…' }
  }
}

async function authCall (p, body) {
  if (!cfg.host) return { ok: false, offline: true, msg: '尚未连接主机' }
  try {
    const r = await request('POST', p, body)
    if (r.json && r.json.ok) {
      const t = pickToken(r.setCookie)
      if (t) { cfg.token = t; persist() }
      return { ok: true, user: r.json.user }
    }
    return { ok: false, msg: (r.json && (r.json.msg || r.json.error)) || '操作失败' }
  } catch (e) {
    state.connected = false
    state.lastError = '主机不可达'
    scheduleReconnect()
    return { ok: false, offline: true, msg: '主机不可达，请检查网络后重试' }
  }
}

function login (u, p) { return authCall('/api/auth/login', { username: u, password: p }) }
function register (u, p) { return authCall('/api/auth/register', { username: u, password: p }) }

async function logout () {
  if (cfg.host) { try { await request('POST', '/api/auth/logout', {}) } catch (_) {} }
  cfg.token = null
  persist()
  return { ok: true }
}

async function getData (urlPath) {
  try {
    const r = await request('GET', urlPath)
    return (r.status === 200 && r.json) ? r.json : { ok: false, status: r.status }
  } catch (_) {
    return { ok: false, offline: true }
  }
}

function status () {
  return {
    connected: state.connected, host: cfg.host, port: cfg.port,
    code_set: !!cfg.code, last_error: state.lastError,
    last_seen: state.lastSeen, retry: state.retry
  }
}

function disconnect () {
  cfg.token = null
  state.connected = false
  persist()
  return { ok: true }
}

// ---------------------------------------------------------------- 管理员 API Key
// 全部经主机端接口完成，权限由服务端按 role=admin 校验；这里不做任何客户端判断。

async function apiKeyStatus () {
  let r
  try { r = await request('GET', '/api/admin/apikey') } catch (_) { return { ok: false, offline: true, msg: '主机不可达' } }
  if (r.status === 200 && r.json) return r.json
  if (r.status === 403) return { ok: false, forbidden: true, msg: (r.json && r.json.msg) || '仅管理员可访问' }
  if (r.status === 401) return { ok: false, unauthorized: true, msg: '请先登录' }
  return { ok: false, msg: (r.json && r.json.msg) || '读取失败' }
}

async function apiKeySave (key) {
  try {
    const r = await request('POST', '/api/admin/apikey', { key: String(key || '') })
    return r.json || { ok: false, msg: '保存失败' }
  } catch (_) { return { ok: false, offline: true, msg: '主机不可达' } }
}

async function apiKeyDelete () {
  try {
    const r = await request('POST', '/api/admin/apikey/delete', {})
    return r.json || { ok: false, msg: '删除失败' }
  } catch (_) { return { ok: false, offline: true, msg: '主机不可达' } }
}

async function apiKeyTest (key) {
  try {
    // 检测可能耗时几秒，单独放宽超时
    const r = await request('POST', '/api/admin/apikey/test', { key: String(key || '') }, 30000)
    return r.json || { ok: false, msg: '检测失败' }
  } catch (e) {
    return { ok: false, msg: '检测请求失败：' + (e && e.message ? e.message : e) }
  }
}

// ---------------------------------------------------------------- 局域网自动配对开关（管理员）
async function lanSettings () {
  try {
    const r = await request('GET', '/api/admin/lan')
    return r.json || { ok: false, msg: '读取失败' }
  } catch (_) { return { ok: false, offline: true, msg: '主机不可达' } }
}

async function setAutoPair (enabled) {
  try {
    const r = await request('POST', '/api/admin/lan/auto-pair', { enabled: !!enabled })
    return r.json || { ok: false, msg: '设置失败' }
  } catch (_) { return { ok: false, offline: true, msg: '主机不可达' } }
}

module.exports = {
  init, discover, connect, status, disconnect,
  me, login, register, logout,
  apiKeyStatus, apiKeySave, apiKeyDelete, apiKeyTest,
  lanSettings, setAutoPair,
  patients: () => getData('/api/patients'),
  patient: (id) => getData('/api/patients/' + id),
  records: (id) => getData('/api/patients/' + id + '/records'),
  alerts: (id) => getData('/api/alerts' + (id ? '?patient_id=' + id : '')),
  metrics: (id) => getData('/api/metrics/daily?patient_id=' + id),
  ackAlert: async (id) => {
    try {
      const r = await request('POST', '/api/alerts/' + id + '/ack', {})
      return r.json || { ok: false }
    } catch (_) { return { ok: false, offline: true } }
  },
  lanDevices: () => getData('/api/lan/devices'),
  pull: () => getData('/api/sync/pull')
}
