<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { http } from '../../api/http'
import type { ApiResponse } from '../../api/types'
import { getErrorMessage } from '../../api/error'

interface PaymentRow {
  orderNo: string
  orderStatus: string
  paymentStatus: string
  reviewReason: string | null
  payableAmount: number
  paidAmount: number
  outTradeNo: string
  transactionId: string | null
  attemptNo: number
  amount: number
  currency: string
  status: string
  failureCode: string | null
  createdAt: string
  successTime: string | null
  source: string
  paymentChannel: string
}
interface PaymentPage { items: PaymentRow[]; total: number; page: number; pageSize: number }
const rows = ref<PaymentRow[]>([])
const total = ref(0)
const page = ref(1)
const loading = ref(false)
const orderNo = ref('')
const status = ref('')
const reviewOnly = ref(false)
const states = ['CREATING', 'PREPAY', 'UNKNOWN', 'SUCCESS', 'CLOSED', 'FAILED']
let generation = 0
async function load() {
  const request = ++generation
  loading.value = true
  try {
    const { data } = await http.get<ApiResponse<PaymentPage>>('/v1/admin/finance/payments', {
      params: { orderNo: orderNo.value.trim() || undefined, status: status.value || undefined,
        reviewOnly: reviewOnly.value, page: page.value, pageSize: 20 },
    })
    if (data.code !== 'SUCCESS') throw new Error(data.message)
    if (request === generation) { rows.value = data.data.items; total.value = data.data.total }
  } catch (error) {
    if (request === generation) {
      rows.value = []; total.value = 0
      ElMessage.error(getErrorMessage(error))
    }
  } finally { if (request === generation) loading.value = false }
}
function search() { page.value = 1; void load() }
onMounted(load)
</script>

<template>
  <el-card>
    <template #header><strong>微信支付记录</strong></template>
    <el-alert title="只读查询：每行代表一次支付尝试，不代表一笔独立订单。异常收款须人工核实；本页面不执行退款或修改订单。"
      type="info" :closable="false" show-icon />
    <el-form inline class="filters" @submit.prevent="search">
      <el-form-item label="订单号"><el-input v-model="orderNo" maxlength="32" clearable /></el-form-item>
      <el-form-item label="支付尝试状态">
        <el-select v-model="status" clearable placeholder="全部" style="width: 150px">
          <el-option v-for="s in states" :key="s" :label="s" :value="s" />
        </el-select>
      </el-form-item>
      <el-form-item><el-checkbox v-model="reviewOnly">仅异常待核实订单</el-checkbox></el-form-item>
      <el-form-item><el-button type="primary" native-type="submit" :loading="loading">查询</el-button></el-form-item>
    </el-form>
    <el-table v-loading="loading" :data="rows" row-key="outTradeNo" stripe>
      <el-table-column prop="orderNo" label="订单号" min-width="190" />
      <el-table-column label="来源" width="100"><template #default="{ row }">{{ row.source === 'SHARE' ? '分享单' : '普通订单' }}</template></el-table-column>
      <el-table-column label="渠道" width="110"><template #default="{ row }">{{ row.paymentChannel === 'MOCK' ? '模拟支付' : '微信支付' }}</template></el-table-column>
      <el-table-column prop="attemptNo" label="尝试序号" width="90" />
      <el-table-column prop="status" label="支付尝试状态" width="140" />
      <el-table-column prop="orderStatus" label="订单状态" width="170" />
      <el-table-column prop="amount" label="尝试金额（元）" width="140" />
      <el-table-column prop="payableAmount" label="订单应付（元）" width="140" />
      <el-table-column prop="paidAmount" label="订单实收（元）" width="140" />
      <el-table-column prop="outTradeNo" label="商户支付单号" min-width="260" />
      <el-table-column prop="transactionId" label="微信交易号" min-width="250" />
      <el-table-column prop="successTime" label="成功时间" min-width="180" />
      <el-table-column prop="failureCode" label="失败代码" min-width="140" />
      <el-table-column prop="reviewReason" label="异常原因" min-width="300" />
    </el-table>
    <el-pagination v-model:current-page="page" :page-size="20" :total="total"
      layout="total, prev, pager, next" @current-change="load" />
  </el-card>
</template>
<style scoped>
.filters { margin-top: 18px; }
.el-pagination { margin-top: 16px; }
</style>
