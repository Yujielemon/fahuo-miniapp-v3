<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import type { FormInstance, FormRules } from 'element-plus'
import { getErrorMessage } from '../../api/error'
import { sortSkusByColor } from '../../utils/skuSort'
import ImageUpload from '../../components/ImageUpload.vue'
import SkuMatrix, {
  type MatrixCreateSnapshot,
  type MatrixRow,
} from '../../components/SkuMatrix.vue'
import NumberFlow from '@number-flow/vue'
import { useAuthStore } from '../../stores/auth'
import {
  productApi,
  type ProductCategory,
  type ProductDetail,
  type ProductListItem,
  type ProductPage,
  type ProductSavePayload,
  type ProductSku,
  type SkuSavePayload,
} from '../../api/products'
import {
  createProductSaveState,
  createSkuSaveState,
  refreshAfterSave,
  runMatrixSave,
  runProductSave,
  runSkuSave,
  type ConfirmAdoptMatrixSku,
  type MatrixSaveResult,
  type ProductSaveApi,
} from './productSave'

const auth = useAuthStore()
const canReadPrice = computed(() => auth.hasPermission('PRICE_READ'))
const canAdjustPrice = computed(() => auth.hasPermission('PRICE_ADJUST') && auth.hasPermission('PRICE_READ'))

const loading = ref(false)
const rows = ref<ProductListItem[]>([])
const total = ref(0)
const page = ref(1)
const pageSize = ref(20)
const categories = ref<ProductCategory[]>([])

const filters = reactive({
  q: '',
  status: '' as number | '',
  categoryId: '' as number | '',
})

const activeCategories = computed(() =>
  categories.value.filter((item) => item.status === 1)
)

const productDialogVisible = ref(false)
const productSaving = ref(false)
const productFormRef = ref<FormInstance>()
const editingProductId = ref<number | null>(null)
const detailImageUrls = ref<string[]>([])
const previewVisible = ref(false)
const previewSkus = ref<ProductSku[]>([])

const detailImageUrlsModel = computed<string | string[]>({
  get: () => detailImageUrls.value,
  set: (value) => {
    detailImageUrls.value = Array.isArray(value) ? value : value ? [value] : []
  },
})
const productForm = reactive<ProductSavePayload & { basePrice: string }>({
  productName: '',
  basePrice: '',
  styleCode: '',
  categoryId: null,
  subtitle: '',
  description: '',
  detailContent: '',
  coverImageUrl: '',
  sortOrder: 0,
})

const coverImageModel = computed<string | string[]>({
  get: () => productForm.coverImageUrl,
  set: (value) => {
    productForm.coverImageUrl = Array.isArray(value) ? value[0] || '' : value
  },
})

const productRules: FormRules = {
  productName: [{ required: true, message: '请输入商品名称', trigger: 'blur' }],
  styleCode: [{ required: true, message: '请输入款式编号', trigger: 'blur' }],
}

const skuDrawerVisible = ref(false)
const skuLoading = ref(false)
const skuRows = ref<ProductSku[]>([])
const currentProduct = ref<ProductDetail | null>(null)
const skuDialogVisible = ref(false)
const skuSaving = ref(false)
const skuFormRef = ref<FormInstance>()
const editingSkuId = ref<number | null>(null)
const skuForm = reactive<SkuSavePayload & { basePrice: string }>({
  skuCode: '',
  basePrice: '',
  colorName: '',
  sizeName: '',
  specificationJson: '{}',
  imageUrl: '',
  status: 1,
  sortOrder: 0,
})

const skuImageModel = computed<string | string[]>({
  get: () => skuForm.imageUrl,
  set: (value) => {
    skuForm.imageUrl = Array.isArray(value) ? value[0] || '' : value
  },
})

const skuRules: FormRules = {
  skuCode: [{ required: true, message: '请输入规格编号', trigger: 'blur' }],
}

const matrixRows = ref<MatrixRow[]>([])
const matrixDialogVisible = ref(false)
const drawerMatrixRows = ref<MatrixRow[]>([])
const matrixSaving = ref(false)
const selectedSkus = ref<ProductSku[]>([])
const batchBusy = ref(false)
const categoryDialogVisible = ref(false)
const categorySaving = ref(false)
const categoryFormRef = ref<FormInstance>()
const categoryForm = reactive({
  categoryName: '',
  parentId: null as number | null,
  sortOrder: 0,
  status: 1,
})

const categoryRules: FormRules = {
  categoryName: [{ required: true, message: '请输入分类名称', trigger: 'blur' }],
}

function errorText(error: unknown): string {
  return getErrorMessage(error)
}

const productSaveApi: ProductSaveApi = {
  create: (payload) => productApi.create(payload),
  update: (id, payload) => productApi.update(id, payload),
  setProductBasePrice: (id, price) => productApi.setProductBasePrice(id, price),
  replaceImages: (id, images) => productApi.replaceImages(id, images),
  createSku: (productId, payload) => productApi.createSku(productId, payload),
  updateSku: (id, payload) => productApi.updateSku(id, payload),
  setSkuBasePrice: (id, price) => productApi.setSkuBasePrice(id, price),
  list: (params) => productApi.list(params),
  getSkus: async (productId) => (await productApi.get(productId)).skus,
}

// P0-12 分步保存会话状态：记住已创建商品/规格 ID 与创建未知标记，
// 失败重试不重建；打开新建/编辑时换新对象隔离旧异步
let productSaveState = createProductSaveState(null)
let skuSaveState = createSkuSaveState(null)

// 弹窗/抽屉异步守卫序号：打开、关闭、切换对象时递增，
// 晚到响应（成功、错误、finally）只在序号仍匹配时写入界面
let listSeq = 0
let productListSeq = 0
let productSeq = 0
let skuDrawerSeq = 0
let skuDialogSeq = 0
let categorySeq = 0
let matrixSeq = 0
let productSavingOwner = 0
let skuSavingOwner = 0
let batchBusyOwner = 0
let matrixSavingOwner = 0
let categorySavingOwner = 0

async function loadCategories(silent = false): Promise<boolean> {
  const seq = ++listSeq
  try {
    const result = await productApi.categories()
    if (seq === listSeq) categories.value = result
    return true
  } catch (error) {
    if (!silent && seq === listSeq) ElMessage.error(errorText(error))
    return false
  }
}

