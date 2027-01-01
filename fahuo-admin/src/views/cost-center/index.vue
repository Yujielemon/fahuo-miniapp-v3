<script setup lang="ts">
import {onMounted,ref,reactive} from 'vue'
import { newRequestKey } from '../../utils/requestKey'
import {ElMessage,ElMessageBox} from 'element-plus'
import {http} from '../../api/http'
import type {ApiResponse} from '../../api/types'
import {getErrorMessage} from '../../api/error'
import {useAuthStore} from '../../stores/auth'
const auth=useAuthStore(),base='/v1/admin/finance/cost'
interface Stock{id:number;warehouseId:number;skuId:number;quantity:number;revision:number;value:number|null;averageCost:number|null;warehouseName:string;skuCode:string}
interface Adjustment{id:number;inventoryId:number;expectedQty:number;expectedRevision:number;previousValue:number|null;newValue:number;reason:string;status:string;createdBy:number;reviewedBy:number|null;reviewNote:string|null;createdAt:string}
interface OrderCost{id:number;orderNo:string;orderStatus:string;fulfillmentStatus:string;paidAt:string;paid:number;refunded:number;saleCost:number|null;restoredCost:number|null;netCost:number|null;contribution:number|null;excludedReason:string|null}
interface Report{orders:number;knownOrders:number;excludedOrders:number;paid:number;refunded:number;knownNetReceipts:number;knownNetCost:number;knownContribution:number;periodRecordedExpenses:number}
interface Flow{id:number;type:string;quantityDelta:number;before:number|null;delta:number|null;after:number|null;basis:string|null;createdAt:string}
interface Page<T>{items:T[];total:number}
const tab=ref('stocks'),stocks=ref<Stock[]>([]),adjustments=ref<Adjustment[]>([]),orders=ref<OrderCost[]>([]),report=ref<Report|null>(null),page=ref(1),total=ref(0),loading=ref(false),busy=ref(false),dialog=ref(false)
const warehouseId=ref<number>(),skuId=ref<number>(),unknown=ref(false),status=ref('PENDING')
const day=(d:Date)=>new Intl.DateTimeFormat('en-CA',{timeZone:'Asia/Shanghai',year:'numeric',month:'2-digit',day:'2-digit'}).format(d)
const range=ref<[string,string]>([day(new Date(Date.now()-29*86400000)),day(new Date())])
const form=reactive({inventoryId:0,requestKey:'',totalValue:'',reason:''})
const flowVisible=ref(false),flowRows=ref<Flow[]>([]),flowId=ref(0),flowPage=ref(1),flowTotal=ref(0)
const statusLabels:Record<string,string>={PENDING:'待复核',APPROVED:'已通过',REJECTED:'已驳回',PAYMENT_REVIEW:'支付异常',MISSING_COST:'缺失历史成本',RESTORE_COST_UNKNOWN:'恢复成本异常'}
const amount=(v:number|null,d=2)=>v===null?'待核算':Number(v).toFixed(d)
let seq=0,flowSeq=0
async function get<T>(path:string,params?:Record<string,unknown>){const {data}=await http.get<ApiResponse<T>>(base+path,{params});if(data.code!=='SUCCESS')throw new Error(data.message);return data.data}
async function post<T>(path:string,body:unknown){const {data}=await http.post<ApiResponse<T>>(base+path,body);if(data.code!=='SUCCESS')throw new Error(data.message);return data.data}
async function load(){const n=++seq;loading.value=true;try{
 const p={page:page.value,pageSize:20}
 if(tab.value==='stocks'){const r=await get<Page<Stock>>('/stocks',{...p,warehouseId:warehouseId.value,skuId:skuId.value,unknown:unknown.value});if(n===seq){stocks.value=r.items;total.value=r.total}}
 else if(tab.value==='adjustments'){const r=await get<Page<Adjustment>>('/adjustments',{...p,status:status.value||undefined});if(n===seq){adjustments.value=r.items;total.value=r.total}}
 else{if(!range.value?.[0]||!range.value?.[1])throw new Error('请选择日期范围');const dates={from:range.value[0],to:range.value[1]};const [r,a]=await Promise.all([get<Page<OrderCost>>('/orders',{...p,...dates}),get<Report>('/report',dates)]);if(n===seq){orders.value=r.items;total.value=r.total;report.value=a}}
 }catch(e){if(n===seq){stocks.value=[];adjustments.value=[];orders.value=[];report.value=null;total.value=0;ElMessage.error(getErrorMessage(e))}}finally{if(n===seq)loading.value=false}}
