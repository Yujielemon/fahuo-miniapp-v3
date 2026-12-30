// P1 第二批管理端：退款后订单显示与按钮误导行为测试
// 行为部分直接 import 管理端共享判定模块（Node 类型剥离）；
// 契约部分断言三页确实把判定接到了按钮/提示上，避免只写模块不接线。
const test = require('node:test')
const assert = require('node:assert/strict')
const fs = require('node:fs')
const path = require('node:path')
const { pathToFileURL } = require('node:url')
const repo = path.resolve(__dirname, '..')
const read = (p) => fs.readFileSync(path.join(repo, p), 'utf8')

let gate
test.before(async () => {
  gate = await import(pathToFileURL(path.join(repo, 'fahuo-admin/src/utils/refundGate.ts')).href)
})

const R = (status, amount = 100, purpose) => ({ status, amount, purpose })
const detail = (over = {}) => ({
  fulfillmentMode: 'MULTI', fulfillmentTaskCount: 1, deductedWarehouseCount: 2,
  order: { orderStatus: 'PAID', paymentStatus: 'PAID', fulfillmentStatus: 'UNFULFILLED', reviewReason: null, paidAmount: 100, refundedAmount: 0 },
  refunds: [], ...over,
})

test('refund state classification distinguishes full/partial/in-flight/closed/price-diff', () => {
  assert.equal(gate.refundBlockState([], 0, 100), 'none')
  assert.equal(gate.refundBlockState([R('SUCCESS')], 100, 100), 'full-success')
  assert.equal(gate.refundBlockState([R('SUCCESS', 30)], 30, 100), 'partial-success')
  assert.equal(gate.refundBlockState([R('PROCESSING')], 0, 100), 'in-flight')
  assert.equal(gate.refundBlockState([R('PENDING')], 0, 100), 'in-flight', 'PENDING 待执行也是未终态')
  assert.equal(gate.refundBlockState([R('PENDING', 100, 'AFTERSALE')], 0, 100), 'in-flight')
  assert.equal(gate.refundBlockState([R('UNKNOWN')], 0, 100), 'in-flight')
  assert.equal(gate.refundBlockState([R('ABNORMAL')], 0, 100), 'in-flight')
  assert.equal(gate.refundBlockState([R('CLOSED')], 0, 100), 'closed-only')
  assert.equal(gate.refundBlockState([R('FAILED')], 0, 100), 'closed-only')
  // 分享单仅退差价：退款 SUCCESS 但成功售后退款额为 0（后端 refundedAmount 只计售后）
  assert.equal(gate.refundBlockState([R('SUCCESS', 5)], 0, 95), 'price-diff-only')
  // purpose 明确区分：退差任何状态都不阻断，售后任何状态都阻断
  for (const st of ['PENDING', 'PROCESSING', 'SUCCESS', 'CLOSED', 'FAILED'])
    assert.equal(gate.refundBlockState([R(st, 5, 'PRICE_DIFF')], 0, 95), 'price-diff-only', 'PRICE_DIFF ' + st)
  assert.equal(gate.refundBlockState([R('CLOSED', 100, 'AFTERSALE')], 0, 100), 'closed-only')
  assert.equal(gate.refundBlockState([R('SUCCESS', 5, 'PRICE_DIFF'), R('CLOSED', 100, 'AFTERSALE')], 0, 100), 'closed-only', '退差不能掩盖售后退款行')
  assert.equal(gate.refundBlockState([R('SUCCESS', 100, 'AFTERSALE')], 0, 100), 'partial-success', '明确售后成功即使退款额未计入也阻断')
  // 已有部分售后成功 + 另一笔处理中，处理中优先
  assert.equal(gate.refundBlockState([R('SUCCESS', 30), R('PROCESSING', 70)], 30, 100), 'in-flight')
})