async function loadProducts(silent = false): Promise<boolean> {
  const seq = ++productListSeq
  loading.value = true
  try {
    const result: ProductPage = await productApi.list({
      q: filters.q.trim() || undefined,
      status: filters.status === '' ? undefined : filters.status,
      categoryId: filters.categoryId === '' ? undefined : filters.categoryId,
      page: page.value,
      pageSize: pageSize.value,
    })
    if (seq !== productListSeq) return true
    rows.value = result.items
    total.value = result.total
    return true
  } catch (error) {
    if (!silent && seq === productListSeq) ElMessage.error(errorText(error))
    return false
  } finally {
    if (seq === productListSeq) loading.value = false
  }
}

// 保存成功后的刷新与保存结果分开提示，刷新失败不冒充保存失败
async function refreshListAfterSave(): Promise<void> {
  const ok = await refreshAfterSave([
    () => loadProducts(true),
    () => loadCategories(true),
  ])
  if (!ok) ElMessage.warning('商品已保存，但列表刷新失败，请手动刷新查看')
}

function search(): void {
  page.value = 1
  void loadProducts()
}

function resetFilters(): void {
  filters.q = ''
  filters.status = ''
  filters.categoryId = ''
  page.value = 1
  void loadProducts()
}

function resetProductForm(): void {
  Object.assign(productForm, {
    productName: '',
    styleCode: '',
    categoryId: null,
    subtitle: '',
    description: '',
    detailContent: '',
    coverImageUrl: '',
    basePrice: '',
    sortOrder: 0,
  })
  detailImageUrls.value = []
}

function openCreateProduct(): void {
  productSeq++
  productSaveState = createProductSaveState(null)
  productSaving.value = false
  editingProductId.value = null
  previewSkus.value = []
  matrixRows.value = []
  resetProductForm()
  productDialogVisible.value = true
}

async function openEditProduct(row: ProductListItem): Promise<void> {
  const seq = ++productSeq
  const productId = row.id
  try {
    const detail = await productApi.get(productId)
    if (seq !== productSeq) return
    if (detail.id !== productId) throw new Error('商品详情与所选商品不一致，已停止载入')
    editingProductId.value = productId
    productSaveState = createProductSaveState(productId)
    productSaving.value = false
    Object.assign(productForm, {
      productName: detail.productName,
      styleCode: detail.styleCode,
      categoryId: detail.categoryId,
      subtitle: detail.subtitle || '',
      description: detail.description || '',
      detailContent: detail.detailContent || '',
      coverImageUrl: detail.coverImageUrl || '',
      basePrice: detail.basePrice == null ? '' : detail.basePrice.toFixed(2),
      sortOrder: detail.sortOrder,
    })
    previewSkus.value = sortSkusByColor(detail.skus || [])
    matrixRows.value = []
    detailImageUrls.value = detail.images
      .filter((image) => image.imageType === 'DETAIL')
      .map((image) => image.imageUrl)
    productDialogVisible.value = true
  } catch (error) {
    if (seq === productSeq) ElMessage.error(errorText(error))
  }
}

function closeProductDialog(): void {
  productSeq++
}

// 矩阵规格创建结果未知核实：候选已由保存层核对编号与全部属性一致且唯一，
// 这里把服务端规格详情展示给用户确认，确认后才向该 ID 补价；
// 取消/弹窗已切换一律不认领、不写价、不重复创建（商品弹窗与抽屉两入口共用）
function confirmAdoptMatrixSku(current: () => boolean): ConfirmAdoptMatrixSku {
  return async (candidate: ProductSku, snapshot: MatrixCreateSnapshot) => {
    if (!current()) return false
    try {
      await ElMessageBox.confirm(
        `上次创建规格 ${snapshot.skuCode}（${[snapshot.colorName, snapshot.sizeName].filter(Boolean).join(' / ') || '无颜色尺码'}）请求结果未知。` +
          `服务端已有一条编号、颜色、尺码和扩展信息都一致的规格：${candidate.skuCode}` +
          `（${[candidate.colorName, candidate.sizeName].filter(Boolean).join(' / ') || '无颜色尺码'}，ID ${candidate.id}，当前基础价 ${formatPrice(candidate.basePrice)}）。` +
          '如果这就是刚才创建的规格，确认后只向该 ID 补写价格，不会重复创建；如果不是，请取消并先核对规格列表。',
        '核对规格创建结果',
        { type: 'warning', confirmButtonText: '是刚创建的，向该规格补价', cancelButtonText: '不是，取消' }
      )
      return current()
    } catch {
      return false
    }
  }
}


