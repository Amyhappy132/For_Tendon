'use strict'
/**
 * 预加载脚本：只做两件事 ——
 * 1) 向页面暴露一个极小的桌面能力对象（剪贴板、平台信息）；
 * 2) 保证页面的复制功能在桌面端可用。
 * 不注入任何会影响业务逻辑的补丁，页面行为与原 APK 一致。
 */
const { contextBridge, clipboard, ipcRenderer } = require('electron')

contextBridge.exposeInMainWorld('__desktop', {
  platform: process.platform,
  isDesktopHost: true,
  versions: {
    electron: process.versions.electron,
    chrome: process.versions.chrome
  },
  writeClipboard (text) {
    try {
      clipboard.writeText(String(text == null ? '' : text))
      return Promise.resolve(true)
    } catch (e) {
      return Promise.reject(e)
    }
  },
  readClipboard () {
    try {
      return Promise.resolve(clipboard.readText())
    } catch (e) {
      return Promise.resolve('')
    }
  }
})

// 账户：与主程序共用同一份账号数据（经主进程转调本机认证接口）
contextBridge.exposeInMainWorld('__auth', {
  me () { return ipcRenderer.invoke('auth:me') },
  login (username, password) { return ipcRenderer.invoke('auth:login', username, password) },
  register (username, password) { return ipcRenderer.invoke('auth:register', username, password) },
  logout () { return ipcRenderer.invoke('auth:logout') }
})

// 局域网连接与业务数据
contextBridge.exposeInMainWorld('__lan', {
  discover () { return ipcRenderer.invoke('lan:discover') },
  connect (host, port, code) { return ipcRenderer.invoke('lan:connect', host, port, code) },
  status () { return ipcRenderer.invoke('lan:status') },
  disconnect () { return ipcRenderer.invoke('lan:disconnect') },
  onReady (cb) { ipcRenderer.on('lan:ready', (_e, d) => cb(d)) },
  hostInfo () { return ipcRenderer.invoke('lan:hostInfo') },
  lanSettings () { return ipcRenderer.invoke('lan:settings') },
  setAutoPair (enabled) { return ipcRenderer.invoke('lan:autoPair', enabled) }
})

contextBridge.exposeInMainWorld('__data', {
  patients () { return ipcRenderer.invoke('data:patients') },
  patient (id) { return ipcRenderer.invoke('data:patient', id) },
  records (id) { return ipcRenderer.invoke('data:records', id) },
  alerts (id) { return ipcRenderer.invoke('data:alerts', id) },
  metrics (id) { return ipcRenderer.invoke('data:metrics', id) },
  ack (id) { return ipcRenderer.invoke('data:ack', id) },
  lanDevices () { return ipcRenderer.invoke('data:lanDevices') }
})

// 管理员 API Key 管理（真正的权限校验在主机端，普通用户调用会被 403 拒绝）
contextBridge.exposeInMainWorld('__apikey', {
  status () { return ipcRenderer.invoke('apikey:status') },
  save (key) { return ipcRenderer.invoke('apikey:save', key) },
  remove () { return ipcRenderer.invoke('apikey:delete') },
  test (key) { return ipcRenderer.invoke('apikey:test', key) }
})
