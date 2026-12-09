<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { http } from '../../api/http'
import type { ApiResponse } from '../../api/types'
import { getErrorMessage } from '../../api/error'
import { useAuthStore } from '../../stores/auth'

const auth=useAuthStore(),base='/v1/admin/fulfillments'
interface Warehouse {id:number;code:string;name:string;status:number;isDefault:boolean}
interface TaskRow {
  fulfillmentId:number;orderId:number;orderNo:string;warehouseId:number;warehouseName:string
  orderStatus:string;paymentStatus:string;orderFulfillmentStatus:string;status:string
  itemCount:number;totalQuantity:number;createdAt:string;startedAt:string|null;packedAt:string|null
}
interface TaskItem {orderItemId:number;productName:string;styleCode:string;skuCode:string;specification:string;quantity:number}
interface Event {actorType:string;operatorId:number|null;action:string;note:string|null;createdAt:string}
interface Address {recipientName:string;phone:string;province:string;city:string;district:string;detailAddress:string}
interface Detail {task:TaskRow;items:TaskItem[];events:Event[]}
interface Page {items:TaskRow[];total:number;page:number;pageSize:number}
interface CheckItem {orderItemId:number;quantity:number}

const rows=ref<TaskRow[]>([]),warehouses=ref<Warehouse[]>([]),total=ref(0),page=ref(1)
const state=ref('WAITING'),orderNo=ref(''),warehouseId=ref<number>()
const loading=ref(false),busy=ref(false),visible=ref(false)
const detail=ref<Detail|null>(null),checks=ref<Record<number,number|undefined>>({}),address=ref<Address|null>(null)
let requestSeq=0,detailSeq=0

const statusLabels:Record<string,string>={
  WAITING:'待拣货',PICKING:'拣货中',PACKED:'已打包',CANCELLED:'已取消',
  PAID:'已付款',UNFULFILLED:'待发货',PARTIALLY_SHIPPED:'部分发货',
  AUTO_CREATE:'系统自动生成',START_PICKING:'开始拣货',PACK:'完成打包'
}
const eventLabel=(action:string)=>statusLabels[action]||action

async function loadWarehouses(){
  const {data}=await http.get<ApiResponse<Warehouse[]>>('/v1/admin/warehouse')
  if(data.code!=='SUCCESS')throw new Error(data.message)
  warehouses.value=data.data
}
async function load(){
  const seq=++requestSeq;loading.value=true
  try{
    const {data}=await http.get<ApiResponse<Page>>(base,{params:{
      state:state.value,orderNo:orderNo.value.trim()||undefined,
      warehouseId:warehouseId.value,page:page.value,pageSize:20
    }})
    if(data.code!=='SUCCESS')throw new Error(data.message)
    if(seq===requestSeq){rows.value=data.data.items;total.value=data.data.total}
  }catch(e){
    if(seq===requestSeq){rows.value=[];total.value=0;ElMessage.error(getErrorMessage(e))}
  }finally{if(seq===requestSeq)loading.value=false}
}
function search(){page.value=1;void load()}