async function saveProduct(): Promise<void> {
  if (!productFormRef.value || productSaving.value) return
  const seq = productSeq
  const state = productSaveState
  // 防双击：保存锁在异步校验前同步上锁，校验窗口内重复点击进不来
  productSaving.value = true
  productSavingOwner = seq
  const current = () =>
    seq === productSeq && productDialogVisible.value && productSaveState === state
  try {
    try {
      await productFormRef.value.validate()
    } catch {
      return
    }
    // 校验期间弹窗已关闭/切换商品，中止提交
    if (!current()) return

    // 提交快照：后续步骤只用快照与会话状态里的商品 ID，不读可能已切换的表单
    const { basePrice, ...productFields } = productForm
    const result = await runProductSave(productSaveApi, state, {
      payload: {
        ...productFields,
        productName: productForm.productName.trim(),
        styleCode: productForm.styleCode.trim(),
        categoryId: productForm.categoryId || null,
        sortOrder: Number(productForm.sortOrder) || 0,
      },
      basePrice: canAdjustPrice.value ? basePrice : '',
      imageUrls: [...detailImageUrls.value],
      matrixRows: [...matrixRows.value],
      existingCodes: previewSkus.value.map((sku) => sku.skuCode),
      canAdjustPrice: canAdjustPrice.value,
      // 创建结果未知时核对到唯一同款号商品：必须经用户确认才接续，
      // 不凭同名/同款号直接覆盖已有商品
      confirmAdopt: async (candidate) => {
        if (!current()) return false
        try {
          await ElMessageBox.confirm(
            `上次创建请求结果未知，服务端已有一件同款号商品：${candidate.productName}（款号 ${candidate.styleCode}，ID ${candidate.id}）。` +
              '如果这就是刚才创建的商品，确认后将接续保存价格、图片和规格，不会重复创建；如果不是，请取消并先在列表核对。',
            '核对创建结果',
            { type: 'warning', confirmButtonText: '是刚创建的，接续保存', cancelButtonText: '不是，取消' }
          )
          return current()
        } catch {
          return false
        }
      },
      // 矩阵规格创建结果未知：核实到唯一且属性一致的候选须确认才补价
      confirmAdoptMatrixSku: confirmAdoptMatrixSku(current),
    })

    if (!current()) {
      // 弹窗已关闭/切换：不写回新弹窗；已保存成功则静默刷新列表
      if (result.ok) void loadProducts(true)
      return
    }
    if (state.productId) editingProductId.value = state.productId

    if (!result.ok) {
      if (result.stage === 'matrix') {
        matrixRows.value = result.failedMatrix
        for (const item of result.matrixErrors) ElMessage.error(item.message)
        ElMessage.warning('商品已保存，失败的规格保留在弹窗里，改好后再保存')
        await refreshListAfterSave()
      } else if (result.stage === 'validate' || result.stage === 'reconcile') {
        ElMessage.warning((result.errors || []).join('；') || errorText(result.error))
      } else if (result.stage === 'create-unknown') {
        ElMessage.warning(
          '创建请求结果未知，商品可能已创建成功。再次保存会先核对服务端，不会直接重复创建'
        )
      } else if (result.stage === 'price') {
        ElMessage.error(
          `商品已保存（ID ${state.productId}），基础价格未保存：${errorText(result.error)}。改好后再次保存只补未完成步骤，不会重复创建`
        )
      } else if (result.stage === 'images') {
        ElMessage.error(
          `商品已保存（ID ${state.productId}），详情图片未保存：${errorText(result.error)}。再次保存只补未完成步骤，不会重复创建`
        )
      } else {
        ElMessage.error(errorText(result.error))
      }
      return
    }

    matrixRows.value = []
    ElMessage.success(result.createdInSession ? '商品已创建' : '商品资料已更新')
    if (result.priceSkippedNoPermission) {
      ElMessage.warning('无调价权限，基础价格未写入')
    }
    productDialogVisible.value = false
    await refreshListAfterSave()
  } finally {
    if (productSavingOwner === seq) productSaving.value = false
  }
}

async function togglePublish(row: ProductListItem): Promise<void> {
  const publishing = row.status !== 1
  try {
    await ElMessageBox.confirm(
      publishing
        ? '上架后，消费者可以搜索并查看该商品。确定上架吗？'
        : '下架后，消费者将无法通过商品搜索访问该商品。确定下架吗？',
      publishing ? '确认上架' : '确认下架',
      { type: 'warning', confirmButtonText: '确认', cancelButtonText: '取消' }
    )
    if (publishing) await productApi.publish(row.id)
    else await productApi.unpublish(row.id)
    ElMessage.success(publishing ? '商品已上架' : '商品已下架')
    await loadProducts()
  } catch (error) {
    if (error !== 'cancel' && error !== 'close') {
      ElMessage.error(errorText(error))
    }
  }
}


async function openSkuManager(row: ProductListItem): Promise<void> {
  const seq = ++skuDrawerSeq
  matrixSaving.value = false
  const productId = row.id
  skuDrawerVisible.value = true
  skuLoading.value = true
  // 切换商品先清空旧规格，避免旧数据在新商品抽屉里被操作
  currentProduct.value = null
  skuRows.value = []
  selectedSkus.value = []
  drawerMatrixRows.value = []
  try {
    const detail = await productApi.get(productId)
    if (seq !== skuDrawerSeq || !skuDrawerVisible.value) return
    if (detail.id !== productId) throw new Error('商品详情与所选商品不一致，已停止载入')
    currentProduct.value = detail
    skuRows.value = sortSkusByColor(detail.skus)
  } catch (error) {
    if (seq === skuDrawerSeq && skuDrawerVisible.value) ElMessage.error(errorText(error))
  } finally {
    if (seq === skuDrawerSeq) skuLoading.value = false
  }
}

function closeSkuDrawer(): void {
  skuDrawerSeq++
  skuDialogSeq++
  currentProduct.value = null
  skuRows.value = []
  selectedSkus.value = []
}

function openCreateSku(): void {
  if (!currentProduct.value) return
  skuDialogSeq++
  skuSaveState = createSkuSaveState(null)
  skuSaving.value = false
  editingSkuId.value = null
  Object.assign(skuForm, {
    skuCode: '',
    basePrice: '',
    colorName: '',
    sizeName: '',
    specificationJson: '{}',
    imageUrl: '',
    status: 1,
    sortOrder: 0,
  })
  skuDialogVisible.value = true
}

function openEditSku(row: ProductSku): void {
  if (!currentProduct.value || !skuRows.value.some((sku) => sku.id === row.id)) {
    ElMessage.warning('规格不属于当前商品，已停止打开')
    return
  }
  skuDialogSeq++
  skuSaveState = createSkuSaveState(row.id)
  skuSaving.value = false
  editingSkuId.value = row.id
  Object.assign(skuForm, {
    skuCode: row.skuCode,
    basePrice: row.basePrice == null ? '' : row.basePrice.toFixed(2),
    colorName: row.colorName || '',
    sizeName: row.sizeName || '',
    specificationJson: row.specificationJson || '{}',
    imageUrl: row.imageUrl || '',
    status: row.status,
    sortOrder: row.sortOrder,
  })
  skuDialogVisible.value = true
}


