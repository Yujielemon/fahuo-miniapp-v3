<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { http } from '../../api/http'
import { getErrorMessage } from '../../api/error'
import type { ApiResponse } from '../../api/types'
import { useAuthStore } from '../../stores/auth'
interface Run {
  id: number; billDate: string; status: string; paymentCount: number; refundCount: number
  paymentAmount: number; refundRequestedAmount: number; differenceCount: number; excludedCount: number; errorCode: string | null
}
interface Difference {kind: string; referenceNo: string; code: string; billAmount: number | null; localAmount: number | null; billStatus: string | null; localStatus: string | null}
const auth = useAuthStore()
const date = ref('')
const runs = ref<Run[]>([])
const selected = ref<Run | null>(null)
const items = ref<Difference[]>([])
const page = ref(1)
const busy = ref(false)
let seq = 0
async function load() {
  try {
    const {data} = await http.get<ApiResponse<Run[]>>('/v1/admin/finance/reconciliation')
    if(data.code !== 'SUCCESS') throw new Error(data.message)
    runs.value = data.data
  } catch(e) { ElMessage.error(getErrorMessage(e)) }
}
async function execute() {
  if(!date.value || busy.value) return
  busy.value = true
  try {
    const {data} = await http.post<ApiResponse<Run>>('/v1/admin/finance/reconciliation', null, {params:{date:date.value}})
    if(data.code !== 'SUCCESS') throw new Error(data.message)
    if(data.data.status === 'FAILED') ElMessage.warning('账单下载或校验失败，请核实配置及账单生成状态')
    else ElMessage.success('对账报告已生成')
    await load()
  } catch(e) { ElMessage.error(getErrorMessage(e)) }
  finally { busy.value = false }
}
async function detail() {
  const id = selected.value?.id
  if(!id) return
  const n = ++seq
  items.value = []
  try {
    const {data} = await http.get<ApiResponse<Difference[]>>('/v1/admin/finance/reconciliation/'+id+'/differences',{params:{page:page.value,pageSize:50}})
    if(data.code !== 'SUCCESS') throw new Error(data.message)
    if(n===seq) items.value=data.data
  } catch(e) { if(n===seq) ElMessage.error(getErrorMessage(e)) }
}
function select(row: Run) { selected.value=row; page.value=1; void detail() }
onMounted(load)
</script>
<template>
  <el-card>
    <template #header><strong>微信支付对账中心</strong></template>
    <el-alert type="info" :closable="false" title="交易账单核对（北京时间）。退款金额为申请金额，不代表到账；差异仅供核实，不自动修改订单或资金。" />
    <el-form inline style="margin-top:16px" @submit.prevent="execute">
      <el-form-item label="账单日期"><el-date-picker v-model="date" type="date" value-format="YYYY-MM-DD" /></el-form-item>
      <el-form-item><el-button v-if="auth.hasPermission('RECONCILIATION_RUN')" type="primary" native-type="submit" :disabled="!date" :loading="busy">下载并对账</el-button><el-button @click="load">刷新记录</el-button></el-form-item>
    </el-form>
    <el-table :data="runs" row-key="id" stripe>
      <el-table-column prop="id" label="批次" width="85" />
      <el-table-column prop="billDate" label="账单日" width="125" />
      <el-table-column prop="status" label="状态" width="130" />
      <el-table-column prop="paymentCount" label="支付笔数" width="100" />
      <el-table-column prop="paymentAmount" label="订单金额（元）" width="140" />
      <el-table-column prop="refundCount" label="退款笔数" width="100" />
      <el-table-column prop="refundRequestedAmount" label="申请退款（元）" width="145" />
      <el-table-column prop="differenceCount" label="差异数" width="90" />
      <el-table-column prop="excludedCount" label="其他应用/类型排除数" width="160" />
      <el-table-column prop="errorCode" label="失败原因" min-width="210" />
      <el-table-column label="操作" width="110"><template #default="{row}"><el-button link type="primary" @click="select(row)">差异明细</el-button></template></el-table-column>
    </el-table>
    <template v-if="selected">
      <h3>批次 {{selected.id}} 差异明细</h3>
      <el-table :data="items">
        <el-table-column prop="kind" label="类型" width="100" />
        <el-table-column prop="referenceNo" label="商户单号" min-width="230" />
        <el-table-column prop="code" label="差异原因" min-width="240" />
        <el-table-column prop="billAmount" label="账单金额" width="120" />
        <el-table-column prop="localAmount" label="本地金额" width="120" />
        <el-table-column prop="billStatus" label="账单状态" width="120" />
        <el-table-column prop="localStatus" label="本地状态" width="120" />
      </el-table>
      <el-pagination v-model:current-page="page" :page-size="50" :total="selected.differenceCount" layout="total, prev, pager, next" @current-change="detail" />
    </template>
  </el-card>
</template>