function search(){page.value=1;void load()}
function begin(row:Stock){Object.assign(form,{inventoryId:row.id,requestKey:newRequestKey(),totalValue:row.value===null?'':String(row.value),reason:''});dialog.value=true}
async function submit(){if(busy.value)return;busy.value=true;try{if(!/^\d+(\.\d{1,8})?$/.test(form.totalValue))throw new Error('填写非负总成本，最多8位小数');await post<Adjustment>('/adjustments',form);dialog.value=false;tab.value='adjustments';status.value='PENDING';page.value=1;ElMessage.success('待独立复核');await load()}catch(e){ElMessage.error(getErrorMessage(e))}finally{busy.value=false}}
async function review(row:Adjustment,approve:boolean){if(busy.value)return;busy.value=true;try{const r=await ElMessageBox.prompt('核实当前库存数量、成本凭证及总金额；历史订单不追溯改价。','成本复核',{inputValidator:v=>!!v?.trim()&&v.length<=255||'请输入说明'});await post<Adjustment>('/adjustments/'+row.id+'/review',{approve,note:r.value});ElMessage.success('复核完成');await load()}catch(e){if(e!=='cancel'&&e!=='close')ElMessage.error(getErrorMessage(e))}finally{busy.value=false}}
async function loadFlows(){const n=++flowSeq;try{const r=await get<Page<Flow>>('/stocks/'+flowId.value+'/flows',{page:flowPage.value,pageSize:20});if(n===flowSeq){flowRows.value=r.items;flowTotal.value=r.total}}catch(e){if(n===flowSeq){flowRows.value=[];flowTotal.value=0;ElMessage.error(getErrorMessage(e))}}}
function showFlows(row:Stock){flowId.value=row.id;flowPage.value=1;flowRows.value=[];flowTotal.value=0;flowVisible.value=true;void loadFlows()}
onMounted(load)
</script>
<template>
 <el-card>
  <template #header><strong>库存成本及订单贡献中心</strong></template>
  <el-alert title="按仓库SKU移动加权成本；未知成本不按零计。订单贡献为付款日期群组截至当前的净收款减净商品成本，含未发货订单，非营业利润或正式期间损益；不扣支付手续费、物流和税费。" type="warning" :closable="false"/>
  <el-tabs v-model="tab" @tab-change="search"><el-tab-pane label="库存成本" name="stocks"/><el-tab-pane label="成本调整复核" name="adjustments"/><el-tab-pane label="付款订单贡献" name="orders"/></el-tabs>
  <el-form inline>
   <template v-if="tab==='stocks'"><el-form-item label="仓库ID"><el-input-number v-model="warehouseId" :min="1" :controls="false"/></el-form-item><el-form-item label="SKU ID"><el-input-number v-model="skuId" :min="1" :controls="false"/></el-form-item><el-form-item><el-checkbox v-model="unknown">仅待核算库存</el-checkbox></el-form-item></template>
   <el-form-item v-else-if="tab==='adjustments'" label="状态"><el-select v-model="status" clearable style="width:140px"><el-option v-for="s in ['PENDING','APPROVED','REJECTED']" :key="s" :value="s" :label="statusLabels[s]"/></el-select></el-form-item>
   <el-form-item v-else label="付款日期"><el-date-picker v-model="range" type="daterange" value-format="YYYY-MM-DD" :clearable="false"/></el-form-item><el-form-item><el-button @click="search">查询</el-button></el-form-item>
  </el-form>
  <el-table v-if="tab==='stocks'" :data="stocks" v-loading="loading"><el-table-column prop="id" label="库存ID"/><el-table-column prop="warehouseName" label="仓库"/><el-table-column prop="skuCode" label="SKU"/><el-table-column prop="quantity" label="账面数量"/><el-table-column label="总成本"><template #default="{row}">{{amount(row.value,8)}}</template></el-table-column><el-table-column label="平均单位成本"><template #default="{row}">{{row.quantity===0?'—':amount(row.averageCost,8)}}</template></el-table-column><el-table-column label="操作" min-width="190"><template #default="{row}"><el-button link @click="showFlows(row)">成本流水</el-button><el-button v-if="auth.hasPermission('COST_SUBMIT')" link @click="begin(row)">提交成本调整</el-button></template></el-table-column></el-table>
  <el-table v-else-if="tab==='adjustments'" :data="adjustments" v-loading="loading"><el-table-column prop="id" label="调整ID"/><el-table-column prop="inventoryId" label="库存ID"/><el-table-column prop="expectedQty" label="核算数量"/><el-table-column label="原成本"><template #default="{row}">{{amount(row.previousValue,8)}}</template></el-table-column><el-table-column prop="newValue" label="新总成本"/><el-table-column prop="reason" label="凭证说明" min-width="160"/><el-table-column label="状态"><template #default="{row}">{{statusLabels[row.status]}}</template></el-table-column><el-table-column prop="reviewNote" label="复核说明"/><el-table-column label="操作" width="130"><template #default="{row}"><template v-if="row.status==='PENDING'&&auth.hasPermission('COST_APPROVE')"><el-button link :disabled="busy" @click="review(row,true)">通过</el-button><el-button link :disabled="busy" @click="review(row,false)">驳回</el-button></template></template></el-table-column></el-table>
  <template v-else>
   <el-descriptions v-if="report" :column="2" border><el-descriptions-item label="付款订单">{{report.orders}}</el-descriptions-item><el-descriptions-item label="成本可核算 / 排除">{{report.knownOrders}} / {{report.excludedOrders}}</el-descriptions-item><el-descriptions-item label="群组累计实付">{{amount(report.paid)}}</el-descriptions-item><el-descriptions-item label="群组累计成功退款">{{amount(report.refunded)}}</el-descriptions-item><el-descriptions-item label="可核算订单净收款">{{amount(report.knownNetReceipts)}}</el-descriptions-item><el-descriptions-item label="可核算订单净成本">{{amount(report.knownNetCost)}}</el-descriptions-item><el-descriptions-item label="可核算订单贡献">{{amount(report.knownContribution)}}</el-descriptions-item><el-descriptions-item label="期间已复核其他费用（独立口径）">{{amount(report.periodRecordedExpenses)}}</el-descriptions-item></el-descriptions>
   <el-table :data="orders" v-loading="loading"><el-table-column prop="orderNo" label="订单号" min-width="210"/><el-table-column prop="paidAt" label="付款时间" min-width="170"/><el-table-column prop="orderStatus" label="订单状态"/><el-table-column prop="paid" label="实付"/><el-table-column prop="refunded" label="成功退款"/><el-table-column label="扣减成本"><template #default="{row}">{{amount(row.saleCost)}}</template></el-table-column><el-table-column label="恢复成本"><template #default="{row}">{{amount(row.restoredCost)}}</template></el-table-column><el-table-column label="净商品成本"><template #default="{row}">{{amount(row.netCost)}}</template></el-table-column><el-table-column label="贡献"><template #default="{row}">{{amount(row.contribution)}}</template></el-table-column><el-table-column label="排除原因" min-width="140"><template #default="{row}">{{row.excludedReason?statusLabels[row.excludedReason]:'—'}}</template></el-table-column></el-table>
  </template>
  <el-pagination v-model:current-page="page" :page-size="20" :total="total" layout="total,prev,pager,next" @current-change="load"/>
  <el-dialog v-model="dialog" title="库存总成本调整" width="min(600px,96vw)"><el-form label-width="120px"><el-form-item label="库存ID">{{form.inventoryId}}</el-form-item><el-form-item label="当前库存总成本"><el-input v-model="form.totalValue" maxlength="31" placeholder="元，最多8位小数"/></el-form-item><el-form-item label="凭证说明"><el-input v-model="form.reason" type="textarea" maxlength="255"/></el-form-item></el-form><template #footer><el-button type="primary" :loading="busy" @click="submit">提交复核</el-button></template></el-dialog>
  <el-dialog v-model="flowVisible" title="库存实物成本流水" width="min(950px,96vw)" @closed="flowSeq++"><el-table :data="flowRows"><el-table-column prop="id" label="流水ID"/><el-table-column prop="type" label="类型"/><el-table-column prop="quantityDelta" label="数量变化"/><el-table-column label="原成本"><template #default="{row}">{{amount(row.before,8)}}</template></el-table-column><el-table-column label="成本变化"><template #default="{row}">{{amount(row.delta,8)}}</template></el-table-column><el-table-column label="结存成本"><template #default="{row}">{{amount(row.after,8)}}</template></el-table-column><el-table-column prop="basis" label="成本来源"/><el-table-column prop="createdAt" label="时间" min-width="160"/></el-table><el-pagination v-model:current-page="flowPage" :page-size="20" :total="flowTotal" layout="total,prev,pager,next" @current-change="loadFlows"/></el-dialog>
 </el-card>
</template>