async function saveSku(): Promise<void> {
  if (!skuFormRef.value || !currentProduct.value || skuSaving.value) return
  const drawerSeq = skuDrawerSeq
  const dialogSeq = skuDialogSeq
  const productId = currentProduct.value.id
  const state = skuSaveState
  if (state.skuId && !skuRows.value.some((sku) => sku.id === state.skuId)) {
    ElMessage.warning('规格不属于当前商品，已停止保存')
    return
  }
  // 防双击：保存锁在异步校验前同步上锁
  skuSaving.value = true
  skuSavingOwner = dialogSeq
  const current = () =>
    drawerSeq === skuDrawerSeq &&
    dialogSeq === skuDialogSeq &&
    skuDialogVisible.value &&
    skuSaveState === state &&
    currentProduct.value?.id === productId
  try {
    try {
      await skuFormRef.value.validate()
    } catch {
      return
    }
    if (!current()) return

    const { basePrice, ...skuFields } = skuForm
    const result = await runSkuSave(productSaveApi, state, {
      productId,
      payload: {
        ...skuFields,
        skuCode: skuForm.skuCode.trim(),
        colorName: skuForm.colorName.trim(),
        sizeName: skuForm.sizeName.trim().toUpperCase(),
        sortOrder: Number(skuForm.sortOrder) || 0,
      },
      basePrice: canAdjustPrice.value ? basePrice : '',
      canAdjustPrice: canAdjustPrice.value,
      confirmAdopt: async (candidate) => {
        if (!current()) return false
        try {
          await ElMessageBox.confirm(
            `上次创建请求结果未知，服务端已有一条同编号规格：${candidate.skuCode}（ID ${candidate.id}）。` +
              '如果这就是刚才创建的规格，确认后将接续保存，不会重复创建；如果不是，请取消并先核对规格列表。',
            '核对创建结果',
            { type: 'warning', confirmButtonText: '是刚创建的，接续保存', cancelButtonText: '不是，取消' }
          )
          return current()
        } catch {
          return false
        }
      },
    })

    if (!current()) {
      if (result.ok) void loadProducts(true)
      return
    }
    if (state.skuId) editingSkuId.value = state.skuId

    if (!result.ok) {
      if (result.stage === 'validate' || result.stage === 'reconcile') {
        ElMessage.warning((result.errors || []).join('；') || errorText(result.error))
      } else if (result.stage === 'create-unknown') {
        ElMessage.warning(
          '创建请求结果未知，规格可能已创建成功。再次保存会先核对服务端，不会直接重复创建'
        )
      } else if (result.stage === 'price') {
        ElMessage.error(
          `规格已保存（ID ${state.skuId}），基础价格未保存：${errorText(result.error)}。改好后再次保存只补价格，不会重复创建`
        )
      } else {
        ElMessage.error(errorText(result.error))
      }
      return
    }

    // 保存已成功：规格列表刷新失败单独提示，不冒充保存失败
    let refreshed = true
    try {
      await refreshSkuRows(productId, drawerSeq)
    } catch {
      refreshed = false
    }
    if (current()) {
      skuDialogVisible.value = false
      ElMessage.success('规格资料已保存')
      if (result.priceSkippedNoPermission) {
        ElMessage.warning('无调价权限，规格基础价格未写入')
      }
      if (!refreshed) {
        ElMessage.warning('规格已保存，但规格列表刷新失败，请手动刷新查看')
      }
    }
    const listOk = await refreshAfterSave([() => loadProducts(true)])
    if (!listOk) ElMessage.warning('规格已保存，但商品列表刷新失败，请手动刷新查看')
  } finally {
    if (skuSavingOwner === dialogSeq) skuSaving.value = false
  }
}

async function createMatrixSkus(
  productId: number,
  matrix: MatrixRow[],
  existingCodes: string[],
  current: () => boolean
): Promise<MatrixSaveResult> {
  const result = await runMatrixSave(
    productSaveApi, productId, matrix, existingCodes, canAdjustPrice.value,
    // 创建结果未知行先核实：唯一且属性一致的候选须用户确认才向该 ID 补价
    { confirmAdopt: confirmAdoptMatrixSku(current) }
  )
  for (const item of result.errors) ElMessage.error(item.message)
  if (result.created || result.priced) {
    ElMessage.success(
      `矩阵规格保存成功：新建 ${result.created} 个` +
        (result.priced ? `，补价 ${result.priced} 个` : '') +
        (result.failed.length ? `，失败 ${result.failed.length} 个` : '')
    )
  }
  if (result.priceSkippedNoPermission) {
    ElMessage.warning('无调价权限，规格基础价格未写入')
  }
  return result
}

async function refreshSkuRows(productId = currentProduct.value?.id, seq = skuDrawerSeq): Promise<void> {
  if (!productId) return
  const detail = await productApi.get(productId)
  if (seq !== skuDrawerSeq || !skuDrawerVisible.value || currentProduct.value?.id !== productId) return
  if (detail.id !== productId) throw new Error('商品详情与所选商品不一致，已停止载入')
  currentProduct.value = detail
  skuRows.value = sortSkusByColor(detail.skus)
  selectedSkus.value = []
}


function openDrawerMatrix(): void {
  matrixSeq++
  // 有已创建待补价/创建结果未知的待处理行时不清空，避免静默丢弃后重复创建或漏补价
  const pending = drawerMatrixRows.value.filter(
    (row) => row.createdSkuId !== undefined || row.createUnknown
  )
  if (pending.length) {
    ElMessage.warning(`有 ${pending.length} 个待处理规格已保留，请先保存处理后再生成新组合`)
  } else {
    drawerMatrixRows.value = []
  }
  matrixDialogVisible.value = true
}

async function saveDrawerMatrix(): Promise<void> {
  if (!currentProduct.value || !drawerMatrixRows.value.length || matrixSaving.value) return
  const seq = skuDrawerSeq
  const productId = currentProduct.value.id
  const matrixSnapshot = [...drawerMatrixRows.value]
  const existingCodes = skuRows.value.map((sku) => sku.skuCode)
  const mSeq = matrixSeq
  const current = () => seq === skuDrawerSeq && mSeq === matrixSeq && skuDrawerVisible.value && currentProduct.value?.id === productId
  matrixSaving.value = true
  matrixSavingOwner = seq
  try {
    const result = await createMatrixSkus(productId, matrixSnapshot, existingCodes, current)
    if (current()) {
      // 失败行保留在弹窗里（含已创建待补价的 SKU ID），改好后再次保存只补未完成
      drawerMatrixRows.value = result.failed
      if (!result.failed.length) matrixDialogVisible.value = false
      // 规格已保存部分不因列表刷新失败而改口径
      let refreshed = true
      try {
        await refreshSkuRows(productId, seq)
      } catch {
        refreshed = false
      }
      if (current() && !refreshed) {
        ElMessage.warning('规格已保存，但规格列表刷新失败，请手动刷新查看')
      }
    }
    const listOk = await refreshAfterSave([() => loadProducts(true)])
    if (!listOk && current()) {
      ElMessage.warning('规格已保存，但商品列表刷新失败，请手动刷新查看')
    }
  } finally {
    if (matrixSavingOwner === seq) matrixSaving.value = false
  }
}

