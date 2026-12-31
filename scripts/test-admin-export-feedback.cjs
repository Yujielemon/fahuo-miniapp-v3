// Issue #99 C 组：导出统计反馈与自审按钮判定（R05/R07/R08）。
// 行为部分直接 import 管理端共享判定模块（Node 类型剥离）；
// 契约部分断言页面/API/后端确实把判定与统计头接上，避免只写模块不接线。
const test = require('node:test')
const assert = require('node:assert/strict')
const fs = require('node:fs')
const path = require('node:path')
const { pathToFileURL } = require('node:url')
const repo = path.resolve(__dirname, '..')
const read = (p) => fs.readFileSync(path.join(repo, p), 'utf8')

let fb
test.before(async () => {
  fb = await import(pathToFileURL(path.join(repo, 'fahuo-admin/src/utils/exportFeedback.ts')).href)
})

test('mixed export: real exported/skipped counts, reasons, not truncated', () => {
  const f = fb.parseExportFeedback({
    'x-export-batch-no': 'EXP202612310001',
    'x-export-order-count': '3',
    'x-export-skipped-count': '2',
    'x-export-skipped': '11:ALREADY_EXPORTED,12:ALREADY_SHIPPED',
    'x-export-skipped-truncated': '0',
  })
  assert.equal(f.batchNo, 'EXP202612310001')
  assert.equal(f.orderCount, 3)
  assert.equal(f.skippedCount, 2)
  assert.deepEqual(f.skipped, [
    { orderId: 11, code: 'ALREADY_EXPORTED' },
    { orderId: 12, code: 'ALREADY_SHIPPED' },
  ])
  assert.deepEqual(f.reasonCounts, { ALREADY_EXPORTED: 1, ALREADY_SHIPPED: 1 })
  assert.equal(f.truncated, false)
  const msg = fb.exportFeedbackMessage(f)
  assert.match(msg, /实际导出 3 单/)
  assert.match(msg, /锁后跳过 2 单/)
  assert.match(msg, /已导出（未勾选重新导出）×1/)
  assert.match(msg, /预先排除，不计入上述跳过数/)
})

test('no skipped orders: explicit zero only when backend says zero', () => {
  const f = fb.parseExportFeedback({
    'x-export-order-count': '5', 'x-export-skipped-count': '0',
    'x-export-skipped-truncated': '0',
  })
  assert.equal(f.skippedCount, 0)
  assert.equal(f.truncated, false)
  assert.match(fb.exportFeedbackMessage(f), /锁后跳过 0 单/)
})

test('missing stats are unknown, never reported as zero', () => {
  const f = fb.parseExportFeedback({})
  assert.equal(f.orderCount, null)
  assert.equal(f.skippedCount, null)
  assert.equal(f.truncated, null)
  const msg = fb.exportFeedbackMessage(f)
  assert.match(msg, /实际导出数未知/)
  assert.match(msg, /锁后跳过数未知/)
  assert.doesNotMatch(msg, /导出 0 单|跳过 0 单/)
  // 不可解析的统计同样未知
  const g = fb.parseExportFeedback({ 'x-export-order-count': 'NaN', 'x-export-skipped-count': '-1' })
  assert.equal(g.orderCount, null)
  assert.equal(g.skippedCount, null)
})

test('truncated skipped detail: exact total and per-reason counts kept', () => {
  const f = fb.parseExportFeedback({
    'x-export-order-count': '1',
    'x-export-skipped-count': '999',
    'x-export-skipped': 'total=999;ALREADY_SHIPPED=900,ALREADY_EXPORTED=99;truncated=1;items=1:ALREADY_SHIPPED,2:ALREADY_SHIPPED',
    'x-export-skipped-truncated': '1',
  })
  assert.equal(f.skippedCount, 999)
  assert.deepEqual(f.reasonCounts, { ALREADY_SHIPPED: 900, ALREADY_EXPORTED: 99 })
  assert.equal(f.skipped.length, 2)
  assert.equal(f.truncated, true)
  const msg = fb.exportFeedbackMessage(f)
  assert.match(msg, /锁后跳过 999 单/)
  assert.match(msg, /订单已发货×900/)
  assert.match(msg, /跳过明细已截断，仅能看到总数与分原因计数汇总和前部部分明细/)
})

test('skipped count without detail header is incomplete, not zero-reason', () => {
  const f = fb.parseExportFeedback({ 'x-export-order-count': '1', 'x-export-skipped-count': '4' })
  assert.equal(f.skippedCount, 4)
  assert.equal(f.truncated, true)
  assert.match(fb.exportFeedbackMessage(f), /原因明细未返回/)
})

test('reexport wording keeps same stats semantics', () => {
  const f = fb.parseExportFeedback({ 'x-export-order-count': '2', 'x-export-skipped-count': '0' })
  assert.match(fb.exportFeedbackMessage(f, true), /重新导出完成：实际导出 2 单/)
})

