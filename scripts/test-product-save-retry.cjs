// P0-12 商品/规格分步保存失败后安全重试：模拟 API 行为测试
// 运行：node scripts/test-product-save-retry.cjs
// 编排逻辑在 fahuo-admin/src/views/products/productSave.ts（无 Vue/axios 依赖），
// 这里用项目自带 typescript 转译后以模拟 API 驱动，断言请求次数、目标 ID 与最终数据。
const test = require('node:test')
const assert = require('node:assert/strict')
const fs = require('node:fs')
const path = require('node:path')

const repo = path.resolve(__dirname, '..')
const ts = require(path.join(repo, 'fahuo-admin/node_modules/typescript'))
const source = fs.readFileSync(
  path.join(repo, 'fahuo-admin/src/views/products/productSave.ts'),
  'utf8'
)
const { outputText } = ts.transpileModule(source, {
  compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
})
const mod = { exports: {} }
new Function('module', 'exports', 'require', outputText)(mod, mod.exports, require)
const {
  createProductSaveState,
  createSkuSaveState,
  runProductSave,
  runMatrixSave,
  runSkuSave,
  refreshAfterSave,
  isUnknownOutcome,
  mergeRegeneratedMatrixRows,
} = mod.exports

const networkError = () => Object.assign(new Error('timeout of 15000ms exceeded'), {
  isAxiosError: true, code: 'ECONNABORTED', response: undefined,
})
const businessError = (msg) => new Error(msg)

// 模拟服务端：记录每次调用，可按步骤注入失败；create 可模拟“已落库但响应丢失”
function mockApi() {
  const db = { products: new Map(), skus: new Map(), nextProductId: 100, nextSkuId: 1000 }
  const calls = []
  const fail = {} // step -> () => Error | 'apply-then-network'
  const maybeFail = (step, apply) => {
    const f = fail[step]
    if (!f) { apply && apply(); return }
    if (f === 'apply-then-network') { apply && apply(); throw networkError() }
    throw typeof f === 'function' ? f() : f
  }
  const api = {
    async create(payload) {
      calls.push(['create', payload.styleCode])
      let id
      maybeFail('create', () => {
        id = db.nextProductId++
        db.products.set(id, { id, ...payload, basePrice: null, images: [] })
      })
      return id
    },
    async update(id, payload) {
      calls.push(['update', id])
      maybeFail('update', () => Object.assign(db.products.get(id), payload))
    },
    async setProductBasePrice(id, price) {
      calls.push(['setProductBasePrice', id, price])
      maybeFail('productPrice', () => { db.products.get(id).basePrice = price })
    },
    async replaceImages(id, images) {
      calls.push(['replaceImages', id, images.length])
      maybeFail('images', () => { db.products.get(id).images = images })
    },
    async createSku(productId, payload) {
      calls.push(['createSku', productId, payload.skuCode])
      let id
      maybeFail('createSku:' + payload.skuCode, () => {
        id = db.nextSkuId++
        db.skus.set(id, { id, productId, ...payload, basePrice: null })
      })
      return id
    },
    async updateSku(id, payload) {
      calls.push(['updateSku', id])
      maybeFail('updateSku', () => Object.assign(db.skus.get(id), payload))
    },
    async setSkuBasePrice(id, price) {
      calls.push(['setSkuBasePrice', id, price])
      maybeFail('skuPrice:' + id, () => { db.skus.get(id).basePrice = price })
    },
    async list(params) {
      calls.push(['list', params.q])
      maybeFail('list')
      const items = [...db.products.values()].filter(
        (p) => !params.q || p.productName.includes(params.q) || p.styleCode.includes(params.q)
      )
      return { items, total: items.length, page: 1, pageSize: 50 }
    },
    async getSkus(productId) {
      calls.push(['getSkus', productId])
      maybeFail('getSkus')
      return [...db.skus.values()].filter((s) => s.productId === productId)
    },
  }
  const count = (name) => calls.filter((c) => c[0] === name).length
  return { api, db, calls, fail, count }
}

const productInput = (over = {}) => ({
  payload: { productName: '保温杯', styleCode: 'BW-01', categoryId: null, subtitle: '', description: '', detailContent: '', coverImageUrl: '', sortOrder: 0 },
  basePrice: '88.00',
  imageUrls: ['a.jpg'],
  matrixRows: [],
  existingCodes: [],
  canAdjustPrice: true,
  ...over,
})
const row = (skuCode, price = '10.00') => ({
  skuCode, colorName: '黑', sizeName: 'M', price, specificationJson: '{}',
})