function onSkuSelectionChange(selection: ProductSku[]): void {
  selectedSkus.value = selection
}

// 批量启用/停用走状态接口，批量删除走逻辑删除接口；逐个执行、逐个报告失败

async function batchSetSkuStatus(targets: ProductSku[], action: 'enable' | 'disable' | 'delete', actionLabel: string): Promise<void> {
  if (!targets.length || batchBusy.value) return
  const seq = skuDrawerSeq
  const productId = currentProduct.value?.id
  if (!productId || targets.some((sku) => !skuRows.value.some((row) => row.id === sku.id))) {
    ElMessage.warning('选中规格不属于当前商品，已停止操作')
    return
  }
  const current = () => seq === skuDrawerSeq && skuDrawerVisible.value && currentProduct.value?.id === productId
  batchBusy.value = true
  batchBusyOwner = seq
  let success = 0
  const failures: string[] = []
  try {
    for (const sku of targets) {
      try {
        if (action === 'delete') await productApi.deleteSku(sku.id)
        else await productApi.setSkuStatus(sku, action === 'enable' ? 1 : 0)
        success++
      } catch (error) {
        failures.push(`${sku.skuCode}：${errorText(error)}`)
      }
    }
    if (current()) {
      if (success) ElMessage.success(`${actionLabel}成功 ${success} 个`)
      if (failures.length) ElMessage.error(`${actionLabel}失败 ${failures.length} 个：${failures.join('；')}`)
      await refreshSkuRows(productId, seq)
    }
    await loadProducts()
  } finally {
    if (batchBusyOwner === seq) batchBusy.value = false
  }
}

async function confirmBatch(action: 'enable' | 'disable' | 'delete'): Promise<void> {
  const targets = [...selectedSkus.value]
  if (!targets.length) return
  const codes = targets.map((sku) => sku.skuCode).join('、')
  const label = action === 'enable' ? '批量启用' : action === 'disable' ? '批量停用' : '批量删除'
  const message = action === 'delete'
    ? `确定删除选中的 ${targets.length} 个规格吗？\n${codes}\n删除后规格将不再显示在列表中，也不能再被下单选用；数据会保留，历史订单仍可查询。删除后可同编号新建，旧记录将自动改名保留。`
    : `确定${label}选中的 ${targets.length} 个规格吗？\n${codes}`
  const seq = skuDrawerSeq
  const productId = currentProduct.value?.id
  try {
    await ElMessageBox.confirm(message, label, { type: 'warning', confirmButtonText: '确认', cancelButtonText: '取消' })
  } catch { return }
  if (seq !== skuDrawerSeq || !skuDrawerVisible.value || currentProduct.value?.id !== productId) {
    ElMessage.warning('商品已切换，已中止批量操作')
    return
  }
  await batchSetSkuStatus(targets, action, label)
}

async function deleteSingleSku(row: ProductSku): Promise<void> {
  const seq = skuDrawerSeq
  const productId = currentProduct.value?.id
  try {
    await ElMessageBox.confirm(
      `确定删除规格 ${row.skuCode} 吗？\n删除后规格将不再显示在列表中，也不能再被下单选用；数据会保留，历史订单仍可查询。删除后可同编号新建，旧记录将自动改名保留。`,
      '删除规格',
      { type: 'warning', confirmButtonText: '确认删除', cancelButtonText: '取消' },
    )
  } catch { return }
  if (seq !== skuDrawerSeq || !skuDrawerVisible.value || currentProduct.value?.id !== productId) {
    ElMessage.warning('商品已切换，已中止删除')
    return
  }
  await batchSetSkuStatus([row], 'delete', '删除')
}

function openCategoryManager(): void {
  categorySeq++
  categorySaving.value = false
  Object.assign(categoryForm, {
    categoryName: '',
    parentId: null,
    sortOrder: 0,
    status: 1,
  })
  categoryDialogVisible.value = true
}


async function saveCategory(): Promise<void> {
  if (!categoryFormRef.value || categorySaving.value) return
  const seq = categorySeq
  categorySaving.value = true
  categorySavingOwner = seq
  try {
    try {
      await categoryFormRef.value.validate()
    } catch {
      return
    }
    if (seq !== categorySeq || !categoryDialogVisible.value) return
    const payload = { ...categoryForm }
    await productApi.createCategory(payload)
    await loadCategories()
    if (seq === categorySeq && categoryDialogVisible.value) {
      categoryForm.categoryName = ''
      categoryForm.parentId = null
      categoryForm.sortOrder = 0
      ElMessage.success('商品分类已创建')
    }
  } catch (error) {
    if (seq === categorySeq && categoryDialogVisible.value) ElMessage.error(errorText(error))
  } finally {
    if (categorySavingOwner === seq) categorySaving.value = false
  }
}

function formatPrice(value: number | null): string {
  return value == null ? '未设置' : `¥${value.toFixed(2)}`
}

function formatDate(value: string): string {
  if (!value) return '--'
  return value.replace('T', ' ').slice(0, 16)
}

onMounted(async () => {
  await Promise.all([loadCategories(), loadProducts()])
})
</script>