async function open(id:number){
  const seq=++detailSeq;visible.value=true;detail.value=null;checks.value={};address.value=null
  try{
    const {data}=await http.get<ApiResponse<Detail>>(base+'/'+id)
    if(data.code!=='SUCCESS')throw new Error(data.message)
    if(seq===detailSeq){
      detail.value=data.data
      checks.value={}
    }
  }catch(e){if(seq===detailSeq)ElMessage.error(getErrorMessage(e))}
}
async function revealAddress(){
  const task=detail.value?.task;if(!task||busy.value)return
  const seq=detailSeq;busy.value=true
  try{
    const {data}=await http.get<ApiResponse<Address>>('/v1/admin/orders/'+encodeURIComponent(task.orderNo)+'/address')
    if(data.code!=='SUCCESS')throw new Error(data.message)
    if(seq===detailSeq&&visible.value)address.value=data.data
  }catch(e){ElMessage.error(getErrorMessage(e))}
  finally{busy.value=false}
}
async function startPicking(){
  const task=detail.value?.task;if(!task||busy.value)return
  busy.value=true
  try{
    const {data}=await http.post<ApiResponse<TaskRow>>(base+'/'+task.fulfillmentId+'/start')
    if(data.code!=='SUCCESS')throw new Error(data.message)
    ElMessage.success('已开始拣货')
    await refreshCurrent(task.fulfillmentId)
  }catch(e){ElMessage.error(getErrorMessage(e))}
  finally{busy.value=false}
}
async function pack(){
  const current=detail.value;if(!current||busy.value)return
  const task=current.task
  if(current.items.some(i=>checks.value[i.orderItemId]!==i.quantity)){
    ElMessage.warning('请逐项核对本仓库实际拣货数量，必须与分配数量一致');return
  }
  try{await ElMessageBox.confirm('请确认本仓库所有商品已完成实物拣货及数量复核。','确认打包')}catch{return}
  busy.value=true
  try{
    const payload:CheckItem[]=current.items.map(i=>({orderItemId:i.orderItemId,quantity:checks.value[i.orderItemId] as number}))
    const {data}=await http.post<ApiResponse<TaskRow>>(base+'/'+task.fulfillmentId+'/pack',payload)
    if(data.code!=='SUCCESS')throw new Error(data.message)
    ElMessage.success('本仓库履约任务已打包')
    await refreshCurrent(task.fulfillmentId)
  }catch(e){ElMessage.error(getErrorMessage(e))}
  finally{busy.value=false}
}
async function refreshCurrent(id:number){
  await load()
  if(visible.value)await open(id)
}
function formatStatus(status:string){return statusLabels[status]||status}
function tagType(status:string):'success'|'warning'|'info'|'danger'{
  if(status==='PACKED')return 'success'
  if(status==='PICKING')return 'warning'
  if(status==='CANCELLED')return 'danger'
  if(status==='WAITING')return 'info'
  return 'info'
}
onMounted(async()=>{
  if(auth.hasPermission('WAREHOUSE_READ')){
    try{await loadWarehouses()}catch(e){ElMessage.error(getErrorMessage(e))}
  }
  await load()
})
</script>