test('商品创建后调价失败：记住 ID，重试不重建，只补未完成步骤', async () => {
  const { api, db, fail, count, calls } = mockApi()
  const state = createProductSaveState(null)
  fail.productPrice = () => businessError('价格服务异常')
  const first = await runProductSave(api, state, productInput())
  assert.equal(first.ok, false)
  assert.equal(first.stage, 'price')
  assert.equal(state.productId, 100)
  assert.equal(state.createdInSession, true)
  assert.equal(db.products.get(100).basePrice, null)

  delete fail.productPrice
  const second = await runProductSave(api, state, productInput())
  assert.equal(second.ok, true)
  assert.equal(second.createdInSession, true, '重试成功提示仍应是新建')
  assert.equal(count('create'), 1, '重试不能再次创建商品')
  assert.deepEqual(calls.filter((c) => c[0] === 'update'), [['update', 100]])
  assert.equal(db.products.get(100).basePrice, '88.00')
  assert.equal(db.products.size, 1)
})

test('商品创建后替换图片失败：重试不重建，图片补上', async () => {
  const { api, db, fail, count } = mockApi()
  const state = createProductSaveState(null)
  fail.images = () => businessError('图片保存失败')
  const first = await runProductSave(api, state, productInput())
  assert.equal(first.ok, false)
  assert.equal(first.stage, 'images')
  assert.equal(state.productId, 100)
  assert.equal(db.products.get(100).basePrice, '88.00', '已保存的价格保留')

  delete fail.images
  const second = await runProductSave(api, state, productInput())
  assert.equal(second.ok, true)
  assert.equal(count('create'), 1)
  assert.equal(db.products.get(100).images.length, 1)
})

test('编辑已有商品失败重试：不创建，提示口径为更新', async () => {
  const { api, db, fail, count } = mockApi()
  db.products.set(7, { id: 7, productName: '旧', styleCode: 'BW-01', basePrice: null, images: [] })
  const state = createProductSaveState(7)
  fail.images = () => businessError('x')
  assert.equal((await runProductSave(api, state, productInput())).ok, false)
  delete fail.images
  const second = await runProductSave(api, state, productInput())
  assert.equal(second.ok, true)
  assert.equal(second.createdInSession, false)
  assert.equal(count('create'), 0)
})

test('矩阵 SKU 创建成功但调价失败：保留 SKU ID 与待写价，重试只补价且不被已有编号去重拦住', async () => {
  const { api, db, fail, count, calls } = mockApi()
  db.products.set(100, { id: 100 })
  const rows = [row('BW-01-黑-M'), row('BW-01-白-M'), row('BW-01-红-M')]
  fail['skuPrice:1001'] = () => businessError('调价失败')
  const first = await runMatrixSave(api, 100, rows, [], true)
  assert.equal(first.failed.length, 1)
  assert.equal(first.failed[0].skuCode, 'BW-01-白-M')
  assert.equal(first.failed[0].createdSkuId, 1001, '失败行保留已创建 SKU ID')
  assert.equal(first.failed[0].pendingPrice, '10.00', '失败行保留待写价格')
  assert.equal(first.errors[0].stage, 'price')
  assert.equal(db.skus.size, 3)

  delete fail['skuPrice:1001']
  // 抽屉刷新后已有编号包含刚创建的规格；重试补价不能被去重逻辑拦住
  const existing = [...db.skus.values()].map((s) => s.skuCode)
  const second = await runMatrixSave(api, 100, first.failed, existing, true)
  assert.equal(second.failed.length, 0)
  assert.equal(count('createSku'), 3, '成功行与已创建行都不再创建')
  assert.deepEqual(
    calls.filter((c) => c[0] === 'setSkuBasePrice' && c[1] === 1001).length, 2)
  assert.equal(db.skus.get(1001).basePrice, '10.00')
  assert.equal(db.skus.size, 3, '不产生重复规格')
})

test('矩阵部分失败：创建失败行可继续编辑后重试，成功行不再创建', async () => {
  const { api, db, fail, count } = mockApi()
  db.products.set(100, { id: 100 })
  const rows = [row('A-1'), row('A-2')]
  fail['createSku:A-2'] = () => businessError('规格编号已存在')
  const first = await runMatrixSave(api, 100, rows, [], true)
  assert.equal(first.failed.length, 1)
  assert.equal(first.failed[0].createdSkuId, undefined)
  first.failed[0].skuCode = 'A-2B' // 失败行可继续编辑
  delete fail['createSku:A-2']
  const second = await runMatrixSave(api, 100, first.failed, ['A-1'], true)
  assert.equal(second.failed.length, 0)
  assert.equal(count('createSku'), 3)
  assert.deepEqual([...db.skus.values()].map((s) => s.skuCode).sort(), ['A-1', 'A-2B'])
})

