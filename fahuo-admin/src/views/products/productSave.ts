import type {
  ProductListItem,
  ProductSavePayload,
  ProductSku,
  SkuSavePayload,
} from '../../api/products'
import type {
  MatrixCreateSnapshot,
  MatrixRow,
} from '../../components/SkuMatrix.vue'

// P0-12：商品/规格分步保存（建商品 → 调价 → 图片 → 矩阵规格；建规格 → 调价）
// 失败后可安全重试的编排逻辑。无 Vue/axios 依赖，API 由调用方注入，
// 便于用模拟 API 做行为测试（scripts/test-product-save-retry.cjs）。
//
// 核心约定：
// - 创建成功拿到 ID 后立即写回 state，后续步骤失败重试走更新，不重复创建；
//   state 由弹窗会话持有，关闭/新建/切换时换新对象，旧异步只写旧对象。
// - 矩阵行创建成功但调价失败时，行上保留 createdSkuId 与 pendingPrice，
//   重试只补价；已有规格编号去重不拦已创建行补价。
// - 创建请求结果未知（超时/断网/5xx，服务端可能已落库）时不盲目重建：
//   先查服务端，候选须经用户确认才接续，禁止凭同名/同款号直接覆盖。
// - 矩阵行发出创建请求前先记首次请求快照（商品/编号/颜色/尺码/扩展信息）：
//   结果未知行在已有编号校验前单独核实，候选须编号与全部属性一致且唯一、
//   经用户看过服务端详情确认后才绑定 ID 补价；属性冲突、多候选、取消、
//   查询失败一律不写价、不重复创建。已创建待补价行同样以快照绑定 ID，
//   编号/属性被改则停止写价（界面同时锁定身份字段、只放行改价）。
// - 本地可确认的字段（价格格式、矩阵编号重复/为空、规格 JSON）在任何
//   请求发出前校验，避免因本地错误产生部分保存。
// - 无调价权限时绝不调用调价接口，跳过的价格以计数报告给界面提示。

export interface ProductSaveApi {
  create(payload: ProductSavePayload): Promise<number>
  update(id: number, payload: ProductSavePayload): Promise<void>
  setProductBasePrice(id: number, basePrice: string | null): Promise<void>
  replaceImages(
    id: number,
    images: Array<{ imageUrl: string; sortOrder: number }>
  ): Promise<void>
  createSku(productId: number, payload: SkuSavePayload): Promise<number>
  updateSku(skuId: number, payload: SkuSavePayload): Promise<void>
  setSkuBasePrice(skuId: number, basePrice: string | null): Promise<void>
  list(params: {
    q?: string
    page: number
    pageSize: number
  }): Promise<{ items: ProductListItem[]; total: number }>
  getSkus(productId: number): Promise<ProductSku[]>
}

export interface ProductSaveState {
  productId: number | null
  /** 本次会话是新建（哪怕重试时已走更新路径，成功提示仍按新建） */
  createdInSession: boolean
  /** 创建请求结果未知，重试前必须先核对服务端 */
  createUnknown: boolean
}

export interface SkuSaveState {
  skuId: number | null
  createdInSession: boolean
  createUnknown: boolean
}

export function createProductSaveState(productId: number | null): ProductSaveState {
  return { productId, createdInSession: false, createUnknown: false }
}

export function createSkuSaveState(skuId: number | null): SkuSaveState {
  return { skuId, createdInSession: false, createUnknown: false }
}

export type SaveStage =
  | 'validate'
  | 'reconcile'
  | 'create'
  | 'create-unknown'
  | 'update'
  | 'price'
  | 'images'
  | 'matrix'

export interface ProductSaveResult {
  ok: boolean
  stage?: SaveStage
  error?: unknown
  errors?: string[]
  productId: number | null
  createdInSession: boolean
  failedMatrix: MatrixRow[]
  matrixErrors: MatrixRowError[]
  /** 无调价权限被跳过的价格数（商品价 + 矩阵价） */
  priceSkippedNoPermission: number
}

export interface MatrixRowError {
  row: MatrixRow
  stage: 'validate' | 'create' | 'create-unknown' | 'price' | 'reconcile'
  error?: unknown
  message: string
}

export interface MatrixSaveResult {
  failed: MatrixRow[]
  errors: MatrixRowError[]
  created: number
  priced: number
  priceSkippedNoPermission: number
}

const PRICE_PATTERN = /^\d+(\.\d{1,2})?$/

