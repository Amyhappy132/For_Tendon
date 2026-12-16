'use strict'
/**
 * 打包脚本：把 Electron 运行时 + 应用资源组装成免安装的绿色目录。
 * 不使用 electron-builder（需额外下载 NSIS / 签名工具），直接组装，产物可离线运行。
 *
 *   node pack.js
 */
const fs = require('node:fs')
const path = require('node:path')

const ROOT = __dirname
const RUNTIME = path.join(ROOT, 'build', 'node_modules', 'electron', 'dist')
const OUT = path.join(ROOT, 'dist')
const APPS = ['app-doctor', 'app-admin']

const KEEP_LOCALES = new Set(['zh-CN.pak', 'en-US.pak'])
const SKIP_RUNTIME = new Set(['resources/default_app.asar', 'LICENSES.chromium.html'])

function rm (p) { fs.rmSync(p, { recursive: true, force: true }) }

/**
 * 按"相对源根目录"的路径做过滤复制。
 * relOf 返回 posix 风格相对路径，交给 filter 判断。
 */
function copyTree (srcRoot, dstRoot, filter) {
  const walk = (rel) => {
    const s = path.join(srcRoot, rel)
    const st = fs.statSync(s)
    if (st.isDirectory()) {
      fs.mkdirSync(path.join(dstRoot, rel), { recursive: true })
      for (const name of fs.readdirSync(s)) walk(rel ? rel + '/' + name : name)
    } else {
      if (filter(rel) === false) return
      fs.mkdirSync(path.dirname(path.join(dstRoot, rel)), { recursive: true })
      fs.copyFileSync(s, path.join(dstRoot, rel))
    }
  }
  for (const name of fs.readdirSync(srcRoot)) walk(name)
}

function dirSize (dir) {
  let n = 0
  for (const e of fs.readdirSync(dir, { withFileTypes: true })) {
    const p = path.join(dir, e.name)
    if (e.isDirectory()) n += dirSize(p)
    else { try { n += fs.statSync(p).size } catch (_) {} }
  }
  return n
}

function main () {
  if (!fs.existsSync(RUNTIME)) {
    console.error('找不到 Electron 运行时：' + RUNTIME)
    process.exit(1)
  }
  if (fs.existsSync(OUT)) {
    const bak = OUT + '_old_' + Date.now()
    try { fs.renameSync(OUT, bak) } catch (e) { console.warn('旧目录重命名失败：' + e.message) }
  }
  fs.mkdirSync(OUT, { recursive: true })

  for (const appDir of APPS) {
    const src = path.join(ROOT, appDir)
    const cfg = JSON.parse(fs.readFileSync(path.join(src, 'app.config.json'), 'utf8'))
    const target = path.join(OUT, cfg.productName)
    console.log('打包 ' + cfg.productName + ' ...')

    // 1. 运行时（剔除多余语言包与默认应用）
    copyTree(RUNTIME, target, (rel) => {
      if (SKIP_RUNTIME.has(rel)) return false
      if (rel.startsWith('locales/') && !KEEP_LOCALES.has(rel.slice('locales/'.length))) return false
      return true
    })

    // 2. 可执行文件改名
    const exeSrc = path.join(target, 'electron.exe')
    const exeDst = path.join(target, cfg.productName + '.exe')
    if (fs.existsSync(exeSrc)) fs.renameSync(exeSrc, exeDst)

    // 3. 应用资源放进 resources/app（Electron 会优先加载它）
    const APP_FILES = new Set(['main.js', 'preload.js', 'package.json', 'app.config.json', 'auth-client.js', 'lan-client.js'])
    copyTree(src, path.join(target, 'resources', 'app'), (rel) => {
      if (APP_FILES.has(rel)) return true
      if (rel.startsWith('ui/')) return true
      return false
    })

    // 管理端内置局域网主机服务（患者端 host-only 模式）
    if (appDir === 'app-admin') {
      const hostSrc = path.join(ROOT, 'host', 'WristGuard.exe')
      if (fs.existsSync(hostSrc)) {
        const hostDir = path.join(target, 'resources', 'app', 'host')
        fs.mkdirSync(hostDir, { recursive: true })
        fs.copyFileSync(hostSrc, path.join(hostDir, 'WristGuard.exe'))
        console.log('  + host service (' + (fs.statSync(hostSrc).size / 1048576).toFixed(0) + ' MB)')
      } else {
        console.warn('  ! 未找到 host/WristGuard.exe，管理端将无法作为主机')
      }
    }

    console.log('  -> ' + target + '  (' + (dirSize(target) / 1048576).toFixed(1) + ' MB)')
  }
  console.log('完成。')
}

main()