test('商品弹窗内矩阵调价失败：商品不重建，失败规格保留待补价', async () => {
  const { api, db, fail, count } = mockApi()
  const state = createProductSaveState(null)
  const rows = [row('BW-01-黑-M')]
  fail['skuPrice:1000'] = () => businessError('调价失败')
  const first = await runProductSave(api, state, productInput({ matrixRows: rows }))
  assert.equal(first.ok, false)
  assert.equal(first.stage, 'matrix')
  assert.equal(first.failedMatrix[0].createdSkuId, 1000)
  assert.equal(state.productId, 100)

  delete fail['skuPrice:1000']
  const second = await runProductSave(api, state, productInput({ matrixRows: first.failedMatrix, existingCodes: ['BW-01-黑-M'] }))
  assert.equal(second.ok, true)
  assert.equal(count('create'), 1)
  assert.equal(count('createSku'), 1)
  assert.equal(db.skus.get(1000).basePrice, '10.00')
})

test('保存前本地校验：价格格式/矩阵重复编号/空编号在任何请求前拦下', async () => {
  const { api, calls } = mockApi()
  const state = createProductSaveState(null)
  const badPrice = await runProductSave(api, state, productInput({ basePrice: '88.999' }))
  assert.equal(badPrice.ok, false)
  assert.equal(badPrice.stage, 'validate')
  const dup = await runProductSave(api, state, productInput({ matrixRows: [row('X-1'), row('X-1')] }))
  assert.equal(dup.stage, 'validate')
  const empty = await runMatrixSave(api, 100, [row('  ')], [], true)
  assert.equal(empty.failed.length, 1)
  assert.equal(empty.errors[0].stage, 'validate')
  const badMatrixPrice = await runMatrixSave(api, 100, [row('Y-1', 'abc')], [], true)
  assert.equal(badMatrixPrice.errors[0].stage, 'validate')
  assert.equal(calls.length, 0, '本地校验失败时零请求，不产生部分保存')
})

test('无调价权限：商品价、矩阵价、单规格价都不调用调价接口，并明确报告跳过', async () => {
  const { api, db, count } = mockApi()
  const state = createProductSaveState(null)
  const result = await runProductSave(api, state, productInput({
    canAdjustPrice: false, matrixRows: [row('BW-01-黑-M')],
  }))
  assert.equal(result.ok, true)
  assert.equal(count('setProductBasePrice'), 0)
  assert.equal(count('setSkuBasePrice'), 0)
  assert.ok(result.priceSkippedNoPermission >= 1)
  assert.equal(db.products.get(100).basePrice, null)

  const skuState = createSkuSaveState(null)
  const sku = await runSkuSave(api, skuState, {
    productId: 100,
    payload: { skuCode: 'BW-01-白-M', colorName: '白', sizeName: 'M', specificationJson: '{}', imageUrl: '', status: 1, sortOrder: 0 },
    basePrice: '12.00', canAdjustPrice: false,
  })
  assert.equal(sku.ok, true)
  assert.equal(count('setSkuBasePrice'), 0)
})

test('创建请求超时结果未知：先核对服务端，确认后才接续同一商品，不凭同名自动覆盖', async () => {
  const { api, db, fail, count } = mockApi()
  const state = createProductSaveState(null)
  fail.create = 'apply-then-network' // 服务端已落库，响应丢失
  const first = await runProductSave(api, state, productInput())
  assert.equal(first.ok, false)
  assert.equal(first.stage, 'create-unknown')
  assert.equal(state.productId, null)
  assert.equal(state.createUnknown, true)
  assert.equal(db.products.size, 1)

  delete fail.create
  let asked = null
  const second = await runProductSave(api, state, productInput({
    confirmAdopt: async (candidate) => { asked = candidate; return true },
  }))
  assert.equal(asked.id, 100, '核对到候选后须经确认')
  assert.equal(second.ok, true)
  assert.equal(count('create'), 1, '核对确认后不重复创建')
  assert.equal(state.productId, 100)
  assert.equal(db.products.get(100).basePrice, '88.00')
})

test('创建结果未知且用户不确认接续：不创建、不覆盖已有商品', async () => {
  const { api, db, fail, count } = mockApi()
  const state = createProductSaveState(null)
  fail.create = 'apply-then-network'
  await runProductSave(api, state, productInput())
  delete fail.create
  const second = await runProductSave(api, state, productInput({
    confirmAdopt: async () => false,
  }))
  assert.equal(second.ok, false)
  assert.equal(second.stage, 'reconcile')
  assert.equal(count('create'), 1)
  assert.equal(count('update'), 0, '未确认不得覆盖同款号商品')
  assert.equal(db.products.get(100).basePrice, null)
})

