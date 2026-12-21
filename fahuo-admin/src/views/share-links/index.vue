<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { shareLinkApi, shareMiniappPath, type ShareLink } from '../../api/share'
import { productApi, type ProductListItem, type ProductVisibility } from '../../api/products'
import { getErrorMessage } from '../../api/error'
import { useAuthStore } from '../../stores/auth'

const auth = useAuthStore()
const rows = ref<ShareLink[]>([])
const total = ref(0)
const page = ref(1)
const loading = ref(false)
const busy = ref(false)
const query = reactive({ status: '' })
const statusLabels: Record<string, string> = { ENABLED: '启用', DISABLED: '停用', EXPIRED: '已过期' }

const dialog = ref(false)
const products = ref<ProductListItem[]>([])
const productsLoading = ref(false)
const form = reactive<{ productId: number | null; title: string; expireAt: string; visibility: ProductVisibility }>({
  productId: null, title: '', expireAt: '', visibility: 'SHARE_ONLY',
})
const createdPath = ref('')

let seq = 0
async function load() {
  const n = ++seq
  loading.value = true
  try {
    const result = await shareLinkApi.list({ status: query.status || undefined, page: page.value, pageSize: 20 })
    if (n === seq) { rows.value = result.items; total.value = result.total }
  } catch (e) {
    if (n === seq) { rows.value = []; total.value = 0; ElMessage.error(getErrorMessage(e)) }
  } finally { if (n === seq) loading.value = false }
}
function search() { page.value = 1; void load() }

async function searchProducts(keyword: string) {
  productsLoading.value = true
  try {
    const result = await productApi.list({ q: keyword || undefined, page: 1, pageSize: 20 })
    products.value = result.items
  } catch (e) { ElMessage.error(getErrorMessage(e)) } finally { productsLoading.value = false }
}
function openCreate() {
  form.productId = null; form.title = ''; form.expireAt = ''; form.visibility = 'SHARE_ONLY'
  createdPath.value = ''
  dialog.value = true
  void searchProducts('')
}
function onProductChange(id: number | null) {
  const product = products.value.find(p => p.id === id)
  if (product) { form.title = product.productName; form.visibility = product.visibility || 'PUBLIC' }
}
async function create() {
  if (!form.productId) { ElMessage.warning('请选择商品'); return }
  busy.value = true
  try {
    const link = await shareLinkApi.create({
      productId: form.productId,
      title: form.title || undefined,
      expireAt: form.expireAt || null,
      markShareOnly: form.visibility === 'SHARE_ONLY',
    })
    if (form.visibility === 'PUBLIC') await shareLinkApi.setProductVisibility(form.productId, 'PUBLIC')
    createdPath.value = shareMiniappPath(link.shareCode)
    ElMessage.success('分享链接已生成，短码：' + link.shareCode)
    await load()
  } catch (e) { ElMessage.error(getErrorMessage(e)) } finally { busy.value = false }
}
async function copyPath(row: ShareLink) {
  const path = shareMiniappPath(row.shareCode)
  try { await navigator.clipboard.writeText(path); ElMessage.success('小程序 path 已复制：' + path) }
  catch { ElMessage.info('小程序 path：' + path) }
}
async function toggle(row: ShareLink) {
  const next = row.status === 'ENABLED' ? 'DISABLED' : 'ENABLED'
  busy.value = true
  try { await shareLinkApi.setStatus(row, next); ElMessage.success(next === 'ENABLED' ? '已启用' : '已停用'); await load() }
  catch (e) { ElMessage.error(getErrorMessage(e)) } finally { busy.value = false }
}
onMounted(load)
</script>

<template>
  <el-card shadow="never">
    <template #header><strong>分享链接管理</strong></template>
    <el-alert title="生成分享卡片后，在小程序/客服微信中转发；消费者凭卡片进入填写金额，后台审核。仅分享商品不进小程序商品列表与搜索。" type="info" :closable="false" />
    <el-form inline style="margin-top: 12px">
      <el-form-item label="状态">
        <el-select v-model="query.status" clearable style="width: 140px">
          <el-option v-for="(label, value) in statusLabels" :key="value" :value="value" :label="label" />
        </el-select>
      </el-form-item>
      <el-button @click="search">查询</el-button>
      <el-button v-if="auth.hasPermission('SHARE_LINK_MANAGE')" type="primary" @click="openCreate">新增分享链接</el-button>
    </el-form>
    <el-table :data="rows" v-loading="loading">
      <el-table-column prop="productName" label="商品" min-width="180" />
      <el-table-column label="可见性" width="110"><template #default="{ row }">{{ row.visibility === 'SHARE_ONLY' ? '仅分享' : '公开' }}</template></el-table-column>
      <el-table-column prop="pendingCount" label="待审核" width="90" />
      <el-table-column prop="shareCode" label="短码" min-width="150" />
      <el-table-column label="小程序 path" min-width="260"><template #default="{ row }">{{ row.sharePath || shareMiniappPath(row.shareCode) }}</template></el-table-column>
      <el-table-column label="状态" width="100">
        <template #default="{ row }"><el-tag :type="row.status === 'ENABLED' ? 'success' : 'info'">{{ statusLabels[row.status] || row.status }}</el-tag></template>
      </el-table-column>
      <el-table-column prop="expireAt" label="有效期至" min-width="160"><template #default="{ row }">{{ row.expireAt || '长期有效' }}</template></el-table-column>
      <el-table-column prop="createdAt" label="创建时间" min-width="160" />
      <el-table-column label="操作" width="180" fixed="right">
        <template #default="{ row }">
          <el-button link @click="copyPath(row)">复制 path</el-button>
          <template v-if="auth.hasPermission('SHARE_LINK_MANAGE')">
            <el-button link :disabled="busy" @click="toggle(row)">{{ row.status === 'ENABLED' ? '停用' : '启用' }}</el-button>
          </template>
        </template>
      </el-table-column>
    </el-table>
    <el-pagination v-model:current-page="page" :page-size="20" :total="total" layout="total,prev,pager,next" @current-change="load" />

    <el-dialog v-model="dialog" title="新增分享链接" width="min(620px,96vw)">
      <el-form label-width="110px">
        <el-form-item label="商品" required>
          <el-select v-model="form.productId" filterable remote :remote-method="searchProducts" :loading="productsLoading" placeholder="搜索并选择商品" style="width: 100%" @change="onProductChange">
            <el-option v-for="p in products" :key="p.id" :value="p.id" :label="`${p.productName}（${p.styleCode}）${p.visibility === 'SHARE_ONLY' ? ' · 仅分享' : ''}`" />
          </el-select>
        </el-form-item>
        <el-form-item label="卡片标题"><el-input v-model="form.title" maxlength="64" placeholder="默认商品名" /></el-form-item>
        <el-form-item label="商品可见性">
          <el-radio-group v-model="form.visibility">
            <el-radio value="SHARE_ONLY">仅分享（列表不可见）</el-radio>
            <el-radio value="PUBLIC">公开</el-radio>
          </el-radio-group>
        </el-form-item>
        <el-form-item label="有效期至"><el-date-picker v-model="form.expireAt" type="datetime" placement="bottom-end" value-format="YYYY-MM-DDTHH:mm:ss" placeholder="不填为长期有效" style="width: 100%" /></el-form-item>
        <el-alert v-if="createdPath" :title="'已生成小程序 path：' + createdPath" type="success" :closable="false" />
      </el-form>
      <template #footer>
        <el-button @click="dialog = false">关闭</el-button>
        <el-button type="primary" :loading="busy" @click="create">生成短码</el-button>
      </template>
    </el-dialog>
  </el-card>
</template>
