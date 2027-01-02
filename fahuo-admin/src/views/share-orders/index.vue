<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { shareOrderApi, shareOrderStatusLabels, type ShareOrder } from '../../api/share'
import { getErrorMessage } from '../../api/error'
import { useAuthStore } from '../../stores/auth'
import { useRouter } from 'vue-router'

const auth = useAuthStore()
const router = useRouter()
const rows = ref<ShareOrder[]>([])
const total = ref(0)
const page = ref(1)
const loading = ref(false)
const busy = ref(false)
const query = reactive({ status: 'PENDING_REVIEW' })

const detailVisible = ref(false)
const detail = ref<ShareOrder | null>(null)
const review = reactive<{ skuId: number | null; amountApproved: string; freight: string; remark: string }>({
  skuId: null, amountApproved: '', freight: '0', remark: '',
})
const payable = computed(() => {
  const amount = Number(review.amountApproved)
  const freight = Number(review.freight)
  return Number.isFinite(amount) && Number.isFinite(freight) ? (amount + freight).toFixed(2) : '—'
})
const selectedSku = computed(() => detail.value?.skus?.find(s => s.skuId === review.skuId))
const units = computed(() => detail.value?.quantity ?? 1)
const reference = computed(() => Math.round(Number(selectedSku.value?.referencePrice || 0) * 100) * units.value / 100)
const difference = computed(() => (Number(payable.value) - Number(detail.value?.paidAmount)).toFixed(2))
const priceChanged = computed(() => detail.value != null && Number(payable.value) > Number(detail.value.paidAmount ?? detail.value.amountInput))
const priceLowered = computed(() => detail.value != null && Number(payable.value) < Number(detail.value.paidAmount ?? detail.value.amountInput))

let seq = 0
async function load() {
  const n = ++seq
  loading.value = true
  try {
    const result = await shareOrderApi.list({ status: query.status || undefined, page: page.value, pageSize: 20 })
    if (n === seq) { rows.value = result.items; total.value = result.total }
  } catch (e) {
    if (n === seq) { rows.value = []; total.value = 0; ElMessage.error(getErrorMessage(e)) }
  } finally { if (n === seq) loading.value = false }
}
function search() { page.value = 1; void load() }

async function openDetail(row: ShareOrder) {
  busy.value = true
  try {
    detail.value = await shareOrderApi.get(row.id)
    review.skuId = detail.value.skuId ?? null
    review.amountApproved = ''
    review.freight = String(detail.value.freight ?? 0)
    review.remark = ''
    detailVisible.value = true
  } catch (e) { ElMessage.error(getErrorMessage(e)) } finally { busy.value = false }
}
function validMoney(text: string, allowZero: boolean): boolean {
  return /^\d+(\.\d{1,2})?$/.test(text.trim()) && (allowZero ? Number(text) >= 0 : Number(text) > 0)
}
async function approve() {
  if (!detail.value) return
  if (busy.value) return
  if (!review.skuId || !selectedSku.value) { ElMessage.warning('请选择实际发货规格（SKU）'); return }
  if (!selectedSku.value.availableQuantity || selectedSku.value.availableQuantity < units.value) { ElMessage.warning('规格缺货，请补货或驳回退款'); return }
  if (Number(payable.value) > 21474836.47) { ElMessage.warning('应付金额超出支付范围'); return }
  if (!validMoney(review.amountApproved, false)) { ElMessage.warning('审核金额须大于 0 且最多两位小数'); return }
  if (Math.round(Number(review.amountApproved) * 100) % units.value !== 0) {
    ElMessage.warning('审核商品总额须能按件均分到分，请核对单价和数量'); return
  }
  if (!validMoney(review.freight, true)) { ElMessage.warning('运费须不小于 0 且最多两位小数'); return }
  if (priceChanged.value && !review.remark.trim()) { ElMessage.warning('应付高于已付须填写原因，消费者确认并补差后生效'); return }
  busy.value = true
  try {
    const id = detail.value.id
    if (reference.value <= 0 || Number(review.amountApproved) !== reference.value ||
        priceChanged.value || priceLowered.value || !detail.value.skuId) {
      const base = reference.value > 0 ? '参考总价 ¥' + reference.value.toFixed(2) : '未设置参考价'
      const message = [skuLabel(selectedSku.value), units.value + ' 件', base, '已付 ¥' + detail.value.paidAmount,
        '含运费应付 ¥' + payable.value, '差额 ¥' + difference.value].join('，')
      const confirmed = await ElMessageBox.confirm(message, '核对发货规格与金额', {
        type: 'warning', confirmButtonText: '确认审核', cancelButtonText: '返回检查',
      }).then(() => true, () => false)
      if (!confirmed || detail.value?.id !== id) return
    }
    const result = await shareOrderApi.review(id, {
      action: 'APPROVE', skuId: review.skuId,
      amountApproved: Number(review.amountApproved), freight: Number(review.freight),
      reviewRemark: review.remark.trim() || undefined,
    })
    ElMessage.success(result.status === 'PRICE_CONFIRMING' ? '已提交改价，等待消费者确认并补差' : '审核通过，已生成已付款订单待发货')
    detailVisible.value = false
    await load()
  } catch (e) { ElMessage.error(getErrorMessage(e)) } finally { busy.value = false }
}
async function reject() {
  if (!detail.value) return
  if (!review.remark.trim()) { ElMessage.warning('驳回须填写原因'); return }
  busy.value = true
  try {
    await shareOrderApi.review(detail.value.id, { action: 'REJECT', reviewRemark: review.remark.trim() })
    ElMessage.success('已驳回，已付金额将原路退回')
    detailVisible.value = false
    await load()
  } catch (e) { ElMessage.error(getErrorMessage(e)) } finally { busy.value = false }
}
function skuLabel(sku: NonNullable<ShareOrder['skus']>[number]): string {
  return [sku.skuCode, sku.colorName, sku.sizeName, sku.availableQuantity != null ? `可售${sku.availableQuantity}` : ''].filter(Boolean).join(' / ')
}
onMounted(load)
</script>