test('创建结果未知但服务端确无此商品：核对后允许重新创建', async () => {
  const { api, db, fail, count } = mockApi()
  const state = createProductSaveState(null)
  fail.create = () => networkError() // 未落库
  const first = await runProductSave(api, state, productInput())
  assert.equal(first.stage, 'create-unknown')
  delete fail.create
  const second = await runProductSave(api, state, productInput({
    confirmAdopt: async () => { throw new Error('无候选时不应询问') },
  }))
  assert.equal(second.ok, true)
  assert.equal(count('create'), 2)
  assert.equal(db.products.size, 1)
})

test('创建结果未知且同款号有多件：停下人工核对，不自动选一件覆盖', async () => {
  const { api, db, fail, count } = mockApi()
  db.products.set(1, { id: 1, productName: '保温杯', styleCode: 'BW-01', images: [] })
  db.products.set(2, { id: 2, productName: '保温杯2', styleCode: 'BW-01', images: [] })
  const state = createProductSaveState(null)
  state.createUnknown = true
  const result = await runProductSave(api, state, productInput({
    confirmAdopt: async () => { throw new Error('多候选时不应询问接续') },
  }))
  assert.equal(result.ok, false)
  assert.equal(result.stage, 'reconcile')
  assert.equal(count('create'), 0)
  assert.equal(count('update'), 0)
})

test('单规格创建后调价失败：记住 SKU ID，重试不重建', async () => {
  const { api, db, fail, count } = mockApi()
  db.products.set(100, { id: 100 })
  const state = createSkuSaveState(null)
  const input = {
    productId: 100,
    payload: { skuCode: 'S-1', colorName: '黑', sizeName: 'M', specificationJson: '{}', imageUrl: '', status: 1, sortOrder: 0 },
    basePrice: '9.90', canAdjustPrice: true,
  }
  fail['skuPrice:1000'] = () => businessError('调价失败')
  const first = await runSkuSave(api, state, input)
  assert.equal(first.ok, false)
  assert.equal(first.stage, 'price')
  assert.equal(state.skuId, 1000)
  delete fail['skuPrice:1000']
  const second = await runSkuSave(api, state, input)
  assert.equal(second.ok, true)
  assert.equal(count('createSku'), 1)
  assert.equal(db.skus.get(1000).basePrice, '9.90')
})

test('矩阵创建超时结果未知：重试先查已有规格，确认后接续补价，不重复创建', async () => {
  const { api, db, fail, count, calls } = mockApi()
  db.products.set(100, { id: 100 })
  const rows = [row('U-1')]
  fail['createSku:U-1'] = 'apply-then-network'
  const first = await runMatrixSave(api, 100, rows, [], true)
  assert.equal(first.failed.length, 1)
  assert.equal(first.failed[0].createUnknown, true)
  assert.deepEqual(first.failed[0].createSnapshot, {
    productId: 100, skuCode: 'U-1', colorName: '黑', sizeName: 'M', specificationJson: '{}',
  }, '首次创建请求快照须保留商品、编号与属性')
  assert.equal(db.skus.size, 1)
  delete fail['createSku:U-1']
  let asked = null
  const second = await runMatrixSave(api, 100, first.failed, [], true, {
    confirmAdopt: async (candidate, snapshot) => { asked = { candidate, snapshot }; return true },
  })
  assert.equal(second.failed.length, 0)
  assert.equal(asked.candidate.id, 1000, '唯一且属性一致的候选须展示服务端详情供确认')
  assert.equal(asked.snapshot.skuCode, 'U-1')
  assert.equal(count('createSku'), 1, '核对确认后不重复创建')
  assert.equal(count('getSkus'), 1)
  assert.deepEqual(calls.filter((c) => c[0] === 'setSkuBasePrice'),
    [['setSkuBasePrice', 1000, '10.00']], '只向核实的 ID 补价')
  assert.equal(db.skus.get(1000).basePrice, '10.00')
})

test('列表刷新失败与保存失败分开：刷新失败不抛错、不改变已保存结果', async () => {
  const okRefresh = await refreshAfterSave([async () => true, async () => true])
  assert.equal(okRefresh, true)
  const badRefresh = await refreshAfterSave([
    async () => { throw new Error('列表接口异常') },
    async () => true,
  ])
  assert.equal(badRefresh, false)
  const silentFalse = await refreshAfterSave([async () => false])
  assert.equal(silentFalse, false)
})

