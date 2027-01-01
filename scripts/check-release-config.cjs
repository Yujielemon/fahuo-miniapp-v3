'use strict'
// Formal-release gate (V7-034). The committed env.js is the TEST
// configuration on purpose; this check makes sure it can never be
// uploaded as a formal package by accident, and that a future formal
// configuration is complete before release. It changes nothing: no
// production address is switched and no real payment is enabled here.
//
// Usage:
//   node scripts/check-release-config.cjs            # test config: must
//                                                    # be recognised as
//                                                    # test, exit 0
//   node scripts/check-release-config.cjs --formal   # formal gate: any
//                                                    # test marker, empty
//                                                    # service WeChat or
//                                                    # non-HTTPS API fails
// Exit code 1 = blocked, with every blocker listed.
const fs = require('fs')
const path = require('path')

const envPath = process.argv[2] && !process.argv[2].startsWith('--')
  ? process.argv[2]
  : path.join(__dirname, '..', 'miniprogram', 'config', 'env.js')
const formal = process.argv.includes('--formal')
const source = fs.readFileSync(envPath, 'utf8')
const env = require(path.resolve(envPath))

const blockers = []
const notes = []
const api = String(env.apiBaseUrl || '')
const wechat = String(env.merchantWechatId || '').trim()

if (!/^https:\/\//.test(api)) blockers.push(`apiBaseUrl 不是 HTTPS：${api || '(空)'}`)
if (/localhost|127\.0\.0\.1|192\.168\.|10\.\d+\.|172\.(1[6-9]|2\d|3[01])\./.test(api)) {
  blockers.push(`apiBaseUrl 指向本机/内网地址：${api}`)
}
const testMarkers = []
if (/test/i.test(api)) testMarkers.push(`apiBaseUrl 含 test 标记：${api}`)
if (/:30001\b/.test(api)) testMarkers.push('apiBaseUrl 使用测试端口 30001')
if (!wechat) testMarkers.push('merchantWechatId（客服微信）为空')
if (/模拟|mock|test/i.test(source) && /mockPayment|模拟付款/.test(source)) {
  testMarkers.push('env.js 含模拟付款标记')
}

if (formal) {
  blockers.push(...testMarkers.map(m => `正式包阻断：${m}`))
  if (blockers.length) {
    console.error('正式发布检查未通过，禁止上传正式包：')
    for (const b of blockers) console.error(' - ' + b)
    console.error('切换正式地址/客服微信/真实支付须另行授权并重新验收（见 docs/正式发布检查清单.md）。')
    process.exit(1)
  }
  console.log('正式发布配置检查通过（仍须真机编译与真实支付联调验收）。')
} else {
  if (blockers.length) {
    console.error('配置检查未通过：')
    for (const b of blockers) console.error(' - ' + b)
    process.exit(1)
  }
  if (testMarkers.length) {
    notes.push('当前为测试配置（预期状态），正式包会被 --formal 阻断：')
    for (const m of testMarkers) notes.push(' - ' + m)
  } else {
    notes.push('未检出测试标记；上传正式包前仍须运行 --formal 并完成清单验收。')
  }
  console.log(notes.join('\n'))
}