<template>
  <el-card>
    <template #header><strong>多仓履约任务管理</strong></template>
    <el-alert
      title="本页面仅管理跨仓订单。每个实际扣减库存的仓库自动生成一项独立履约任务；当前支持开始拣货及数量复核打包。包裹拆分、快递100面单及逐包裹发货将在后续阶段接入。"
      type="info" :closable="false" show-icon
    />
    <el-form inline style="margin-top:16px" @submit.prevent="search">
      <el-form-item label="任务状态">
        <el-select v-model="state" style="width:140px" @change="search">
          <el-option label="待拣货" value="WAITING"/>
          <el-option label="拣货中" value="PICKING"/>
          <el-option label="已打包" value="PACKED"/>
          <el-option label="已取消" value="CANCELLED"/>
          <el-option label="全部" value="ALL"/>
        </el-select>
      </el-form-item>
      <el-form-item v-if="warehouses.length" label="仓库">
        <el-select v-model="warehouseId" clearable filterable style="width:180px">
          <el-option v-for="w in warehouses" :key="w.id" :label="w.name" :value="w.id"/>
        </el-select>
      </el-form-item>
      <el-form-item label="订单号"><el-input v-model="orderNo" maxlength="32" clearable placeholder="输入订单号"/></el-form-item>
      <el-form-item><el-button type="primary" native-type="submit">查询</el-button><el-button @click="search">刷新</el-button></el-form-item>
    </el-form>

    <el-table :data="rows" v-loading="loading" row-key="fulfillmentId" stripe>
      <el-table-column prop="orderNo" label="订单号" min-width="205"/>
      <el-table-column prop="warehouseName" label="履约仓库" min-width="130"/>
      <el-table-column label="商品种类" width="100"><template #default="{row}">{{row.itemCount}}</template></el-table-column>
      <el-table-column label="分配总数量" width="110"><template #default="{row}">{{row.totalQuantity}}</template></el-table-column>
      <el-table-column label="任务状态" width="110"><template #default="{row}"><el-tag :type="tagType(row.status)">{{formatStatus(row.status)}}</el-tag></template></el-table-column>
      <el-table-column label="订单状态" width="110"><template #default="{row}">{{formatStatus(row.orderStatus)}}</template></el-table-column>
      <el-table-column prop="createdAt" label="生成时间" min-width="175"/>
      <el-table-column prop="startedAt" label="开始拣货" min-width="175"/>
      <el-table-column prop="packedAt" label="打包时间" min-width="175"/>
      <el-table-column label="操作" width="90" fixed="right"><template #default="{row}"><el-button link type="primary" @click="open(row.fulfillmentId)">详情</el-button></template></el-table-column>
    </el-table>
    <el-pagination
      v-model:current-page="page" :page-size="20" :total="total"
      layout="total,prev,pager,next" style="margin-top:16px" @current-change="load"
    />

    <el-dialog v-model="visible" title="仓库履约任务详情" width="min(1000px,96vw)" @closed="detailSeq++;detail=null">
      <template v-if="detail">
        <el-descriptions :column="2" border>
          <el-descriptions-item label="订单号">{{detail.task.orderNo}}</el-descriptions-item>
          <el-descriptions-item label="履约仓库">{{detail.task.warehouseName}}</el-descriptions-item>
          <el-descriptions-item label="任务状态"><el-tag :type="tagType(detail.task.status)">{{formatStatus(detail.task.status)}}</el-tag></el-descriptions-item>
          <el-descriptions-item label="订单支付状态">{{formatStatus(detail.task.paymentStatus)}}</el-descriptions-item>
          <el-descriptions-item label="商品种类">{{detail.task.itemCount}}</el-descriptions-item>
          <el-descriptions-item label="本仓库分配数量">{{detail.task.totalQuantity}}</el-descriptions-item>
        </el-descriptions>
        <h3>收货信息</h3>
        <el-button v-if="auth.hasPermission('ORDER_READ')&&auth.hasPermission('ORDER_ADDRESS_READ')&&!address" :loading="busy" @click="revealAddress">查看历史收货地址（记录审计）</el-button>
        <div v-if="address" style="margin:8px 0;color:#606266">
          {{address.recipientName}} {{address.phone}}
          {{address.province}}{{address.city}}{{address.district}}{{address.detailAddress}}
        </div>
        <h3>本仓库商品拣货清单</h3>
        <el-table :data="detail.items" border>
          <el-table-column prop="productName" label="商品名称" min-width="150"/>
          <el-table-column prop="styleCode" label="款式编号" min-width="120"/>
          <el-table-column prop="skuCode" label="SKU编号" min-width="160"/>
          <el-table-column prop="specification" label="规格快照" min-width="180"/>
          <el-table-column prop="quantity" label="本仓应拣数量" width="115"/>
          <el-table-column v-if="detail.task.status==='PICKING'" label="实拣数量" width="170">
            <template #default="{row}"><el-input-number v-model="checks[row.orderItemId]" :min="0" :max="1000000000" :precision="0"/></template>
          </el-table-column>
        </el-table>
        <el-alert v-if="detail.task.status==='PACKED'" title="本仓库已完成拣货及打包。当前阶段尚未生成物流包裹或运单，请等待后续包裹履约功能。" type="success" :closable="false" style="margin-top:12px"/>
        <div v-if="auth.hasPermission('SHIPPING_PREPARE')" style="display:flex;gap:10px;margin-top:18px">
          <el-button v-if="detail.task.status==='WAITING'" type="primary" :loading="busy" @click="startPicking">开始拣货</el-button>
          <el-button v-if="detail.task.status==='PICKING'" type="success" :loading="busy" @click="pack">确认数量并完成打包</el-button>
        </div>
        <h3>任务操作记录</h3>
        <el-table :data="detail.events" size="small">
          <el-table-column label="操作来源" width="100"><template #default="{row}">{{row.actorType==='SYSTEM'?'系统':'员工'}}</template></el-table-column>
          <el-table-column prop="operatorId" label="操作人ID" width="100"/>
          <el-table-column label="操作" width="140"><template #default="{row}">{{eventLabel(row.action)}}</template></el-table-column>
          <el-table-column prop="note" label="说明" min-width="220"/>
          <el-table-column prop="createdAt" label="时间" min-width="175"/>
        </el-table>
      </template>
    </el-dialog>
  </el-card>
</template>