test('regenerate-tasks button hidden after full/partial/in-flight refund, kept otherwise', () => {
  assert.equal(gate.canRegenerateTasks(detail()), true)
  const full = detail({ refunds: [R('SUCCESS')] }); full.order.refundedAmount = 100
  assert.equal(gate.canRegenerateTasks(full), false, '全额退款成功（回库前订单仍 PAID）不得显示补生成')
  const partial = detail({ refunds: [R('SUCCESS', 30)] }); partial.order.refundedAmount = 30
  assert.equal(gate.canRegenerateTasks(partial), false, '部分退款成功不得按整单补生成')
  assert.equal(gate.canRegenerateTasks(detail({ refunds: [R('PROCESSING')] })), false, '退款处理中不得补生成')
  assert.equal(gate.canRegenerateTasks(detail({ refunds: [R('CLOSED')] })), false, '售后退款 CLOSED 后端守卫仍挡，须人工核实（纠正 v1 旧断言）')
  assert.equal(gate.canRegenerateTasks(detail({ refunds: [R('FAILED', 100, 'AFTERSALE')] })), false)
  assert.equal(gate.canRegenerateTasks(detail({ refunds: [R('PENDING', 100, 'AFTERSALE')] })), false, '售后退款待执行不得补生成')
  assert.equal(gate.canRegenerateTasks(detail({ refunds: [R('PENDING', 5, 'PRICE_DIFF')] })), true, '退差待执行不阻断补生成')
  assert.equal(gate.canRegenerateTasks(detail({ refunds: [R('CLOSED', 5, 'PRICE_DIFF')] })), true, '退差关闭不阻断补生成')
  const diff = detail({ refunds: [R('SUCCESS', 5)] }); diff.order.paidAmount = 95
  assert.equal(gate.canRegenerateTasks(diff), true, '仅退差价的正常可发订单不得隐藏')
  const refunded = detail(); refunded.order.orderStatus = 'REFUNDED'
  assert.equal(gate.canRegenerateTasks(refunded), false)
  const shipped = detail(); shipped.order.fulfillmentStatus = 'PARTIALLY_SHIPPED'
  assert.equal(gate.canRegenerateTasks(shipped), false, '已有包裹发货不补生成')
  assert.equal(gate.tasksMissingButRefundBlocked(full), true, '须给出退款阻断说明而非静默消失')
  assert.equal(gate.tasksMissingButRefundBlocked(detail()), false)
  assert.equal(gate.tasksMissingButRefundBlocked(detail({ refunds: [R('CLOSED')] })), true, 'CLOSED 阻断也要说明原因')
})

test('server regenerateAvailable/regenerateBlockReason take priority over local inference', () => {
  const full = detail({ refunds: [R('SUCCESS')] }); full.order.refundedAmount = 100
  assert.equal(gate.canRegenerateTasks({ ...full, regenerateAvailable: true }), true, '服务端放行优先于本地全额退款推断')
  assert.equal(gate.canRegenerateTasks(detail({ regenerateAvailable: false, regenerateBlockReason: '服务端阻断原因' })), false, '服务端阻断优先于本地放行')
  assert.equal(gate.canRegenerateTasks(detail({ regenerateAvailable: null })), true, '字段为 null 时回退本地推断')
  assert.equal(gate.canRegenerateTasks(detail({ regenerateAvailable: undefined, refunds: [R('CLOSED')] })), false, '旧后端无字段时本地推断')
  assert.equal(gate.tasksMissingButRefundBlocked(detail({ regenerateAvailable: false, regenerateBlockReason: '服务端阻断原因' })), true)
  assert.equal(gate.tasksMissingButRefundBlocked({ ...full, regenerateAvailable: true }), false)
  assert.equal(gate.regenerateBlockReasonText(detail({ regenerateAvailable: false, regenerateBlockReason: ' 服务端阻断原因 ' })), '服务端阻断原因')
  assert.equal(gate.regenerateBlockReasonText(detail()), null)
  assert.equal(gate.canRegenerateTasks(null), false)
})

