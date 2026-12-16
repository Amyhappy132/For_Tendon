'use strict'
/**
 * 共享认证客户端（Electron 主进程）。
 *
 * 账号唯一数据源是主程序 WristGuard 的 SQLite（wristguard.db），
 * 本客户端通过本机 HTTP 接口 /api/auth/* 复用同一套账户与会话，
 * 不在本地另存密码。渲染进程经 preload 的 window.__auth 调用。
 */

const http = require('node:http')
const fs = require('node:fs')
const path = require('node:path')

const HOST = '127.0.0.1'
const PORTS = []
for (let p = 8765; p <= 8785; p++) PORTS.push(p)

let statePath = null
const state = { token: null, port: null }

function init (userDataDir) {
  statePath = path.join(userDataDir, 'auth-session.json')
  try {
    const s = JSON.parse(fs.readFileSync(statePath, 'utf8'))
    if (s && typeof s.token === 'string') state.token = s.token
    if (s && Number.isInteger(s.port)) state.port = s.port
  } catch (_) {}
}

function persist () {
  try { fs.writeFileSync(statePath, JSON.stringify(state), 'utf8') } catch (_) {}
}

function request (port, method, urlPath, body, token) {
  return new Promise((resolve, reject) => {
    const data = body == null ? null : Buffer.from(JSON.stringify(body), 'utf8')
    const headers = { 'Content-Type': 'application/json' }
    if (data) headers['Content-Length'] = data.length
    if (token) headers.Cookie = 'wg_session=' + encodeURIComponent(token)
    const req = http.request({ host: HOST, port, method, path: urlPath, timeout: 4000, headers }, (res) => {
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

function extractToken (setCookie) {
  if (!setCookie) return null
  const arr = Array.isArray(setCookie) ? setCookie : [setCookie]
  for (const c of arr) {
    const m = /wg_session=([^;]+)/.exec(c)
    if (m) return decodeURIComponent(m[1])
  }
  return null
}

async function findPort () {
  const order = state.port
    ? [state.port].concat(PORTS.filter((p) => p !== state.port))
    : PORTS
  for (const port of order) {
    try {
      const r = await request(port, 'GET', '/api/auth/me', null, state.token)
      if (r.status === 200 && r.json && typeof r.json.authenticated === 'boolean') {
        state.port = port
        persist()
        return port
      }
    } catch (_) {}
  }
  return null
}

const OFFLINE = { ok: false, offline: true, msg: '未连接到主程序（WristGuard 客户端），请先启动主程序后重试' }

async function me () {
  const port = await findPort()
  if (!port) return { ok: false, authenticated: false, offline: true, hasUsers: true, msg: OFFLINE.msg }
  let r
  try { r = await request(port, 'GET', '/api/auth/me', null, state.token) } catch (_) { return { ok: false, authenticated: false, offline: true, msg: OFFLINE.msg } }
  if (r.status === 200 && r.json) {
    if (r.json.authenticated) return { ok: true, authenticated: true, hasUsers: true, user: r.json.user }
    return { ok: false, authenticated: false, hasUsers: !!r.json.has_users }
  }
  if (r.status === 401) return { ok: false, authenticated: false, hasUsers: true }
  return { ok: false, msg: '认证服务响应异常' }
}

async function authCall (urlPath, body) {
  const port = await findPort()
  if (!port) return OFFLINE
  let r
  try { r = await request(port, 'POST', urlPath, body, state.token) } catch (e) { return { ok: false, offline: true, msg: '连接失败：' + e.message } }
  if (r.json && r.json.ok) {
    const token = extractToken(r.setCookie)
    if (token) { state.token = token; persist() }
    return { ok: true, user: r.json.user }
  }
  return { ok: false, msg: (r.json && (r.json.msg || r.json.error)) || '操作失败' }
}

function login (username, password) { return authCall('/api/auth/login', { username, password }) }
function register (username, password) { return authCall('/api/auth/register', { username, password }) }

async function logout () {
  const port = await findPort()
  if (port && state.token) {
    try { await request(port, 'POST', '/api/auth/logout', {}, state.token) } catch (_) {}
  }
  state.token = null
  persist()
  return { ok: true }
}

module.exports = { init, me, login, register, logout }