test('未知结果判定：无响应/超时/5xx 为未知，业务错误与 4xx 为明确失败', () => {
  assert.equal(isUnknownOutcome(networkError()), true)
  assert.equal(isUnknownOutcome(Object.assign(new Error('x'), { isAxiosError: true, response: { status: 503 } })), true)
  assert.equal(isUnknownOutcome(Object.assign(new Error('x'), { isAxiosError: true, response: { status: 400 } })), false)
  assert.equal(isUnknownOutcome(businessError('款式编号已存在')), false)
})

test('抽屉入口：矩阵创建超时后已有编号含该规格，重试先核实再补价，不被重复编号挡住', async () => {
  const { api, db, fail, count, calls } = mockApi()
  db.products.set(100, { id: 100 })
  const rows = [{ skuCode: 'A', colorName: '黑色', sizeName: 'M', price: '10', specificationJson: '{}' }]
  fail['createSku:A'] = 'apply-then-network' // 服务端已落库，响应超时
  const first = await runMatrixSave(api, 100, rows, [], true)
  assert.equal(first.failed.length, 1)
  assert.equal(first.failed[0].createUnknown, true)
  assert.deepEqual(first.failed[0].createSnapshot, {
    productId: 100, skuCode: 'A', colorName: '黑色', sizeName: 'M', specificationJson: '{}',
  })
  delete fail['createSku:A']
  // 抽屉刷新成功后已有编号包含 A：旧逻辑在此报“编号已存在”且不进核实
  let asked = null
  const second = await runMatrixSave(api, 100, first.failed, ['A'], true, {
    confirmAdopt: async (candidate, snapshot) => { asked = { candidate, snapshot }; return true },
  })
  assert.equal(second.failed.length, 0, JSON.stringify(second.errors.map((e) => e.message)))
  assert.equal(count('getSkus'), 1, '已有编号校验前须先核实结果未知行')
  assert.equal(asked.candidate.id, 1000)
  assert.equal(asked.candidate.colorName, '黑色')
  assert.equal(asked.candidate.sizeName, 'M')
  assert.equal(count('createSku'), 1, '不重复创建')
  assert.deepEqual(calls.filter((c) => c[0] === 'setSkuBasePrice'),
    [['setSkuBasePrice', 1000, '10']], '确认后仅向核实的 ID 补价')
  assert.equal(db.skus.size, 1)
  assert.equal(db.skus.get(1000).basePrice, '10')
})

test('商品弹窗入口：同编号但属性冲突的服务端规格不认领、不写价、不重复创建', async () => {
  const { api, db, fail, count } = mockApi()
  // 服务端已有同编号 A、白色 XL（可能是其他操作创建），弹窗旧列表 existingCodes=[]
  db.skus.set(987, {
    id: 987, productId: 100, skuCode: 'A', colorName: '白色', sizeName: 'XL',
    specificationJson: '{}', basePrice: '55.00',
  })
  const state = createProductSaveState(null)
  const rows = [{ skuCode: 'A', colorName: '黑色', sizeName: 'M', price: '10', specificationJson: '{}' }]
  fail['createSku:A'] = () => networkError() // 本次创建未落库但结果未知
  const first = await runProductSave(api, state, productInput({ matrixRows: rows }))
  assert.equal(first.ok, false)
  assert.equal(first.stage, 'matrix')
  assert.equal(first.failedMatrix[0].createUnknown, true)
  assert.equal(state.productId, 100)
  delete fail['createSku:A']
  let confirmCalls = 0
  const second = await runProductSave(api, state, productInput({
    matrixRows: first.failedMatrix,
    existingCodes: [],
    confirmAdoptMatrixSku: async () => { confirmCalls++; return true },
  }))
  assert.equal(second.ok, false)
  assert.equal(second.stage, 'matrix')
  assert.match(second.matrixErrors[0].message, /属性不一致/)
  assert.equal(confirmCalls, 0, '属性冲突时不应询问认领')
  assert.equal(count('createSku'), 1, '不重复创建')
  assert.equal(count('setSkuBasePrice'), 0, '不得给其他规格写价')
  assert.equal(db.skus.get(987).basePrice, '55.00', '他人规格价格未被改动')
  assert.equal(second.failedMatrix[0].createUnknown, true, '失败行保留待核实状态')
  assert.equal(second.failedMatrix[0].createdSkuId, undefined)
})

