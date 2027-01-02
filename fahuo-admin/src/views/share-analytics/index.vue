<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { http } from '../../api/http'
import type { ApiResponse } from '../../api/types'
import { getErrorMessage } from '../../api/error'
import { useAuthStore } from '../../stores/auth'
import NumberFlow from '@number-flow/vue'

interface ShareRow {
  productId: number
  productName: string
  styleCode: string
  shareSource: string
  shareChannel: string
  shareCount: number
  openCount: number
  openedShareCount: number
}
interface ShareReport {
  from: string
  to: string
  shareCount: number
  openCount: number
  rows: ShareRow[]
  rowsTruncated?: boolean
}
const auth = useAuthStore()
const report = ref<ShareReport | null>(null)
const loading = ref(false)
const error = ref('')
const date = (value: Date) => {
  const d = new Date(value.getTime() - value.getTimezoneOffset() * 60000)
  return d.toISOString().slice(0, 10)
}
const from = ref(date(new Date(Date.now() - 6 * 86400000)))
const to = ref(date(new Date()))
const visitRatio = computed(() => report.value && report.value.shareCount
  ? report.value.openCount / report.value.shareCount * 100
  : null)
const sourceLabel = (value: string) => value === 'LIVESTREAM' ? '直播活动' : '商品详情'
const rowKey = (row: ShareRow) => row.productId + ':' + row.shareSource + ':' + row.shareChannel
const channelLabel = (value: string) => ({
  FRIEND: '微信好友/群',
  TIMELINE: '朋友圈',
  LIVE_ROOM: '直播间商品链接',
}[value] || value)

async function load(): Promise<void> {
  if (!auth.hasPermission('PRODUCT_SHARE_READ')) return
  if (!from.value || !to.value || from.value > to.value) {
    ElMessage.warning('请选择正确的统计日期范围')
    return
  }
  loading.value = true
  error.value = ''
  report.value = null
  try {
    const response = await http.get<ApiResponse<ShareReport>>(
      '/v1/admin/product-share-analytics',
      { params: { from: from.value, to: to.value } },
    )
    if (response.data.code !== 'SUCCESS') throw new Error(response.data.message || '分享统计读取失败')
    report.value = response.data.data
  } catch (cause) {
    error.value = getErrorMessage(cause)
  } finally {
    loading.value = false
  }
}
onMounted(() => { void load() })
</script>

<template>
  <div class="share-analytics">
    <el-card shadow="never">
      <div class="heading">
        <div>
          <h2>商品分享统计</h2>
          <p>查看商品详情、直播活动及不同微信分享渠道带来的分享发起和商品页访问</p>
        </div>
        <el-tag type="success">按商家隔离</el-tag>
      </div>
      <el-form inline>
        <el-form-item label="开始日期">
          <el-date-picker v-model="from" type="date" value-format="YYYY-MM-DD" />
        </el-form-item>
        <el-form-item label="结束日期">
          <el-date-picker v-model="to" type="date" value-format="YYYY-MM-DD" />
        </el-form-item>
        <el-button type="primary" :loading="loading" @click="load">查询</el-button>
      </el-form>
      <el-alert v-if="error" :title="error" type="error" :closable="false" />
    </el-card>

    <el-row v-if="report" :gutter="14">
      <el-col :xs="12" :sm="8">
        <el-card shadow="never" class="metric"><span>分享发起次数</span><strong><NumberFlow :value="report.shareCount" locales="zh-CN" /></strong></el-card>
      </el-col>
      <el-col :xs="12" :sm="8">
        <el-card shadow="never" class="metric"><span>分享链接访问次数</span><strong><NumberFlow :value="report.openCount" locales="zh-CN" /></strong></el-card>
      </el-col>
      <el-col :xs="12" :sm="8">
        <el-card shadow="never" class="metric"><span>访问/分享发起比例</span><strong><template v-if="visitRatio === null">—</template><NumberFlow v-else :value="visitRatio" :format="{ minimumFractionDigits: 1, maximumFractionDigits: 1 }" suffix="%" locales="zh-CN" /></strong></el-card>
      </el-col>
    </el-row>

    <el-card shadow="never">
      <template #header><strong>商品及渠道明细</strong></template>
      <el-table v-loading="loading" :data="report?.rows || []" :row-key="rowKey">
        <el-table-column prop="productName" label="商品名称" min-width="160" />
        <el-table-column prop="styleCode" label="款号" min-width="120" />
        <el-table-column label="分享来源" width="110">
          <template #default="{ row }">{{ sourceLabel(row.shareSource) }}</template>
        </el-table-column>
        <el-table-column label="分享渠道" min-width="150">
          <template #default="{ row }">{{ channelLabel(row.shareChannel) }}</template>
        </el-table-column>
        <el-table-column prop="shareCount" label="分享发起" width="100" align="right" />
        <el-table-column prop="openCount" label="链接访问" width="100" align="right" />
        <el-table-column prop="openedShareCount" label="产生访问的分享链接数" min-width="150" align="right" />
        <template #empty><el-empty description="所选日期暂无分享记录" /></template>
      </el-table>
      <el-alert v-if="report?.rowsTruncated" title="明细超过 500 组，仅显示分享量最高的前 500 组；上方总计为全部数据，明细合计可能小于总计，请缩小日期范围查看。" type="warning" :closable="false" />
      <p class="note">说明：分享发起次数表示小程序分享面板被触发或商家复制直播链接的次数，不代表微信平台确认发送成功；链接访问次数是商品页成功打开的记录，不代表独立用户数。统计按分享标识归因，不采集访问者微信 OpenID 或手机号。</p>
    </el-card>
  </div>
</template>

<style scoped>
.share-analytics { display: flex; flex-direction: column; gap: 16px; min-width: 0; }
.heading { display: flex; align-items: flex-start; justify-content: space-between; gap: 16px; margin-bottom: 18px; }
.heading h2 { margin: 0 0 6px; color: #273449; font-size: 22px; }
.heading p, .note { margin: 0; color: #8793a4; font-size: 12px; line-height: 1.7; }
.metric :deep(.el-card__body) { display: flex; flex-direction: column; gap: 14px; padding: 20px 22px; }
.metric span { color: #64748b; font-size: 13px; line-height: 1.5; }
.metric strong { color: #0f172a; font-size: 28px; line-height: 1.2; }
.note { margin-top: 14px; }
</style>