export function isValidPrice(value: string): boolean {
  const trimmed = value.trim()
  return trimmed === '' || PRICE_PATTERN.test(trimmed)
}

/** 创建类请求失败时结果是否未知：无响应（超时/断网）或 5xx 时服务端可能已落库 */
export function isUnknownOutcome(error: unknown): boolean {
  if (!error || typeof error !== 'object') return false
  const err = error as {
    isAxiosError?: boolean
    code?: string
    response?: { status?: number }
  }
  if (err.code === 'ECONNABORTED' || err.code === 'ERR_NETWORK' || err.code === 'ETIMEDOUT') {
    return true
  }
  if (err.isAxiosError) {
    if (!err.response) return true
    return (err.response.status ?? 0) >= 500
  }
  return false
}

function errorMessage(error: unknown): string {
  return error instanceof Error ? error.message : String(error)
}

/** 已创建待补价或创建结果未知的行：身份已绑定服务端（或待核实），编号/属性锁定 */
export function isIdentityLockedMatrixRow(row: MatrixRow): boolean {
  return row.createdSkuId !== undefined || !!row.createUnknown
}

/**
 * 重新生成矩阵组合时合并待处理行：已创建待补价/创建结果未知的行保留在最前，
 * 与它们同编号的新组合跳过，避免静默丢弃待处理行后重复创建或漏补价。
 */
export function mergeRegeneratedMatrixRows(
  current: MatrixRow[],
  generated: MatrixRow[]
): { rows: MatrixRow[]; preserved: number; skippedDuplicates: number } {
  const pending = current.filter(isIdentityLockedMatrixRow)
  const pendingCodes = new Set(pending.map((row) => row.skuCode.trim()))
  const fresh = generated.filter((row) => !pendingCodes.has(row.skuCode.trim()))
  return {
    rows: [...pending, ...fresh],
    preserved: pending.length,
    skippedDuplicates: generated.length - fresh.length,
  }
}

function canonicalJson(value: string): string | null {
  try {
    const sort = (input: unknown): unknown => {
      if (Array.isArray(input)) return input.map(sort)
      if (input && typeof input === 'object') {
        return Object.fromEntries(
          Object.entries(input as Record<string, unknown>)
            .sort(([a], [b]) => a.localeCompare(b))
            .map(([key, item]) => [key, sort(item)])
        )
      }
      return input
    }
    return JSON.stringify(sort(JSON.parse(value || '{}')))
  } catch {
    return null
  }
}

function specificationMatches(a: string, b: string): boolean {
  const left = canonicalJson(a)
  const right = canonicalJson(b)
  return left !== null && right !== null ? left === right : a === b
}

/**
 * 身份锁定行与首次创建快照是否一致。不一致返回停止原因：
 * 无快照无法证明 ID/待核实记录属于本行，编号/属性被改则显示与写价目标不一致，
 * 快照商品与当前商品不一致则行来自别的商品会话——三种情况都不写价、不创建。
 * productId 传 undefined 表示调用方尚不知道商品（跳过商品核对），
 * 传 null 表示商品尚未创建，此时带快照的行必然不属于本会话。
 */
export function matrixRowIdentityError(
  row: MatrixRow,
  productId?: number | null
): string | null {
  if (!isIdentityLockedMatrixRow(row)) return null
  const snapshot = row.createSnapshot
  if (!snapshot) {
    return `规格 ${row.skuCode.trim()} 缺少首次创建快照，无法核实它与服务端记录的对应关系，已停止保存，请刷新规格列表后人工核对`
  }
  if (productId !== undefined && snapshot.productId !== productId) {
    return `规格 ${snapshot.skuCode} 的首次创建属于其他商品（ID ${snapshot.productId}），与当前商品不一致，已停止保存`
  }
  const changed =
    row.skuCode.trim() !== snapshot.skuCode ||
    row.colorName.trim() !== snapshot.colorName ||
    row.sizeName.trim().toUpperCase() !== snapshot.sizeName ||
    !specificationMatches(row.specificationJson || '{}', snapshot.specificationJson)
  if (changed) {
    return (
      `规格 ${snapshot.skuCode} 已创建或创建结果待核对，编号/颜色/尺码已被改动` +
      `（当前显示 ${row.skuCode.trim() || '空'}），已停止写价和创建，请改回原编号和属性后重试（价格可以改）`
    )
  }
  return null
}

