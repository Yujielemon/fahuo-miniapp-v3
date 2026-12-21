<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { getErrorMessage } from '../../api/error'
import {
  schemeEPriceApi,
  type LivestreamActivity,
  type LivestreamActivityPayload,
} from '../../api/scheme-e-prices'
import { useAuthStore } from '../../stores/auth'

const auth = useAuthStore()
const canManage = computed(() => auth.hasPermission('PRICE_LIVE_MANAGE'))
const canShare = computed(() => auth.hasPermission('PRICE_READ'))
const shareDialogVisible = ref(false)
const shareLoading = ref(false)
const shareLinks = ref<Array<{ productId: number; productName: string; skuId: number | null; skuCode: string; activityPrice: number; shareId: string; path: string }>>([])
const shareActivityId = ref<number | null>(null)
const loading = ref(true)
const rows = ref<LivestreamActivity[]>([])
const statusFilter = ref<number | undefined>()
const dialogVisible = ref(false)
const saving = ref(false)
const editingId = ref<number | null>(null)

const form = reactive<LivestreamActivityPayload>({
  activityCode: '',
  activityName: '',
  startsAt: '',
  endsAt: '',
  items: [],
})

function errorText(error: unknown): string {
  return getErrorMessage(error)
}

function formatDate(value: string): string {
  return value ? value.replace('T', ' ').slice(0, 19) : '—'
}

async function load(): Promise<void> {
  loading.value = true
  try {
    rows.value = await schemeEPriceApi.listLivestreamActivities(statusFilter.value)
  } catch (error) {
    ElMessage.error(errorText(error))
  } finally {
    loading.value = false
  }
}

function createShareId(): string {
  return Date.now().toString(36) + Math.random().toString(36).slice(2, 14) + Math.random().toString(36).slice(2, 14)
}

async function openShareLinks(row: LivestreamActivity): Promise<void> {
  if (row.status !== 1) {
    ElMessage.warning('请先启用直播活动，再生成直播商品链接')
    return
  }
  shareLoading.value = true
  try {
    const detail = await schemeEPriceApi.getLivestreamActivity(row.id)
    shareActivityId.value = row.id
    shareLinks.value = detail.items.map(item => {
      const shareId = createShareId()
      const params = [
        'id=' + encodeURIComponent(String(item.productId)),
        ...(item.skuId ? ['skuId=' + encodeURIComponent(String(item.skuId))] : []),
        'livestreamActivityId=' + encodeURIComponent(String(row.id)),
        'shareId=' + encodeURIComponent(shareId),
        'shareSource=LIVESTREAM',
        'shareChannel=LIVE_ROOM',
      ]
      return {
        productId: item.productId,
        productName: item.productName || '商品 #' + item.productId,
        skuId: item.skuId,
        skuCode: item.skuCode || '',
        activityPrice: item.activityPrice,
        shareId,
        path: 'pages/product/index?' + params.join('&'),
      }
    })
    if (!shareLinks.value.length) {
      ElMessage.warning('该活动没有可分享的商品')
      return
    }
    shareDialogVisible.value = true
  } catch (error) {
    ElMessage.error(errorText(error))
  } finally {
    shareLoading.value = false
  }
}

async function copyShareLink(link: (typeof shareLinks.value)[number]): Promise<void> {
  try {
    await navigator.clipboard.writeText(link.path)
  } catch {
    ElMessage.error('浏览器未允许剪贴板访问，请在安全环境下重试')
    return
  }
  try {
    await schemeEPriceApi.recordShareEvent({
      eventId: createShareId(),
      shareId: link.shareId,
      eventType: 'SHARE_INITIATED',
      shareSource: 'LIVESTREAM',
      shareChannel: 'LIVE_ROOM',
      productId: link.productId,
      skuId: link.skuId,
      livestreamActivityId: shareActivityId.value,
    })
    ElMessage.success('直播商品小程序路径已复制')
  } catch {
    ElMessage.warning('路径已复制，但分享统计暂未记录')
  }
}

function resetForm(): void {
  Object.assign(form, {
    activityCode: '',
    activityName: '',
    startsAt: '',
    endsAt: '',
    items: [{ productId: 0, skuId: null, activityPrice: 0 }],
  })
}

function addItem(): void {
  form.items.push({ productId: 0, skuId: null, activityPrice: 0 })
}

function removeItem(index: number): void {
  form.items.splice(index, 1)
}

function openCreate(): void {
  editingId.value = null
  resetForm()
  dialogVisible.value = true
}

