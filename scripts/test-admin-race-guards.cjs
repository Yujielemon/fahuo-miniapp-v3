// 管理后台竞态守卫契约测试（C 批 #8/#9/#13）
// 由 test-miniapp-catalog.cjs 引入，借现有 CI 的 Mini Program static checks 作业运行；
// 后台本身的编译由 Admin Vue production build 作业负责。
const test = require('node:test')
const assert = require('node:assert/strict')
const fs = require('node:fs')
const path = require('node:path')
const repo = path.resolve(__dirname, '..')
const read = (p) => fs.readFileSync(path.join(repo, p), 'utf8')

test('#8 logout never refresh-replays and late refresh results are discarded', () => {
  const http = read('fahuo-admin/src/api/http.ts')
  const auth = read('fahuo-admin/src/stores/auth.ts')
  const token = read('fahuo-admin/src/api/auth-token.ts')
  // logout 排除在 401 自动刷新之外
  assert.match(http, /url\?\.includes\('\/v1\/auth\/logout'\)/)
  // 并发 401 已有新令牌时直接重发，不二次轮换
  assert.match(http, /currentAccessToken !== failedAccessToken/)
  // 刷新结果晚到（代际已变）丢弃，且不复用旧会话在途刷新
  assert.match(http, /epoch !== getSessionEpoch\(\)/)
  assert.match(http, /refreshPromiseEpoch !== epoch/)
  // 退出先作废本地会话，再凭 refreshToken 注销服务端会话族
  assert.ok(auth.indexOf('invalidateAuthSession()') < auth.indexOf('authApi.logout(refreshToken)'))
  assert.match(token, /export function invalidateAuthSession/)
  // 后端整族注销 + 刷新/退出共用员工行锁 + logout 不依赖未过期 accessToken
  const svc = read('fahuo-backend/fahuo-auth/src/main/java/com/jiejie/fahuo/auth/service/AuthService.java')
  assert.match(svc, /WHERE family_id = \? AND staff_id = \? AND merchant_id = \?/)
  assert.equal((svc.match(/lockStaffRow\(/g) || []).length >= 3, true)
  const security = read('fahuo-backend/fahuo-app/src/main/java/com/jiejie/fahuo/app/config/SecurityConfig.java')
  assert.match(security, /"\/api\/v1\/auth\/logout",/)
  assert.doesNotMatch(security, /requestMatchers\("\/api\/v1\/auth\/me", "\/api\/v1\/auth\/logout"\)/)
})

test('#9 warehouse switch clears form, validates ownership, blocks save, stable policy keys', () => {
  const page = read('fahuo-admin/src/views/logistics/accounts.vue')
  assert.match(page, /const seq=\+\+loadSeq/)
  assert.match(page, /loadedWarehouseId\.value=null/)
  assert.match(page, /accounts\.value=\[\]/)
  assert.match(page, /Object\.assign\(sender,blankSender\(id\)\)/)
  assert.match(page, /accountRows\.some\(a=>a\.warehouseId!==id\)/)
  assert.match(page, /function dataReady\(\)/)
  assert.match(page, /row-key="_key"/)
  assert.doesNotMatch(page, /<el-table :data="policies" row-key="carrierCode">/)
  // 保存入口都复核归属
  for (const fn of ['saveSender', 'savePolicies', 'saveAccount']) {
    const start = page.indexOf(`async function ${fn}`)
    assert.ok(start >= 0, fn)
    assert.match(page.slice(start, start + 500), /dataReady\(\)/, fn)
  }
})

test('#13 dialogs guard async writes by sequence and entity id, close invalidates', () => {
  const shipping = read('fahuo-admin/src/views/shipping/index.vue')
  assert.match(shipping, /function isCurrent\(n:number,orderNo:string\)/)
  assert.match(shipping, /@closed="closeDetail"/)
  assert.match(shipping, /const snapshot=\{carrierCode:carrier\.value,trackingNo:tracking\.value/)
  assert.match(shipping, /data\.data\.order\.orderNo!==orderNo/)
  assert.match(shipping, /@closed="batchSeq\+\+/)

  const products = read('fahuo-admin/src/views/products/index.vue')
  for (const seq of ['productSeq', 'skuDrawerSeq', 'skuDialogSeq', 'categorySeq', 'matrixSeq']) {
    assert.match(products, new RegExp(seq), seq)
  }
  assert.match(products, /@closed="closeProductDialog"/)
  assert.match(products, /@closed="closeSkuDrawer"/)
  assert.match(products, /detail\.id !== productId/)
  // 创建成功立即回填 ID，重试不重复创建（P0-12 后 ID 由保存状态持有并回填）
  assert.match(products, /if \(state\.productId\) editingProductId\.value = state\.productId/)
  assert.match(products, /if \(state\.skuId\) editingSkuId\.value = state\.skuId/)

  const fulfillment = read('fahuo-admin/src/views/fulfillment/index.vue')
  assert.match(fulfillment, /function waybillCtx/)
  assert.match(fulfillment, /function waybillCurrent/)
  assert.match(fulfillment, /@closed="closeDetail"/)
  assert.match(fulfillment, /@closed="closeWaybill"/)
  assert.match(fulfillment, /detailResponse\.data\.data\.task\.fulfillmentId!==id/)
  // 刷新当前任务前复核仍是同一任务，不把旧任务重新打开覆盖新任务
  assert.match(fulfillment, /if\(!isCurrent\(seq,id\)\)return false/)
})