/** 服务端候选与首次创建快照是否全部属性一致（仅同编号不够认领） */
function candidateMatchesSnapshot(
  candidate: ProductSku,
  snapshot: MatrixCreateSnapshot
): boolean {
  return (
    candidate.skuCode === snapshot.skuCode &&
    (candidate.colorName || '').trim() === snapshot.colorName &&
    (candidate.sizeName || '').trim().toUpperCase() === snapshot.sizeName &&
    specificationMatches(candidate.specificationJson || '{}', snapshot.specificationJson)
  )
}

function describeSkuAttributes(
  skuCode: string,
  colorName: string,
  sizeName: string
): string {
  return `${skuCode}（${[colorName, sizeName].filter(Boolean).join(' / ') || '无颜色尺码'}）`
}

/**
 * 矩阵行本地校验。已创建待补价与创建结果未知的行不参与已有编号去重：
 * 前者自己的编号刷新后必然在已有列表里，后者要先核实服务端再决定补价/重建，
 * 都不能被“编号已存在”在核实前拦下；但身份与首次创建快照不一致时直接停下。
 */
export function validateMatrixRows(
  rows: MatrixRow[],
  existingCodes: string[],
  productId?: number | null
): MatrixRowError[] {
  const errors: MatrixRowError[] = []
  const existing = new Set(existingCodes)
  const seen = new Set<string>()
  for (const row of rows) {
    const code = row.skuCode.trim()
    if (!code) {
      errors.push({ row, stage: 'validate', message: '规格编号为空' })
      continue
    }
    if (seen.has(code)) {
      errors.push({ row, stage: 'validate', message: `规格 ${code} 编号重复` })
      continue
    }
    seen.add(code)
    const identityError = matrixRowIdentityError(row, productId)
    if (identityError) {
      errors.push({ row, stage: 'validate', message: identityError })
      continue
    }
    if (!isIdentityLockedMatrixRow(row) && existing.has(code)) {
      errors.push({ row, stage: 'validate', message: `规格 ${code} 编号已存在` })
      continue
    }
    if (!isValidPrice(row.price)) {
      errors.push({ row, stage: 'validate', message: `规格 ${code} 价格格式不对（最多两位小数）` })
      continue
    }
    try {
      JSON.parse(row.specificationJson || '{}')
    } catch {
      errors.push({ row, stage: 'validate', message: `规格 ${code} 扩展信息不是有效 JSON` })
    }
  }
  return errors
}

/** 创建结果未知行核实到唯一且属性一致的候选后，须经用户确认才绑定 ID 补价 */
export type ConfirmAdoptMatrixSku = (
  candidate: ProductSku,
  snapshot: MatrixCreateSnapshot
) => Promise<boolean>

