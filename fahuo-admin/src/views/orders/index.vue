<script setup lang="ts">
import { onMounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { http } from '../../api/http'
import { getErrorMessage } from '../../api/error'
import type { ApiResponse } from '../../api/types'
import { useAuthStore } from '../../stores/auth'
import { canRegenerateTasks, tasksMissingButRefundBlocked, regenerateBlockReasonText, refundBlockState, orderStateLabel, refundStatusLabel, refundPurposeLabel } from '../../utils/refundGate'
interface Order {id:number;orderNo:string;customerId:number;warehouseId:number;warehouseName:string;orderStatus:string;paymentStatus:string;fulfillmentStatus:string;currency:string;itemAmount:number;discountAmount:number;shippingFee:number;payableAmount:number;paidAmount:number;refundedAmount:number;refundCount:number;reviewReason:string|null;merchantRemark:string|null;customerRemark:string|null;createdAt:string;paymentDeadlineAt:string;paidAt:string|null;closedAt:string|null}
interface Item {id:number;productName:string;styleCode:string;skuCode:string;specification:{colorName?:string;sizeName?:string};unitPrice:number;quantity:number;lineAmount:number;priceSource:string}
interface Payment {outTradeNo:string;attemptNo:number;amount:number;status:string;successTime:string|null}
interface Refund {outRefundNo:string;outTradeNo:string;amount:number;status:string;purpose?:string|null;createdAt:string}
interface Detail {order:Order;items:Item[];payments:Payment[];refunds:Refund[];fulfillmentBlockReason:string|null;fulfillmentMode:string;fulfillmentTaskCount:number;deductedWarehouseCount:number;regenerateAvailable?:boolean|null;regenerateBlockReason?:string|null}
interface RegenerateResult {orderNo:string;scenario:string;taskCount:number;orderStatus:string}
interface Page {items:Order[];total:number}
interface Warehouse {id:number;code:string;name:string;status:number;isDefault:boolean}
interface Address {recipientName:string;phone:string;province:string;city:string;district:string;detailAddress:string;postalCode?:string}
const auth=useAuthStore()
const rows=ref<Order[]>([]), total=ref(0), page=ref(1), loading=ref(false), busy=ref(false)
const orderNo=ref(''),orderStatus=ref(''),paymentStatus=ref(''),fulfillmentStatus=ref(''),warehouseId=ref<number>(),customerId=ref<number>(),dates=ref<string[]>([])
const visible=ref(false), detail=ref<Detail|null>(null),address=ref<Address|null>(null),remark=ref('')
const warehouses=ref<Warehouse[]>([]), assignWarehouseId=ref<number>()
let generation=0, detailGeneration=0
const label=(s:string)=>orderStateLabel(s)
// 全额退款成功后（回库审批前订单仍 PAID）顶部提示须明说不可发货，不能只说须核实售后
function detailAlert(){const d=detail.value;if(!d)return{title:'',type:'info' as const}
  const state=refundBlockState(d.refunds,d.order.refundedAmount,d.order.paidAmount)
  if(d.order.orderStatus==='REFUNDED'||state==='full-success')
    return{title:'该订单已全额售后退款，不可再生成履约任务或发货；以下为历史记录。',type:'error' as const}
  if(state==='in-flight')
    return{title:'该订单售后退款处理中（含待执行），退款结果确认前不可生成履约任务或发货。',type:'warning' as const}
  if(state==='partial-success')
    return{title:'该订单已部分售后退款，不可按整单生成履约任务或发货，请先人工核实剩余商品。',type:'warning' as const}
  if(state==='closed-only')
    return{title:'该订单售后退款已关闭或失败，资金未退确认前不可生成履约任务或发货，请人工核实。',type:'warning' as const}
  return{title:d.fulfillmentBlockReason||'当前基础履约校验通过',type:(d.fulfillmentBlockReason?'warning':'success') as 'warning'|'success'}}
async function load(){
  const n=++generation;loading.value=true
  try{const {data}=await http.get<ApiResponse<Page>>('/v1/admin/orders',{params:{orderNo:orderNo.value.trim()||undefined,orderStatus:orderStatus.value||undefined,paymentStatus:paymentStatus.value||undefined,fulfillmentStatus:fulfillmentStatus.value||undefined,warehouseId:warehouseId.value,customerId:customerId.value,from:dates.value?.[0],to:dates.value?.[1],page:page.value,pageSize:20}})
    if(data.code!=='SUCCESS')throw new Error(data.message)
    if(n===generation){rows.value=data.data.items;total.value=data.data.total}
  }catch(e){if(n===generation){rows.value=[];total.value=0;ElMessage.error(getErrorMessage(e))}}
  finally{if(n===generation)loading.value=false}
}
function search(){page.value=1;void load()}
async function open(no:string){
  const n=++detailGeneration;visible.value=true;detail.value=null;address.value=null;warehouses.value=[];assignWarehouseId.value=undefined
  try{const {data}=await http.get<ApiResponse<Detail>>('/v1/admin/orders/'+encodeURIComponent(no))
    if(data.code!=='SUCCESS')throw new Error(data.message)
    if(n===detailGeneration){detail.value=data.data;remark.value=data.data.order.merchantRemark||'';void loadWarehousesForAssign()}
  }catch(e){if(n===detailGeneration)ElMessage.error(getErrorMessage(e))}
}
async function loadWarehousesForAssign(){
  const o=detail.value?.order
  if(!o||o.orderStatus!=='PENDING_PAYMENT'||o.paymentStatus!=='UNPAID'||!auth.hasPermission('ORDER_WAREHOUSE_ASSIGN'))return
  try{const {data}=await http.get<ApiResponse<Warehouse[]>>('/v1/admin/warehouse')
    if(data.code!=='SUCCESS')throw new Error(data.message)
    warehouses.value=(data.data||[]).filter(w=>w.status===1);assignWarehouseId.value=o.warehouseId
  }catch(e){ElMessage.error(getErrorMessage(e))}
}
async function assignWarehouse(){
  const no=detail.value?.order.orderNo;if(!no||busy.value||!assignWarehouseId.value)return
  if(assignWarehouseId.value===detail.value?.order.warehouseId){ElMessage.info('已是当前发货仓库');return}
  busy.value=true
  try{
    const {data}=await http.post<ApiResponse<Order>>('/v1/admin/orders/'+encodeURIComponent(no)+'/assign-warehouse',{warehouseId:assignWarehouseId.value})
    if(data.code!=='SUCCESS')throw new Error(data.message)
    ElMessage.success('已指定发货仓库');await load();if(visible.value&&detail.value?.order.orderNo===no)await open(no)
  }catch(e){ElMessage.error(getErrorMessage(e))}
  finally{busy.value=false}
}
async function regenerateTasks(){
  const no=detail.value?.order.orderNo;if(!no||busy.value)return
  busy.value=true
  try{
    await ElMessageBox.confirm('将按订单原库存扣减仓库重新生成履约任务，操作会记录日志。','确认补生成履约任务')
    const {data}=await http.post<ApiResponse<RegenerateResult>>('/v1/admin/orders/'+encodeURIComponent(no)+'/regenerate-fulfillment-tasks')
    if(data.code!=='SUCCESS')throw new Error(data.message)
    ElMessage.success('履约任务已补生成，共 '+data.data.taskCount+' 个')
    await load();if(visible.value&&detail.value?.order.orderNo===no)await open(no)
  }catch(e){if(e!=='cancel'&&e!=='close')ElMessage.error(getErrorMessage(e))}
  finally{busy.value=false}
}
async function showAddress(){
  const no=detail.value?.order.orderNo;if(!no||busy.value)return
  const n=detailGeneration;busy.value=true
  try{const {data}=await http.get<ApiResponse<Address>>('/v1/admin/orders/'+encodeURIComponent(no)+'/address')
    if(data.code!=='SUCCESS')throw new Error(data.message)
    if(n===detailGeneration&&visible.value)address.value=data.data
  }catch(e){ElMessage.error(getErrorMessage(e))}
  finally{busy.value=false}
}
async function update(kind:'remark'|'close'){
  const no=detail.value?.order.orderNo;if(!no||busy.value)return
  busy.value=true
  try{
    const url='/v1/admin/orders/'+encodeURIComponent(no)+'/'+kind
    if(kind==='close')await ElMessageBox.confirm('仅超期、未付款且所有支付尝试已终止时允许关闭，库存将释放。','确认关闭')
    const {data}=kind==='close'?await http.post<ApiResponse<Order>>(url):await http.put<ApiResponse<Order>>(url,{remark:remark.value})
    if(data.code!=='SUCCESS')throw new Error(data.message)
    ElMessage.success('操作成功');await load();if(visible.value&&detail.value?.order.orderNo===no)await open(no)
  }catch(e){if(e!=='cancel'&&e!=='close')ElMessage.error(getErrorMessage(e))}
  finally{busy.value=false}
}
const route=useRoute()
onMounted(()=>{
  const id=Number(route.query.customerId)
  if(Number.isSafeInteger(id)&&id>0)customerId.value=id
  // 顶栏订单搜索直达：/orders?orderNo=xxx
  if(typeof route.query.orderNo==='string'&&route.query.orderNo)orderNo.value=route.query.orderNo
  void load()
})
// 已在订单页时顶栏再次搜索，同步单号并重新查询
watch(()=>route.query.orderNo,(value)=>{
  if(typeof value==='string'&&value&&value!==orderNo.value){orderNo.value=value;search()}
})
</script>
<template>
  <el-card>
    <template #header><strong>商家订单管理</strong></template>
    <el-alert title="历史订单金额及收货地址以订单快照为准。已付款、退款中及异常订单禁止直接关闭或发货。" type="info" :closable="false" />
    <el-form inline style="margin-top:16px" @submit.prevent="search">
      <el-form-item label="订单号"><el-input v-model="orderNo" maxlength="32" clearable /></el-form-item>
      <el-form-item label="订单状态"><el-select v-model="orderStatus" clearable style="width:150px"><el-option v-for="s in ['PENDING_PAYMENT','PAID','PAYMENT_REVIEW','CLOSED','SHIPPED','REFUNDED']" :key="s" :label="label(s)" :value="s"/></el-select></el-form-item>
      <el-form-item label="付款状态"><el-select v-model="paymentStatus" clearable style="width:120px"><el-option v-for="s in ['UNPAID','PAID']" :key="s" :label="label(s)" :value="s"/></el-select></el-form-item>
      <el-form-item label="履约状态"><el-select v-model="fulfillmentStatus" clearable style="width:120px"><el-option label="未发货" value="UNFULFILLED"/><el-option label="已打包" value="PACKED"/><el-option label="部分发货" value="PARTIALLY_SHIPPED"/><el-option label="已发货" value="SHIPPED"/><el-option label="已签收" value="SIGNED"/></el-select></el-form-item>
      <el-form-item label="客户ID"><el-input-number v-model="customerId" :min="1" :controls="false" /></el-form-item>
      <el-form-item label="仓库ID"><el-input-number v-model="warehouseId" :min="1" :controls="false" /></el-form-item>
      <el-form-item label="下单日期"><el-date-picker v-model="dates" type="daterange" value-format="YYYY-MM-DD"/></el-form-item>
      <el-form-item><el-button type="primary" native-type="submit" :loading="loading">查询</el-button></el-form-item>
    </el-form>
    <el-table :data="rows" v-loading="loading" row-key="id" stripe>
      <el-table-column prop="orderNo" label="订单号" min-width="205"/>
      <el-table-column label="订单状态" min-width="125"><template #default="{row}">{{label(row.orderStatus)}}</template></el-table-column>
      <el-table-column label="付款" width="100"><template #default="{row}">{{label(row.paymentStatus)}}</template></el-table-column>
      <el-table-column label="履约" width="100"><template #default="{row}">{{label(row.fulfillmentStatus)}}</template></el-table-column>
      <el-table-column prop="payableAmount" label="应付（元）" width="120"/><el-table-column prop="paidAmount" label="历史实收" width="120"/><el-table-column prop="refundedAmount" label="已退款" width="120"/>
      <el-table-column prop="warehouseName" label="仓库" min-width="130"/><el-table-column prop="createdAt" label="下单时间" min-width="180"/>
      <el-table-column label="操作" width="100"><template #default="{row}"><el-button link type="primary" @click="open(row.orderNo)">详情</el-button></template></el-table-column>
    </el-table>
    <el-pagination v-model:current-page="page" :page-size="20" :total="total" layout="total, prev, pager, next" @current-change="load"/>
    <el-dialog v-model="visible" title="订单详情" width="min(1050px, 96vw)" @closed="detailGeneration++;detail=null;address=null;warehouses=[];assignWarehouseId=undefined">
      <template v-if="detail">
        <el-alert :title="detailAlert().title" :type="detailAlert().type" :closable="false"/>
        <el-descriptions :column="2" border style="margin-top:12px">
          <el-descriptions-item label="订单号">{{detail.order.orderNo}}</el-descriptions-item>
          <el-descriptions-item label="仓库">{{detail.order.warehouseName}}</el-descriptions-item>
          <el-descriptions-item label="订单状态">{{label(detail.order.orderStatus)}}</el-descriptions-item>
          <el-descriptions-item label="客户ID">{{detail.order.customerId}}</el-descriptions-item>
          <el-descriptions-item label="商品金额">{{detail.order.itemAmount}}</el-descriptions-item>
          <el-descriptions-item label="优惠">{{detail.order.discountAmount}}</el-descriptions-item>
          <el-descriptions-item label="运费">{{detail.order.shippingFee}}</el-descriptions-item>
          <el-descriptions-item label="应付">{{detail.order.payableAmount}}</el-descriptions-item>
          <el-descriptions-item label="历史实收">{{detail.order.paidAmount}}</el-descriptions-item>
          <el-descriptions-item label="成功退款">{{detail.order.refundedAmount}}</el-descriptions-item>
          <el-descriptions-item label="付款截止">{{detail.order.paymentDeadlineAt}}</el-descriptions-item>
          <el-descriptions-item label="消费者备注">{{detail.order.customerRemark||'—'}}</el-descriptions-item>
        </el-descriptions>
        <h3>收货信息</h3>
        <el-button v-if="auth.hasPermission('ORDER_ADDRESS_READ')&&!address" :loading="busy" @click="showAddress">查看历史地址（记录日志）</el-button>
        <div v-if="address">{{address.recipientName}} {{address.phone}} {{address.province}}{{address.city}}{{address.district}}{{address.detailAddress}}</div>
        <h3>商品明细</h3>
        <el-table :data="detail.items"><el-table-column prop="productName" label="商品" min-width="140"/><el-table-column prop="styleCode" label="款号"/><el-table-column prop="skuCode" label="规格号"/><el-table-column label="颜色/尺码"><template #default="{row}">{{row.specification?.colorName}} / {{row.specification?.sizeName}}</template></el-table-column><el-table-column prop="unitPrice" label="单价"/><el-table-column prop="quantity" label="数量"/><el-table-column prop="lineAmount" label="小计"/><el-table-column prop="priceSource" label="价格来源" min-width="125"/></el-table>
        <h3>支付记录</h3><el-table :data="detail.payments"><el-table-column prop="outTradeNo" label="支付单号" min-width="240"/><el-table-column prop="amount" label="金额"/><el-table-column prop="status" label="状态"/><el-table-column prop="successTime" label="成功时间" min-width="180"/></el-table>
        <h3>退款记录</h3><el-table :data="detail.refunds"><el-table-column prop="outRefundNo" label="退款单号" min-width="240"/><el-table-column prop="amount" label="申请金额"/><el-table-column label="用途"><template #default="{row}">{{refundPurposeLabel(row.purpose)}}</template></el-table-column><el-table-column label="状态"><template #default="{row}">{{refundStatusLabel(row.status)}}</template></el-table-column></el-table>
        <h3>指定发货仓库</h3>
        <div v-if="auth.hasPermission('ORDER_WAREHOUSE_ASSIGN')&&detail.order.orderStatus==='PENDING_PAYMENT'&&detail.order.paymentStatus==='UNPAID'">
          <el-alert title="仅未付款订单可以指定仓库，目标仓库必须能满足整单全部商品，否则会被拒绝。" type="info" :closable="false" style="margin-bottom:8px"/>
          <el-select v-model="assignWarehouseId" placeholder="选择发货仓库" style="width:220px">
            <el-option v-for="w in warehouses" :key="w.id" :label="w.name+(w.isDefault?'（默认仓）':'')" :value="w.id"/>
          </el-select>
          <el-button type="primary" :loading="busy" :disabled="!assignWarehouseId||assignWarehouseId===detail.order.warehouseId" @click="assignWarehouse" style="margin-left:8px">指定发货仓库</el-button>
        </div>
        <div v-else-if="detail.order.orderStatus!=='PENDING_PAYMENT'||detail.order.paymentStatus!=='UNPAID'">仅未付款订单可以指定发货仓库。</div>
        <template v-if="canRegenerateTasks(detail)">
          <h3>履约任务补偿</h3>
          <el-alert :title="'多仓订单履约任务缺失或不一致：应有 '+detail.deductedWarehouseCount+' 个（按扣减仓库），现有 '+detail.fulfillmentTaskCount+' 个。定时扫尾会自动补偿，也可在此手动补生成，操作会记录日志。'" type="warning" :closable="false" style="margin-bottom:8px"/>
          <el-button v-if="auth.hasPermission('ORDER_FULFILLMENT_REPAIR')" type="primary" :loading="busy" @click="regenerateTasks">补生成履约任务</el-button>
          <div v-else>当前账号没有补生成履约任务的权限（ORDER_FULFILLMENT_REPAIR），请联系管理员处理。</div>
        </template>
        <template v-else-if="tasksMissingButRefundBlocked(detail)">
          <h3>履约任务补偿</h3>
          <el-alert :title="regenerateBlockReasonText(detail)||'该多仓订单存在售后退款记录（含处理中、已关闭），履约任务不完整也不能补生成可发任务；请先在售后/退款流程人工核实，历史发货记录不受影响。退差退款不阻断补生成。'" type="warning" :closable="false"/>
        </template>
        <h3>商家内部备注</h3>
        <el-input v-model="remark" type="textarea" maxlength="500" show-word-limit :disabled="!auth.hasPermission('ORDER_REMARK')" />
        <el-button v-if="auth.hasPermission('ORDER_REMARK')" :loading="busy" @click="update('remark')">保存备注</el-button>
        <el-button v-if="auth.hasPermission('ORDER_CLOSE')&&detail.order.orderStatus==='PENDING_PAYMENT'&&detail.order.paymentStatus==='UNPAID'" type="danger" plain :loading="busy" @click="update('close')">尝试关闭超期订单</el-button>
      </template>
    </el-dialog>
  </el-card>
</template>
