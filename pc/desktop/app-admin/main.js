'use strict'
/**
 * 腱鞘炎智能护腕 · 桌面外壳主进程
 *
 * 设计原则：不改变原有前端资源。ui/index.html 与 APK 内 assets/index.html 逐字节一致，
 * 本进程只提供原 APK 中 Android WebView 提供过的那一层宿主能力（窗口、菜单、剪贴板、
 * 外链跳转、生命周期），因此页面内的功能模块、交互流程、界面布局全部沿用原实现。
 */

const { app, BrowserWindow, Menu, shell, protocol, net, dialog, ipcMain } = require('electron')
const path = require('node:path')
const fs = require('node:fs')
const http = require('node:http')
const { spawn } = require('node:child_process')
const { pathToFileURL } = require('node:url')

const CFG = require('./app.config.json')
const lanClient = require('./lan-client.js')

// ---------------------------------------------------------------- 内置主机服务
// 管理端即局域网主机：启动随包内置的 host/WristGuard.exe（--host-only），
// 再让自身 UI 连接 127.0.0.1，从而无需另开患者端作主机。
let hostProc = null
let hostInfo = null

function probeHost (port, timeout = 800) {
  return new Promise((resolve) => {
    const req = http.request({ host: '127.0.0.1', port, path: '/api/lan/info', method: 'GET', timeout }, (res) => {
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

function loadOrCreateCode () {
  const p = path.join(app.getPath('userData'), 'host-code.json')
  try {
    const j = JSON.parse(fs.readFileSync(p, 'utf8'))
    if (j && typeof j.code === 'string' && j.code.length === 6) return j.code
  } catch (_) {}
  const c = randomCode()
  try { fs.writeFileSync(p, JSON.stringify({ code: c }), 'utf8') } catch (_) {}
  return c
}

function randomCode () {
  const A = 'ABCDEFGHJKLMNPQRSTUVWXYZ23456789'
  let s = ''
  for (let i = 0; i < 6; i++) s += A[Math.floor(Math.random() * A.length)]
  return s
}

async function startHost () {
  const exe = path.join(__dirname, 'host', 'WristGuard.exe')
  if (!fs.existsSync(exe)) return null
  const code = loadOrCreateCode()
  for (const port of [8770, 8771, 8772, 8773, 8774]) {
    if (await probeHost(port)) continue          // 端口已被其他主机占用
    hostProc = spawn(exe, ['--host-only', '--port', String(port),
      '--pair-code', code, '--server-name', '管理端主机'],
    { cwd: path.dirname(exe), windowsHide: true, stdio: 'ignore' })
    for (let i = 0; i < 60; i++) {
      await new Promise((r) => setTimeout(r, 500))
      const info = await probeHost(port)
      if (info && info.port === port) return { port, code, info }
      if (hostProc && hostProc.exitCode !== null) break
    }
    try { if (hostProc) hostProc.kill() } catch (_) {}
    hostProc = null
  }
  return null
}

async function startHostAndConnect () {
  try {
    const h = await startHost()
    if (!h) return
    hostInfo = h
    const r = await lanClient.connect('127.0.0.1', h.port, h.code)
    if (mainWindow && !mainWindow.isDestroyed()) {
      mainWindow.webContents.send('lan:ready', { ok: !!(r && r.ok), port: h.port })
    }
  } catch (_) {}
}

const UI_DIR = path.join(__dirname, 'ui')
const STATE_FILE = () => path.join(app.getPath('userData'), 'window-state.json')

// ---------------------------------------------------------------- 自定义协议
// 用 app:// 而非 file:// 承载页面：得到标准 secure origin，
// navigator.clipboard 等"安全上下文"API 才能像在真机上一样工作。
protocol.registerSchemesAsPrivileged([
  {
    scheme: 'app',
    privileges: { standard: true, secure: true, supportFetchAPI: true, corsEnabled: true, stream: true }
  }
])

function registerAppProtocol () {
  protocol.handle('app', async (request) => {
    try {
      let p = decodeURIComponent(new URL(request.url).pathname)
      if (p === '/' || p === '') p = '/index.html'
      const target = path.normalize(path.join(UI_DIR, p))
      if (!target.startsWith(UI_DIR)) return new Response('Forbidden', { status: 403 })
      if (!fs.existsSync(target)) return new Response('Not Found', { status: 404 })
      return await net.fetch(pathToFileURL(target).toString())
    } catch (e) {
      return new Response('Error: ' + e.message, { status: 500 })
    }
  })
}

// ---------------------------------------------------------------- 窗口状态记忆
function readState () {
  try {
    const s = JSON.parse(fs.readFileSync(STATE_FILE(), 'utf8'))
    if (s && Number.isFinite(s.width) && Number.isFinite(s.height)) return s
  } catch (_) {}
  return null
}

function saveState (win) {
  try {
    if (!win || win.isDestroyed() || win.isMinimized() || win.isMaximized()) return
    fs.writeFileSync(STATE_FILE(), JSON.stringify(win.getNormalBounds()), 'utf8')
  } catch (_) {}
}

// ---------------------------------------------------------------- 菜单
function buildMenu (win) {
  const isDev = !app.isPackaged
  const template = [
    {
      label: '文件(&F)',
      submenu: [
        { label: '重新加载页面', accelerator: 'CmdOrCtrl+R', click: () => win.webContents.reload() },
        { type: 'separator' },
        { label: '退出', accelerator: 'Alt+F4', role: 'quit' }
      ]
    },
    {
      label: '编辑(&E)',
      submenu: [
        { label: '撤销', role: 'undo' },
        { label: '重做', role: 'redo' },
        { type: 'separator' },
        { label: '剪切', role: 'cut' },
        { label: '复制', role: 'copy' },
        { label: '粘贴', role: 'paste' },
        { label: '全选', role: 'selectAll' }
      ]
    },
    {
      label: '视图(&V)',
      submenu: [
        { label: '放大', role: 'zoomIn' },
        { label: '缩小', role: 'zoomOut' },
        { label: '实际大小', role: 'resetZoom' },
        { type: 'separator' },
        { label: '全屏', role: 'togglefullscreen' },
        { label: '开发者工具', accelerator: 'F12', click: () => win.webContents.toggleDevTools() }
      ]
    },
    {
      label: '帮助(&H)',
      submenu: [
        {
          label: '关于本程序',
          click: () => {
            dialog.showMessageBox(win, {
              type: 'info',
              title: '关于',
              message: CFG.productName,
              detail:
                '版本 ' + app.getVersion() + '\n\n' +
                '本程序由同名 Android 应用转换生成，界面与功能模块与原应用一致。\n' +
                '原应用为 WebView 型应用，转换后使用相同的页面资源与渲染引擎。',
              buttons: ['确定']
            })
          }
        }
      ]
    }
  ]
  if (isDev) {
    template[3].submenu.push({ type: 'separator' }, { label: '打开资源目录', click: () => shell.openPath(__dirname) })
  }
  Menu.setApplicationMenu(Menu.buildFromTemplate(template))
}

// ---------------------------------------------------------------- 创建窗口
let mainWindow = null

function createWindow () {
  const saved = readState()
  const win = new BrowserWindow({
    width: saved ? saved.width : CFG.width,
    height: saved ? saved.height : CFG.height,
    x: saved ? saved.x : undefined,
    y: saved ? saved.y : undefined,
    minWidth: CFG.minWidth || 900,
    minHeight: CFG.minHeight || 620,
    title: CFG.windowTitle || CFG.productName,
    backgroundColor: CFG.backgroundColor || '#f5f7fa',
    show: false,
    autoHideMenuBar: false,
    icon: path.join(__dirname, 'ui', 'app.ico'),
    webPreferences: {
      preload: path.join(__dirname, 'preload.js'),
      contextIsolation: true,
      nodeIntegration: false,
      sandbox: false,
      spellcheck: false,
      webgl: true
    }
  })

  mainWindow = win

  // 页面内所有站外跳转交给系统浏览器，避免应用窗口被导航走
  win.webContents.setWindowOpenHandler(({ url }) => {
    if (/^https?:\/\//i.test(url)) shell.openExternal(url)
    return { action: 'deny' }
  })
  win.webContents.on('will-navigate', (e, url) => {
    if (!url.startsWith('app://')) {
      e.preventDefault()
      if (/^https?:\/\//i.test(url)) shell.openExternal(url)
    }
  })
  // 阻止把文件拖进窗口导致页面被替换
  win.webContents.on('will-attach-webview', (e) => e.preventDefault())

  win.once('ready-to-show', () => {
    win.show()
    win.focus()
    if (process.env.SHOT_PATH) captureAndExit(win)
  })
  win.on('close', () => saveState(win))
  win.on('closed', () => { mainWindow = null })

  win.loadURL('app://ui/index.html')
  buildMenu(win)

  // 剪贴板兜底：极少数环境下 navigator.clipboard 不可用，用主进程能力补齐
  win.webContents.on('dom-ready', () => {
    win.webContents.executeJavaScript(`
      (function () {
        var w = window;
        if (!w.navigator.clipboard || typeof w.navigator.clipboard.writeText !== 'function') {
          try {
            Object.defineProperty(w.navigator, 'clipboard', {
              value: {
                writeText: function (t) { return w.__desktop.writeClipboard(String(t)) },
                readText: function () { return Promise.resolve('') }
              },
              configurable: true
            });
          } catch (e) {}
        }
      })();
    `).catch(() => {})
  })

  return win
}

// ---------------------------------------------------------------- 自检：截图
// 仅用于构建期验证（设置 SHOT_PATH 环境变量），不影响正式运行。
function captureAndExit (win) {
  const logs = []
  win.webContents.on('console-message', (_e, level, message) => {
    logs.push('[' + level + '] ' + message)
  })
  setTimeout(async () => {
    try {
      const img = await win.webContents.capturePage()
      fs.writeFileSync(process.env.SHOT_PATH, img.toPNG())
      const out = process.env.SHOT_LOG
      if (out) {
        fs.writeFileSync(out, JSON.stringify({
          title: win.getTitle(),
          url: win.webContents.getURL(),
          size: win.getSize(),
          logs
        }, null, 2), 'utf8')
      }
    } catch (e) {
      if (process.env.SHOT_LOG) fs.writeFileSync(process.env.SHOT_LOG, 'ERROR ' + e.stack, 'utf8')
    }
    app.exit(0)
  }, Number(process.env.SHOT_DELAY || 2500))
}

// ---------------------------------------------------------------- 生命周期
if (!app.requestSingleInstanceLock()) {
  app.quit()
} else {
  app.on('second-instance', () => {
    if (mainWindow) {
      if (mainWindow.isMinimized()) mainWindow.restore()
      mainWindow.focus()
    }
  })

  app.whenReady().then(() => {
    app.setAppUserModelId(CFG.appId)
    registerAppProtocol()
    lanClient.init(app.getPath('userData'))
    ipcMain.handle('auth:me', () => lanClient.me())
    ipcMain.handle('auth:login', (_e, u, p) => lanClient.login(u, p))
    ipcMain.handle('auth:register', (_e, u, p) => lanClient.register(u, p))
    ipcMain.handle('auth:logout', () => lanClient.logout())
    ipcMain.handle('lan:discover', () => lanClient.discover())
    ipcMain.handle('lan:connect', (_e, host, port, code) => lanClient.connect(host, port, code))
    ipcMain.handle('lan:status', () => lanClient.status())
    ipcMain.handle('lan:disconnect', () => lanClient.disconnect())
    ipcMain.handle('data:patients', () => lanClient.patients())
    ipcMain.handle('data:patient', (_e, id) => lanClient.patient(id))
    ipcMain.handle('data:records', (_e, id) => lanClient.records(id))
    ipcMain.handle('data:alerts', (_e, id) => lanClient.alerts(id))
    ipcMain.handle('data:metrics', (_e, id) => lanClient.metrics(id))
    ipcMain.handle('data:ack', (_e, id) => lanClient.ackAlert(id))
    ipcMain.handle('data:lanDevices', () => lanClient.lanDevices())
    ipcMain.handle('lan:hostInfo', () => (hostInfo ? { port: hostInfo.port, code: hostInfo.code } : null))
    // 管理员 API Key：透传到主机端，权限由服务端判定
    ipcMain.handle('apikey:status', () => lanClient.apiKeyStatus())
    ipcMain.handle('apikey:save', (_e, key) => lanClient.apiKeySave(key))
    ipcMain.handle('apikey:delete', () => lanClient.apiKeyDelete())
    ipcMain.handle('apikey:test', (_e, key) => lanClient.apiKeyTest(key))
    ipcMain.handle('lan:settings', () => lanClient.lanSettings())
    ipcMain.handle('lan:autoPair', (_e, on) => lanClient.setAutoPair(on))
    createWindow()
    startHostAndConnect()
    app.on('activate', () => {
      if (BrowserWindow.getAllWindows().length === 0) createWindow()
    })
  })

  app.on('will-quit', () => {
    try { if (hostProc) hostProc.kill() } catch (_) {}
  })

  app.on('window-all-closed', () => app.quit())
}