<template>
  <div class="products-page">
    <div class="page-heading">
      <div>
        <h2>商品管理</h2>
        <p>维护商品款式、规格编号、商品图片及上下架状态</p>
      </div>
      <div class="heading-actions">
        <el-button @click="openCategoryManager">分类管理</el-button>
        <el-button type="primary" @click="openCreateProduct">新增商品</el-button>
      </div>
    </div>

    <el-card shadow="never" class="filter-card">
      <el-form :inline="true" :model="filters" @submit.prevent="search">
        <el-form-item label="商品搜索">
          <el-input
            v-model="filters.q"
            clearable
            placeholder="商品名称 / 款式编号 / 规格编号"
            style="width: 260px"
            @keyup.enter="search"
          />
        </el-form-item>
        <el-form-item label="商品状态">
          <el-select v-model="filters.status" clearable placeholder="全部状态" style="width: 130px">
            <el-option label="已上架" :value="1" />
            <el-option label="已下架" :value="0" />
          </el-select>
        </el-form-item>
        <el-form-item label="商品分类">
          <el-select v-model="filters.categoryId" clearable placeholder="全部分类" style="width: 160px">
            <el-option
              v-for="item in activeCategories"
              :key="item.id"
              :label="item.categoryName"
              :value="item.id"
            />
          </el-select>
        </el-form-item>
        <el-form-item>
          <el-button type="primary" @click="search">查询</el-button>
          <el-button @click="resetFilters">重置</el-button>
        </el-form-item>
      </el-form>
    </el-card>

    <el-card shadow="never" class="table-card">
      <div class="table-summary">
        <strong>商品列表</strong>
        <span>共 <NumberFlow :value="total" locales="zh-CN" /> 件商品</span>
      </div>

      <el-table v-loading="loading" :data="rows" row-key="id">
        <el-table-column label="商品" min-width="250">
          <template #default="{ row }">
            <div class="product-cell">
              <el-image
                v-if="row.coverImageUrl"
                :src="row.coverImageUrl"
                fit="cover"
                class="product-cover"
              />
              <div v-else class="product-cover product-cover-empty">无图片</div>
              <div class="product-info">
                <strong>{{ row.productName }}</strong>
                <span>款式编号：{{ row.styleCode }}</span>
              </div>
            </div>
          </template>
        </el-table-column>
        <el-table-column v-if="canReadPrice" label="商品基础价" width="120" align="right">
          <template #default="{ row }">{{ formatPrice(row.basePrice) }}</template>
        </el-table-column>
        <el-table-column label="分类" prop="categoryName" width="130">
          <template #default="{ row }">{{ row.categoryName || '未分类' }}</template>
        </el-table-column>
        <el-table-column label="规格数" width="110" align="center">
          <template #default="{ row }">
            {{ row.activeSkuCount }} / {{ row.skuCount }}
          </template>
        </el-table-column>
        <el-table-column label="状态" width="100" align="center">
          <template #default="{ row }">
            <el-tag :type="row.status === 1 ? 'success' : 'info'">
              {{ row.status === 1 ? '已上架' : '已下架' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="更新时间" width="160">
          <template #default="{ row }">{{ formatDate(row.updatedAt) }}</template>
        </el-table-column>
        <el-table-column label="操作" fixed="right" width="250">
          <template #default="{ row }">
            <el-button link type="primary" @click="openEditProduct(row)">编辑</el-button>
            <el-button link type="primary" @click="openSkuManager(row)">规格管理</el-button>
            <el-button
              link
              :type="row.status === 1 ? 'warning' : 'success'"
              @click="togglePublish(row)"
            >
              {{ row.status === 1 ? '下架' : '上架' }}
            </el-button>
          </template>
        </el-table-column>
        <template #empty>
          <el-empty description="暂无商品，先新增一件商品吧" />
        </template>
      </el-table>

      <div class="pagination-wrap">
        <el-pagination
          v-model:current-page="page"
          v-model:page-size="pageSize"
          :total="total"
          :page-sizes="[10, 20, 50, 100]"
          layout="total, sizes, prev, pager, next, jumper"
          @current-change="() => loadProducts()"
          @size-change="search"
        />
      </div>
    </el-card>

    <el-dialog
      v-model="productDialogVisible"
      :title="editingProductId ? '编辑商品' : '新增商品'"
      width="760px"
      top="5vh"
      destroy-on-close
      @closed="closeProductDialog"
    >
      <el-form
        ref="productFormRef"
        :model="productForm"
        :rules="productRules"
        label-width="108px"
      >
        <el-row :gutter="18">
          <el-col :xs="24" :sm="12">
            <el-form-item label="商品名称" prop="productName">
              <el-input v-model="productForm.productName" maxlength="128" show-word-limit />
            </el-form-item>
          </el-col>
          <el-col :xs="24" :sm="12">
            <el-form-item label="款式编号" prop="styleCode">
              <el-input v-model="productForm.styleCode" maxlength="64" />
            </el-form-item>
          </el-col>
          <el-col :xs="24" :sm="12">
            <el-form-item label="商品分类">
              <el-select v-model="productForm.categoryId" clearable placeholder="请选择分类" style="width: 100%">
                <el-option
                  v-for="item in activeCategories"
                  :key="item.id"
                  :label="item.categoryName"
                  :value="item.id"
                />
              </el-select>
            </el-form-item>
          </el-col>
          <el-col :xs="24" :sm="12">
            <el-form-item label="排序值">
              <el-input-number v-model="productForm.sortOrder" :min="0" :max="999999" />
            </el-form-item>
          </el-col>
          <el-col v-if="canAdjustPrice" :xs="24" :sm="12">
            <el-form-item label="商品基础价格">
              <el-input v-model="productForm.basePrice" placeholder="选填，最多两位小数" />
            </el-form-item>
          </el-col>
          <el-col :span="24">
            <el-form-item label="商品副标题">
              <el-input v-model="productForm.subtitle" maxlength="255" />
            </el-form-item>
          </el-col>
          <el-col :span="24">
            <el-form-item label="商品封面图片">
              <ImageUpload v-model="coverImageModel" usage="cover" />
            </el-form-item>
          </el-col>
          <el-col :span="24">
            <el-form-item label="商品简介">
              <el-input v-model="productForm.description" type="textarea" :rows="2" />
            </el-form-item>
          </el-col>
          <el-col :span="24">
            <el-form-item label="详情内容">
              <el-input v-model="productForm.detailContent" type="textarea" :rows="4" />
            </el-form-item>
          </el-col>
          <el-col :span="24">
            <el-form-item label="商品详情图片">
              <ImageUpload
                v-model="detailImageUrlsModel"
                usage="detail"
                multiple
                :limit="30"
              />
            </el-form-item>
          </el-col>
        </el-row>
        <el-form-item label="规格矩阵">
          <SkuMatrix v-model="matrixRows" :style-code="productForm.styleCode" :base-price="productForm.basePrice" :existing-codes="previewSkus.map((sku) => sku.skuCode)" />
        </el-form-item>
        <el-alert
          title="商品/规格基础价格仅作为价格引擎的基础数据，不代表最终成交价；最终成交价由后端统一价格规则计算。图片保存在测试服务器本地磁盘，支持 JPG、PNG、WebP，单张最大10MB；正式环境可切换阿里云 OSS。"
          type="info"
          :closable="false"
          show-icon
        />
      </el-form>
      <template #footer>
        <el-button @click="previewVisible = true">商品预览</el-button>
        <el-button @click="productDialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="productSaving" @click="saveProduct">保存商品</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="previewVisible" title="商品预览（小程序详情）" width="420px" top="4vh" append-to-body>
      <div class="phone-preview">
        <img v-if="productForm.coverImageUrl" :src="productForm.coverImageUrl" class="preview-cover" alt="" />
        <div v-else class="preview-cover preview-empty">暂无封面图</div>
        <div class="preview-body">
          <div class="preview-price">{{ productForm.basePrice ? '¥' + productForm.basePrice : '价格待定' }}</div>
          <h3>{{ productForm.productName || '未填写商品名称' }}</h3>
          <p v-if="productForm.subtitle" class="preview-sub">{{ productForm.subtitle }}</p>
          <p class="preview-meta">款号 {{ productForm.styleCode || '—' }}</p>
          <div v-if="previewSkus.length" class="preview-section">
            <strong>规格</strong>
            <div class="preview-skus">
              <span v-for="sku in previewSkus" :key="sku.id" class="preview-sku">{{ [sku.colorName, sku.sizeName].filter(Boolean).join(' / ') || sku.skuCode }}</span>
            </div>
          </div>
          <div v-if="productForm.description" class="preview-section"><strong>简介</strong><p>{{ productForm.description }}</p></div>
          <div v-if="productForm.detailContent" class="preview-section"><strong>详情</strong><p class="preview-detail">{{ productForm.detailContent }}</p></div>
          <img v-for="url in detailImageUrls" :key="url" :src="url" class="preview-detail-img" alt="" />
        </div>
      </div>
    </el-dialog>

    <el-drawer
      v-model="skuDrawerVisible"
      :title="currentProduct ? '规格管理 · ' + currentProduct.productName : '规格管理'"
      size="min(820px, 96vw)"
      destroy-on-close
      @closed="closeSkuDrawer"
    >
      <div class="sku-toolbar">
        <div>
          <strong>商品规格</strong>
          <p>规格编号需在当前商家范围内唯一</p>
        </div>
        <div class="sku-actions">
          <el-button @click="openDrawerMatrix">矩阵生成</el-button>
          <el-button type="primary" @click="openCreateSku">新增规格</el-button>
        </div>
      </div>
      <div v-if="selectedSkus.length" class="batch-bar">
        <span>已选 {{ selectedSkus.length }} 个规格</span>
        <el-button size="small" type="success" :loading="batchBusy" @click="confirmBatch('enable')">批量启用</el-button>
        <el-button size="small" type="warning" :loading="batchBusy" @click="confirmBatch('disable')">批量停用</el-button>
        <el-button size="small" type="danger" :loading="batchBusy" @click="confirmBatch('delete')">批量删除</el-button>
      </div>
      <el-table v-loading="skuLoading" :data="skuRows" row-key="id" @selection-change="onSkuSelectionChange">
        <el-table-column type="selection" width="45" />
        <el-table-column prop="skuCode" label="规格编号" min-width="150" />
        <el-table-column prop="colorName" label="颜色" width="100" />
        <el-table-column prop="sizeName" label="尺码" width="100" />
        <el-table-column v-if="canReadPrice" label="规格基础价" width="120" align="right">
          <template #default="{ row }">{{ formatPrice(row.basePrice) }}</template>
        </el-table-column>
        <el-table-column label="状态" width="90">
          <template #default="{ row }">
            <el-tag :type="row.status === 1 ? 'success' : 'info'">
              {{ row.status === 1 ? '启用' : '停用' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="110" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" @click="openEditSku(row)">编辑</el-button>
            <el-tooltip content="删除" placement="top">
              <el-button link type="danger" class="sku-delete-x" aria-label="删除" @click="deleteSingleSku(row)">×</el-button>
            </el-tooltip>
          </template>
        </el-table-column>
        <template #empty><el-empty description="暂无规格，请新增规格后再上架商品" /></template>
      </el-table>
    </el-drawer>

    <el-dialog v-model="matrixDialogVisible" title="矩阵生成规格" width="760px" append-to-body @closed="matrixSeq++">
      <SkuMatrix v-model="drawerMatrixRows" :style-code="currentProduct?.styleCode || ''" :base-price="currentProduct?.basePrice == null ? '' : String(currentProduct.basePrice)" :existing-codes="skuRows.map((sku) => sku.skuCode)" />
      <template #footer>
        <el-button @click="matrixDialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="matrixSaving" :disabled="!drawerMatrixRows.length" @click="saveDrawerMatrix">生成并保存</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="skuDialogVisible" :title="editingSkuId ? '编辑规格' : '新增规格'" width="600px" @closed="skuDialogSeq++">
      <el-form ref="skuFormRef" :model="skuForm" :rules="skuRules" label-width="110px">
        <el-form-item label="规格编号" prop="skuCode">
          <el-input v-model="skuForm.skuCode" maxlength="64" />
        </el-form-item>
        <el-form-item label="颜色">
          <el-input v-model="skuForm.colorName" maxlength="64" />
        </el-form-item>
        <el-form-item label="尺码">
          <el-input v-model="skuForm.sizeName" maxlength="64" @blur="skuForm.sizeName = skuForm.sizeName.trim().toUpperCase()" />
        </el-form-item>
        <el-form-item v-if="canAdjustPrice" label="规格基础价格">
          <el-input v-model="skuForm.basePrice" placeholder="选填，最多两位小数" />
        </el-form-item>
        <el-form-item label="规格图片">
          <ImageUpload v-model="skuImageModel" usage="sku" />
        </el-form-item>
        <el-form-item label="扩展规格 JSON">
          <el-input v-model="skuForm.specificationJson" type="textarea" :rows="4" />
        </el-form-item>
        <el-form-item label="状态">
          <el-radio-group v-model="skuForm.status">
            <el-radio :value="1">启用</el-radio>
            <el-radio :value="0">停用</el-radio>
          </el-radio-group>
        </el-form-item>
        <el-form-item label="排序值">
          <el-input-number v-model="skuForm.sortOrder" :min="0" :max="999999" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="skuDialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="skuSaving" @click="saveSku">保存规格</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="categoryDialogVisible" title="商品分类管理" width="520px" @closed="categorySeq++">
      <el-form ref="categoryFormRef" :model="categoryForm" :rules="categoryRules" label-width="100px">
        <el-form-item label="分类名称" prop="categoryName">
          <el-input v-model="categoryForm.categoryName" maxlength="64" />
        </el-form-item>
        <el-form-item label="上级分类">
          <el-select v-model="categoryForm.parentId" clearable placeholder="顶级分类" style="width: 100%">
            <el-option
              v-for="item in activeCategories"
              :key="item.id"
              :label="item.categoryName"
              :value="item.id"
            />
          </el-select>
        </el-form-item>
        <el-form-item label="排序值">
          <el-input-number v-model="categoryForm.sortOrder" :min="0" :max="999999" />
        </el-form-item>
      </el-form>
      <el-table :data="categories" max-height="240" size="small">
        <el-table-column prop="categoryName" label="分类名称" />
        <el-table-column label="状态" width="90">
          <template #default="{ row }">
            <el-tag :type="row.status === 1 ? 'success' : 'info'">
              {{ row.status === 1 ? '启用' : '停用' }}
            </el-tag>
          </template>
        </el-table-column>
      </el-table>
      <template #footer>
        <el-button @click="categoryDialogVisible = false">关闭</el-button>
        <el-button type="primary" :loading="categorySaving" @click="saveCategory">新增分类</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped lang="scss">
.products-page {
  display: flex;
  flex-direction: column;
  gap: 18px;
  min-width: 0;
}

.page-heading,
.heading-actions,
.table-summary,
.product-cell,
.sku-actions { display: flex; gap: 10px; }
.batch-bar { display: flex; align-items: center; gap: 10px; margin-bottom: 12px; padding: 8px 12px; background: var(--color-primary-light); border-radius: 8px; font-size: 13px; color: #34435a; }
.sku-delete-x { font-size: 18px; line-height: 1; padding: 0 4px; }
.sku-toolbar {
  display: flex;
  align-items: center;
}

.page-heading,
.table-summary,
.sku-actions { display: flex; gap: 10px; }
.batch-bar { display: flex; align-items: center; gap: 10px; margin-bottom: 12px; padding: 8px 12px; background: var(--color-primary-light); border-radius: 8px; font-size: 13px; color: #34435a; }
.sku-delete-x { font-size: 18px; line-height: 1; padding: 0 4px; }
.sku-toolbar {
  justify-content: space-between;
}

.page-heading {
  justify-content: space-between;
  align-items: center;
  gap: 16px;

  h2 {
    margin: 0 0 7px;
    color: #273449;
    font-size: 22px;
  }

  p {
    margin: 0;
    color: #8b97a8;
    font-size: 13px;
  }
}

.heading-actions {
  gap: 10px;
}

.filter-card,
.table-card {
  border: none;
  border-radius: 10px;
}

.filter-card :deep(.el-card__body) {
  padding-bottom: 2px;
}

.table-summary {
  margin-bottom: 16px;

  strong {
    color: #34435a;
    font-size: 15px;
  }

  span {
    color: #929dad;
    font-size: 12px;
  }
}

.product-cell {
  gap: 12px;
}

.product-cover {
  width: 54px;
  height: 54px;
  flex: 0 0 54px;
  border-radius: 7px;
  background: #f2f4f7;
}

.product-cover-empty {
  display: grid;
  place-items: center;
  color: #a1aab7;
  font-size: 11px;
}

.product-info {
  display: flex;
  flex-direction: column;
  gap: 6px;
  min-width: 0;

  strong {
    overflow: hidden;
    color: #34435a;
    text-overflow: ellipsis;
    white-space: nowrap;
  }

  span {
    color: #929dad;
    font-size: 12px;
  }
}

.pagination-wrap {
  display: flex;
  justify-content: flex-end;
  padding-top: 18px;
}

.sku-actions { display: flex; gap: 10px; }
.batch-bar { display: flex; align-items: center; gap: 10px; margin-bottom: 12px; padding: 8px 12px; background: var(--color-primary-light); border-radius: 8px; font-size: 13px; color: #34435a; }
.sku-delete-x { font-size: 18px; line-height: 1; padding: 0 4px; }
.sku-toolbar {
  margin-bottom: 18px;

  strong {
    color: #34435a;
  }

  p {
    margin: 6px 0 0;
    color: #929dad;
    font-size: 12px;
  }
}

.phone-preview { max-width: 375px; margin: 0 auto; border: 1px solid #e2e8f0; border-radius: 20px; overflow: hidden; background: #f1f5f9; max-height: 72vh; overflow-y: auto; }
.preview-cover { width: 100%; aspect-ratio: 1; object-fit: cover; display: block; background: #e2e8f0; }
.preview-empty { display: grid; place-items: center; color: #94a3b8; font-size: 13px; }
.preview-body { padding: 16px; background: #fff; display: flex; flex-direction: column; gap: 8px; }
.preview-price { color: #dc2626; font-size: 22px; font-weight: 700; }
.preview-body h3 { margin: 0; font-size: 17px; color: #0f172a; line-height: 1.45; }
.preview-sub { margin: 0; color: #64748b; font-size: 13px; }
.preview-meta { margin: 0; color: #94a3b8; font-size: 12px; }
.preview-section { border-top: 1px solid #eef2f7; padding-top: 12px; }
.preview-section p { margin: 8px 0 0; color: #334155; font-size: 13px; line-height: 1.7; }
.preview-detail { white-space: pre-wrap; }
.preview-skus { display: flex; flex-wrap: wrap; gap: 8px; margin-top: 8px; }
.preview-sku { padding: 6px 12px; border: 1px solid #e2e8f0; border-radius: 8px; font-size: 13px; color: #334155; }
.preview-detail-img { width: 100%; display: block; border-radius: 8px; }

@media (max-width: 768px) {
  .page-heading {
    align-items: flex-start;
    flex-direction: column;
  }

  .heading-actions {
    width: 100%;
  }

  .pagination-wrap {
    justify-content: center;
    overflow-x: auto;
  }
}
</style>
