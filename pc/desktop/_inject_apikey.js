'use strict'
/**
 * 把管理员专属的 API Key 管理面板注入到管理端 ui/index.html。
 * 与 _inject_auth.js 同一套做法：先移除旧面板，再追加新面板（可重复执行）。
 *   node _inject_apikey.js
 */
const fs = require('node:fs')
const path = require('node:path')

const ROOT = __dirname
const tpl = fs.readFileSync(path.join(ROOT, '_apikey_panel.html'), 'utf8')
const file = path.join(ROOT, 'app-admin', 'ui', 'index.html')
let html = fs.readFileSync(file, 'utf8')

const MARK = '<button type="button" id="wg-apikey-fab"'
const start = html.indexOf(MARK)
if (start !== -1) {
  const end = html.indexOf('</script>', start)
  if (end !== -1) html = html.slice(0, start) + html.slice(end + '</script>'.length)
}

if (html.indexOf('</body>') === -1) throw new Error('未找到 </body>：' + file)
html = html.replace('</body>', tpl + '\n</body>')
fs.writeFileSync(file, html, 'utf8')
console.log('已注入 API Key 面板：' + file + '  (+' + tpl.length + ' 字符)')