export async function runMatrixSave(
  api: ProductSaveApi,
  productId: number,
  rows: MatrixRow[],
  existingCodes: string[],
  canAdjustPrice: boolean,
  options: { confirmAdopt?: ConfirmAdoptMatrixSku } = {}
): Promise<MatrixSaveResult> {
  const result: MatrixSaveResult = {
    failed: [],
    errors: [],
    created: 0,
    priced: 0,
    priceSkippedNoPermission: 0,
  }
  // 保存前先整体校验：本地错误不发出任何请求，不产生部分保存。
  // 创建结果未知/已创建待补价行在此单独核对身份快照，不被已有编号校验拦下，
  // 随后在循环里先核实服务端，再决定补价还是重建。
  const validationErrors = validateMatrixRows(rows, existingCodes, productId)
  if (validationErrors.length) {
    result.failed = [...rows]
    result.errors = validationErrors
    return result
  }

  for (const row of rows) {
    const price = row.price.trim()
    try {
      if (!row.createdSkuId) {
        if (row.createUnknown) {
          // 上次创建结果未知：按首次创建快照核实服务端，不能仅凭同编号认领。
          // 快照存在性与身份一致已由保存前校验保证。
          const snapshot = row.createSnapshot as MatrixCreateSnapshot
          let existingSkus: ProductSku[]
          try {
            existingSkus = await api.getSkus(snapshot.productId)
          } catch (error) {
            result.failed.push(row)
            result.errors.push({
              row, stage: 'reconcile', error,
              message: `规格 ${snapshot.skuCode} 上次创建结果未知，核对服务端失败，未写价、未重复创建，请稍后重试`,
            })
            continue
          }
          const found = existingSkus.filter((sku) => sku.skuCode === snapshot.skuCode)
          if (found.length > 1) {
            result.failed.push(row)
            result.errors.push({
              row, stage: 'reconcile',
              message: `规格 ${snapshot.skuCode} 在服务端有多条同编号记录（ID ${found.map((sku) => sku.id).join('、')}），未写价、未重复创建，请人工核对后再保存`,
            })
            continue
          }
          if (found.length === 1) {
            const candidate = found[0]
            if (!candidateMatchesSnapshot(candidate, snapshot)) {
              result.failed.push(row)
              result.errors.push({
                row, stage: 'reconcile',
                message:
                  `服务端同编号规格 ${describeSkuAttributes(candidate.skuCode, candidate.colorName || '', candidate.sizeName || '')}（ID ${candidate.id}）` +
                  `与首次创建的 ${describeSkuAttributes(snapshot.skuCode, snapshot.colorName, snapshot.sizeName)} 属性不一致，` +
                  '未认领、未写价、未重复创建，请人工核对后再保存',
              })
              continue
            }
            // 唯一且属性一致也须用户看过服务端详情确认，才绑定该 ID 补价
            let confirmed = false
            try {
              confirmed = options.confirmAdopt
                ? await options.confirmAdopt(candidate, snapshot)
                : false
            } catch {
              confirmed = false
            }
            if (!confirmed) {
              result.failed.push(row)
              result.errors.push({
                row, stage: 'reconcile',
                message: `未确认接续服务端规格 ${snapshot.skuCode}（ID ${candidate.id}），未写价、未重复创建；再次保存会重新核对`,
              })
              continue
            }
            // 确认弹窗期间行内容可能被改：绑定前再核对一次身份
            const identityError = matrixRowIdentityError(row, productId)
            if (identityError) {
              result.failed.push(row)
              result.errors.push({ row, stage: 'validate', message: identityError })
              continue
            }
            row.createdSkuId = candidate.id
            row.createUnknown = false
            if (price) row.pendingPrice = price
          } else {
            // 核实服务端确无此编号，才允许重新创建
            row.createUnknown = false
          }
        }
        if (!row.createdSkuId) {
          // 发出创建请求前先记首次请求快照：超时结果未知时靠它核实，
          // 创建成功后靠它把 ID 与原始编号/属性绑定
          const snapshot: MatrixCreateSnapshot = {
            productId,
            skuCode: row.skuCode.trim(),
            colorName: row.colorName.trim(),
            sizeName: row.sizeName.trim().toUpperCase(),
            specificationJson: row.specificationJson || '{}',
          }
          row.createSnapshot = snapshot
          const skuId = await api.createSku(productId, {
            skuCode: snapshot.skuCode,
            colorName: snapshot.colorName,
            sizeName: snapshot.sizeName,
            specificationJson: snapshot.specificationJson,
            imageUrl: '',
            status: 1,
            sortOrder: 0,
          })
          // 创建成功立即记下 ID：后面调价失败时重试只补价
          row.createdSkuId = skuId
          result.created++
          if (price) row.pendingPrice = price
        }
      }
      if (row.pendingPrice !== undefined) {
        // 写价前再核对 ID 与原始编号/属性的绑定：保存/确认期间被改则停止写价
        const identityError = matrixRowIdentityError(row, productId)
        if (identityError) {
          result.failed.push(row)
          result.errors.push({ row, stage: 'validate', message: identityError })
          continue
        }
        if (!canAdjustPrice) {
          result.priceSkippedNoPermission++
          row.pendingPrice = undefined
        } else {
          // 以行上当前价格为准（失败后用户可能改过价；编号/属性已锁定核对）
          await api.setSkuBasePrice(row.createdSkuId, price || null)
          row.pendingPrice = undefined
          result.priced++
        }
      }
    } catch (error) {
      result.failed.push(row)
      if (row.createdSkuId) {
        result.errors.push({
          row, stage: 'price', error,
          message: `规格 ${row.skuCode} 已创建（ID ${row.createdSkuId}），价格未保存，再次保存只补价格`,
        })
      } else if (isUnknownOutcome(error)) {
        row.createUnknown = true
        result.errors.push({
          row, stage: 'create-unknown', error,
          message: `规格 ${row.skuCode} 创建结果未知，再次保存会先核对服务端，不会直接重复创建`,
        })
      } else {
        // 明确创建失败：服务端没有这条记录，解除快照绑定，行可改编号后重试
        row.createSnapshot = undefined
        result.errors.push({
          row, stage: 'create', error,
          message: `规格 ${row.skuCode} 创建失败：${errorMessage(error)}`,
        })
      }
    }
  }
  return result
}