test('商品弹窗入口：创建超时后唯一属性一致候选经确认补价，商品与规格都不重建', async () => {
  const { api, db, fail, count, calls } = mockApi()
  const state = createProductSaveState(null)
  const rows = [{ skuCode: 'A', colorName: '黑色', sizeName: 'M', price: '10.00', specificationJson: '{}' }]
  fail['createSku:A'] = 'apply-then-network'
  const first = await runProductSave(api, state, productInput({ matrixRows: rows }))
  assert.equal(first.ok, false)
  assert.equal(first.failedMatrix[0].createUnknown, true)
  delete fail['createSku:A']
  let asked = null
  const second = await runProductSave(api, state, productInput({
    matrixRows: first.failedMatrix,
    existingCodes: ['A'],
    confirmAdoptMatrixSku: async (candidate, snapshot) => { asked = { candidate, snapshot }; return true },
  }))
  assert.equal(second.ok, true, JSON.stringify(second.matrixErrors))
  assert.equal(asked.candidate.id, 1000)
  assert.equal(asked.snapshot.productId, 100)
  assert.equal(count('create'), 1)
  assert.equal(count('createSku'), 1)
  assert.equal(count('getSkus'), 1)
  assert.deepEqual(calls.filter((c) => c[0] === 'setSkuBasePrice'),
    [['setSkuBasePrice', 1000, '10.00']])
  assert.equal(db.skus.get(1000).basePrice, '10.00')
})

test('创建结果未知多候选：不询问、不写价、不重复创建', async () => {
  const { api, db, fail, count } = mockApi()
  db.products.set(100, { id: 100 })
  const rows = [row('A')]
  fail['createSku:A'] = () => networkError()
  const first = await runMatrixSave(api, 100, rows, [], true)
  assert.equal(first.failed[0].createUnknown, true)
  delete fail['createSku:A']
  for (const id of [901, 902]) {
    db.skus.set(id, {
      id, productId: 100, skuCode: 'A', colorName: '黑', sizeName: 'M',
      specificationJson: '{}', basePrice: null,
    })
  }
  let confirmCalls = 0
  const second = await runMatrixSave(api, 100, first.failed, ['A'], true, {
    confirmAdopt: async () => { confirmCalls++; return true },
  })
  assert.equal(second.failed.length, 1)
  assert.equal(second.errors[0].stage, 'reconcile')
  assert.match(second.errors[0].message, /多条同编号/)
  assert.equal(confirmCalls, 0)
  assert.equal(count('createSku'), 1)
  assert.equal(count('setSkuBasePrice'), 0)
  assert.equal(second.failed[0].createUnknown, true)
})

test('创建结果未知用户取消确认：不写价不重建，再次保存可重新核实补价', async () => {
  const { api, db, fail, count, calls } = mockApi()
  db.products.set(100, { id: 100 })
  fail['createSku:A'] = 'apply-then-network'
  const first = await runMatrixSave(api, 100, [row('A')], [], true)
  delete fail['createSku:A']
  const cancelled = await runMatrixSave(api, 100, first.failed, ['A'], true, {
    confirmAdopt: async () => false,
  })
  assert.equal(cancelled.failed.length, 1)
  assert.equal(cancelled.errors[0].stage, 'reconcile')
  assert.equal(count('createSku'), 1, '取消后不重复创建')
  assert.equal(count('setSkuBasePrice'), 0, '取消后不写价')
  assert.equal(cancelled.failed[0].createUnknown, true)
  assert.equal(cancelled.failed[0].createdSkuId, undefined)
  const retried = await runMatrixSave(api, 100, cancelled.failed, ['A'], true, {
    confirmAdopt: async () => true,
  })
  assert.equal(retried.failed.length, 0)
  assert.equal(count('getSkus'), 2, '每次重试都重新核实')
  assert.deepEqual(calls.filter((c) => c[0] === 'setSkuBasePrice'),
    [['setSkuBasePrice', 1000, '10.00']])
  assert.equal(db.skus.size, 1)
})

test('创建结果未知查询失败：不写价不重建，查询恢复后核实补价', async () => {
  const { api, db, fail, count } = mockApi()
  db.products.set(100, { id: 100 })
  fail['createSku:A'] = 'apply-then-network'
  const first = await runMatrixSave(api, 100, [row('A')], [], true)
  delete fail['createSku:A']
  fail.getSkus = () => businessError('规格列表接口异常')
  let confirmCalls = 0
  const second = await runMatrixSave(api, 100, first.failed, ['A'], true, {
    confirmAdopt: async () => { confirmCalls++; return true },
  })
  assert.equal(second.failed.length, 1)
  assert.equal(second.errors[0].stage, 'reconcile')
  assert.equal(confirmCalls, 0)
  assert.equal(count('createSku'), 1)
  assert.equal(count('setSkuBasePrice'), 0)
  assert.equal(second.failed[0].createUnknown, true)
  delete fail.getSkus
  const third = await runMatrixSave(api, 100, second.failed, ['A'], true, {
    confirmAdopt: async () => true,
  })
  assert.equal(third.failed.length, 0)
  assert.equal(db.skus.get(1000).basePrice, '10.00')
})