test('fulfillment/shipping operable gate follows order status, batch excludes refund rows', () => {
  assert.equal(gate.orderOperable('PAID', 'PAID'), true)
  for (const s of ['REFUNDED', 'CLOSED', 'PAYMENT_REVIEW', 'PENDING_PAYMENT', 'SHIPPED', 'COMPLETED'])
    assert.equal(gate.orderOperable(s, 'PAID'), false, s)
  assert.equal(gate.orderOperable('PAID', 'UNPAID'), false)
  assert.equal(gate.orderOperable('PAID', 'PAID', true), false, 'refund-blocked PAID window')
  assert.equal(gate.orderOperable('PAID', 'PAID', false), true)
  assert.equal(gate.batchShippable({ orderStatus: 'PAID', hasRefund: false, reviewReason: null }), true)
  assert.equal(gate.batchShippable({ orderStatus: 'PAID', hasRefund: true, reviewReason: null }), false)
  assert.equal(gate.batchShippable({ orderStatus: 'REFUNDED', hasRefund: false, reviewReason: null }), false)
  assert.equal(gate.batchShippable({ orderStatus: 'PAID', hasRefund: false, reviewReason: 'x' }), false)
})

test('status labels cover refunded/closed/partial states in Chinese', () => {
  for (const s of ['REFUNDED', 'CLOSED', 'PAYMENT_REVIEW', 'PENDING_PAYMENT', 'COMPLETED', 'PACKED', 'PARTIALLY_SHIPPED', 'PARTIALLY_SIGNED', 'SIGNED', 'UNFULFILLED', 'SHIPPED', 'PAID', 'UNPAID'])
    assert.match(gate.orderStateLabel(s), /[一-鿿]/, s)
  assert.doesNotMatch(gate.orderStateLabel('REFUNDED'), /恢复库存/, '隔离/支付异常退款未必恢复库存，不得过度承诺')
  for (const s of ['SUCCESS', 'PENDING', 'PROCESSING', 'CLOSED', 'FAILED', 'UNKNOWN', 'ABNORMAL', 'CREATING'])
    assert.match(gate.refundStatusLabel(s), /[一-鿿]/, s)
  assert.equal(gate.refundStatusLabel('PENDING'), '待执行')
  assert.match(gate.refundPurposeLabel('AFTERSALE'), /售后/)
  assert.match(gate.refundPurposeLabel('PRICE_DIFF'), /退差/)
  assert.notEqual(gate.refundPurposeLabel('AFTERSALE'), gate.refundPurposeLabel('PRICE_DIFF'))
  assert.equal(gate.refundPurposeLabel(null), '—')
})

test('views wire the gate into buttons and alerts', () => {
  const orders = read('fahuo-admin/src/views/orders/index.vue')
  assert.match(orders, /canRegenerateTasks\(detail\)/)
  assert.match(orders, /tasksMissingButRefundBlocked/)
  assert.match(orders, /regenerateAvailable/, 'Detail 须声明服务端新字段')
  assert.match(orders, /regenerateBlockReasonText\(detail\)/, '阻断提示优先展示服务端原因')
  assert.match(orders, /refundPurposeLabel\(row\.purpose\)/, '退款记录须区分售后/退差用途展示')
  assert.doesNotMatch(orders, /function tasksMissing\(\)/)
  const fulfillment = read('fahuo-admin/src/views/fulfillment/index.vue')
  // 开始拣货/新增包裹/打包/面单申请/确认发货都须受订单可操作状态约束
  assert.ok((fulfillment.match(/orderOperable\(detail\.task\.orderStatus,detail\.task\.paymentStatus,detail\.task\.fulfillmentBlocked\)/g) || []).length >= 5,
    'fulfillment buttons must gate on orderOperable')
  assert.match(fulfillment, /订单状态/)
  const shipping = read('fahuo-admin/src/views/shipping/index.vue')
  assert.match(shipping, /batchShippable/)
  // 申请电子面单须与生成/打包/发货一致地受 fulfillmentBlockReason 禁用
  assert.match(shipping, /申请快递100电子面单[^<]*:disabled="!!detail\.fulfillmentBlockReason"|:disabled="!!detail\.fulfillmentBlockReason"[^>]*>申请快递100电子面单/)
})
