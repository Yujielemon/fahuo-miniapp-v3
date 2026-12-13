<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { http } from '../../api/http'
import { getErrorMessage } from '../../api/error'
import type { ApiResponse } from '../../api/types'
import { useAuthStore } from '../../stores/auth'
interface CaseRow {id:number; kind:string; referenceNo:string; code:string; detail:string|null; status:string; submitterId:number|null; reviewerId:number|null; reviewNote:string|null; lastSyncAt:string|null; lastSyncResult:string|null; createdAt:string; lastSeenAt:string}
interface Page {items:CaseRow[]; total:number}
interface EventRow {operatorId:number|null; action:string; note:string|null; createdAt:string}
const auth=useAuthStore(), rows=ref<CaseRow[]>([]), status=ref('OPEN'), page=ref(1), total=ref(0), busy=ref(false)
const selected=ref<CaseRow|null>(null), events=ref<EventRow[]>([]), visible=ref(false)
let seq=0, eventSeq=0
const labels:Record<string,string>={OPEN:'待处理',REVIEW_PENDING:'待复核',REVIEWED:'已复核（非资金结案）'}
async function load(){
  const n=++seq
  try{
    const {data}=await http.get<ApiResponse<Page>>('/v1/admin/finance/exceptions',{params:{status:status.value||undefined,page:page.value,pageSize:20}})
    if(data.code!=='SUCCESS')throw new Error(data.message)
    if(n===seq){rows.value=data.data.items;total.value=data.data.total}
  }catch(e){if(n===seq)ElMessage.error(getErrorMessage(e))}
}
async function scan(){
  if(busy.value)return
  busy.value=true
  try{const {data}=await http.post<ApiResponse<number>>('/v1/admin/finance/exceptions/scan')
    if(data.code!=='SUCCESS')throw new Error(data.message)
    ElMessage.success('异常扫描已执行'); await load()
  }catch(e){ElMessage.error(getErrorMessage(e))}
  finally{busy.value=false}
}
async function detail(row:CaseRow){
  selected.value=row;visible.value=true;events.value=[]
  const n=++eventSeq
  try{const {data}=await http.get<ApiResponse<EventRow[]>>('/v1/admin/finance/exceptions/'+row.id+'/events')
    if(data.code!=='SUCCESS')throw new Error(data.message)
    if(n===eventSeq)events.value=data.data
  }catch(e){if(n===eventSeq)ElMessage.error(getErrorMessage(e))}
}
async function action(row:CaseRow,op:string,approve?:boolean){
  if(busy.value)return
  busy.value=true
  try{
    let payload:unknown=null
    if(op==='sync'){await ElMessageBox.confirm('主动查单可能触发现有安全入账流程，但不会自动退款或强制修改状态。','确认查单')}
    else{
      const result=await ElMessageBox.prompt('填写核实证据及处理说明，勿填写密钥或个人敏感信息','核实说明',{inputType:'textarea',inputValidator:v=>!!v?.trim()&&v.length<=500||'请输入1至500字'})
      payload=op==='review'?{note:result.value,approve}:{note:result.value}
    }
    const {data}=await http.post<ApiResponse<CaseRow>>('/v1/admin/finance/exceptions/'+row.id+'/'+op,payload)
    if(data.code!=='SUCCESS')throw new Error(data.message)
    if(data.data.lastSyncResult==='QUERY_FAILED_OR_UNVERIFIED'&&op==='sync')ElMessage.warning('查单失败或未通过校验，保留异常')
    else ElMessage.success('操作已记录')
    await load()
    if(visible.value&&selected.value?.id===row.id)await detail(data.data)
  }catch(e){if(e!=='cancel'&&e!=='close')ElMessage.error(getErrorMessage(e))}
  finally{busy.value=false}
}
onMounted(load)
</script>
<template>
  <el-card>
    <template #header><strong>支付异常补偿与处理中心</strong></template>
    <el-alert type="warning" :closable="false" title="工单复核不代表资金结案。仅微信查单确认成功且符合现有业务校验时才允许安全补偿；不自动退款、恢复库存或解除异常订单。" />
    <el-form inline style="margin-top:16px">
      <el-form-item label="工单状态">
        <el-select v-model="status" style="width:200px" @change="page=1;load()">
          <el-option label="全部" value="" /><el-option v-for="(label,key) in labels" :key="key" :label="label" :value="key" />
        </el-select>
      </el-form-item>
      <el-form-item><el-button @click="load">刷新</el-button><el-button v-if="auth.hasPermission('PAYMENT_EXCEPTION_HANDLE')" type="primary" :loading="busy" @click="scan">扫描异常</el-button></el-form-item>
    </el-form>
    <el-table :data="rows" row-key="id" stripe>
      <el-table-column prop="id" label="工单" width="80" />
      <el-table-column prop="kind" label="来源" width="95" />
      <el-table-column prop="referenceNo" label="关联单号" min-width="230" />
      <el-table-column prop="code" label="异常类型" min-width="230" />
      <el-table-column prop="detail" label="异常说明" min-width="200" />
      <el-table-column label="工单状态" min-width="160"><template #default="{row}">{{labels[row.status]||row.status}}</template></el-table-column>
      <el-table-column prop="lastSyncResult" label="查单结果" min-width="230" />
      <el-table-column label="操作" min-width="300"><template #default="{row}">
        <el-button link type="primary" @click="detail(row)">日志</el-button>
        <template v-if="row.status==='OPEN'&&auth.hasPermission('PAYMENT_EXCEPTION_HANDLE')">
          <el-button v-if="row.kind!=='BILL'" link :disabled="busy" @click="action(row,'sync')">查单</el-button>
          <el-button link :disabled="busy" @click="action(row,'submit')">提交复核</el-button>
        </template>
        <template v-if="row.status==='REVIEW_PENDING'&&auth.hasPermission('PAYMENT_EXCEPTION_APPROVE')&&row.submitterId!==auth.user?.staffId">
          <el-button link :disabled="busy" @click="action(row,'review',true)">通过</el-button>
          <el-button link :disabled="busy" @click="action(row,'review',false)">驳回</el-button>
        </template>
        <el-button v-if="row.status==='REVIEWED'&&auth.hasPermission('PAYMENT_EXCEPTION_HANDLE')" link :disabled="busy" @click="action(row,'reopen')">重新打开</el-button>
      </template></el-table-column>
    </el-table>
    <el-pagination v-model:current-page="page" :page-size="20" :total="total" layout="total, prev, pager, next" @current-change="load" />
    <el-dialog v-model="visible" :title="'工单 '+(selected?.id||'')+' 操作记录'" width="min(850px, 95vw)">
      <el-table :data="events">
        <el-table-column prop="createdAt" label="时间" min-width="170" /><el-table-column prop="operatorId" label="员工" width="90" />
        <el-table-column prop="action" label="操作" min-width="150" /><el-table-column prop="note" label="核实记录" min-width="220" />
      </el-table>
    </el-dialog>
  </el-card>
</template>