export interface ProductSaveInput {
  payload: ProductSavePayload
  basePrice: string
  imageUrls: string[]
  matrixRows: MatrixRow[]
  existingCodes: string[]
  canAdjustPrice: boolean
  /** 创建结果未知时核对到唯一候选，须经用户确认才接续（禁止凭同名/同款号自动覆盖） */
  confirmAdopt?: (candidate: ProductListItem) => Promise<boolean>
  /** 矩阵规格创建结果未知时核对到唯一且属性一致的候选，须经用户确认才绑定 ID 补价 */
  confirmAdoptMatrixSku?: ConfirmAdoptMatrixSku
}

export async function runProductSave(
  api: ProductSaveApi,
  state: ProductSaveState,
  input: ProductSaveInput
): Promise<ProductSaveResult> {
  const base: ProductSaveResult = {
    ok: false,
    productId: state.productId,
    createdInSession: state.createdInSession,
    failedMatrix: [],
    matrixErrors: [],
    priceSkippedNoPermission: 0,
  }
  const fail = (stage: SaveStage, error?: unknown, errors?: string[]): ProductSaveResult => ({
    ...base,
    stage,
    error,
    errors,
    productId: state.productId,
    createdInSession: state.createdInSession,
  })

  // 1) 本地校验先行：价格格式、矩阵编号/价格/JSON，零请求
  const validation: string[] = []
  if (!input.payload.productName.trim()) validation.push('请输入商品名称')
  if (!input.payload.styleCode.trim()) validation.push('请输入款式编号')
  if (input.canAdjustPrice && !isValidPrice(input.basePrice)) {
    validation.push('商品基础价格格式不对（最多两位小数）')
  }
  const matrixValidation = validateMatrixRows(
    input.matrixRows, input.existingCodes, state.productId
  )
  validation.push(...matrixValidation.map((item) => item.message))
  if (validation.length) return fail('validate', undefined, validation)

  // 2) 上次创建结果未知：先核对服务端，确认后才接续同一商品
  if (state.createUnknown && !state.productId) {
    let candidates: ProductListItem[]
    try {
      const page = await api.list({ q: input.payload.styleCode.trim(), page: 1, pageSize: 50 })
      candidates = page.items.filter(
        (item) => item.styleCode === input.payload.styleCode.trim()
      )
    } catch (error) {
      return fail('reconcile', error, ['上次创建结果未知，核对服务端失败，未重复创建，请稍后重试'])
    }
    if (candidates.length > 1) {
      return fail('reconcile', undefined, [
        `服务端已有多件同款号（${input.payload.styleCode.trim()}）商品，请先在列表核对，不要直接重复创建`,
      ])
    }
    if (candidates.length === 1) {
      const confirmed = input.confirmAdopt ? await input.confirmAdopt(candidates[0]) : false
      if (!confirmed) {
        return fail('reconcile', undefined, [
          '未接续服务端已有商品，也未重复创建；请先在列表核对该商品',
        ])
      }
      state.productId = candidates[0].id
      state.createdInSession = true
      state.createUnknown = false
    } else {
      state.createUnknown = false
    }
  }

  // 3) 建/改商品。创建成功立即记住 ID，后续步骤失败重试不重建
  if (state.productId) {
    try {
      await api.update(state.productId, input.payload)
    } catch (error) {
      return fail('update', error)
    }
  } else {
    try {
      const productId = await api.create(input.payload)
      state.productId = productId
      state.createdInSession = true
    } catch (error) {
      if (isUnknownOutcome(error)) {
        state.createUnknown = true
        return fail('create-unknown', error)
      }
      return fail('create', error)
    }
  }
  const productId = state.productId

  // 4) 商品基础价（无调价权限绝不调用）
  if (input.canAdjustPrice) {
    try {
      await api.setProductBasePrice(productId, input.basePrice.trim() || null)
    } catch (error) {
      return fail('price', error)
    }
  } else if (input.basePrice.trim()) {
    base.priceSkippedNoPermission++
  }

  // 5) 详情图片
  try {
    await api.replaceImages(
      productId,
      input.imageUrls.map((imageUrl, index) => ({ imageUrl, sortOrder: index }))
    )
  } catch (error) {
    return fail('images', error)
  }

  // 6) 矩阵规格
  if (input.matrixRows.length) {
    const matrix = await runMatrixSave(
      api, productId, input.matrixRows, input.existingCodes, input.canAdjustPrice,
      { confirmAdopt: input.confirmAdoptMatrixSku }
    )
    base.priceSkippedNoPermission += matrix.priceSkippedNoPermission
    if (matrix.failed.length) {
      return {
        ...fail('matrix'),
        failedMatrix: matrix.failed,
        matrixErrors: matrix.errors,
        priceSkippedNoPermission: base.priceSkippedNoPermission,
      }
    }
  }

  return {
    ...base,
    ok: true,
    productId,
    createdInSession: state.createdInSession,
  }
}

