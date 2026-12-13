<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { http } from '../../api/http'
import type { ApiResponse } from '../../api/types'
import { getErrorMessage } from '../../api/error'
import { useAuthStore } from '../../stores/auth'
interface Customer {id:number;customerNo:string;displayName:string|null;alias:string|null;level:string|null;remark:string|null;tags:string[];status:number;wechatBound:boolean;maskedPhone:string|null;createdAt:string;lastLoginAt:string|null;orderCount:number;paidOrderCount:number;grossPaid:number;refunded:number;netPaid:number;activePriceCount:number}
interface Page {items:Customer[];total:number}
interface Order {orderNo:string;orderStatus:string;paymentStatus:string;fulfillmentStatus:string;payableAmount:number;paidAmount:number;createdAt:string}
const auth=useAuthStore(),router=useRouter()
const rows=ref<Customer[]>([]),total=ref(0),page=ref(1),loading=ref(false),busy=ref(false)
const keyword=ref(''),id=ref<number>(),customerNo=ref(''),status=ref<number>(),level=ref(''),tag=ref('')
const visible=ref(false),selected=ref<Customer|null>(null),alias=ref(''),editLevel=ref(''),remark=ref(''),tags=ref<string[]>([]),phone=ref<string|null>(null),phoneLoaded=ref(false)
const orders=ref<Order[]>([]),orderPage=ref(1)
let seq=0,detailSeq=0,orderSeq=0
async function load(){
  const n=++seq;loading.value=true
  try{const {data}=await http.get<ApiResponse<Page>>('/v1/admin/customers',{params:{id:id.value,customerNo:customerNo.value||undefined,keyword:keyword.value||undefined,status:status.value,level:level.value||undefined,tag:tag.value||undefined,page:page.value,pageSize:20}})
    if(data.code!=='SUCCESS')throw new Error(data.message)
    if(n===seq){rows.value=data.data.items;total.value=data.data.total}
  }catch(e){if(n===seq){rows.value=[];total.value=0;ElMessage.error(getErrorMessage(e))}}
  finally{if(n===seq)loading.value=false}
}
function search(){page.value=1;void load()}
async function history(){
  const current=selected.value?.id;if(!current||!auth.hasPermission('ORDER_READ'))return
  const n=++orderSeq;orders.value=[]
  try{const {data}=await http.get<ApiResponse<Order[]>>('/v1/admin/customers/'+current+'/orders',{params:{page:orderPage.value,pageSize:10}})
    if(data.code!=='SUCCESS')throw new Error(data.message)
    if(n===orderSeq&&selected.value?.id===current)orders.value=data.data
  }catch(e){if(n===orderSeq)ElMessage.error(getErrorMessage(e))}
}
async function open(customerId:number){
  const n=++detailSeq;visible.value=true;selected.value=null;phone.value=null;phoneLoaded.value=false;orders.value=[];orderPage.value=1
  try{const {data}=await http.get<ApiResponse<Customer>>('/v1/admin/customers/'+customerId)
    if(data.code!=='SUCCESS')throw new Error(data.message)
    if(n===detailSeq){selected.value=data.data;alias.value=data.data.alias||'';editLevel.value=data.data.level||'';remark.value=data.data.remark||'';tags.value=[...data.data.tags];await history()}
  }catch(e){if(n===detailSeq)ElMessage.error(getErrorMessage(e))}
}
async function reveal(){
  const current=selected.value?.id;if(!current||busy.value)return
  const n=detailSeq;busy.value=true
  try{const {data}=await http.get<ApiResponse<{phone:string|null}>>('/v1/admin/customers/'+current+'/phone')
    if(data.code!=='SUCCESS')throw new Error(data.message)
    if(n===detailSeq&&visible.value){phone.value=data.data.phone;phoneLoaded.value=true}
  }catch(e){ElMessage.error(getErrorMessage(e))}
  finally{busy.value=false}
}
async function save(changeStatus=false){
  const current=selected.value;if(!current||busy.value)return
  busy.value=true
  try{
    if(changeStatus)await ElMessageBox.confirm(current.status===1?'停用后客户需重新启用并登录，已有订单及收款记录保留；请先确认客户服务安排。':'启用后客户需要重新微信登录。','确认客户状态变更')
    const {data}=changeStatus?await http.put<ApiResponse<Customer>>('/v1/admin/customers/'+current.id+'/status',{status:current.status===1?0:1}):await http.put<ApiResponse<Customer>>('/v1/admin/customers/'+current.id,{alias:alias.value,level:editLevel.value,remark:remark.value,tags:tags.value})
    if(data.code!=='SUCCESS')throw new Error(data.message)
    ElMessage.success('操作成功');await load();if(visible.value&&selected.value?.id===current.id)await open(current.id)
  }catch(e){if(e!=='cancel'&&e!=='close')ElMessage.error(getErrorMessage(e))}
  finally{busy.value=false}
}
onMounted(load)
</script>
<template>
  <el-card>
    <template #header><strong>商家客户管理中心</strong></template>
    <el-alert title="客户身份由微信登录验证绑定；等级标签仅用于分类，不自动改变方案E价格。净收款为成功收款减成功退款，不等于银行到账。" type="info" :closable="false"/>
    <el-form inline style="margin-top:16px" @submit.prevent="search">
      <el-form-item label="客户ID"><el-input-number v-model="id" :min="1" :controls="false"/></el-form-item>
      <el-form-item label="客户编号"><el-input v-model="customerNo" maxlength="24" clearable placeholder="KH000001"/></el-form-item>
      <el-form-item label="名称/称呼"><el-input v-model="keyword" maxlength="128" clearable/></el-form-item>
      <el-form-item label="状态"><el-select v-model="status" clearable style="width:120px"><el-option label="正常" :value="1"/><el-option label="停用" :value="0"/></el-select></el-form-item>
      <el-form-item label="等级"><el-input v-model="level" maxlength="32" clearable/></el-form-item>
      <el-form-item label="标签"><el-input v-model="tag" maxlength="32" clearable/></el-form-item>
      <el-form-item><el-button type="primary" native-type="submit" :loading="loading">查询</el-button></el-form-item>
    </el-form>
    <el-table :data="rows" v-loading="loading" row-key="id" stripe>
      <el-table-column prop="customerNo" label="客户编号" width="135"/><el-table-column prop="id" label="客户ID" width="85"/><el-table-column prop="displayName" label="客户名称" min-width="130"/><el-table-column prop="alias" label="内部称呼" min-width="130"/><el-table-column prop="level" label="等级" width="105"/>
      <el-table-column label="标签" min-width="150"><template #default="{row}"><el-tag v-for="t in row.tags" :key="t" style="margin:2px">{{t}}</el-tag></template></el-table-column>
      <el-table-column label="微信绑定" width="100"><template #default="{row}">{{row.wechatBound?'已绑定':'未绑定'}}</template></el-table-column>
      <el-table-column prop="maskedPhone" label="登记手机号" min-width="130"/><el-table-column prop="paidOrderCount" label="已付订单" width="100"/><el-table-column prop="netPaid" label="净收款（元）" width="125"/>
      <el-table-column label="状态" width="90"><template #default="{row}"><el-tag :type="row.status===1?'success':'info'">{{row.status===1?'正常':'停用'}}</el-tag></template></el-table-column>
      <el-table-column label="操作" width="90"><template #default="{row}"><el-button link type="primary" @click="open(row.id)">详情</el-button></template></el-table-column>
    </el-table>
    <el-pagination v-model:current-page="page" :page-size="20" :total="total" layout="total, prev, pager, next" @current-change="load"/>
    <el-dialog v-model="visible" title="客户详情" width="min(1000px, 96vw)" @closed="detailSeq++;orderSeq++;selected=null;phone=null;phoneLoaded=false">
      <template v-if="selected">
        <el-descriptions :column="2" border>
          <el-descriptions-item label="客户编号">{{selected.customerNo}}</el-descriptions-item><el-descriptions-item label="客户ID">{{selected.id}}</el-descriptions-item><el-descriptions-item label="微信身份">{{selected.wechatBound?'已绑定':'未绑定'}}（不显示OpenID）</el-descriptions-item>
          <el-descriptions-item label="创建时间">{{selected.createdAt}}</el-descriptions-item><el-descriptions-item label="最后登录">{{selected.lastLoginAt||'—'}}</el-descriptions-item>
          <el-descriptions-item label="手机号">{{phoneLoaded?(phone||'未登记'):(selected.maskedPhone||'未登记')}} <el-button v-if="auth.hasPermission('CUSTOMER_PHONE_READ')&&!phoneLoaded" link :loading="busy" @click="reveal">查看（记录日志）</el-button></el-descriptions-item>
          <el-descriptions-item label="状态">{{selected.status===1?'正常':'停用'}}</el-descriptions-item><el-descriptions-item label="历史订单">{{selected.orderCount}}</el-descriptions-item><el-descriptions-item label="已付订单">{{selected.paidOrderCount}}</el-descriptions-item>
          <el-descriptions-item label="成功收款">{{selected.grossPaid}}</el-descriptions-item><el-descriptions-item label="成功退款">{{selected.refunded}}</el-descriptions-item><el-descriptions-item label="净收款">{{selected.netPaid}}</el-descriptions-item><el-descriptions-item label="有效期内启用专属价">{{selected.activePriceCount}}</el-descriptions-item>
        </el-descriptions>
        <h3>商家内部档案</h3>
        <el-form label-width="110px" :disabled="!auth.hasPermission('CUSTOMER_EDIT')">
          <el-form-item label="客户称呼"><el-input v-model="alias" maxlength="128"/></el-form-item><el-form-item label="运营等级"><el-input v-model="editLevel" maxlength="32" placeholder="自定义分类，不影响价格"/></el-form-item>
          <el-form-item label="客户标签"><el-select v-model="tags" multiple filterable allow-create default-first-option :multiple-limit="10" style="width:100%" placeholder="输入后回车添加（最多10个）"><el-option v-for="t in tags" :key="t" :label="t" :value="t"/></el-select></el-form-item>
          <el-form-item label="内部备注"><el-input v-model="remark" type="textarea" maxlength="500" show-word-limit/></el-form-item>
        </el-form>
        <el-button v-if="auth.hasPermission('CUSTOMER_EDIT')" type="primary" :loading="busy" @click="save()">保存档案</el-button><el-button v-if="auth.hasPermission('CUSTOMER_STATUS')" :loading="busy" @click="save(true)">{{selected.status===1?'停用':'启用'}}客户</el-button>
        <el-button v-if="auth.hasPermission('PRICE_READ')" @click="router.push({name:'customer-prices',query:{customerId:String(selected.id)}})">专属价格</el-button>
        <template v-if="auth.hasPermission('ORDER_READ')"><h3>历史订单</h3><el-table :data="orders"><el-table-column prop="orderNo" label="订单号" min-width="200"/><el-table-column prop="orderStatus" label="订单状态" min-width="145"/><el-table-column prop="paidAmount" label="历史实收"/><el-table-column prop="createdAt" label="创建时间" min-width="180"/></el-table><el-pagination v-model:current-page="orderPage" :page-size="10" :total="selected.orderCount" layout="total, prev, pager, next" @current-change="history"/><el-button @click="router.push({name:'orders',query:{customerId:String(selected.id)}})">全部订单</el-button></template>
      </template>
    </el-dialog>
  </el-card>
</template>