<template>
  <el-card shadow="never">
    <template #header><strong>分享单审核</strong></template>
    <el-alert title="先付款后审核：消费者先按自填金额付款，付款成功才进入待审核（未付款单不在此列表审核）。审核定 SKU/金额/运费：应付高于已付须消费者确认补差，低于已付自动退差额，驳回全额退款。" type="info" :closable="false" />
    <el-form inline style="margin-top: 12px">
      <el-form-item label="状态">
        <el-select v-model="query.status" clearable style="width: 170px">
          <el-option v-for="(label, value) in shareOrderStatusLabels" :key="value" :value="value" :label="label" />
        </el-select>
      </el-form-item>
      <el-form-item><el-button @click="search">查询</el-button></el-form-item>
    </el-form>
    <el-table :data="rows" v-loading="loading">
      <el-table-column prop="productName" label="商品" min-width="170" />
      <el-table-column prop="styleCode" label="款式编号" min-width="110" />
      <el-table-column label="客户" min-width="150">
        <template #default="{ row }">{{ row.customerNo || '—' }}{{ row.codeStatus === 'TEMPORARY' ? '（临时）' : '' }}</template>
      </el-table-column>
      <el-table-column prop="quantity" label="件数" width="72" />
      <el-table-column label="自填总额" width="120"><template #default="{ row }">¥{{ Number(row.amountInput).toFixed(2) }}</template></el-table-column>
      <el-table-column label="已付金额" width="120"><template #default="{ row }">{{ row.paidAmount != null ? '¥' + Number(row.paidAmount).toFixed(2) : '未付款' }}</template></el-table-column>
      <el-table-column label="颜色 / 尺码" min-width="140"><template #default="{ row }">{{ row.requestedColor || '—' }} / {{ row.requestedSize || '—' }}</template></el-table-column>
      <el-table-column prop="remark" label="消费者备注" min-width="160" />
      <el-table-column label="退款" min-width="140"><template #default="{ row }">{{ row.refundAmount ? '¥' + Number(row.refundAmount).toFixed(2) + '（' + (({ SUCCESS: '已退回', PENDING: '待执行', PROCESSING: '处理中', CLOSED: '关闭待处理', ABNORMAL: '异常待人工' } as Record<string,string>)[row.refundStatus || ''] || row.refundStatus) + '）' : '—' }}</template></el-table-column>
      <el-table-column label="状态" width="130">
        <template #default="{ row }"><el-tag :type="row.status === 'PENDING_REVIEW' ? 'warning' : row.status === 'REJECTED' ? 'danger' : 'info'">{{ shareOrderStatusLabels[row.status] || row.status }}</el-tag></template>
      </el-table-column>
      <el-table-column prop="createdAt" label="提交时间" min-width="160" />
      <el-table-column label="操作" width="110" fixed="right">
        <template #default="{ row }"><el-button link :disabled="busy" @click="openDetail(row)">{{ row.status === 'PENDING_REVIEW' && auth.hasPermission('SHARE_ORDER_REVIEW') ? '审核' : '详情' }}</el-button></template>
      </el-table-column>
    </el-table>
    <el-pagination v-model:current-page="page" :page-size="20" :total="total" layout="total,prev,pager,next" @current-change="load" />

    <el-drawer v-model="detailVisible" title="分享单详情 / 审核" size="min(560px,96vw)">
      <template v-if="detail">
        <el-descriptions :column="1" border>
          <el-descriptions-item label="商品">{{ detail.productName }}{{ detail.styleCode ? `（${detail.styleCode}）` : '' }}</el-descriptions-item>
          <el-descriptions-item label="客户编号">{{ detail.customerNo || '—' }}{{ detail.codeStatus === 'TEMPORARY' ? '（临时，付款后保留）' : '' }}</el-descriptions-item>
          <el-descriptions-item label="收货人">{{ detail.address?.recipientName || detail.customerName || '—' }} {{ detail.address?.recipientPhone || detail.address?.phone || '' }}</el-descriptions-item>
          <el-descriptions-item label="地址">{{ [detail.address?.province, detail.address?.city, detail.address?.district, detail.address?.detailAddress].filter(Boolean).join('') || '—' }}（{{ detail.addressSource || '' }}）</el-descriptions-item>
          <el-descriptions-item label="购买数量">{{ units }} 件</el-descriptions-item>
          <el-descriptions-item label="自填总额">¥{{ Number(detail.amountInput).toFixed(2) }}</el-descriptions-item>
          <el-descriptions-item label="已付金额">{{ detail.paidAmount != null ? '¥' + Number(detail.paidAmount).toFixed(2) + (detail.paidAt ? '（' + detail.paidAt + '）' : '') : '未付款，不能审核' }}</el-descriptions-item>
          <el-descriptions-item label="消费者选择规格">{{ detail.requestedColor || '—' }} / {{ detail.requestedSize || '—' }}</el-descriptions-item>
          <el-descriptions-item label="消费者备注">{{ detail.remark || '—' }}</el-descriptions-item>
          <el-descriptions-item v-if="detail.refundAmount" label="退款">¥{{ Number(detail.refundAmount).toFixed(2) }}（{{ ({ SUCCESS: '已退回', PENDING: '待执行', PROCESSING: '处理中', CLOSED: '关闭待处理', ABNORMAL: '异常，待人工处理' } as Record<string,string>)[detail.refundStatus || ''] || detail.refundStatus }}）<el-button v-if="auth.hasPermission('REFUND_READ')" link type="primary" @click="router.push({ path: '/refund-exceptions', query: { no: String(detail.id) } })">在异常退款页逐笔查单</el-button></el-descriptions-item>
          <el-descriptions-item label="状态">{{ shareOrderStatusLabels[detail.status] || detail.status }}</el-descriptions-item>
          <el-descriptions-item v-if="detail.salesOrderNo" label="正式订单号">{{ detail.salesOrderNo }}</el-descriptions-item>
          <el-descriptions-item v-if="detail.reviewRemark" label="审核备注">{{ detail.reviewRemark }}</el-descriptions-item>
        </el-descriptions>

        <el-form v-if="detail.status === 'PENDING_REVIEW' && auth.hasPermission('SHARE_ORDER_REVIEW')" label-width="110px" style="margin-top: 18px">
          <el-form-item label="发货规格" required>
            <el-select v-model="review.skuId" :disabled="detail.skuId != null" placeholder="选择实际发货 SKU" style="width: 100%">
              <el-option v-for="sku in detail.skus || []"  :key="sku.skuId" :value="sku.skuId" :label="skuLabel(sku)" :disabled="!sku.availableQuantity || sku.availableQuantity < units" />
            </el-select>
            <el-alert v-if="!(detail.skus || []).length" title="该商品尚无 SKU，须先补齐规格映射后才能审核通过" type="warning" :closable="false" style="margin-top: 8px" />
          </el-form-item>
          <el-form-item label="参考总价">{{ reference > 0 ? '¥' + reference.toFixed(2) : '未设置，请人工核价' }}</el-form-item>
          <el-form-item label="商品总额" required><el-input v-model="review.amountApproved" placeholder="全部件数的金额，不含运费"><template #prepend>¥</template></el-input></el-form-item>
          <el-form-item label="运费" required><el-input v-model="review.freight" placeholder="0 为免运费"><template #prepend>¥</template></el-input></el-form-item>
          <el-form-item label="应付合计"><strong>¥{{ payable }}</strong><span v-if="review.amountApproved">（与已付差额 ¥{{ difference }}）</span><span v-if="priceChanged" style="margin-left: 10px; color: #b45309">高于已付，须消费者确认并补差</span><span v-else-if="priceLowered" style="margin-left: 10px; color: #047857">低于已付，差额自动退回</span></el-form-item>
          <el-form-item label="审核备注"><el-input v-model="review.remark" type="textarea" maxlength="500" placeholder="应付高于已付/驳回时必填原因" /></el-form-item>
          <el-form-item>
            <el-button type="primary" :loading="busy" @click="approve">审核通过</el-button>
            <el-button type="danger" plain :loading="busy" @click="reject">驳回</el-button>
          </el-form-item>
        </el-form>
      </template>
    </el-drawer>
  </el-card>
</template>