test('创建结果未知且无确认回调：默认不认领', async () => {
  const { api, db, fail, count } = mockApi()
  db.products.set(100, { id: 100 })
  fail['createSku:A'] = 'apply-then-network'
  const first = await runMatrixSave(api, 100, [row('A')], [], true)
  delete fail['createSku:A']
  const second = await runMatrixSave(api, 100, first.failed, ['A'], true)
  assert.equal(second.failed.length, 1)
  assert.equal(count('setSkuBasePrice'), 0)
  assert.equal(count('createSku'), 1)
  assert.equal(db.skus.get(1000).basePrice, null)
})

test('待补价行改编号：保存层停止写价，零新请求；改回原编号后可补价', async () => {
  const { api, db, fail, count, calls } = mockApi()
  db.products.set(100, { id: 100 })
  const rows = [{ skuCode: 'A', colorName: '黑', sizeName: 'M', price: '10.00', specificationJson: '{}' }]
  fail['skuPrice:1000'] = () => businessError('调价失败')
  const first = await runMatrixSave(api, 100, rows, [], true)
  assert.equal(first.failed[0].createdSkuId, 1000)
  assert.equal(first.failed[0].pendingPrice, '10.00')
  delete fail['skuPrice:1000']
  // 复审复现：编号改成 B、价格改成 66，已有编号含 A、B
  first.failed[0].skuCode = 'B'
  first.failed[0].price = '66.00'
  const callsBefore = calls.length
  const second = await runMatrixSave(api, 100, first.failed, ['A', 'B'], true)
  assert.equal(second.failed.length, 1)
  assert.equal(second.errors[0].stage, 'validate')
  assert.match(second.errors[0].message, /已被改动/)
  assert.equal(calls.length, callsBefore, '编号被改时零新请求')
  assert.equal(count('setSkuBasePrice'), 1, '只有首次失败的那次调价')
  assert.equal(db.skus.get(1000).basePrice, null, 'A 的价格未被写成 66')
  first.failed[0].skuCode = 'A'
  const third = await runMatrixSave(api, 100, first.failed, ['A', 'B'], true)
  assert.equal(third.failed.length, 0)
  assert.deepEqual(calls.filter((c) => c[0] === 'setSkuBasePrice').at(-1),
    ['setSkuBasePrice', 1000, '66.00'])
  assert.equal(db.skus.get(1000).basePrice, '66.00')
})

test('待补价行只改价格：正常向原 ID 补价', async () => {
  const { api, db, fail, count, calls } = mockApi()
  db.products.set(100, { id: 100 })
  fail['skuPrice:1000'] = () => businessError('调价失败')
  const first = await runMatrixSave(api, 100, [row('A')], [], true)
  delete fail['skuPrice:1000']
  first.failed[0].price = '66.00'
  const second = await runMatrixSave(api, 100, first.failed, ['A'], true)
  assert.equal(second.failed.length, 0)
  assert.equal(count('createSku'), 1)
  assert.deepEqual(calls.filter((c) => c[0] === 'setSkuBasePrice'),
    [['setSkuBasePrice', 1000, '10.00'], ['setSkuBasePrice', 1000, '66.00']])
  assert.equal(db.skus.get(1000).basePrice, '66.00')
})

test('待补价/结果未知行改颜色或尺码：同样停止保存', async () => {
  const { api, db, fail, calls } = mockApi()
  db.products.set(100, { id: 100 })
  fail['skuPrice:1000'] = () => businessError('调价失败')
  const first = await runMatrixSave(api, 100, [row('A')], [], true)
  delete fail['skuPrice:1000']
  first.failed[0].colorName = '白'
  const callsBefore = calls.length
  const second = await runMatrixSave(api, 100, first.failed, ['A'], true)
  assert.equal(second.failed.length, 1)
  assert.match(second.errors[0].message, /已被改动/)
  assert.equal(calls.length, callsBefore)
  assert.equal(db.skus.get(1000).basePrice, null)
})

test('无快照或快照商品不一致的锁定行：无法核实身份，零请求停止', async () => {
  const { api, calls } = mockApi()
  const unknownNoSnapshot = [{ ...row('A'), createUnknown: true }]
  const r1 = await runMatrixSave(api, 100, unknownNoSnapshot, [], true, {
    confirmAdopt: async () => true,
  })
  assert.equal(r1.failed.length, 1)
  assert.match(r1.errors[0].message, /缺少首次创建快照/)
  const createdNoSnapshot = [{ ...row('A'), createdSkuId: 123, pendingPrice: '10.00' }]
  const r2 = await runMatrixSave(api, 100, createdNoSnapshot, ['A'], true)
  assert.equal(r2.failed.length, 1)
  assert.match(r2.errors[0].message, /缺少首次创建快照/)
  const otherProduct = [{
    ...row('A'), createUnknown: true,
    createSnapshot: { productId: 999, skuCode: 'A', colorName: '黑', sizeName: 'M', specificationJson: '{}' },
  }]
  const r3 = await runMatrixSave(api, 100, otherProduct, [], true, {
    confirmAdopt: async () => true,
  })
  assert.equal(r3.failed.length, 1)
  assert.match(r3.errors[0].message, /属于其他商品/)
  assert.equal(calls.length, 0, '身份无法核实时不发任何请求')
})