async function openEdit(row: LivestreamActivity): Promise<void> {
  try {
    const detail = await schemeEPriceApi.getLivestreamActivity(row.id)
    editingId.value = row.id
    Object.assign(form, {
      activityCode: detail.activity.activityCode,
      activityName: detail.activity.activityName,
      startsAt: detail.activity.startsAt,
      endsAt: detail.activity.endsAt,
      items: detail.items.map(item => ({
        productId: item.productId,
        skuId: item.skuId,
        activityPrice: item.activityPrice,
      })),
    })
    dialogVisible.value = true
  } catch (error) {
    ElMessage.error(errorText(error))
  }
}

async function save(): Promise<void> {
  if (!form.activityCode.trim() || !form.activityName.trim()) {
    ElMessage.warning('请填写活动编码和活动名称')
    return
  }
  if (!form.startsAt || !form.endsAt || form.startsAt >= form.endsAt) {
    ElMessage.warning('请设置正确的活动开始和结束时间')
    return
  }
  if (!form.items.length || form.items.some(item =>
    !item.productId || item.productId <= 0 || item.activityPrice < 0
  )) {
    ElMessage.warning('请至少添加一条有效的活动商品价格')
    return
  }

  saving.value = true
  try {
    const payload: LivestreamActivityPayload = {
      ...form,
      items: form.items.map(item => ({
        productId: Number(item.productId),
        skuId: item.skuId ? Number(item.skuId) : null,
        activityPrice: Number(item.activityPrice),
      })),
    }
    if (editingId.value) {
      await schemeEPriceApi.updateLivestreamActivity(editingId.value, payload)
      ElMessage.success('直播活动已更新')
    } else {
      await schemeEPriceApi.createLivestreamActivity(payload)
      ElMessage.success('直播活动已创建，默认处于草稿状态')
    }
    dialogVisible.value = false
    await load()
  } catch (error) {
    ElMessage.error(errorText(error))
  } finally {
    saving.value = false
  }
}

async function toggleStatus(row: LivestreamActivity): Promise<void> {
  const next = row.status === 1 ? 0 : 1
  try {
    await ElMessageBox.confirm(
      next === 1
        ? '启用后，活动时间范围内将允许命中该活动价；活动结束后会自动停止命中。'
        : '停用后，该活动价将立即停止命中。',
      next === 1 ? '启用直播活动' : '停用直播活动',
      { type: 'warning' }
    )
    await schemeEPriceApi.setLivestreamActivityStatus(row.id, next)
    ElMessage.success(next === 1 ? '直播活动已启用' : '直播活动已停用')
    await load()
  } catch (error) {
    if (error !== 'cancel' && error !== 'close') ElMessage.error(errorText(error))
  }
}

onMounted(() => { void load() })
</script>