export interface SkuSaveInput {
  productId: number
  payload: SkuSavePayload
  basePrice: string
  canAdjustPrice: boolean
  confirmAdopt?: (candidate: ProductSku) => Promise<boolean>
}

export interface SkuSaveResult {
  ok: boolean
  stage?: SaveStage
  error?: unknown
  errors?: string[]
  skuId: number | null
  createdInSession: boolean
  priceSkippedNoPermission: number
}

export async function runSkuSave(
  api: ProductSaveApi,
  state: SkuSaveState,
  input: SkuSaveInput
): Promise<SkuSaveResult> {
  const fail = (stage: SaveStage, error?: unknown, errors?: string[]): SkuSaveResult => ({
    ok: false, stage, error, errors,
    skuId: state.skuId, createdInSession: state.createdInSession,
    priceSkippedNoPermission: 0,
  })

  const validation: string[] = []
  if (!input.payload.skuCode.trim()) validation.push('请输入规格编号')
  if (input.canAdjustPrice && !isValidPrice(input.basePrice)) {
    validation.push('规格基础价格格式不对（最多两位小数）')
  }
  try {
    JSON.parse(input.payload.specificationJson || '{}')
  } catch {
    validation.push('规格扩展信息必须是有效的 JSON')
  }
  if (validation.length) return fail('validate', undefined, validation)

  if (state.createUnknown && !state.skuId) {
    let candidates: ProductSku[]
    try {
      const skus = await api.getSkus(input.productId)
      candidates = skus.filter((sku) => sku.skuCode === input.payload.skuCode.trim())
    } catch (error) {
      return fail('reconcile', error, ['上次创建结果未知，核对服务端失败，未重复创建，请稍后重试'])
    }
    if (candidates.length > 1) {
      return fail('reconcile', undefined, ['服务端已有多条同编号规格，请人工核对后再保存'])
    }
    if (candidates.length === 1) {
      const confirmed = input.confirmAdopt ? await input.confirmAdopt(candidates[0]) : false
      if (!confirmed) {
        return fail('reconcile', undefined, ['未接续服务端已有规格，也未重复创建；请先核对规格列表'])
      }
      state.skuId = candidates[0].id
      state.createdInSession = true
      state.createUnknown = false
    } else {
      state.createUnknown = false
    }
  }

  if (state.skuId) {
    try {
      await api.updateSku(state.skuId, input.payload)
    } catch (error) {
      return fail('update', error)
    }
  } else {
    try {
      const skuId = await api.createSku(input.productId, input.payload)
      state.skuId = skuId
      state.createdInSession = true
    } catch (error) {
      if (isUnknownOutcome(error)) {
        state.createUnknown = true
        return fail('create-unknown', error)
      }
      return fail('create', error)
    }
  }

  let priceSkippedNoPermission = 0
  if (input.canAdjustPrice) {
    try {
      await api.setSkuBasePrice(state.skuId, input.basePrice.trim() || null)
    } catch (error) {
      return fail('price', error)
    }
  } else if (input.basePrice.trim()) {
    priceSkippedNoPermission++
  }

  return {
    ok: true,
    skuId: state.skuId,
    createdInSession: state.createdInSession,
    priceSkippedNoPermission,
  }
}

/**
 * 保存成功后的列表刷新：与保存结果分开判定。刷新失败返回 false 供界面
 * 单独提示，绝不抛错冒充保存失败。loader 返回 false 也算刷新失败。
 */
export async function refreshAfterSave(
  loaders: Array<() => Promise<boolean | void>>
): Promise<boolean> {
  const results = await Promise.allSettled(loaders.map((load) => load()))
  return results.every(
    (result) => result.status === 'fulfilled' && result.value !== false
  )
}