test('重新生成矩阵组合：保留待补价与结果未知行，同编号新组合跳过', () => {
  const pendingPrice = {
    ...row('A'), createdSkuId: 1000, pendingPrice: '10.00',
    createSnapshot: { productId: 100, skuCode: 'A', colorName: '黑', sizeName: 'M', specificationJson: '{}' },
  }
  const unknown = {
    ...row('B'), createUnknown: true,
    createSnapshot: { productId: 100, skuCode: 'B', colorName: '黑', sizeName: 'M', specificationJson: '{}' },
  }
  const plain = row('C')
  const generated = [row('A'), row('B'), row('D'), row('E')]
  const merged = mergeRegeneratedMatrixRows([pendingPrice, unknown, plain], generated)
  assert.deepEqual(merged.rows.map((r) => r.skuCode), ['A', 'B', 'D', 'E'])
  assert.equal(merged.rows[0], pendingPrice, '待补价行原对象保留（含 ID 与待写价）')
  assert.equal(merged.rows[1], unknown, '结果未知行原对象保留（含快照）')
  assert.equal(merged.preserved, 2)
  assert.equal(merged.skippedDuplicates, 2)
  const fresh = mergeRegeneratedMatrixRows([plain], generated)
  assert.deepEqual(fresh.rows.map((r) => r.skuCode), ['A', 'B', 'D', 'E'])
  assert.equal(fresh.preserved, 0)
})

test('Vue 接线：防双击在校验前上锁，关闭/新建/切换隔离旧状态，刷新失败单独提示', () => {
  const page = fs.readFileSync(path.join(repo, 'fahuo-admin/src/views/products/index.vue'), 'utf8')
  const fn = (name) => {
    const start = page.indexOf(`async function ${name}`)
    assert.ok(start >= 0, name)
    return page.slice(start, start + 4000)
  }
  const save = fn('saveProduct')
  assert.ok(save.indexOf('productSaving.value = true') < save.indexOf('validate()'),
    '保存锁须在异步校验前同步上锁，双击不能穿过校验窗口')
  const sku = fn('saveSku')
  assert.ok(sku.indexOf('skuSaving.value = true') < sku.indexOf('validate()'))
  // 新建/编辑打开时重置保存状态与锁，旧异步结果写不回新弹窗
  assert.match(page, /productSaveState = createProductSaveState\(null\)/)
  assert.match(page, /productSaveState = createProductSaveState\(productId\)/)
  assert.match(page, /skuSaveState = createSkuSaveState\(null\)/)
  // 保存成功后刷新失败单独提示，不冒充保存失败
  assert.match(page, /已保存，但列表刷新失败/)
  assert.match(page, /refreshAfterSave/)
  // 创建未知须经确认才接续
  assert.match(page, /confirmAdopt/)
  assert.match(page, /ElMessageBox\.confirm/)
  // 矩阵创建未知两入口（商品弹窗/抽屉）都接核实确认，展示服务端规格详情
  assert.match(page, /confirmAdoptMatrixSku: confirmAdoptMatrixSku\(current\)/)
  assert.match(page, /\{ confirmAdopt: confirmAdoptMatrixSku\(current\) \}/)
  assert.match(page, /核对规格创建结果/)
  assert.match(page, /当前基础价/)
  // 抽屉打开矩阵弹窗不静默清空待处理行
  assert.match(page, /function openDrawerMatrix/)
  assert.match(page, /@click="openDrawerMatrix"/)
  assert.doesNotMatch(page, /drawerMatrixRows = \[\]; matrixDialogVisible = true/)
  // SkuMatrix：锁定身份字段只放行改价，重新生成保留待处理行，待处理行不可删
  const matrix = fs.readFileSync(
    path.join(repo, 'fahuo-admin/src/components/SkuMatrix.vue'), 'utf8')
  assert.match(matrix, /:disabled="isIdentityLockedMatrixRow\(row\)"/)
  assert.match(matrix, /mergeRegeneratedMatrixRows\(rows\.value, generated\)/)
  assert.match(matrix, /编号已锁定，可改价格/)
  assert.match(matrix, /createSnapshot/)
})