test('truncated copy: operation log is also length-limited, summary and partial detail only', () => {
  const f = fb.parseExportFeedback({
    'x-export-order-count': '1',
    'x-export-skipped-count': '999',
    'x-export-skipped': 'total=999;ALREADY_SHIPPED=999;truncated=1;items=1:ALREADY_SHIPPED',
    'x-export-skipped-truncated': '1',
  })
  const msg = fb.exportFeedbackMessage(f)
  assert.match(msg, /操作日志同样限长，也只能看到汇总与部分明细，看不到完整名单/)
  assert.doesNotMatch(msg, /完整原因见操作日志/)
  const page = read('fahuo-admin/src/views/order-export/index.vue')
  assert.match(page, /操作日志同样限长，也只能看到汇总与部分明细，看不到完整名单/)
  assert.doesNotMatch(page, /完整原因见操作日志/)
  const util = read('fahuo-admin/src/utils/exportFeedback.ts')
  assert.doesNotMatch(util, /完整原因见操作日志/)
})

test('reexport copy: already-exported orders can be selected, not all pre-excluded', () => {
  const f = fb.parseExportFeedback({ 'x-export-order-count': '2', 'x-export-skipped-count': '0' })
  const reMsg = fb.exportFeedbackMessage(f, true)
  assert.match(reMsg, /已导出订单可以入选候选/)
  assert.doesNotMatch(reMsg, /不合格、已导出或不在日期内的订单在候选阶段已被预先排除/)
  const msg = fb.exportFeedbackMessage(f)
  assert.match(msg, /不合格、已导出或不在日期内的订单在候选阶段已被预先排除，不计入上述跳过数/)
})

test('self-review: finance voucher has no role exception', () => {
  assert.equal(fb.canReviewFinanceVoucher({ staffId: 7, roles: ['SUPER_ADMIN'] }, 7), false)
  assert.equal(fb.canReviewFinanceVoucher({ staffId: 8, roles: [] }, 7), true)
  assert.equal(fb.canReviewFinanceVoucher(null, 7), false)
})

test('self-review: inventory/stocktake keeps SUPER_ADMIN exception only', () => {
  assert.equal(fb.canReviewInventoryOperation({ staffId: 7, roles: ['WAREHOUSE_MANAGER'] }, 7), false)
  assert.equal(fb.canReviewInventoryOperation({ staffId: 7, roles: ['SUPER_ADMIN'] }, 7), true)
  assert.equal(fb.canReviewInventoryOperation({ staffId: 8, roles: [] }, 7), true)
  assert.equal(fb.canReviewInventoryOperation(null, 7), false)
})

test('self-review: aftersale finance approver must differ from reviewer and inspector', () => {
  assert.equal(fb.canApproveAftersaleFinance({ staffId: 7, roles: ['SUPER_ADMIN'] }, 7, 9), false)
  assert.equal(fb.canApproveAftersaleFinance({ staffId: 9, roles: [] }, 7, 9), false)
  assert.equal(fb.canApproveAftersaleFinance({ staffId: 10, roles: [] }, 7, 9), true)
  assert.equal(fb.canApproveAftersaleFinance({ staffId: 10, roles: [] }, 7, null), true)
  assert.equal(fb.canApproveAftersaleFinance(null, 7, 9), false)
})

test('wiring: export API returns parsed feedback and page displays it', () => {
  const api = read('fahuo-admin/src/api/share.ts')
  assert.match(api, /parseExportFeedback\(response\.headers/)
  assert.match(api, /Promise<ExportFeedback>/)
  const page = read('fahuo-admin/src/views/order-export/index.vue')
  assert.match(page, /exportFeedbackMessage\(result, form\.reexport\)/)
  assert.match(page, /exportResult/)
  assert.doesNotMatch(page, /ElMessage\.success\('导出完成，文件已下载'\)/)
})

test('wiring: backend sends explicit truncated header, file/eligibility untouched', () => {
  const controller = read('fahuo-backend/fahuo-app/src/main/java/com/jiejie/fahuo/app/web/AdminOrderExportController.java')
  assert.match(controller, /X-Export-Skipped-Truncated/)
  assert.match(controller, /X-Export-Order-Count/)
  assert.match(controller, /X-Export-Skipped-Count/)
})

test('wiring: self-review buttons gated on all three pages with explanation', () => {
  const finance = read('fahuo-admin/src/views/finance-center/index.vue')
  assert.match(finance, /canReviewFinanceVoucher\(auth\.user, row\.createdBy\)/)
  assert.match(finance, /本人提交，须他人复核/)
  const warehouse = read('fahuo-admin/src/views/warehouse/index.vue')
  assert.match(warehouse, /canReviewInventoryOperation\(auth\.user, row\.submitterId\)/)
  assert.match(warehouse, /本人提交，须他人复核/)
  const aftersale = read('fahuo-admin/src/views/aftersale-cases/index.vue')
  assert.match(aftersale, /canApproveAftersaleFinance\(auth\.user, detail\.reviewedBy, detail\.inspectedBy\)/)
  assert.match(aftersale, /资金审批须独立于商家审核与退货验收/)
})
