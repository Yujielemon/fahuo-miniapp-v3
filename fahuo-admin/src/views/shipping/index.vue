<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { newRequestKey } from '../../utils/requestKey'
import { ElMessage, ElMessageBox } from 'element-plus'
import { http } from '../../api/http'
import type { ApiResponse } from '../../api/types'
import { getErrorMessage } from '../../api/error'
import { useAuthStore } from '../../stores/auth'
const auth=useAuthStore(),base='/v1/admin/shipping'
interface Row {orderId:number;orderNo:string;warehouseId:number;warehouseName:string;orderStatus:string;paymentStatus:string;fulfillmentStatus:string;reviewReason:string|null;taskId:number|null;taskStatus:string|null;carrierCode:string|null;trackingNo:string|null;packedAt:string|null;shippedAt:string|null;createdAt:string;hasRefund:boolean}
interface Item {itemId:number;productName:string;styleCode:string;skuCode:string;specification:string;quantity:number}
interface Event {operatorId:number;action:string;note:string|null;createdAt:string}
interface Detail {order:Row;items:Item[];events:Event[];fulfillmentBlockReason:string|null}
interface Page {items:Row[];total:number}
interface BatchItem {orderNo:string;carrierCode:string;trackingNo:string}
interface BatchResult {orderNo:string;success:boolean;code:string}
interface Address {recipientName:string;phone:string;province:string;city:string;district:string;detailAddress:string}
interface LabelView {id:number;orderNo:string;carrierCode:string;trackingNo:string;labelUrl:string|null;labelOrderStatus:string;printStatus:string|null;printType:string|null}
interface LabelOrderSummary {id:number;carrierCode:string;status:string;trackingNo:string|null;labelUrl:string|null;providerCode:string|null;providerMessage:string|null;printType:string|null;printStatus:string|null;createdAt:string;supportsLabelTemplate:boolean;waybillId:number|null}
interface CarrierCandidate {carrierCode:string;kuaidi100Code:string;carrierName:string|null}
interface EtaView {arrivalTime:string|null;deliveryExpendTimeDays:string|null;totalTimeHours:string|null;remainTimeHours:string|null;fromName:string|null;toName:string|null;mode:string;predictedRoute:unknown}
interface MapNode {time:number;description:string;location:string|null;lng:number|null;lat:number|null}
interface MapTrackView {trailUrl:string|null;nodes:MapNode[];fromCache:boolean;queriedAt:string|null}
interface AttachmentFile {fileType:string|null;fileName:string|null;fileUrl:string}
interface InterceptView {id:number;waybillId:number;orderNo:string;carrierCode:string;trackingNo:string;interceptType:string;status:string;providerCode:string|null;providerMessage:string|null;interceptResult:number|null;interceptResultDesc:string|null;returnTrackingNo:string|null;createdAt:string;updatedAt:string}
interface QuoteRow {carrierCode:string;carrierName:string|null;reachable:boolean|null;reachableReason:string|null;price:number|null;expType:string|null;priceNote:string|null}
interface PrintJobView {id:number;waybillId:number;orderNo:string;printType:string;templateId:string;providerTaskId:string|null;labelUrl:string|null;status:string;providerCode:string|null;providerMessage:string|null;createdAt:string}
interface WaybillRow {id:number;taskId:number;orderNo:string;provider:string;providerOrderNo:string;carrierCode:string;trackingNo:string;status:string}
const rows=ref<Row[]>([]),total=ref(0),page=ref(1),state=ref('WAITING'),no=ref(''),warehouseId=ref<number>(),loading=ref(false),busy=ref(false)
const carriers=ref<Record<string,string>>({}),selected=ref<Row[]>([]),visible=ref(false),detail=ref<Detail|null>(null),checks=ref<Record<number,number>>({}),carrier=ref(''),tracking=ref(''),address=ref<Address|null>(null)
const batchVisible=ref(false),batchRows=ref<BatchItem[]>([]),batchResults=ref<BatchResult[]>([]),labelUrl=ref<string|null>(null),labelAttempts=ref<LabelOrderSummary[]>([])
const detectNote=ref(''),etaInfo=ref<EtaView|null>(null),mapTrackInfo=ref<MapTrackView|null>(null),attachmentFiles=ref<AttachmentFile[]>([]),interceptList=ref<InterceptView[]>([]),quoteRows=ref<QuoteRow[]>([]),printJobList=ref<PrintJobView[]>([]),logisticsWaybillId=ref<number|null>(null)
const interceptType=ref('RETURN_SEND_STATION'),interceptReason=ref(''),newRecName=ref(''),newRecMobile=ref(''),newRecAddr=ref('')
const waybillId=computed(()=>latestSuccessfulLabel.value?.waybillId||logisticsWaybillId.value||null)
const latestSuccessfulLabel=computed(()=>labelAttempts.value.find(x=>x.status==='SUCCESS')||null)
const labelOrderUnresolved=computed(()=>labelAttempts.value.some(x=>['PENDING','UNKNOWN'].includes(x.status)))
const labelPrintReady=computed(()=>{
  if(labelOrderUnresolved.value)return false
  const label=latestSuccessfulLabel.value
  if(!label)return true
  if(label.printType==='IMAGE'||label.printType==='HTML')return !!label.labelUrl&&label.printStatus==='SUCCESS'
  if(label.printType==='CLOUD'||label.printType==='ORDERFIRST')return label.printStatus==='SUCCESS'
  if(label.printType==='NON'&&!label.supportsLabelTemplate)return label.printStatus==='SUCCESS'
  return true
})
const labels:Record<string,string>={WAITING:'待建任务',PICKING:'拣货中',PACKED:'已打包',SHIPPED:'已发货',CANCELLED:'任务取消',ALL:'全部',PAID:'已付款',PAYMENT_REVIEW:'支付待核实'}
let seq=0,detailSeq=0
async function load(){
  const n=++seq;loading.value=true
  try{const {data}=await http.get<ApiResponse<Page>>(base,{params:{state:state.value,orderNo:no.value||undefined,warehouseId:warehouseId.value,page:page.value,pageSize:20}});if(data.code!=='SUCCESS')throw new Error(data.message);if(n===seq){rows.value=data.data.items;total.value=data.data.total;selected.value=[]}}
  catch(e){if(n===seq){rows.value=[];total.value=0;ElMessage.error(getErrorMessage(e))}}
  finally{if(n===seq)loading.value=false}
}
function search(){page.value=1;void load()}
async function loadLabelAttempts(orderNo:string){
  try{
    const {data}=await http.get<ApiResponse<LabelOrderSummary[]>>('/v1/admin/logistics/kuaidi100/label-orders',{params:{orderNo}})
    if(data.code!=='SUCCESS')throw new Error(data.message)
    labelAttempts.value=data.data||[]
    const latest=labelAttempts.value.find(x=>x.status==='SUCCESS')
    if(latest){carrier.value=latest.carrierCode;tracking.value=latest.trackingNo||tracking.value;labelUrl.value=latest.labelUrl}
  }catch(e){ElMessage.error(getErrorMessage(e))}
}
async function open(orderNo:string){
  const n=++detailSeq;visible.value=true;detail.value=null;address.value=null;checks.value={};carrier.value='';tracking.value='';labelUrl.value=null;labelAttempts.value=[]
  detectNote.value='';etaInfo.value=null;mapTrackInfo.value=null;attachmentFiles.value=[];interceptList.value=[];quoteRows.value=[];printJobList.value=[];logisticsWaybillId.value=null
  try{const {data}=await http.get<ApiResponse<Detail>>(base+'/tasks/'+encodeURIComponent(orderNo));if(data.code!=='SUCCESS')throw new Error(data.message);if(n===detailSeq){detail.value=data.data;carrier.value=data.data.order.carrierCode||'';tracking.value=data.data.order.trackingNo||'';await loadLabelAttempts(orderNo);await loadLogisticsWaybill(orderNo);await loadIntercepts();await loadPrintJobs()}}
  catch(e){if(n===detailSeq)ElMessage.error(getErrorMessage(e))}
}
async function reveal(){
  const orderNo=detail.value?.order.orderNo;if(!orderNo||busy.value)return
  const n=detailSeq;busy.value=true
  try{const {data}=await http.get<ApiResponse<Address>>('/v1/admin/orders/'+encodeURIComponent(orderNo)+'/address');if(data.code!=='SUCCESS')throw new Error(data.message);if(n===detailSeq&&visible.value)address.value=data.data}
  catch(e){ElMessage.error(getErrorMessage(e))}finally{busy.value=false}
}
async function action(kind:'create'|'pack'|'ship'|'cancel'){
  const d=detail.value;if(!d||busy.value)return
  busy.value=true
  try{
    let payload:unknown=null
    if(kind==='pack'){
      if(d.items.some(i=>checks.value[i.itemId]!==i.quantity))throw new Error('请逐项核对实际拣货数量')
      payload=d.items.map(i=>({itemId:i.itemId,quantity:checks.value[i.itemId]}))
    }
    if(kind==='cancel'){const r=await ElMessageBox.prompt('请输入取消原因，取消不会释放已付款库存','取消发货任务',{inputValidator:v=>!!v?.trim()&&v.length<=255||'请输入1至255字'});payload={note:r.value}}
    if(kind==='ship'){await ElMessageBox.confirm('请核实全部包裹、快递单号与收货信息，确认后不可自行撤销。','确认发货');payload={carrierCode:carrier.value,trackingNo:tracking.value}}
    const url=base+'/tasks/'+encodeURIComponent(d.order.orderNo)+(kind==='create'?'':'/'+kind)
    const {data}=await http.post<ApiResponse<Row>>(url,payload);if(data.code!=='SUCCESS')throw new Error(data.message)
    ElMessage.success('操作成功');await load();if(visible.value&&detail.value?.order.orderNo===d.order.orderNo)await open(d.order.orderNo)
  }catch(e){if(e!=='cancel'&&e!=='close')ElMessage.error(getErrorMessage(e))}
  finally{busy.value=false}
}
async function syncTrack(){
  const orderNo=detail.value?.order.orderNo;if(!orderNo||busy.value)return
  busy.value=true
  try{
    const {data}=await http.post<ApiResponse<{syncStatus:string|null}>>(base+'/tasks/'+encodeURIComponent(orderNo)+'/sync-track')
    if(data.code!=='SUCCESS')throw new Error(data.message)
    if(data.data.syncStatus==='SUCCESS')ElMessage.success('已同步最新物流轨迹')
    else ElMessage.warning('物流平台暂未返回轨迹，请稍后再试')
    await load()
  }catch(e){ElMessage.error(getErrorMessage(e))}
  finally{busy.value=false}
}
async function createKuaidi100Label(){
  const orderNo=detail.value?.order.orderNo;if(!orderNo||busy.value)return
  busy.value=true
  try{
    let weight:number|null=null
    if(['JT','jtexpress'].includes(carrier.value)||!carrier.value){
      const required=['JT','jtexpress'].includes(carrier.value)
      const result=await ElMessageBox.prompt(
        required?'极兔电子面单必须填写包裹重量，单位KG，最多3位小数。':'自动选择可能使用极兔；建议填写包裹重量（KG），如果留空且自动选中极兔，系统会提示补充。',
        required?'极兔电子面单重量':'包裹重量（可选）',
        {inputValue:'',inputValidator:v=>!required&&!v?.trim()||!!v&&Number(v)>0&&Number(v)<=1000||'请输入大于0且不超过1000KG的重量'}
      )
      weight=result.value.trim()?Number(result.value):null
    }
    const payload={orderNo,carrierCode:carrier.value||null,requestKey:newRequestKey(),weight,cargo:'服装',remark:null}
    const {data}=await http.post<ApiResponse<LabelView>>('/v1/admin/logistics/kuaidi100/label-orders',payload)
    if(data.code!=='SUCCESS')throw new Error(data.message)
    carrier.value=data.data.carrierCode;tracking.value=data.data.trackingNo;labelUrl.value=data.data.labelUrl
    ElMessage.success('快递100已返回运单号；请先核对面单，再确认发货')
    await loadLabelAttempts(orderNo);await load()
  }catch(e){if(e!=='cancel'&&e!=='close'){ElMessage.error(getErrorMessage(e));const orderNo=detail.value?.order.orderNo;if(orderNo)await loadLabelAttempts(orderNo)}}
  finally{busy.value=false}
}
async function confirmProviderPrint(row:LabelOrderSummary){
  if(busy.value||!row.waybillId)return
  try{
    await ElMessageBox.confirm('请先确认快递网点或快递员已经处理纸质面单，再登记此确认。','确认网点打印')
  }catch{return}
  busy.value=true
  try{
    const {data}=await http.post<ApiResponse<LabelView>>('/v1/admin/logistics/kuaidi100/waybills/'+row.waybillId+'/confirm-provider-print')
    if(data.code!=='SUCCESS')throw new Error(data.message)
    ElMessage.success('已记录快递网点面单处理确认')
    await loadLabelAttempts(data.data.orderNo)
    await load()
  }catch(e){ElMessage.error(getErrorMessage(e))}
  finally{busy.value=false}
}
async function confirmLocalPrint(row:LabelOrderSummary){
  if(busy.value||!row.waybillId)return
  busy.value=true
  try{
    const {data}=await http.post<ApiResponse<LabelView>>('/v1/admin/logistics/kuaidi100/waybills/'+row.waybillId+'/confirm-local-print')
    if(data.code!=='SUCCESS')throw new Error(data.message)
    ElMessage.success('已记录本地面单打印确认')
    await loadLabelAttempts(data.data.orderNo)
    await load()
  }catch(e){ElMessage.error(getErrorMessage(e))}
  finally{busy.value=false}
}
async function reprintLabel(row:LabelOrderSummary){
  if(busy.value||!row.waybillId)return
  busy.value=true
  try{
    const {data}=await http.post<ApiResponse<LabelView>>('/v1/admin/logistics/kuaidi100/waybills/'+row.waybillId+'/reprint')
    if(data.code!=='SUCCESS')throw new Error(data.message)
    ElMessage.success('已提交快递100复打，请等待打印回调')
    await loadLabelAttempts(data.data.orderNo)
    await load()
  }catch(e){ElMessage.error(getErrorMessage(e))}
  finally{busy.value=false}
}
async function reconcileLabel(row:LabelOrderSummary){
  if(busy.value)return
  busy.value=true
  try{
    const {data}=await http.post<ApiResponse<LabelView>>('/v1/admin/logistics/kuaidi100/label-orders/'+row.id+'/reconcile')
    if(data.code!=='SUCCESS')throw new Error(data.message)
    carrier.value=data.data.carrierCode;tracking.value=data.data.trackingNo;labelUrl.value=data.data.labelUrl
    await loadLabelAttempts(data.data.orderNo)
    if(data.data.labelUrl)ElMessage.success('已核对原电子面单并刷新面单链接')
    else ElMessage.warning('运单已核对，面单链接仍在生成；可在48小时内稍后再次刷新')
    await load()
  }catch(e){ElMessage.error(getErrorMessage(e))}
  finally{busy.value=false}
}
function beginBatch(){
  if(!selected.value.length||selected.value.length>20){ElMessage.warning('请选择1至20条已打包任务');return}
  batchRows.value=selected.value.map(r=>({orderNo:r.orderNo,carrierCode:'',trackingNo:''}));batchResults.value=[];batchVisible.value=true
}
async function batchShip(){
  if(busy.value)return;busy.value=true
  try{
    if(batchRows.value.some(r=>!r.carrierCode||!r.trackingNo.trim()))throw new Error('请填写每个订单的物流信息')
    await ElMessageBox.confirm('逐单独立确认，可能部分成功；请按逐单结果核实。','批量发货')
    const {data}=await http.post<ApiResponse<BatchResult[]>>(base+'/batch-ship',batchRows.value);if(data.code!=='SUCCESS')throw new Error(data.message);batchResults.value=data.data;await load()
  }catch(e){if(e!=='cancel'&&e!=='close')ElMessage.error(getErrorMessage(e))}
  finally{busy.value=false}
}
async function loadLogisticsWaybill(orderNo:string){
  logisticsWaybillId.value=null
  try{
    const {data}=await http.get<ApiResponse<{items:WaybillRow[]}>>('/v1/admin/logistics/waybills',{params:{orderNo,page:1,pageSize:1}})
    if(data.code!=='SUCCESS')throw new Error(data.message)
    logisticsWaybillId.value=data.data.items[0]?.id||null
  }catch(e){/* waybill id is best-effort; label attempts already cover KUAIDI100 waybills */}
}
async function detectCarrier(){
  if(carrier.value||!tracking.value||tracking.value.trim().length<5||detail.value?.order.taskStatus==='SHIPPED')return
  detectNote.value=''
  try{
    const {data}=await http.get<ApiResponse<CarrierCandidate[]>>('/v1/admin/logistics/kuaidi100/detect',{params:{trackingNo:tracking.value.trim()}})
    if(data.code!=='SUCCESS')throw new Error(data.message)
    const first=data.data?.[0]
    if(first){carrier.value=first.carrierCode;detectNote.value=`由快递100猜测：${first.carrierName||first.kuaidi100Code}，请核对后确认`}
  }catch(e){ElMessage.warning('单号识别失败：'+getErrorMessage(e))}
}
const kuaidi100Base='/v1/admin/logistics/kuaidi100'
async function loadEta(){
  if(!waybillId.value||busy.value)return;busy.value=true
  try{const {data}=await http.get<ApiResponse<EtaView>>(kuaidi100Base+'/waybills/'+waybillId.value+'/eta');if(data.code!=='SUCCESS')throw new Error(data.message);etaInfo.value=data.data}
  catch(e){ElMessage.error(getErrorMessage(e))}finally{busy.value=false}
}
async function loadMapTrack(){
  if(!waybillId.value||busy.value)return;busy.value=true
  try{const {data}=await http.get<ApiResponse<MapTrackView>>(kuaidi100Base+'/waybills/'+waybillId.value+'/map-track');if(data.code!=='SUCCESS')throw new Error(data.message);mapTrackInfo.value=data.data}
  catch(e){ElMessage.error(getErrorMessage(e))}finally{busy.value=false}
}
async function loadAttachments(){
  if(!waybillId.value||busy.value)return;busy.value=true
  try{const {data}=await http.get<ApiResponse<AttachmentFile[]>>(kuaidi100Base+'/waybills/'+waybillId.value+'/attachments');if(data.code!=='SUCCESS')throw new Error(data.message);attachmentFiles.value=data.data||[];if(!attachmentFiles.value.length)ElMessage.info('暂无回单附件')}
  catch(e){ElMessage.error(getErrorMessage(e))}finally{busy.value=false}
}
async function loadIntercepts(){
  if(!waybillId.value)return
  try{const {data}=await http.get<ApiResponse<InterceptView[]>>(kuaidi100Base+'/waybills/'+waybillId.value+'/intercepts');if(data.code!=='SUCCESS')throw new Error(data.message);interceptList.value=data.data||[]}
  catch(e){ElMessage.error(getErrorMessage(e))}
}
async function submitIntercept(){
  if(!waybillId.value||busy.value)return;busy.value=true
  try{
    const payload:{interceptType:string;reason:string|null;newRecipientName:string|null;newRecipientMobile:string|null;newRecipientAddress:string|null;newRecipientCompany:string|null}={interceptType:interceptType.value,reason:interceptReason.value||null,newRecipientName:null,newRecipientMobile:null,newRecipientAddress:null,newRecipientCompany:null}
    if(interceptType.value==='MODIFY_ADDR'){payload.newRecipientName=newRecName.value;payload.newRecipientMobile=newRecMobile.value;payload.newRecipientAddress=newRecAddr.value}
    const {data}=await http.post<ApiResponse<InterceptView>>(kuaidi100Base+'/waybills/'+waybillId.value+'/intercept',payload);if(data.code!=='SUCCESS')throw new Error(data.message)
    ElMessage.success('拦截申请已受理，最终结果以快递公司回调为准');await loadIntercepts()
  }catch(e){ElMessage.error(getErrorMessage(e))}finally{busy.value=false}
}
async function refreshInterceptStatus(){
  if(!waybillId.value||busy.value)return;busy.value=true
  try{const {data}=await http.get<ApiResponse<InterceptView>>(kuaidi100Base+'/waybills/'+waybillId.value+'/intercept-status');if(data.code!=='SUCCESS')throw new Error(data.message);await loadIntercepts();ElMessage.success('拦截状态：'+data.data.status)}
  catch(e){ElMessage.error(getErrorMessage(e))}finally{busy.value=false}
}
async function cancelIntercept(){
  if(!waybillId.value||busy.value)return;busy.value=true
  try{const {data}=await http.post<ApiResponse<InterceptView>>(kuaidi100Base+'/waybills/'+waybillId.value+'/intercept-cancel',{note:interceptReason.value||'取消拦截'});if(data.code!=='SUCCESS')throw new Error(data.message);ElMessage.success('拦截已取消');await loadIntercepts()}
  catch(e){ElMessage.error(getErrorMessage(e))}finally{busy.value=false}
}
async function printPackingList(){
  if(!waybillId.value||busy.value)return;busy.value=true
  try{const {data}=await http.post<ApiResponse<PrintJobView>>(kuaidi100Base+'/waybills/'+waybillId.value+'/print-packing-list');if(data.code!=='SUCCESS')throw new Error(data.message);ElMessage.success('发货单已提交打印');await loadPrintJobs()}
  catch(e){ElMessage.error(getErrorMessage(e))}finally{busy.value=false}
}
async function loadPrintJobs(){
  if(!waybillId.value)return
  try{const {data}=await http.get<ApiResponse<PrintJobView[]>>(kuaidi100Base+'/waybills/'+waybillId.value+'/print-jobs');if(data.code!=='SUCCESS')throw new Error(data.message);printJobList.value=data.data||[]}
  catch(e){/* print jobs are best-effort */}
}
async function loadQuote(){
  const orderNo=detail.value?.order.orderNo;if(!orderNo||busy.value)return;busy.value=true
  try{const {data}=await http.post<ApiResponse<QuoteRow[]>>(kuaidi100Base+'/quote',{orderNo});if(data.code!=='SUCCESS')throw new Error(data.message);quoteRows.value=data.data||[]}
  catch(e){ElMessage.error(getErrorMessage(e))}finally{busy.value=false}
}
onMounted(async()=>{try{const {data}=await http.get<ApiResponse<Record<string,string>>>(base+'/carriers');if(data.code!=='SUCCESS')throw new Error(data.message);carriers.value=data.data}catch(e){ElMessage.error(getErrorMessage(e))}await load()})
</script>
<template>
  <el-card>
    <template #header><strong>发货管理中心</strong></template>
    <el-alert title="当前按订单原仓库创建发货任务；打包后可按仓库快递策略自动申请快递100电子面单，也可人工录入外部运单。跨仓拆单和同仓多包裹仍待后续履约模型升级。" type="warning" :closable="false"/>
    <el-form inline style="margin-top:16px" @submit.prevent="search">
      <el-form-item label="状态"><el-select v-model="state" style="width:150px" @change="search"><el-option v-for="s in ['WAITING','PICKING','PACKED','SHIPPED','CANCELLED','ALL']" :key="s" :value="s" :label="labels[s]"/></el-select></el-form-item>
      <el-form-item label="订单号"><el-input v-model="no" maxlength="32" clearable/></el-form-item><el-form-item label="仓库ID"><el-input-number v-model="warehouseId" :min="1" :controls="false"/></el-form-item>
      <el-form-item><el-button native-type="submit" type="primary">查询</el-button><el-button v-if="state==='PACKED'&&auth.hasPermission('SHIPPING_CONFIRM')" @click="beginBatch">批量确认发货</el-button></el-form-item>
    </el-form>
    <el-table :data="rows" v-loading="loading" row-key="orderId" @selection-change="selected=$event">
      <el-table-column v-if="state==='PACKED'" type="selection" width="45"/>
      <el-table-column prop="orderNo" label="订单号" min-width="200"/><el-table-column prop="warehouseName" label="仓库" min-width="120"/><el-table-column label="订单状态" min-width="130"><template #default="{row}">{{labels[row.orderStatus]||row.orderStatus}}</template></el-table-column>
      <el-table-column label="发货任务" width="120"><template #default="{row}">{{labels[row.taskStatus||'WAITING']}}</template></el-table-column><el-table-column label="异常提示" min-width="190"><template #default="{row}">{{row.reviewReason||(row.hasRefund?'存在退款记录，须核实':'—')}}</template></el-table-column><el-table-column prop="trackingNo" label="物流单号" min-width="160"/><el-table-column prop="shippedAt" label="发货时间" min-width="170"/>
      <el-table-column label="操作" width="95"><template #default="{row}"><el-button link type="primary" @click="open(row.orderNo)">详情</el-button></template></el-table-column>
    </el-table>
    <el-pagination v-model:current-page="page" :page-size="20" :total="total" layout="total,prev,pager,next" @current-change="load"/>
    <el-dialog v-model="visible" title="发货任务详情" width="min(1000px,96vw)" @closed="detailSeq++;detail=null;address=null">
      <template v-if="detail">
        <el-descriptions :column="2" border><el-descriptions-item label="订单">{{detail.order.orderNo}}</el-descriptions-item><el-descriptions-item label="原仓库">{{detail.order.warehouseName}}</el-descriptions-item><el-descriptions-item label="任务状态">{{labels[detail.order.taskStatus||'WAITING']}}</el-descriptions-item><el-descriptions-item label="订单状态">{{labels[detail.order.orderStatus]||detail.order.orderStatus}}</el-descriptions-item></el-descriptions>
        <el-alert v-if="detail.order.reviewReason||detail.fulfillmentBlockReason" :title="detail.order.reviewReason||detail.fulfillmentBlockReason||''" type="error" :closable="false"/>
        <h3>收货信息</h3><el-button v-if="auth.hasPermission('ORDER_READ')&&auth.hasPermission('ORDER_ADDRESS_READ')&&!address" @click="reveal">查看历史地址（审计）</el-button><div v-if="address">{{address.recipientName}} {{address.phone}} {{address.province}}{{address.city}}{{address.district}}{{address.detailAddress}}</div>
        <h3>拣货核对</h3><el-table :data="detail.items"><el-table-column prop="productName" label="商品" min-width="130"/><el-table-column prop="styleCode" label="款号"/><el-table-column prop="skuCode" label="SKU"/><el-table-column prop="specification" label="规格快照" min-width="180"/><el-table-column prop="quantity" label="应拣数量"/><el-table-column v-if="detail.order.taskStatus==='PICKING'" label="实际核对数量" width="175"><template #default="{row}"><el-input-number v-model="checks[row.itemId]" :min="0" :max="999" :precision="0"/></template></el-table-column></el-table>
        <el-button v-if="(!detail.order.taskStatus||detail.order.taskStatus==='CANCELLED')&&auth.hasPermission('SHIPPING_PREPARE')" :loading="busy" type="primary"  :disabled="!!detail.fulfillmentBlockReason" @click="action('create')">生成拣货任务</el-button>
        <el-button v-if="detail.order.taskStatus==='PICKING'&&auth.hasPermission('SHIPPING_PREPARE')" :loading="busy" type="primary"  :disabled="!!detail.fulfillmentBlockReason" @click="action('pack')">确认核对并打包</el-button>
        <el-button v-if="['PICKING','PACKED'].includes(detail.order.taskStatus||'')&&auth.hasPermission('SHIPPING_PREPARE')" :loading="busy" @click="action('cancel')">取消任务</el-button>
        <template v-if="detail.order.taskStatus==='PACKED'||detail.order.taskStatus==='SHIPPED'"><h3>物流信息</h3><div v-for="attempt in labelAttempts" :key="attempt.id" style="display:flex;align-items:center;gap:8px;flex-wrap:wrap;margin:6px 0"><el-tag :type="attempt.status==='SUCCESS'?'success':attempt.status==='FAILED'?'danger':'warning'">{{attempt.carrierCode}} / {{attempt.status}}</el-tag><el-tag v-if="attempt.printStatus" type="info">打印：{{attempt.printStatus}}</el-tag><span v-if="attempt.providerMessage" style="color:#909399;font-size:12px">{{attempt.providerMessage}}</span><el-link v-if="attempt.labelUrl" :href="attempt.labelUrl" target="_blank" rel="noopener" type="primary">打开面单</el-link><el-button v-if="detail.order.taskStatus==='PACKED'&&auth.hasPermission('LOGISTICS_LABEL_PRINT')&&attempt.status==='SUCCESS'&&attempt.waybillId&&attempt.printType==='NON'&&!attempt.supportsLabelTemplate&&attempt.printStatus!=='SUCCESS'" link type="warning" :loading="busy" @click="confirmProviderPrint(attempt)">确认网点打印已处理</el-button><el-button v-if="detail.order.taskStatus==='PACKED'&&auth.hasPermission('LOGISTICS_LABEL_PRINT')&&attempt.status==='SUCCESS'&&attempt.waybillId&&['IMAGE','HTML'].includes(attempt.printType||'')&&attempt.labelUrl&&attempt.printStatus!=='SUCCESS'" link type="success" :loading="busy" @click="confirmLocalPrint(attempt)">确认本地打印完成</el-button><el-button v-if="detail.order.taskStatus==='PACKED'&&auth.hasPermission('LOGISTICS_LABEL_PRINT')&&attempt.status==='SUCCESS'&&attempt.waybillId&&['IMAGE','CLOUD','ORDERFIRST'].includes(attempt.printType||'')&&!['PENDING','UNKNOWN'].includes(attempt.printStatus||'')" link type="primary" :loading="busy" @click="reprintLabel(attempt)">快递100复打</el-button><el-button v-if="detail.order.taskStatus==='PACKED'&&auth.hasPermission('LOGISTICS_LABEL_CREATE')&&(attempt.status==='PENDING'||attempt.status==='UNKNOWN'||(attempt.status==='SUCCESS'&&!attempt.labelUrl))" link type="primary" :loading="busy" @click="reconcileLabel(attempt)">核对/刷新面单</el-button></div><el-form inline><el-form-item label="物流公司"><el-select v-model="carrier" :disabled="detail.order.taskStatus==='SHIPPED'" clearable placeholder="留空按仓库优先级自动选择" style="width:220px"><el-option v-for="(name,code) in carriers" :key="code" :label="name" :value="code"/></el-select></el-form-item><el-form-item label="物流单号"><el-input v-model="tracking" maxlength="64" :disabled="detail.order.taskStatus==='SHIPPED'" @blur="detectCarrier"/></el-form-item><span v-if="detectNote" style="color:#909399;font-size:12px">{{detectNote}}</span></el-form><div v-if="labelUrl" style="margin:8px 0"><el-link type="primary" :href="labelUrl" target="_blank" rel="noopener">打开快递100电子面单</el-link><span style="margin-left:8px;color:#909399">请核对收寄件信息和纸质面单</span></div><el-button v-if="detail.order.taskStatus==='PACKED'&&auth.hasPermission('LOGISTICS_LABEL_CREATE')&&!tracking" type="success" :loading="busy" @click="createKuaidi100Label">申请快递100电子面单</el-button><el-alert v-if="labelOrderUnresolved" type="warning" :closable="false" title="快递100电子面单申请仍在处理中或结果未知，请先核对/刷新申请结果；不得直接改用其他运单发货，避免重复下单。"/><el-alert v-else-if="!labelPrintReady" type="warning" :closable="false" title="电子面单尚未打印确认：IMAGE/HTML请打开面单完成本地打印后确认；CLOUD等待打印回调；ORDERFIRST先提交复打并等待回调；网点打印型快递请确认网点已处理纸质面单。"/><el-button v-if="detail.order.taskStatus==='PACKED'&&auth.hasPermission('SHIPPING_CONFIRM')" type="primary" :loading="busy" :disabled="!!detail.fulfillmentBlockReason||!carrier||!tracking||!labelPrintReady" @click="action('ship')">确认发货</el-button><el-button v-if="detail.order.taskStatus==='SHIPPED'&&auth.hasPermission('LOGISTICS_SYNC')" :loading="busy" @click="syncTrack">同步物流轨迹</el-button>
        <div v-if="waybillId" style="margin-top:12px;border-top:1px solid #ebeef5;padding-top:12px">
          <h4>快递100增值服务</h4>
          <el-button v-if="detail.order.taskStatus==='PACKED'&&auth.hasPermission('LOGISTICS_LABEL_PRINT')" :loading="busy" @click="printPackingList">打印发货单</el-button>
          <el-button v-if="detail.order.taskStatus==='PACKED'&&auth.hasPermission('LOGISTICS_READ')" :loading="busy" @click="loadQuote">比价（可用性 + 价格）</el-button>
          <el-button v-if="detail.order.taskStatus==='SHIPPED'&&auth.hasPermission('LOGISTICS_READ')" :loading="busy" @click="loadEta">预估送达</el-button>
          <el-button v-if="detail.order.taskStatus==='SHIPPED'&&auth.hasPermission('LOGISTICS_READ')" :loading="busy" @click="loadMapTrack">查看地图轨迹</el-button>
          <el-button v-if="detail.order.taskStatus==='SHIPPED'&&auth.hasPermission('LOGISTICS_READ')" :loading="busy" @click="loadAttachments">查看回单</el-button>
          <div v-if="etaInfo" style="margin:8px 0;color:#606266;font-size:13px">预计送达：{{etaInfo.arrivalTime||'—'}}（{{etaInfo.mode==='IN_TRANSIT'?'在途预估':'全程预估'}}，约 {{etaInfo.deliveryExpendTimeDays||'—'}} 天）</div>
          <div v-if="mapTrackInfo" style="margin:8px 0"><el-link v-if="mapTrackInfo.trailUrl" :href="mapTrackInfo.trailUrl" target="_blank" rel="noopener" type="primary">打开地图轨迹</el-link><span style="margin-left:8px;color:#909399;font-size:12px">节点 {{mapTrackInfo.nodes.length}} 个{{mapTrackInfo.fromCache?'（30分钟内缓存）':''}}</span></div>
          <div v-if="attachmentFiles.length" style="margin:8px 0"><span v-for="f in attachmentFiles" :key="f.fileUrl" style="margin-right:12px"><el-link :href="f.fileUrl" target="_blank" rel="noopener" type="primary">{{f.fileName||f.fileType||'回单'}}</el-link></span></div>
          <div v-if="printJobList.length" style="margin:8px 0"><span v-for="j in printJobList" :key="j.id" style="margin-right:12px"><el-tag type="info">发货单 {{j.status}}</el-tag><el-link v-if="j.labelUrl" :href="j.labelUrl" target="_blank" rel="noopener" type="primary">打开</el-link></span></div>
          <el-table v-if="quoteRows.length" :data="quoteRows" style="margin:8px 0"><el-table-column prop="carrierName" label="快递公司"/><el-table-column label="可达"><template #default="{row}">{{row.reachable===null?'—':row.reachable?'可达':'不可达'}}</template></el-table-column><el-table-column prop="price" label="预估价（元）"/><el-table-column prop="expType" label="产品类型"/><el-table-column label="备注"><template #default="{row}">{{row.reachableReason||row.priceNote||''}}</template></el-table-column></el-table>
          <div v-if="detail.order.taskStatus==='SHIPPED'&&auth.hasPermission('LOGISTICS_LABEL_CREATE')" style="margin-top:8px">
            <el-form inline><el-form-item label="拦截类型"><el-select v-model="interceptType" style="width:180px"><el-option value="RETURN_SEND_STATION" label="退回寄件网点"/><el-option value="RETURN_SEND_ADDR" label="退回寄件地址"/><el-option value="MODIFY_ADDR" label="修改收件地址"/></el-select></el-form-item><el-form-item label="原因"><el-input v-model="interceptReason" maxlength="255" style="width:200px"/></el-form-item></el-form>
            <el-form v-if="interceptType==='MODIFY_ADDR'" inline><el-form-item label="新收件人"><el-input v-model="newRecName" maxlength="64" style="width:120px"/></el-form-item><el-form-item label="新手机号"><el-input v-model="newRecMobile" maxlength="20" style="width:140px"/></el-form-item><el-form-item label="新地址"><el-input v-model="newRecAddr" maxlength="255" style="width:260px"/></el-form-item></el-form>
            <el-button type="warning" :loading="busy" @click="submitIntercept">发起拦截</el-button><el-button :loading="busy" @click="refreshInterceptStatus">查询拦截状态</el-button><el-button :loading="busy" @click="cancelIntercept">取消拦截</el-button>
            <span style="margin-left:8px;color:#909399;font-size:12px">拦截结果以快递公司回调为准；仅运输中未签收快件可拦截。</span>
          </div>
          <div v-for="item in interceptList" :key="item.id" style="margin:6px 0"><el-tag :type="item.status==='SUCCESS'?'success':item.status==='FAILED'?'danger':'warning'">{{item.interceptType}} / {{item.status}}</el-tag><span v-if="item.interceptResultDesc" style="margin-left:8px;color:#909399;font-size:12px">{{item.interceptResultDesc}}</span><span v-if="item.returnTrackingNo" style="margin-left:8px;font-size:12px">退回单号：{{item.returnTrackingNo}}</span></div>
        </div></template>
        <h3>发货操作记录</h3><el-table :data="detail.events"><el-table-column prop="operatorId" label="操作人"/><el-table-column prop="action" label="动作"/><el-table-column prop="note" label="说明" min-width="180"/><el-table-column prop="createdAt" label="时间" min-width="180"/></el-table>
      </template>
    </el-dialog>
    <el-dialog v-model="batchVisible" title="批量确认发货（逐单执行）" width="min(900px,96vw)"><el-table :data="batchRows"><el-table-column prop="orderNo" label="订单号" min-width="200"/><el-table-column label="物流公司" min-width="160"><template #default="{row}"><el-select v-model="row.carrierCode" :disabled="!!batchResults.length"><el-option v-for="(name,code) in carriers" :key="code" :label="name" :value="code"/></el-select></template></el-table-column><el-table-column label="物流单号" min-width="200"><template #default="{row}"><el-input v-model="row.trackingNo" :disabled="!!batchResults.length" maxlength="64"/></template></el-table-column></el-table><el-table v-if="batchResults.length" :data="batchResults"><el-table-column prop="orderNo" label="订单号"/><el-table-column label="结果"><template #default="{row}">{{row.success?'已发货':'失败，需核实'}}</template></el-table-column><el-table-column prop="code" label="结果代码"/></el-table><template #footer><el-button v-if="!batchResults.length" type="primary" :loading="busy" @click="batchShip">确认全部</el-button></template></el-dialog>
  </el-card>
</template>
