<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { newRequestKey } from '../../utils/requestKey'
import { ElMessage, ElMessageBox } from 'element-plus'
import { http } from '../../api/http'
import type { ApiResponse } from '../../api/types'
import { getErrorMessage } from '../../api/error'
import { useAuthStore } from '../../stores/auth'
import { batchShippable, orderStateLabel } from '../../utils/refundGate'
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
interface AttachmentResult {files:AttachmentFile[];preparing:boolean;retryAfterSeconds:number}
interface InterceptView {id:number;waybillId:number;orderNo:string;carrierCode:string;trackingNo:string;interceptType:string;status:string;providerCode:string|null;providerMessage:string|null;interceptResult:number|null;interceptResultDesc:string|null;returnTrackingNo:string|null;createdAt:string;updatedAt:string}
interface QuoteRow {carrierCode:string;carrierName:string|null;reachable:boolean|null;reachableReason:string|null;price:number|null;expType:string|null;priceNote:string|null}
interface PrintJobView {id:number;waybillId:number;orderNo:string;printType:string;templateId:string;providerTaskId:string|null;labelUrl:string|null;status:string;providerCode:string|null;providerMessage:string|null;createdAt:string}
interface WaybillRow {id:number;taskId:number;orderNo:string;provider:string;providerOrderNo:string;carrierCode:string;trackingNo:string;status:string}
const rows=ref<Row[]>([]),total=ref(0),page=ref(1),state=ref('WAITING'),no=ref(''),warehouseId=ref<number>(),loading=ref(false),busy=ref(false)
const carriers=ref<Record<string,string>>({}),selected=ref<Row[]>([]),visible=ref(false),detail=ref<Detail|null>(null),checks=ref<Record<number,number>>({}),carrier=ref(''),tracking=ref(''),address=ref<Address|null>(null)
const batchVisible=ref(false),batchRows=ref<BatchItem[]>([]),batchResults=ref<BatchResult[]>([]),labelUrl=ref<string|null>(null),labelAttempts=ref<LabelOrderSummary[]>([])
const detectNote=ref(''),etaInfo=ref<EtaView|null>(null),mapTrackInfo=ref<MapTrackView|null>(null),attachmentFiles=ref<AttachmentFile[]>([]),interceptList=ref<InterceptView[]>([]),quoteRows=ref<QuoteRow[]>([]),printJobList=ref<PrintJobView[]>([]),logisticsWaybillId=ref<number|null>(null)
const printReconcileDialog=ref(false),printReconcileRow=ref<LabelOrderSummary|null>(null),printReconcileForm=ref({decision:'CONFIRMED_NOT_PRINTED',evidenceReference:'',note:''})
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
const labels:Record<string,string>={WAITING:'待建任务',PICKING:'拣货中',PACKED:'已打包',SHIPPED:'已发货',CANCELLED:'任务取消',ALL:'全部'}
const orderLabel=(status:string)=>orderStateLabel(status)
let seq=0,detailSeq=0,batchSeq=0,busyOwner=0
const detailOrderNo=ref<string|null>(null)
// 弹窗异步守卫：序号、订单号、可见状态三者都匹配才允许写入界面
function isCurrent(n:number,orderNo:string){return n===detailSeq&&visible.value&&detailOrderNo.value===orderNo}
function beginBusy(n:number){busy.value=true;busyOwner=n}
function endBusy(n:number){if(busyOwner===n){busy.value=false;busyOwner=0}}
function resetDetail(){
  detail.value=null;address.value=null;checks.value={};carrier.value='';tracking.value='';labelUrl.value=null;labelAttempts.value=[]
  detectNote.value='';etaInfo.value=null;mapTrackInfo.value=null;attachmentFiles.value=[];interceptList.value=[];quoteRows.value=[];printJobList.value=[];logisticsWaybillId.value=null
}
let attachmentSeq=0
function closeDetail(){detailSeq++;attachmentSeq++;detailOrderNo.value=null;resetDetail()}
async function load(){
  const n=++seq;loading.value=true
  try{const {data}=await http.get<ApiResponse<Page>>(base,{params:{state:state.value,orderNo:no.value||undefined,warehouseId:warehouseId.value,page:page.value,pageSize:20}});if(data.code!=='SUCCESS')throw new Error(data.message);if(n===seq){rows.value=data.data.items;total.value=data.data.total;selected.value=[]}}
  catch(e){if(n===seq){rows.value=[];total.value=0;ElMessage.error(getErrorMessage(e))}}
  finally{if(n===seq)loading.value=false}
}
function search(){page.value=1;void load()}
async function loadLabelAttempts(orderNo:string,n=detailSeq){
  try{
    const {data}=await http.get<ApiResponse<LabelOrderSummary[]>>('/v1/admin/logistics/kuaidi100/label-orders',{params:{orderNo}})
    if(data.code!=='SUCCESS')throw new Error(data.message)
    if(!isCurrent(n,orderNo))return
    labelAttempts.value=data.data||[]
    const latest=labelAttempts.value.find(x=>x.status==='SUCCESS')
    if(latest){carrier.value=latest.carrierCode;tracking.value=latest.trackingNo||tracking.value;labelUrl.value=latest.labelUrl}
  }catch(e){if(isCurrent(n,orderNo))ElMessage.error(getErrorMessage(e))}
}
async function open(orderNo:string){
  const n=++detailSeq;visible.value=true;detailOrderNo.value=orderNo;resetDetail()
  try{
    const {data}=await http.get<ApiResponse<Detail>>(base+'/tasks/'+encodeURIComponent(orderNo))
    if(data.code!=='SUCCESS')throw new Error(data.message)
    if(!isCurrent(n,orderNo))return
    if(data.data.order.orderNo!==orderNo)throw new Error('发货详情与所选订单不一致，已停止载入')
    detail.value=data.data;carrier.value=data.data.order.carrierCode||'';tracking.value=data.data.order.trackingNo||''
    await loadLabelAttempts(orderNo,n)
    if(!isCurrent(n,orderNo))return
    await loadLogisticsWaybill(orderNo,n)
    if(!isCurrent(n,orderNo))return
    await loadIntercepts(n,orderNo)
    if(!isCurrent(n,orderNo))return
    await loadPrintJobs(n,orderNo)
  }catch(e){if(isCurrent(n,orderNo))ElMessage.error(getErrorMessage(e))}
}
async function reveal(){
  const orderNo=detail.value?.order.orderNo;if(!orderNo||busy.value)return
  const n=detailSeq;beginBusy(n)
  try{const {data}=await http.get<ApiResponse<Address>>('/v1/admin/orders/'+encodeURIComponent(orderNo)+'/address');if(data.code!=='SUCCESS')throw new Error(data.message);if(isCurrent(n,orderNo))address.value=data.data}
  catch(e){if(isCurrent(n,orderNo))ElMessage.error(getErrorMessage(e))}finally{endBusy(n)}
}
async function action(kind:'create'|'pack'|'ship'|'cancel'){
  const d=detail.value;if(!d||busy.value)return
  const n=detailSeq,orderNo=d.order.orderNo
  // 提交前快照表单，确认框等待期间切单也不能把新单的单号发到旧单上
  const snapshot={carrierCode:carrier.value,trackingNo:tracking.value,checks:{...checks.value}}
  beginBusy(n)
  try{
    let payload:unknown=null
    if(kind==='pack'){
      if(d.items.some(i=>snapshot.checks[i.itemId]!==i.quantity))throw new Error('请逐项核对实际拣货数量')
      payload=d.items.map(i=>({itemId:i.itemId,quantity:snapshot.checks[i.itemId]}))
    }
    if(kind==='cancel'){const r=await ElMessageBox.prompt('请输入取消原因，取消不会释放已付款库存','取消发货任务',{inputValidator:v=>!!v?.trim()&&v.length<=255||'请输入1至255字'});payload={note:r.value}}
    if(kind==='ship'){await ElMessageBox.confirm('请核实全部包裹、快递单号与收货信息，确认后不可自行撤销。','确认发货');payload={carrierCode:snapshot.carrierCode,trackingNo:snapshot.trackingNo}}
    // 确认框返回后复核弹窗归属，已切单/关闭则中止提交
    if(!isCurrent(n,orderNo)||detail.value?.order.orderNo!==orderNo){ElMessage.warning('订单已切换，已中止本次操作');return}
    const url=base+'/tasks/'+encodeURIComponent(orderNo)+(kind==='create'?'':'/'+kind)
    const {data}=await http.post<ApiResponse<Row>>(url,payload);if(data.code!=='SUCCESS')throw new Error(data.message)
    if(data.data.orderNo!==orderNo)throw new Error('操作结果与所选订单不一致，请刷新核实')
    ElMessage.success('操作成功');await load();if(isCurrent(n,orderNo))await open(orderNo)
  }catch(e){if(e!=='cancel'&&e!=='close'&&isCurrent(n,orderNo))ElMessage.error(getErrorMessage(e))}
  finally{endBusy(n)}
}
async function syncTrack(){
  const orderNo=detail.value?.order.orderNo;if(!orderNo||busy.value)return
  const n=detailSeq;beginBusy(n)
  try{
    const {data}=await http.post<ApiResponse<{syncStatus:string|null}>>(base+'/tasks/'+encodeURIComponent(orderNo)+'/sync-track')
    if(data.code!=='SUCCESS')throw new Error(data.message)
    if(!isCurrent(n,orderNo))return
    if(data.data.syncStatus==='SUCCESS')ElMessage.success('已同步最新物流轨迹')
    else ElMessage.warning('物流平台暂未返回轨迹，请稍后再试')
    await load()
  }catch(e){if(isCurrent(n,orderNo))ElMessage.error(getErrorMessage(e))}
  finally{endBusy(n)}
}
async function createKuaidi100Label(){
  const orderNo=detail.value?.order.orderNo;if(!orderNo||busy.value)return
  const n=detailSeq,carrierCode=carrier.value
  beginBusy(n)
  try{
    let weight:number|null=null
    if(['JT','jtexpress'].includes(carrierCode)||!carrierCode){
      const required=['JT','jtexpress'].includes(carrierCode)
      const result=await ElMessageBox.prompt(
        required?'极兔电子面单必须填写包裹重量，单位KG，最多3位小数。':'自动选择可能使用极兔；建议填写包裹重量（KG），如果留空且自动选中极兔，系统会提示补充。',
        required?'极兔电子面单重量':'包裹重量（可选）',
        {inputValue:'',inputValidator:v=>!required&&!v?.trim()||!!v&&Number(v)>0&&Number(v)<=1000||'请输入大于0且不超过1000KG的重量'}
      )
      weight=result.value.trim()?Number(result.value):null
    }
    if(!isCurrent(n,orderNo)){ElMessage.warning('订单已切换，已中止申请电子面单');return}
    const payload={orderNo,carrierCode:carrierCode||null,requestKey:newRequestKey(),weight,cargo:'服装',remark:null}
    const {data}=await http.post<ApiResponse<LabelView>>('/v1/admin/logistics/kuaidi100/label-orders',payload)
    if(data.code!=='SUCCESS')throw new Error(data.message)
    if(data.data.orderNo!==orderNo)throw new Error('电子面单结果与所选订单不一致，请刷新核实')
    if(!isCurrent(n,orderNo))return
    carrier.value=data.data.carrierCode;tracking.value=data.data.trackingNo;labelUrl.value=data.data.labelUrl
    ElMessage.success('快递100已返回运单号；请先核对面单，再确认发货')
    await loadLabelAttempts(orderNo,n);await load()
  }catch(e){
    if(e!=='cancel'&&e!=='close'&&isCurrent(n,orderNo)){ElMessage.error(getErrorMessage(e));await loadLabelAttempts(orderNo,n)}
  }
  finally{endBusy(n)}
}
// 面单行操作统一守卫：行必须属于当前弹窗订单的面单记录
function labelRowContext(row:LabelOrderSummary){
  const orderNo=detail.value?.order.orderNo
  if(!orderNo||busy.value)return null
  if(!labelAttempts.value.some(x=>x.id===row.id&&x.waybillId===row.waybillId))return null
  return {n:detailSeq,orderNo}
}
async function confirmProviderPrint(row:LabelOrderSummary){
  const ctx=labelRowContext(row);if(!ctx||!row.waybillId)return
  try{
    await ElMessageBox.confirm('请先确认快递网点或快递员已经处理纸质面单，再登记此确认。','确认网点打印')
  }catch{return}
  if(!isCurrent(ctx.n,ctx.orderNo)){ElMessage.warning('订单已切换，已中止确认');return}
  beginBusy(ctx.n)
  try{
    const {data}=await http.post<ApiResponse<LabelView>>('/v1/admin/logistics/kuaidi100/waybills/'+row.waybillId+'/confirm-provider-print')
    if(data.code!=='SUCCESS')throw new Error(data.message)
    if(data.data.orderNo!==ctx.orderNo)throw new Error('面单结果与所选订单不一致，请刷新核实')
    if(!isCurrent(ctx.n,ctx.orderNo))return
    ElMessage.success('已记录快递网点面单处理确认')
    await loadLabelAttempts(ctx.orderNo,ctx.n)
    await load()
  }catch(e){if(isCurrent(ctx.n,ctx.orderNo))ElMessage.error(getErrorMessage(e))}
  finally{endBusy(ctx.n)}
}
async function confirmLocalPrint(row:LabelOrderSummary){
  const ctx=labelRowContext(row);if(!ctx||!row.waybillId)return
  beginBusy(ctx.n)
  try{
    const {data}=await http.post<ApiResponse<LabelView>>('/v1/admin/logistics/kuaidi100/waybills/'+row.waybillId+'/confirm-local-print')
    if(data.code!=='SUCCESS')throw new Error(data.message)
    if(data.data.orderNo!==ctx.orderNo)throw new Error('面单结果与所选订单不一致，请刷新核实')
    if(!isCurrent(ctx.n,ctx.orderNo))return
    ElMessage.success('已记录本地面单打印确认')
    await loadLabelAttempts(ctx.orderNo,ctx.n)
    await load()
  }catch(e){if(isCurrent(ctx.n,ctx.orderNo))ElMessage.error(getErrorMessage(e))}
  finally{endBusy(ctx.n)}
}
async function reprintLabel(row:LabelOrderSummary){
  const ctx=labelRowContext(row);if(!ctx||!row.waybillId)return
  beginBusy(ctx.n)
  try{
    const {data}=await http.post<ApiResponse<LabelView>>('/v1/admin/logistics/kuaidi100/waybills/'+row.waybillId+'/reprint')
    if(data.code!=='SUCCESS')throw new Error(data.message)
    if(data.data.orderNo!==ctx.orderNo)throw new Error('面单结果与所选订单不一致，请刷新核实')
    if(!isCurrent(ctx.n,ctx.orderNo))return
    ElMessage.success('已提交快递100复打，请等待打印回调')
    await loadLabelAttempts(ctx.orderNo,ctx.n)
    await load()
  }catch(e){if(isCurrent(ctx.n,ctx.orderNo))ElMessage.error(getErrorMessage(e))}
  finally{endBusy(ctx.n)}
}
function openPrintReconcile(row:LabelOrderSummary){if(!labelRowContext(row)||!row.waybillId)return;printReconcileRow.value=row;printReconcileForm.value={decision:'CONFIRMED_NOT_PRINTED',evidenceReference:'',note:''};printReconcileDialog.value=true}
async function submitPrintReconcile(){
  const row=printReconcileRow.value;if(!row||!row.waybillId)return
  const ctx=labelRowContext(row);if(!ctx)return
  const form=printReconcileForm.value
  if(form.evidenceReference.trim().length<6||form.note.trim().length<8){ElMessage.warning('填写至少6位外部凭证编号和8字以上核实说明');return}
  beginBusy(ctx.n)
  try{
    const {data}=await http.post<ApiResponse<LabelView>>('/v1/admin/logistics/kuaidi100/waybills/'+row.waybillId+'/print/reconcile',{decision:form.decision,evidenceReference:form.evidenceReference.trim(),note:form.note.trim()})
    if(data.code!=='SUCCESS')throw new Error(data.message)
    if(data.data.orderNo!==ctx.orderNo)throw new Error('面单结果与所选订单不一致，请刷新核实')
    if(!isCurrent(ctx.n,ctx.orderNo))return
    printReconcileDialog.value=false;ElMessage.success('已记录打印结果人工核实')
    await loadLabelAttempts(ctx.orderNo,ctx.n);await load()
  }catch(e){if(isCurrent(ctx.n,ctx.orderNo))ElMessage.error(getErrorMessage(e))}
  finally{endBusy(ctx.n)}
}
async function reconcileLabel(row:LabelOrderSummary){
  const ctx=labelRowContext(row);if(!ctx)return
  beginBusy(ctx.n)
  try{
    const {data}=await http.post<ApiResponse<LabelView>>('/v1/admin/logistics/kuaidi100/label-orders/'+row.id+'/reconcile')
    if(data.code!=='SUCCESS')throw new Error(data.message)
    if(data.data.orderNo!==ctx.orderNo)throw new Error('面单结果与所选订单不一致，请刷新核实')
    if(!isCurrent(ctx.n,ctx.orderNo))return
    carrier.value=data.data.carrierCode;tracking.value=data.data.trackingNo;labelUrl.value=data.data.labelUrl
    await loadLabelAttempts(ctx.orderNo,ctx.n)
    if(!isCurrent(ctx.n,ctx.orderNo))return
    if(data.data.labelUrl)ElMessage.success('已核对原电子面单并刷新面单链接')
    else ElMessage.warning('运单已核对，面单链接仍在生成；可在48小时内稍后再次刷新')
    await load()
  }catch(e){if(isCurrent(ctx.n,ctx.orderNo))ElMessage.error(getErrorMessage(e))}
  finally{endBusy(ctx.n)}
}
function beginBatch(){
  const eligible=selected.value.filter(batchShippable)
  if(eligible.length!==selected.value.length)ElMessage.warning('已排除 '+(selected.value.length-eligible.length)+' 条存在退款记录、支付异常或非已付款状态的订单，须逐单核实后处理')
  selected.value=eligible
  if(!selected.value.length||selected.value.length>20){ElMessage.warning('请选择1至20条可批量发货的已打包任务');return}
  batchSeq++
  batchRows.value=selected.value.map(r=>({orderNo:r.orderNo,carrierCode:'',trackingNo:''}));batchResults.value=[];batchVisible.value=true
}
async function batchShip(){
  if(busy.value)return
  const n=++batchSeq,rows=batchRows.value.map(r=>({...r}))
  beginBusy(-n)
  try{
    if(rows.some(r=>!r.carrierCode||!r.trackingNo.trim()))throw new Error('请填写每个订单的物流信息')
    await ElMessageBox.confirm('逐单独立确认，可能部分成功；请按逐单结果核实。','批量发货')
    if(n!==batchSeq||!batchVisible.value){ElMessage.warning('批量弹窗已关闭或重开，已中止批量发货');return}
    const {data}=await http.post<ApiResponse<BatchResult[]>>(base+'/batch-ship',rows);if(data.code!=='SUCCESS')throw new Error(data.message)
    if(n===batchSeq&&batchVisible.value)batchResults.value=data.data
    await load()
  }catch(e){if(e!=='cancel'&&e!=='close'&&n===batchSeq)ElMessage.error(getErrorMessage(e))}
  finally{endBusy(-n)}
}
async function loadLogisticsWaybill(orderNo:string,n=detailSeq){
  try{
    const {data}=await http.get<ApiResponse<{items:WaybillRow[]}>>('/v1/admin/logistics/waybills',{params:{orderNo,page:1,pageSize:1}})
    if(data.code!=='SUCCESS')throw new Error(data.message)
    if(!isCurrent(n,orderNo))return
    const row=data.data.items[0]
    logisticsWaybillId.value=row&&row.orderNo===orderNo?row.id:null
  }catch(e){/* waybill id is best-effort; label attempts already cover KUAIDI100 waybills */}
}
async function detectCarrier(){
  const orderNo=detail.value?.order.orderNo
  if(!orderNo||carrier.value||!tracking.value||tracking.value.trim().length<5||detail.value?.order.taskStatus==='SHIPPED')return
  const n=detailSeq,trackingNo=tracking.value.trim()
  detectNote.value=''
  try{
    const {data}=await http.get<ApiResponse<CarrierCandidate[]>>('/v1/admin/logistics/kuaidi100/detect',{params:{trackingNo}})
    if(data.code!=='SUCCESS')throw new Error(data.message)
    if(!isCurrent(n,orderNo)||tracking.value.trim()!==trackingNo||carrier.value)return
    const first=data.data?.[0]
    if(first){carrier.value=first.carrierCode;detectNote.value=`由快递100猜测：${first.carrierName||first.kuaidi100Code}，请核对后确认`}
  }catch(e){if(isCurrent(n,orderNo))ElMessage.warning('单号识别失败：'+getErrorMessage(e))}
}
const kuaidi100Base='/v1/admin/logistics/kuaidi100'
// 运单级操作上下文：序号+订单号+运单ID，返回后逐项复核
function waybillContext(){
  const orderNo=detail.value?.order.orderNo,id=waybillId.value
  if(!orderNo||!id||busy.value)return null
  return {n:detailSeq,orderNo,id}
}
function waybillCurrent(ctx:{n:number;orderNo:string;id:number}){
  return isCurrent(ctx.n,ctx.orderNo)&&waybillId.value===ctx.id
}
async function loadEta(){
  const ctx=waybillContext();if(!ctx)return;beginBusy(ctx.n)
  try{const {data}=await http.get<ApiResponse<EtaView>>(kuaidi100Base+'/waybills/'+ctx.id+'/eta');if(data.code!=='SUCCESS')throw new Error(data.message);if(waybillCurrent(ctx))etaInfo.value=data.data}
  catch(e){if(waybillCurrent(ctx))ElMessage.error(getErrorMessage(e))}finally{endBusy(ctx.n)}
}
async function loadMapTrack(){
  const ctx=waybillContext();if(!ctx)return;beginBusy(ctx.n)
  try{const {data}=await http.get<ApiResponse<MapTrackView>>(kuaidi100Base+'/waybills/'+ctx.id+'/map-track');if(data.code!=='SUCCESS')throw new Error(data.message);if(waybillCurrent(ctx))mapTrackInfo.value=data.data}
  catch(e){if(waybillCurrent(ctx))ElMessage.error(getErrorMessage(e))}finally{endBusy(ctx.n)}
}
async function loadAttachments(){
  const ctx=waybillContext();if(!ctx)return;const token=++attachmentSeq;beginBusy(ctx.n)
  // V6-17: SF attachments prepare asynchronously after the first query.
  // Poll a bounded number of times (max ~40s total), stopping as soon as
  // the dialog closes or switches order/waybill (token + waybillCurrent).
  try{
    let retryAfterSeconds=10
    for(let attempt=0;attempt<=3;attempt++){
      if(attempt>0){
        await new Promise(resolve=>setTimeout(resolve,retryAfterSeconds*1000))
        if(token!==attachmentSeq||!waybillCurrent(ctx))return
      }
      const {data}=await http.get<ApiResponse<AttachmentResult>>(kuaidi100Base+'/waybills/'+ctx.id+'/attachments')
      if(data.code!=='SUCCESS')throw new Error(data.message)
      if(token!==attachmentSeq||!waybillCurrent(ctx))return
      const files=data.data?.files||[]
      if(files.length||!data.data?.preparing){
        attachmentFiles.value=files
        if(!files.length)ElMessage.info('暂无回单附件')
        return
      }
      retryAfterSeconds=Math.min(15,Math.max(1,data.data.retryAfterSeconds||10))
      if(attempt===0)ElMessage.info('顺丰回单准备中，稍后自动重试')
    }
    if(token===attachmentSeq&&waybillCurrent(ctx))ElMessage.info('回单仍在准备中，请稍后再查')
  }catch(e){if(token===attachmentSeq&&waybillCurrent(ctx))ElMessage.error(getErrorMessage(e))}finally{endBusy(ctx.n)}
}
async function loadIntercepts(n=detailSeq,orderNo=detailOrderNo.value??''){
  const id=waybillId.value
  if(!id||!orderNo)return
  try{const {data}=await http.get<ApiResponse<InterceptView[]>>(kuaidi100Base+'/waybills/'+id+'/intercepts');if(data.code!=='SUCCESS')throw new Error(data.message);if(isCurrent(n,orderNo)&&waybillId.value===id)interceptList.value=(data.data||[]).filter(x=>x.waybillId===id&&x.orderNo===orderNo)}
  catch(e){if(isCurrent(n,orderNo))ElMessage.error(getErrorMessage(e))}
}
async function submitIntercept(){
  const ctx=waybillContext();if(!ctx)return;beginBusy(ctx.n)
  try{
    const payload:{interceptType:string;reason:string|null;newRecipientName:string|null;newRecipientMobile:string|null;newRecipientAddress:string|null;newRecipientCompany:string|null}={interceptType:interceptType.value,reason:interceptReason.value||null,newRecipientName:null,newRecipientMobile:null,newRecipientAddress:null,newRecipientCompany:null}
    if(interceptType.value==='MODIFY_ADDR'){payload.newRecipientName=newRecName.value;payload.newRecipientMobile=newRecMobile.value;payload.newRecipientAddress=newRecAddr.value}
    const {data}=await http.post<ApiResponse<InterceptView>>(kuaidi100Base+'/waybills/'+ctx.id+'/intercept',payload);if(data.code!=='SUCCESS')throw new Error(data.message)
    if(data.data.waybillId!==ctx.id||data.data.orderNo!==ctx.orderNo)throw new Error('拦截结果与所选订单不一致，请刷新核实')
    if(!waybillCurrent(ctx))return
    ElMessage.success('拦截申请已受理，最终结果以快递公司回调为准');await loadIntercepts(ctx.n,ctx.orderNo)
  }catch(e){if(waybillCurrent(ctx))ElMessage.error(getErrorMessage(e))}finally{endBusy(ctx.n)}
}
async function refreshInterceptStatus(){
  const ctx=waybillContext();if(!ctx)return;beginBusy(ctx.n)
  try{const {data}=await http.get<ApiResponse<InterceptView>>(kuaidi100Base+'/waybills/'+ctx.id+'/intercept-status');if(data.code!=='SUCCESS')throw new Error(data.message);if(!waybillCurrent(ctx))return;await loadIntercepts(ctx.n,ctx.orderNo);if(waybillCurrent(ctx))ElMessage.success('拦截状态：'+data.data.status)}
  catch(e){if(waybillCurrent(ctx))ElMessage.error(getErrorMessage(e))}finally{endBusy(ctx.n)}
}
async function cancelIntercept(){
  const ctx=waybillContext();if(!ctx)return;beginBusy(ctx.n)
  const note=interceptReason.value||'取消拦截'
  try{const {data}=await http.post<ApiResponse<InterceptView>>(kuaidi100Base+'/waybills/'+ctx.id+'/intercept-cancel',{note});if(data.code!=='SUCCESS')throw new Error(data.message);if(!waybillCurrent(ctx))return;ElMessage.success('拦截已取消');await loadIntercepts(ctx.n,ctx.orderNo)}
  catch(e){if(waybillCurrent(ctx))ElMessage.error(getErrorMessage(e))}finally{endBusy(ctx.n)}
}
async function printPackingList(){
  const ctx=waybillContext();if(!ctx)return;beginBusy(ctx.n)
  try{const {data}=await http.post<ApiResponse<PrintJobView>>(kuaidi100Base+'/waybills/'+ctx.id+'/print-packing-list');if(data.code!=='SUCCESS')throw new Error(data.message);if(!waybillCurrent(ctx))return;ElMessage.success('发货单已提交打印');await loadPrintJobs(ctx.n,ctx.orderNo)}
  catch(e){if(waybillCurrent(ctx))ElMessage.error(getErrorMessage(e))}finally{endBusy(ctx.n)}
}
async function loadPrintJobs(n=detailSeq,orderNo=detailOrderNo.value??''){
  const id=waybillId.value
  if(!id||!orderNo)return
  try{const {data}=await http.get<ApiResponse<PrintJobView[]>>(kuaidi100Base+'/waybills/'+id+'/print-jobs');if(data.code!=='SUCCESS')throw new Error(data.message);if(isCurrent(n,orderNo)&&waybillId.value===id)printJobList.value=(data.data||[]).filter(x=>x.waybillId===id&&x.orderNo===orderNo)}
  catch(e){/* print jobs are best-effort */}
}
async function loadQuote(){
  const orderNo=detail.value?.order.orderNo;if(!orderNo||busy.value)return
  const n=detailSeq;beginBusy(n)
  try{const {data}=await http.post<ApiResponse<QuoteRow[]>>(kuaidi100Base+'/quote',{orderNo});if(data.code!=='SUCCESS')throw new Error(data.message);if(isCurrent(n,orderNo))quoteRows.value=data.data||[]}
  catch(e){if(isCurrent(n,orderNo))ElMessage.error(getErrorMessage(e))}finally{endBusy(n)}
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
      <el-table-column prop="orderNo" label="订单号" min-width="200"/><el-table-column prop="warehouseName" label="仓库" min-width="120"/><el-table-column label="订单状态" min-width="130"><template #default="{row}">{{orderLabel(row.orderStatus)}}</template></el-table-column>
      <el-table-column label="发货任务" width="120"><template #default="{row}">{{labels[row.taskStatus||'WAITING']}}</template></el-table-column><el-table-column label="异常提示" min-width="190"><template #default="{row}">{{row.reviewReason||(row.hasRefund?'存在退款记录，须核实':'—')}}</template></el-table-column><el-table-column prop="trackingNo" label="物流单号" min-width="160"/><el-table-column prop="shippedAt" label="发货时间" min-width="170"/>
      <el-table-column label="操作" width="95"><template #default="{row}"><el-button link type="primary" @click="open(row.orderNo)">详情</el-button></template></el-table-column>
    </el-table>
    <el-pagination v-model:current-page="page" :page-size="20" :total="total" layout="total,prev,pager,next" @current-change="load"/>
    <el-dialog v-model="visible" title="发货任务详情" width="min(1000px,96vw)" @closed="closeDetail">
      <template v-if="detail">
        <el-descriptions :column="2" border><el-descriptions-item label="订单">{{detail.order.orderNo}}</el-descriptions-item><el-descriptions-item label="原仓库">{{detail.order.warehouseName}}</el-descriptions-item><el-descriptions-item label="任务状态">{{labels[detail.order.taskStatus||'WAITING']}}</el-descriptions-item><el-descriptions-item label="订单状态">{{orderLabel(detail.order.orderStatus)}}</el-descriptions-item></el-descriptions>
        <el-alert v-if="detail.order.reviewReason||detail.fulfillmentBlockReason" :title="detail.order.reviewReason||detail.fulfillmentBlockReason||''" type="error" :closable="false"/>
        <h3>收货信息</h3><el-button v-if="auth.hasPermission('ORDER_READ')&&auth.hasPermission('ORDER_ADDRESS_READ')&&!address" @click="reveal">查看历史地址（审计）</el-button><div v-if="address">{{address.recipientName}} {{address.phone}} {{address.province}}{{address.city}}{{address.district}}{{address.detailAddress}}</div>
        <h3>拣货核对</h3><el-table :data="detail.items"><el-table-column prop="productName" label="商品" min-width="130"/><el-table-column prop="styleCode" label="款号"/><el-table-column prop="skuCode" label="SKU"/><el-table-column prop="specification" label="规格快照" min-width="180"/><el-table-column prop="quantity" label="应拣数量"/><el-table-column v-if="detail.order.taskStatus==='PICKING'" label="实际核对数量" width="175"><template #default="{row}"><el-input-number v-model="checks[row.itemId]" :min="0" :max="999" :precision="0"/></template></el-table-column></el-table>
        <el-button v-if="(!detail.order.taskStatus||detail.order.taskStatus==='CANCELLED')&&auth.hasPermission('SHIPPING_PREPARE')" :loading="busy" type="primary"  :disabled="!!detail.fulfillmentBlockReason" @click="action('create')">生成拣货任务</el-button>
        <el-button v-if="detail.order.taskStatus==='PICKING'&&auth.hasPermission('SHIPPING_PREPARE')" :loading="busy" type="primary"  :disabled="!!detail.fulfillmentBlockReason" @click="action('pack')">确认核对并打包</el-button>
        <el-button v-if="['PICKING','PACKED'].includes(detail.order.taskStatus||'')&&auth.hasPermission('SHIPPING_PREPARE')" :loading="busy" @click="action('cancel')">取消任务</el-button>
        <template v-if="detail.order.taskStatus==='PACKED'||detail.order.taskStatus==='SHIPPED'"><h3>物流信息</h3><div v-for="attempt in labelAttempts" :key="attempt.id" style="display:flex;align-items:center;gap:8px;flex-wrap:wrap;margin:6px 0"><el-tag :type="attempt.status==='SUCCESS'?'success':attempt.status==='FAILED'?'danger':'warning'">{{attempt.carrierCode}} / {{attempt.status}}</el-tag><el-tag v-if="attempt.printStatus" type="info">打印：{{attempt.printStatus}}</el-tag><span v-if="attempt.providerMessage" style="color:#909399;font-size:12px">{{attempt.providerMessage}}</span><el-link v-if="attempt.labelUrl" :href="attempt.labelUrl" target="_blank" rel="noopener" type="primary">打开面单</el-link><el-button v-if="detail.order.taskStatus==='PACKED'&&auth.hasPermission('LOGISTICS_LABEL_PRINT')&&attempt.status==='SUCCESS'&&attempt.waybillId&&attempt.printType==='NON'&&!attempt.supportsLabelTemplate&&attempt.printStatus!=='SUCCESS'" link type="warning" :disabled="!!detail.fulfillmentBlockReason" :loading="busy" @click="confirmProviderPrint(attempt)">确认网点打印已处理</el-button><el-button v-if="detail.order.taskStatus==='PACKED'&&auth.hasPermission('LOGISTICS_LABEL_PRINT')&&attempt.status==='SUCCESS'&&attempt.waybillId&&['IMAGE','HTML'].includes(attempt.printType||'')&&attempt.labelUrl&&attempt.printStatus!=='SUCCESS'" link type="success" :disabled="!!detail.fulfillmentBlockReason" :loading="busy" @click="confirmLocalPrint(attempt)">确认本地打印完成</el-button><el-button v-if="detail.order.taskStatus==='PACKED'&&auth.hasPermission('LOGISTICS_LABEL_PRINT')&&attempt.status==='SUCCESS'&&attempt.waybillId&&['IMAGE','CLOUD','ORDERFIRST'].includes(attempt.printType||'')&&!['PENDING','UNKNOWN'].includes(attempt.printStatus||'')" link type="primary" :disabled="!!detail.fulfillmentBlockReason" :loading="busy" @click="reprintLabel(attempt)">快递100复打</el-button><el-button v-if="detail.order.taskStatus==='PACKED'&&auth.hasPermission('LOGISTICS_LABEL_PRINT')&&attempt.status==='SUCCESS'&&attempt.waybillId&&attempt.printStatus==='UNKNOWN'" link type="warning" :disabled="!!detail.fulfillmentBlockReason" :loading="busy" @click="openPrintReconcile(attempt)">核实打印结果</el-button><el-button v-if="detail.order.taskStatus==='PACKED'&&auth.hasPermission('LOGISTICS_LABEL_CREATE')&&(attempt.status==='PENDING'||attempt.status==='UNKNOWN'||(attempt.status==='SUCCESS'&&!attempt.labelUrl))" link type="primary" :loading="busy" @click="reconcileLabel(attempt)">核对/刷新面单</el-button></div><el-form inline><el-form-item label="物流公司"><el-select v-model="carrier" :disabled="detail.order.taskStatus==='SHIPPED'" clearable placeholder="留空按仓库优先级自动选择" style="width:220px"><el-option v-for="(name,code) in carriers" :key="code" :label="name" :value="code"/></el-select></el-form-item><el-form-item label="物流单号"><el-input v-model="tracking" maxlength="64" :disabled="detail.order.taskStatus==='SHIPPED'" @blur="detectCarrier"/></el-form-item><span v-if="detectNote" style="color:#909399;font-size:12px">{{detectNote}}</span></el-form><div v-if="labelUrl" style="margin:8px 0"><el-link type="primary" :href="labelUrl" target="_blank" rel="noopener">打开快递100电子面单</el-link><span style="margin-left:8px;color:#909399">请核对收寄件信息和纸质面单</span></div><el-button v-if="detail.order.taskStatus==='PACKED'&&auth.hasPermission('LOGISTICS_LABEL_CREATE')&&!tracking" type="success" :loading="busy" :disabled="!!detail.fulfillmentBlockReason" @click="createKuaidi100Label">申请快递100电子面单</el-button><el-alert v-if="labelOrderUnresolved" type="warning" :closable="false" title="快递100电子面单申请仍在处理中或结果未知，请先核对/刷新申请结果；不得直接改用其他运单发货，避免重复下单。"/><el-alert v-else-if="!labelPrintReady" type="warning" :closable="false" title="电子面单尚未打印确认：IMAGE/HTML请打开面单完成本地打印后确认；CLOUD等待打印回调；ORDERFIRST先提交复打并等待回调；网点打印型快递请确认网点已处理纸质面单。"/><el-button v-if="detail.order.taskStatus==='PACKED'&&auth.hasPermission('SHIPPING_CONFIRM')" type="primary" :loading="busy" :disabled="!!detail.fulfillmentBlockReason||!carrier||!tracking||!labelPrintReady" @click="action('ship')">确认发货</el-button><el-button v-if="detail.order.taskStatus==='SHIPPED'&&auth.hasPermission('LOGISTICS_SYNC')" :loading="busy" @click="syncTrack">同步物流轨迹</el-button>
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
    <el-dialog v-model="printReconcileDialog" title="人工核实打印结果" width="min(620px,95vw)">
      <el-alert type="warning" :closable="false" title="仅在已实际检查快递100打印记录、打印机与纸质面单后使用。核实不会自动重打或重新申请面单；确认未打印后如需补打，请再点复打。"/>
      <el-form label-width="110px" style="margin-top:14px">
        <el-form-item label="核实结论"><el-select v-model="printReconcileForm.decision" style="width:260px"><el-option label="确认未打印" value="CONFIRMED_NOT_PRINTED"/><el-option label="确认已打印" value="CONFIRMED_PRINTED"/></el-select></el-form-item>
        <el-form-item label="外部凭证"><el-input v-model="printReconcileForm.evidenceReference" maxlength="128" placeholder="如快递100打印记录编号（至少6位）"/></el-form-item>
        <el-form-item label="核实说明"><el-input v-model="printReconcileForm.note" type="textarea" maxlength="255" show-word-limit placeholder="如：已查打印记录无输出、打印机旁无该面单（至少8字）"/></el-form-item>
      </el-form>
      <template #footer><el-button @click="printReconcileDialog=false">取消</el-button><el-button type="primary" :loading="busy" @click="submitPrintReconcile">确认记录</el-button></template>
    </el-dialog>
    <el-dialog v-model="batchVisible" title="批量确认发货（逐单执行）" width="min(900px,96vw)" @closed="batchSeq++;batchRows=[];batchResults=[]"><el-table :data="batchRows"><el-table-column prop="orderNo" label="订单号" min-width="200"/><el-table-column label="物流公司" min-width="160"><template #default="{row}"><el-select v-model="row.carrierCode" :disabled="!!batchResults.length"><el-option v-for="(name,code) in carriers" :key="code" :label="name" :value="code"/></el-select></template></el-table-column><el-table-column label="物流单号" min-width="200"><template #default="{row}"><el-input v-model="row.trackingNo" :disabled="!!batchResults.length" maxlength="64"/></template></el-table-column></el-table><el-table v-if="batchResults.length" :data="batchResults"><el-table-column prop="orderNo" label="订单号"/><el-table-column label="结果"><template #default="{row}">{{row.success?'已发货':'失败，需核实'}}</template></el-table-column><el-table-column prop="code" label="结果代码"/></el-table><template #footer><el-button v-if="!batchResults.length" type="primary" :loading="busy" @click="batchShip">确认全部</el-button></template></el-dialog>
  </el-card>
</template>