<template>
  <div class="live-price-page">
    <div class="page-heading">
      <div>
        <h2>直播活动价格</h2>
        <p>设置直播期间的临时商品/规格价格，到达结束时间后自动停止命中</p>
      </div>
      <el-button v-if="canManage" type="primary" @click="openCreate">新建直播活动</el-button>
    </div>

    <el-alert
      title="活动价只在指定活动有效期内参与试算。活动结束后自动停止命中；若同时命中客户专属价，系统自动比较两者并取较低价。"
      type="warning"
      :closable="false"
      show-icon
    />

    <el-card shadow="never">
      <el-form :inline="true">
        <el-form-item label="活动状态">
          <el-select v-model="statusFilter" clearable placeholder="全部状态" style="width: 140px">
            <el-option label="草稿/停用" :value="0" />
            <el-option label="启用" :value="1" />
          </el-select>
        </el-form-item>
        <el-form-item>
          <el-button type="primary" @click="load">查询</el-button>
          <el-button @click="statusFilter = undefined; load()">重置</el-button>
        </el-form-item>
      </el-form>

      <el-table v-loading="loading" :data="rows" row-key="id" show-header style="min-height: 240px">
        <el-table-column prop="activityCode" label="活动编码" min-width="130" />
        <el-table-column prop="activityName" label="活动名称" min-width="160" />
        <el-table-column label="活动时间" min-width="300">
          <template #default="{ row }">
            {{ formatDate(row.startsAt) }} 至 {{ formatDate(row.endsAt) }}
          </template>
        </el-table-column>
        <el-table-column prop="itemCount" label="商品/规格数" width="110" align="center" />
        <el-table-column label="状态" width="100">
          <template #default="{ row }">
            <el-tag :type="row.status === 1 ? 'success' : 'info'">
              {{ row.status === 1 ? '启用' : '草稿/停用' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column v-if="canManage || canShare" label="操作" width="260" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" :loading="shareLoading" @click="openShareLinks(row)">小程序链接</el-button>
            <el-button v-if="canManage && row.status === 0" link type="primary" @click="openEdit(row)">编辑</el-button>
            <el-button v-if="canManage" link :type="row.status === 1 ? 'warning' : 'success'" @click="toggleStatus(row)">
              {{ row.status === 1 ? '停用' : '启用' }}
            </el-button>
          </template>
        </el-table-column>
        <template #empty><el-empty v-if="!loading" description="暂无直播活动" /></template>
      </el-table>
    </el-card>

    <el-dialog v-model="dialogVisible" :title="editingId ? '编辑直播活动' : '新建直播活动'" width="900px" top="4vh">
      <el-form :model="form" label-width="110px">
        <el-row :gutter="16">
          <el-col :span="12">
            <el-form-item label="活动编码">
              <el-input v-model="form.activityCode" maxlength="64" />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="活动名称">
              <el-input v-model="form.activityName" maxlength="128" />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="开始时间">
              <el-date-picker v-model="form.startsAt" type="datetime" value-format="YYYY-MM-DDTHH:mm:ss" style="width: 100%" />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="结束时间">
              <el-date-picker v-model="form.endsAt" type="datetime" value-format="YYYY-MM-DDTHH:mm:ss" style="width: 100%" />
            </el-form-item>
          </el-col>
        </el-row>

        <div class="items-heading">
          <strong>活动商品价格</strong>
          <el-button size="small" @click="addItem">添加商品/规格</el-button>
        </div>
        <el-table :data="form.items" border>
          <el-table-column label="商品ID" min-width="140">
            <template #default="{ row }">
              <el-input-number v-model="row.productId" :min="1" :controls="false" style="width: 100%" />
            </template>
          </el-table-column>
          <el-table-column label="SKU ID（选填）" min-width="150">
            <template #default="{ row }">
              <el-input-number v-model="row.skuId" :min="1" :controls="false" style="width: 100%" />
            </template>
          </el-table-column>
          <el-table-column label="活动价格" min-width="150">
            <template #default="{ row }">
              <el-input-number v-model="row.activityPrice" :min="0" :precision="2" style="width: 100%" />
            </template>
          </el-table-column>
          <el-table-column label="操作" width="80">
            <template #default="{ $index }">
              <el-button link type="danger" @click="removeItem($index)">删除</el-button>
            </template>
          </el-table-column>
        </el-table>
        <p class="field-tip">SKU ID 留空表示整款商品活动价；填写 SKU ID 表示只对指定规格生效。</p>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="save">保存草稿</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="shareDialogVisible" title="直播商品小程序路径" width="820px">
      <el-alert
        title="将路径复制到微信直播间商品链接配置。接收方打开后会重新校验商品、规格、客户身份和当前活动有效期，不会沿用复制时的价格。"
        type="info"
        :closable="false"
        show-icon
      />
      <el-table :data="shareLinks" row-key="shareId" size="small" style="margin-top: 14px">
        <el-table-column prop="productName" label="商品" min-width="150" />
        <el-table-column prop="productId" label="商品ID" width="90" />
        <el-table-column label="规格" min-width="110">
          <template #default="{ row }">{{ row.skuCode || '整款商品' }}</template>
        </el-table-column>
        <el-table-column label="活动价" width="100">
          <template #default="{ row }">¥{{ Number(row.activityPrice).toFixed(2) }}</template>
        </el-table-column>
        <el-table-column label="小程序页面路径" min-width="240">
          <template #default="{ row }"><span class="share-path">{{ row.path }}</span></template>
        </el-table-column>
        <el-table-column label="操作" width="90" fixed="right">
          <template #default="{ row }"><el-button link type="primary" @click="copyShareLink(row)">复制路径</el-button></template>
        </el-table-column>
      </el-table>
      <template #footer><el-button @click="shareDialogVisible = false">关闭</el-button></template>
    </el-dialog>
  </div>
</template>

<style scoped lang="scss">
.live-price-page { display: flex; flex-direction: column; gap: 18px; min-width: 0; }
.page-heading, .items-heading { display: flex; align-items: center; justify-content: space-between; gap: 16px; }
.page-heading h2 { margin: 0 0 7px; color: #273449; font-size: 22px; }
.page-heading p, .field-tip { margin: 0; color: #8b97a8; font-size: 12px; }
.items-heading { margin: 12px 0; }
.field-tip { margin-top: 8px; }
.share-path { display: block; overflow-wrap: anywhere; color: #596579; font-size: 12px; line-height: 1.5; }
</style>
