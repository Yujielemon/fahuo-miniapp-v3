<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { useRoute } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { http } from '../../api/http'
import type { ApiResponse } from '../../api/types'
import { getErrorMessage } from '../../api/error'
import { useAuthStore } from '../../stores/auth'
interface Row { source:string; outRefundNo:string; refundId:string|null; outTradeNo:string; transactionId:string|null;
  amount:number; reason:string; refundType:string|null; status:string; manualRequired:boolean; superseded:boolean;
  retryCount:number; failureMessage:string|null; customerNo:string|null; customerName:string|null;
  orderNo:string|null; shareOrderId:number|null; aftersaleCaseId:number|null; createdAt:string; updatedAt:string }
interface Page { items:Row[]; total:number }
const route=useRoute(); const auth=useAuthStore()
const rows=ref<Row[]>([]); const total=ref(0); const page=ref(1); const loading=ref(false); const busy=ref('')
const keyword=ref(typeof route.query.no==='string'?route.query.no:''); const status=ref('')
const labels:Record<string,string>={PAYMENT:'普通订单',SHARE:'分享单',ABNORMAL:'异常待人工',CLOSED:'已关闭待处理',
  PROCESSING:'退款中',SUCCESS:'已退款',PENDING:'待执行',PRICE_DIFF:'退差',REJECT:'审核驳回',
  PRICE_REJECTED:'拒绝改价',DUPLICATE:'重复到账',AFTERSALE:'售后'}
async function load(){loading.value=true;try{
  const {data}=await http.get<ApiResponse<Page>>('/v1/admin/finance/refunds/exceptions',
    {params:{keyword:keyword.value.trim()||undefined,status:status.value||undefined,page:page.value,size:20}})
  if(data.code!=='SUCCESS')throw new Error(data.message)
  rows.value=data.data.items;total.value=data.data.total
}catch(e){ElMessage.error(getErrorMessage(e))}finally{loading.value=false}}
function search(){page.value=1;void load()}
async function act(row:Row,kind:'sync'|'confirm-rebuild'){
  if(kind==='confirm-rebuild')await ElMessageBox.confirm(
    '将先查询微信原退款，仅微信确认已关闭（CLOSED）才以新单号重建；处理中/异常/查无结果均禁止重建，防止重复退款。','确认重建异常退款')
  busy.value=row.outRefundNo+kind;try{
    const {data}=await http.post<ApiResponse<{outRefundNo:string;status:string}>>(
      `/v1/admin/finance/refunds/${row.outRefundNo}/${kind}`,{})
    if(data.code!=='SUCCESS')throw new Error(data.message)
    ElMessage.success(`退款 ${data.data.outRefundNo} 状态 ${labels[data.data.status]||data.data.status}`)
    await load()
  }catch(e){ElMessage.error(getErrorMessage(e))}finally{busy.value=''}
}
onMounted(load)
</script>
<template>
  <el-card>
    <template #header><strong>异常退款处理</strong>
      <span style="margin-left:8px;color:#909399">普通订单与分享单统一处理，无售后案件也可核实重建</span></template>
    <el-form inline @submit.prevent="search">
      <el-form-item><el-input v-model="keyword" clearable placeholder="退款单号/支付单号/订单号/客户编号" style="width:300px"/></el-form-item>
      <el-form-item><el-select v-model="status" clearable placeholder="状态" style="width:160px">
        <el-option label="异常待人工" value="ABNORMAL"/><el-option label="已关闭待处理" value="CLOSED"/>
        <el-option label="退款中" value="PROCESSING"/><el-option label="已退款" value="SUCCESS"/></el-select></el-form-item>
      <el-form-item><el-button type="primary" @click="search">查询</el-button></el-form-item>
    </el-form>
    <el-table v-loading="loading" :data="rows" stripe>
      <el-table-column label="来源" width="90"><template #default="{row}">{{labels[row.source]||row.source}}</template></el-table-column>
      <el-table-column label="退款单号" min-width="200"><template #default="{row}">{{row.outRefundNo}}
        <div style="color:#909399">{{row.refundId||'微信退款号未回填'}}</div></template></el-table-column>
      <el-table-column label="原支付" min-width="200"><template #default="{row}">{{row.outTradeNo}}
        <div style="color:#909399">{{row.transactionId||'—'}}</div></template></el-table-column>
      <el-table-column label="金额/原因" min-width="170"><template #default="{row}">¥{{Number(row.amount).toFixed(2)}}
        <div>{{labels[row.refundType]||row.refundType||''}} {{row.reason}}</div></template></el-table-column>
      <el-table-column label="状态" min-width="140"><template #default="{row}">
        <el-tag :type="row.status==='ABNORMAL'?'danger':row.status==='SUCCESS'?'success':'warning'">
          {{labels[row.status]||row.status}}</el-tag>
        <div v-if="row.manualRequired">转人工</div><div v-if="row.superseded">已被重建替代</div>
        <div v-if="row.failureMessage" style="color:#f56c6c">{{row.failureMessage}}</div>
        <div style="color:#909399">{{row.superseded&&row.status==='SUCCESS'?'疑似重复退款：已冻结同支付其余退款，人工核对':row.status==='ABNORMAL'?'下一步：发起异常退款/商户平台处理，禁止换号重建':row.status==='CLOSED'?'下一步：查单确认关闭后可换号重建':row.status==='PROCESSING'?'下一步：等待/查单跟踪，禁止重建':''}}</div></template></el-table-column>
      <el-table-column label="客户/订单" min-width="170"><template #default="{row}">
        {{row.customerNo||''}} {{row.customerName||''}}
        <div>{{row.orderNo||(row.shareOrderId?'分享单 #'+row.shareOrderId:'—')}}
          <span v-if="row.aftersaleCaseId"> · 售后 #{{row.aftersaleCaseId}}</span></div></template></el-table-column>
      <el-table-column label="更新" min-width="150"><template #default="{row}">{{row.updatedAt}}
        <div style="color:#909399">重试 {{row.retryCount}} 次</div></template></el-table-column>
      <el-table-column label="操作" width="220" fixed="right"><template #default="{row}">
        <el-button v-if="auth.hasPermission('REFUND_MANAGE')" size="small"
          :loading="busy===row.outRefundNo+'sync'" @click="act(row,'sync')">查询微信原退款</el-button>
        <el-button v-if="auth.hasPermission('REFUND_MANAGE')&&!row.superseded&&['ABNORMAL','CLOSED'].includes(row.status)"
          size="small" type="warning" :loading="busy===row.outRefundNo+'confirm-rebuild'"
          @click="act(row,'confirm-rebuild')">核实关闭后重建</el-button>
      </template></el-table-column>
    </el-table>
    <el-pagination style="margin-top:12px" layout="total,prev,pager,next" :total="total" :page-size="20"
      v-model:current-page="page" @current-change="load"/>
  </el-card>
</template>
