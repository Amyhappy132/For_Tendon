'use strict'
/**
 * 把局域网连接 + 登录遮罩注入到两个应用的 ui/index.html。
 * 会先移除旧版本遮罩，再插入新版本（可重复执行）。
 *   node _inject_auth.js
 */
const fs = require('node:fs')
const path = require('node:path')

const ROOT = __dirname
const tpl = fs.readFileSync(path.join(ROOT, '_auth_gate.html'), 'utf8')

const TARGETS = [
  { dir: 'app-doctor', role: '医生端' },
  { dir: 'app-admin', role: '管理端' }
]

for (const t of TARGETS) {
  const file = path.join(ROOT, t.dir, 'ui', 'index.html')
  let html = fs.readFileSync(file, 'utf8')

  // 移除旧遮罩：从 <div id="wg-auth-gate" 到其后的第一个 </script>
  const start = html.indexOf('<div id="wg-auth-gate"')
  if (start !== -1) {
    const end = html.indexOf('</script>', start)
    if (end !== -1) html = html.slice(0, start) + html.slice(end + '</script>'.length)
  }

  const block = tpl.replace('__ROLE__', t.role)
  if (html.indexOf('</body>') === -1) throw new Error('未找到 </body>：' + file)
  html = html.replace('</body>', block + '\n</body>')
  fs.writeFileSync(file, html, 'utf8')
  console.log('已更新：' + file + '  (+' + block.length + ' 字符)')
}
