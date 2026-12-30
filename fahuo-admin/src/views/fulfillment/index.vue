<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { newRequestKey } from '../../utils/requestKey'
import { ElMessage, ElMessageBox } from 'element-plus'
import { http } from '../../api/http'
import type { ApiResponse } from '../../api/types'
import { getErrorMessage } from '../../api/error'
import { useAuthStore } from '../../stores/auth'
import { orderOperable, orderStateLabel } from '../../utils/refundGate'

const auth=useAuthStore(),base='/v1/admin/fulfillments'
interface Warehouse {id:number;code:string;name:string;status:number;isDefault:boolean}
interface TaskRow {
  fulfillmentId:number;orderId:number;orderNo:string;warehouseId:number;warehouseName:string
  orderStatus:string;paymentStatus:string;orderFulfillmentStatus:string;status:string;fulfillmentBlocked?:boolean
  itemCount:number;totalQuantity:number;packageCount:number;packedPackageCount:number;createdAt:string;startedAt:string|null;packedAt:string|null
}
interface TaskItem {orderItemId:number;productName:string;styleCode:string;skuCode:string;specification:string;quantity:number}
interface Event {actorType:string;operatorId:number|null;action:string;note:string|null;createdAt:string}
interface Address {recipientName:string;phone:string;province:string;city:string;district:string;detailAddress:string}
interface Detail {task:TaskRow;items:TaskItem[];events:Event[]}
interface Page {items:TaskRow[];total:number;page:number;pageSize:number}
interface PackageItem {packageId:number;orderItemId:number;productName:string;styleCode:string;skuCode:string;specification:string;quantity:number}
interface PackageAllocation {
  orderItemId:number;productName:string;styleCode:string;skuCode:string;specification:string
  allocatedQuantity:number;assignedQuantity:number;packedQuantity:number;remainingQuantity:number
}
interface PackageRow {
  packageId:number;packageNo:string;status:string;weightKg:number|null
  createdAt:string;packedAt:string|null;cancelledAt:string|null
  itemCount:number;totalQuantity:number;items:PackageItem[]
}
interface PackageWorkspace {allocations:PackageAllocation[];packages:PackageRow[]}
interface PackageItemCommand {orderItemId:number;quantity:number}
interface PackageCommand {items:PackageItemCommand[];weightKg:number|null}
interface CreatePackageCommand extends PackageCommand {requestKey:string}
interface Carrier {carrierCode:string;carrierName:string;supportsCancel:boolean;supportsLabelTemplate:boolean}
interface Waybill {
  waybillId:number;fulfillmentId:number;packageId:number;packageNo:string;orderNo:string
  carrierCode:string;trackingNo:string;status:string;labelUrl:string|null;labelOrderStatus:string
  printStatus:string|null;cancelStatus:string|null;providerTaskId:string|null
  providerErrorCode:string|null;providerErrorMessage:string|null;labelCreatedAt:string
  shippedAt:string|null;cancelledAt:string|null;labelOrderId:number;requestStatus:string
  syncStatus:string|null;trackJson:string|null;trackAt:string|null;subscriptionStatus:string|null
}
interface LabelAttempt {
  labelOrderId:number;carrierCode:string;status:string;trackingNo:string|null;labelUrl:string|null
  providerCode:string|null;providerMessage:string|null;printType:string|null;createdAt:string;waybillId:number|null
}

const rows=ref<TaskRow[]>([]),warehouses=ref<Warehouse[]>([]),total=ref(0),page=ref(1)
const state=ref('WAITING'),orderNo=ref(''),warehouseId=ref<number>()
const loading=ref(false),busy=ref(false),visible=ref(false)
const detail=ref<Detail|null>(null),workspace=ref<PackageWorkspace|null>(null)
const address=ref<Address|null>(null)
const packageEditorVisible=ref(false),packageSaving=ref(false),packageRequestKey=ref('')
const editingPackageId=ref<number|null>(null),packageQuantities=ref<Record<number,number|undefined>>({})
const packageWeight=ref<number|undefined>(undefined)
const waybillVisible=ref(false),waybillBusy=ref(false),activeParcel=ref<PackageRow|null>(null)
const carriers=ref<Carrier[]>([]),waybills=ref<Waybill[]>([]),labelAttempts=ref<LabelAttempt[]>([])
const selectedCarrier=ref(''),labelWeight=ref<number|undefined>(undefined),labelCargo=ref('服装'),labelRemark=ref('')
const labelRequestKey=ref('')
type ResolutionIssue='CANCEL'|'PRINT'
const resolutionVisible=ref(false),resolutionBusy=ref(false)
const resolutionIssue=ref<ResolutionIssue>('CANCEL')
const resolutionDecision=ref('CONFIRMED_CANCELLED')
const resolutionWaybill=ref<Waybill|null>(null)
const resolutionEvidence=ref(''),resolutionNote=ref('')
let requestSeq=0,detailSeq=0,waybillSeq=0,packageSeq=0,resolutionSeq=0
let busyOwner=0,waybillBusyOwner=0,packageSavingOwner=0,resolutionBusyOwner=0
const detailId=ref<number|null>(null)
// 弹窗异步守卫：序号+履约任务ID+可见状态都匹配才写入界面
function isCurrent(seq:number,id:number){return seq===detailSeq&&visible.value&&detailId.value===id}
function beginBusy(seq:number){busy.value=true;busyOwner=seq}
function endBusy(seq:number){if(busyOwner===seq){busy.value=false;busyOwner=0}}
function beginWaybillBusy(seq:number){waybillBusy.value=true;waybillBusyOwner=seq}
function endWaybillBusy(seq:number){if(waybillBusyOwner===seq){waybillBusy.value=false;waybillBusyOwner=0}}
function resetWaybillState(){
  activeParcel.value=null;waybills.value=[];labelAttempts.value=[]
  selectedCarrier.value='';labelWeight.value=undefined;labelCargo.value='服装';labelRemark.value='';labelRequestKey.value=''
}
function closeDetail(){
  detailSeq++;waybillSeq++;packageSeq++;resolutionSeq++
  detailId.value=null;detail.value=null;workspace.value=null;address.value=null
  waybillVisible.value=false;packageEditorVisible.value=false;resolutionVisible.value=false
  resolutionWaybill.value=null;resetWaybillState()
}
function closeWaybill(){waybillSeq++;resolutionSeq++;resolutionVisible.value=false;resolutionWaybill.value=null;resetWaybillState()}

const statusLabels:Record<string,string>={
  WAITING:'待拣货',PICKING:'拣货中',PACKED:'全部包裹已打包',CANCELLED:'已取消',
  DRAFT:'待打包',PAID:'已付款',UNFULFILLED:'待发货',PARTIALLY_SHIPPED:'部分发货',
  SHIPPED:'已发货',SIGNED:'已签收',
  AUTO_CREATE:'系统自动生成',START_PICKING:'开始拣货',PACK:'仓库任务完成打包',
  PACKAGE_CREATE:'创建包裹',PACKAGE_UPDATE:'修改包裹',PACKAGE_PACK:'完成包裹打包',PACKAGE_CANCEL:'取消包裹'
}
const eventLabel=(action:string)=>statusLabels[action]||action
const orderLabel=(status:string)=>orderStateLabel(status)
const packageStatusLabel=(status:string)=>status==='PACKED'?'已打包':formatStatus(status)
function formatTrackSummary(raw:string|null){
  if(!raw)return '暂无轨迹'
  try{
    const items=JSON.parse(raw) as Array<{time?:number;description?:string}>
    const latest=items?.[0]
    if(!latest)return '暂无轨迹'
    const time=typeof latest.time==='number'?new Date(latest.time*1000).toLocaleString():''
    return [time,latest.description??''].filter(Boolean).join(' ')
  }catch{return '轨迹数据格式异常'}
}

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

async function open(id:number,preserveSubDialogs=false){
  const seq=++detailSeq;visible.value=true;detailId.value=id;detail.value=null;workspace.value=null;address.value=null
  if(!preserveSubDialogs){
    waybillSeq++;packageSeq++;resolutionSeq++
    waybillVisible.value=false;packageEditorVisible.value=false;resolutionVisible.value=false
    resolutionWaybill.value=null;resetWaybillState()
  }
  try{
    const [detailResponse,packageResponse]=await Promise.all([
      http.get<ApiResponse<Detail>>(base+'/'+id),
      http.get<ApiResponse<PackageWorkspace>>(base+'/'+id+'/packages')
    ])
    if(detailResponse.data.code!=='SUCCESS')throw new Error(detailResponse.data.message)
    if(packageResponse.data.code!=='SUCCESS')throw new Error(packageResponse.data.message)
    if(!isCurrent(seq,id))return
    if(detailResponse.data.data.task.fulfillmentId!==id)throw new Error('履约详情与所选任务不一致，已停止载入')
    detail.value=detailResponse.data.data
    workspace.value=packageResponse.data.data
    // 保留子弹窗刷新时，同步当前包裹快照（仍属同一任务）
    if(preserveSubDialogs&&activeParcel.value){
      activeParcel.value=workspace.value.packages.find(x=>x.packageId===activeParcel.value?.packageId)??activeParcel.value
    }
  }catch(e){if(isCurrent(seq,id))ElMessage.error(getErrorMessage(e))}
}
async function revealAddress(){
  const task=detail.value?.task;if(!task||busy.value)return
  const seq=detailSeq,id=task.fulfillmentId;beginBusy(seq)
  try{
    const {data}=await http.get<ApiResponse<Address>>('/v1/admin/orders/'+encodeURIComponent(task.orderNo)+'/address')
    if(data.code!=='SUCCESS')throw new Error(data.message)
    if(isCurrent(seq,id))address.value=data.data
  }catch(e){if(isCurrent(seq,id))ElMessage.error(getErrorMessage(e))}
  finally{endBusy(seq)}
}
async function startPicking(){
  const task=detail.value?.task;if(!task||busy.value)return
  const seq=detailSeq,id=task.fulfillmentId;beginBusy(seq)
  try{
    const {data}=await http.post<ApiResponse<TaskRow>>(base+'/'+id+'/start')
    if(data.code!=='SUCCESS')throw new Error(data.message)
    if(data.data.fulfillmentId!==id)throw new Error('操作结果与所选任务不一致，请刷新核实')
    if(!isCurrent(seq,id))return
    ElMessage.success('已开始拣货')
    await refreshCurrent(id,seq)
  }catch(e){if(isCurrent(seq,id))ElMessage.error(getErrorMessage(e))}
  finally{endBusy(seq)}
}
function openPackageEditor(parcel?:PackageRow){
  const current=workspace.value;if(!current||!detail.value)return
  if(parcel&&!current.packages.some(x=>x.packageId===parcel.packageId)){ElMessage.warning('包裹不属于当前任务，已停止打开');return}
  packageSeq++
  editingPackageId.value=parcel?.packageId??null
  packageRequestKey.value=parcel? '' : newRequestKey().replaceAll('-','')
  packageWeight.value=parcel?.weightKg??undefined
  const values:Record<number,number|undefined>={}
  for(const allocation of current.allocations)values[allocation.orderItemId]=0
  if(parcel)for(const item of parcel.items)values[item.orderItemId]=item.quantity
  packageQuantities.value=values
  packageEditorVisible.value=true
}
function refreshCreateRequestKey(){
  if(editingPackageId.value===null)packageRequestKey.value=newRequestKey().replaceAll('-','')
}
function maxPackageQuantity(orderItemId:number):number{
  const allocation=workspace.value?.allocations.find(x=>x.orderItemId===orderItemId)
  if(!allocation)return 0
  const current=workspace.value?.packages.find(x=>x.packageId===editingPackageId.value)
  const currentQty=current?.items.find(x=>x.orderItemId===orderItemId)?.quantity??0
  return allocation.remainingQuantity+currentQty
}
async function savePackage(){
  const task=detail.value?.task;if(!task||busy.value||packageSaving.value)return
  const seq=detailSeq,id=task.fulfillmentId,pSeq=packageSeq,editingId=editingPackageId.value
  if(editingId!==null&&!workspace.value?.packages.some(x=>x.packageId===editingId)){ElMessage.warning('包裹不属于当前任务，已停止保存');return}
  const items:PackageItemCommand[]=Object.entries(packageQuantities.value)
    .filter(([,quantity])=>quantity!==undefined&&quantity>0)
    .map(([itemId,quantity])=>({orderItemId:Number(itemId),quantity:quantity as number}))
  if(items.length===0){ElMessage.error('请至少为一个商品填写数量');return}
  const command:PackageCommand={items,weightKg:packageWeight.value??null}
  const createCommand:CreatePackageCommand={...command,requestKey:packageRequestKey.value}
  const current=()=>isCurrent(seq,id)&&pSeq===packageSeq&&packageEditorVisible.value
  packageSaving.value=true;packageSavingOwner=pSeq
  try{
    const response=editingId===null
      ?await http.post<ApiResponse<PackageWorkspace>>(base+'/'+id+'/packages',createCommand)
      :await http.put<ApiResponse<PackageWorkspace>>(base+'/'+id+'/packages/'+editingId,command)
    if(response.data.code!=='SUCCESS')throw new Error(response.data.message)
    if(!current())return
    workspace.value=response.data.data
    packageEditorVisible.value=false
    ElMessage.success(editingId===null?'包裹草稿已创建':'包裹草稿已保存')
    await refreshCurrent(id,seq)
  }catch(e){if(current())ElMessage.error(getErrorMessage(e))}
  finally{if(packageSavingOwner===pSeq)packageSaving.value=false}
}
async function packPackage(parcel:PackageRow){
  const task=detail.value?.task;if(!task||busy.value)return
  if(!workspace.value?.packages.some(x=>x.packageId===parcel.packageId)){ElMessage.warning('包裹不属于当前任务，已停止操作');return}
  const seq=detailSeq,id=task.fulfillmentId,packageId=parcel.packageId
  try{await ElMessageBox.confirm('确认本包裹商品和数量已完成实物复核，并已封装？','完成包裹打包')}catch{return}
  if(!isCurrent(seq,id)){ElMessage.warning('任务已切换，已中止打包');return}
  beginBusy(seq)
  try{
    const {data}=await http.post<ApiResponse<PackageWorkspace>>(base+'/'+id+'/packages/'+packageId+'/pack')
    if(data.code!=='SUCCESS')throw new Error(data.message)
    if(!isCurrent(seq,id))return
    workspace.value=data.data
    ElMessage.success('包裹已完成打包')
    await refreshCurrent(id,seq)
  }catch(e){if(isCurrent(seq,id))ElMessage.error(getErrorMessage(e))}
  finally{endBusy(seq)}
}
async function cancelPackage(parcel:PackageRow){
  const task=detail.value?.task;if(!task||busy.value)return
  if(!workspace.value?.packages.some(x=>x.packageId===parcel.packageId)){ElMessage.warning('包裹不属于当前任务，已停止操作');return}
  const seq=detailSeq,id=task.fulfillmentId,packageId=parcel.packageId
  try{await ElMessageBox.confirm('取消后，该包裹占用的商品数量会释放，可重新分配到其他包裹。','取消包裹草稿')}catch{return}
  if(!isCurrent(seq,id)){ElMessage.warning('任务已切换，已中止取消');return}
  beginBusy(seq)
  try{
    const {data}=await http.post<ApiResponse<PackageWorkspace>>(base+'/'+id+'/packages/'+packageId+'/cancel')
    if(data.code!=='SUCCESS')throw new Error(data.message)
    if(!isCurrent(seq,id))return
    workspace.value=data.data
    ElMessage.success('包裹草稿已取消')
    await refreshCurrent(id,seq)
  }catch(e){if(isCurrent(seq,id))ElMessage.error(getErrorMessage(e))}
  finally{endBusy(seq)}
}
// 面单弹窗上下文：详情序号+任务ID+包裹ID+面单弹窗序号
interface WaybillCtx{seq:number;id:number;packageId:number;wSeq:number}
function waybillCtx(parcelId?:number):WaybillCtx|null{
  const task=detail.value?.task,parcel=activeParcel.value
  if(!task||!parcel||!waybillVisible.value)return null
  if(parcelId!==undefined&&parcel.packageId!==parcelId)return null
  if(!workspace.value?.packages.some(x=>x.packageId===parcel.packageId))return null
  return {seq:detailSeq,id:task.fulfillmentId,packageId:parcel.packageId,wSeq:waybillSeq}
}
function waybillCurrent(ctx:WaybillCtx){
  return isCurrent(ctx.seq,ctx.id)&&ctx.wSeq===waybillSeq&&waybillVisible.value&&activeParcel.value?.packageId===ctx.packageId
}
function waybillRowCtx(row:Waybill):WaybillCtx|null{
  if(row.packageId!==activeParcel.value?.packageId||row.fulfillmentId!==detail.value?.task.fulfillmentId)return null
  if(!waybills.value.some(x=>x.waybillId===row.waybillId))return null
  return waybillCtx(row.packageId)
}
async function openWaybillManager(parcel:PackageRow){
  const task=detail.value?.task;if(!task)return
  if(!workspace.value?.packages.some(x=>x.packageId===parcel.packageId)){ElMessage.warning('包裹不属于当前任务，已停止打开');return}
  waybillSeq++
  activeParcel.value=parcel
  waybills.value=[];labelAttempts.value=[]
  selectedCarrier.value=''
  labelWeight.value=parcel.weightKg??undefined
  labelCargo.value='服装'
  labelRemark.value=''
  labelRequestKey.value=newRequestKey().replaceAll('-','')
  waybillVisible.value=true
  const ctx=waybillCtx(parcel.packageId)
  if(!carriers.value.length){
    try{
      const {data}=await http.get<ApiResponse<Carrier[]>>('/v1/admin/logistics/kuaidi100/carriers')
      if(data.code!=='SUCCESS')throw new Error(data.message)
      carriers.value=data.data
    }catch(e){if(ctx&&waybillCurrent(ctx))ElMessage.error(getErrorMessage(e))}
  }
  if(ctx&&waybillCurrent(ctx))await refreshWaybillData(ctx)
}
async function refreshWaybillData(ctx=waybillCtx()){
  if(!ctx)return
  try{
    const [waybillResponse,labelResponse]=await Promise.all([
      http.get<ApiResponse<Waybill[]>>(base+'/'+ctx.id+'/packages/'+ctx.packageId+'/waybills'),
      http.get<ApiResponse<LabelAttempt[]>>(base+'/'+ctx.id+'/packages/'+ctx.packageId+'/label-orders')
    ])
    if(waybillResponse.data.code!=='SUCCESS')throw new Error(waybillResponse.data.message)
    if(labelResponse.data.code!=='SUCCESS')throw new Error(labelResponse.data.message)
    if(!waybillCurrent(ctx))return
    waybills.value=waybillResponse.data.data.filter(x=>x.fulfillmentId===ctx.id&&x.packageId===ctx.packageId)
    labelAttempts.value=labelResponse.data.data
  }catch(e){if(waybillCurrent(ctx))ElMessage.error(getErrorMessage(e))}
}
async function applyPackageLabel(){
  const ctx=waybillCtx()
  if(!ctx||waybillBusy.value)return
  const payload={carrierCode:selectedCarrier.value||null,requestKey:labelRequestKey.value,
    weight:labelWeight.value??null,cargo:labelCargo.value,remark:labelRemark.value||null}
  beginWaybillBusy(ctx.wSeq)
  try{
    const {data}=await http.post<ApiResponse<Waybill>>(
      base+'/'+ctx.id+'/packages/'+ctx.packageId+'/waybill',payload)
    if(data.code!=='SUCCESS')throw new Error(data.message)
    if(data.data.fulfillmentId!==ctx.id||data.data.packageId!==ctx.packageId)throw new Error('面单结果与所选包裹不一致，请刷新核实')
    if(!waybillCurrent(ctx))return
    ElMessage.success('包裹电子面单申请已处理')
    labelRequestKey.value=newRequestKey().replaceAll('-','')
    await refreshWaybillData(ctx)
    if(waybillCurrent(ctx))await refreshCurrent(ctx.id,ctx.seq,true)
  }catch(e){if(waybillCurrent(ctx))ElMessage.error(getErrorMessage(e))}
  finally{endWaybillBusy(ctx.wSeq)}
}
async function reconcilePackageLabel(attempt:LabelAttempt){
  const ctx=waybillCtx()
  if(!ctx||waybillBusy.value)return
  if(!labelAttempts.value.some(x=>x.labelOrderId===attempt.labelOrderId)){ElMessage.warning('面单申请不属于当前包裹，已停止核对');return}
  beginWaybillBusy(ctx.wSeq)
  try{
    const {data}=await http.post<ApiResponse<Waybill>>(
      base+'/'+ctx.id+'/packages/'+ctx.packageId+'/label-orders/'+attempt.labelOrderId+'/reconcile')
    if(data.code!=='SUCCESS')throw new Error(data.message)
    if(data.data.fulfillmentId!==ctx.id||data.data.packageId!==ctx.packageId)throw new Error('面单结果与所选包裹不一致，请刷新核实')
    if(!waybillCurrent(ctx))return
    ElMessage.success('原面单申请已核对')
    await refreshWaybillData(ctx)
  }catch(e){if(waybillCurrent(ctx))ElMessage.error(getErrorMessage(e))}
  finally{endWaybillBusy(ctx.wSeq)}
}
async function cancelPackageWaybill(row:Waybill){
  const ctx=waybillRowCtx(row)
  if(!ctx||waybillBusy.value)return
  try{await ElMessageBox.confirm('将向快递100提交该包裹运单取消请求。结果未知时包裹不会解锁。','取消包裹电子面单')}catch{return}
  if(!waybillCurrent(ctx)){ElMessage.warning('包裹已切换，已中止取消面单');return}
  beginWaybillBusy(ctx.wSeq)
  try{
    const {data}=await http.post<ApiResponse<Waybill>>(
      base+'/'+ctx.id+'/packages/'+ctx.packageId+'/waybills/'+row.waybillId+'/cancel',
      {note:'仓库包裹取消面单'})
    if(data.code!=='SUCCESS')throw new Error(data.message)
    if(!waybillCurrent(ctx))return
    ElMessage.success('取消请求已处理')
    await refreshWaybillData(ctx)
  }catch(e){
    if(waybillCurrent(ctx)){await refreshWaybillData(ctx);ElMessage.error(getErrorMessage(e))}
  }
  finally{endWaybillBusy(ctx.wSeq)}
}
function openWaybillResolution(row:Waybill,issue:ResolutionIssue){
  if(!waybillRowCtx(row)){ElMessage.warning('运单不属于当前包裹，已停止打开');return}
  resolutionSeq++
  resolutionWaybill.value=row
  resolutionIssue.value=issue
  resolutionDecision.value=issue==='CANCEL'?'CONFIRMED_CANCELLED':'CONFIRMED_PRINTED'
  resolutionEvidence.value=''
  resolutionNote.value=''
  resolutionVisible.value=true
}
async function submitWaybillResolution(){
  const row=resolutionWaybill.value
  if(!row||resolutionBusy.value)return
  const ctx=waybillRowCtx(row)
  if(!ctx){ElMessage.warning('运单不属于当前包裹，已停止提交');return}
  const rSeq=resolutionSeq,issue=resolutionIssue.value
  const payload={decision:resolutionDecision.value,evidenceReference:resolutionEvidence.value.trim(),note:resolutionNote.value.trim()}
  if(payload.evidenceReference.length<6||payload.note.length<8){
    ElMessage.warning('请填写至少6位外部凭证编号和8字核实说明')
    return
  }
  const current=()=>waybillCurrent(ctx)&&rSeq===resolutionSeq&&resolutionVisible.value&&resolutionWaybill.value?.waybillId===row.waybillId
  resolutionBusy.value=true;resolutionBusyOwner=rSeq
  try{
    const endpoint=issue==='CANCEL'?'cancel/reconcile':'print/reconcile'
    const {data}=await http.post<ApiResponse<Waybill>>(
      base+'/'+ctx.id+'/packages/'+ctx.packageId+'/waybills/'+row.waybillId+'/'+endpoint,payload)
    if(data.code!=='SUCCESS')throw new Error(data.message)
    if(data.data.fulfillmentId!==ctx.id||data.data.packageId!==ctx.packageId)throw new Error('核对结果与所选包裹不一致，请刷新核实')
    if(!current())return
    ElMessage.success('人工核对结果已记录')
    resolutionVisible.value=false
    resolutionWaybill.value=null
    await refreshWaybillData(ctx)
  }catch(e){if(current())ElMessage.error(getErrorMessage(e))}
  finally{if(resolutionBusyOwner===rSeq)resolutionBusy.value=false}
}
async function confirmPackagePrint(row:Waybill,provider:boolean){
  const ctx=waybillRowCtx(row)
  if(!ctx||waybillBusy.value)return
  beginWaybillBusy(ctx.wSeq)
  try{
    const mode=provider?'provider':'local'
    const {data}=await http.post<ApiResponse<Waybill>>(
      base+'/'+ctx.id+'/packages/'+ctx.packageId+'/waybills/'+row.waybillId+'/print/'+mode)
    if(data.code!=='SUCCESS')throw new Error(data.message)
    if(!waybillCurrent(ctx))return
    ElMessage.success('已记录面单打印确认')
    await refreshWaybillData(ctx)
  }catch(e){if(waybillCurrent(ctx))ElMessage.error(getErrorMessage(e))}
  finally{endWaybillBusy(ctx.wSeq)}
}
async function reprintPackageWaybill(row:Waybill){
  const ctx=waybillRowCtx(row)
  if(!ctx||waybillBusy.value)return
  beginWaybillBusy(ctx.wSeq)
  try{
    const {data}=await http.post<ApiResponse<Waybill>>(
      base+'/'+ctx.id+'/packages/'+ctx.packageId+'/waybills/'+row.waybillId+'/print/reprint')
    if(data.code!=='SUCCESS')throw new Error(data.message)
    if(!waybillCurrent(ctx))return
    ElMessage.success('已提交快递100复打请求')
    await refreshWaybillData(ctx)
  }catch(e){if(waybillCurrent(ctx))ElMessage.error(getErrorMessage(e))}
  finally{endWaybillBusy(ctx.wSeq)}
}
async function syncPackageTracking(row:Waybill){
  const ctx=waybillRowCtx(row)
  if(!ctx||waybillBusy.value)return
  beginWaybillBusy(ctx.wSeq)
  try{
    const {data}=await http.post<ApiResponse<Waybill>>(
      base+'/'+ctx.id+'/packages/'+ctx.packageId+'/waybills/'+row.waybillId+'/track/sync')
    if(data.code!=='SUCCESS')throw new Error(data.message)
    if(!waybillCurrent(ctx))return
    ElMessage.success(data.data.syncStatus==='SUCCESS'?'物流轨迹已更新':'物流轨迹查询未成功，请查看异常信息')
    await refreshWaybillData(ctx)
  }catch(e){if(waybillCurrent(ctx))ElMessage.error(getErrorMessage(e))}
  finally{endWaybillBusy(ctx.wSeq)}
}
async function retryPackageTracking(row:Waybill){
  const ctx=waybillRowCtx(row)
  if(!ctx||waybillBusy.value)return
  beginWaybillBusy(ctx.wSeq)
  try{
    const {data}=await http.post<ApiResponse<{id:number;status:string;attemptCount:number;maxAttempts:number}>>(
      base+'/'+ctx.id+'/packages/'+ctx.packageId+'/waybills/'+row.waybillId+'/subscription-retry')
    if(data.code!=='SUCCESS')throw new Error(data.message)
    if(!waybillCurrent(ctx))return
    ElMessage.success('包裹物流订阅已重新排队')
    await refreshWaybillData(ctx)
  }catch(e){if(waybillCurrent(ctx))ElMessage.error(getErrorMessage(e))}
  finally{endWaybillBusy(ctx.wSeq)}
}
async function shipPackage(parcel?:PackageRow){
  const task=detail.value?.task,target=parcel??activeParcel.value
  if(!task||!target||waybillBusy.value)return
  if(!workspace.value?.packages.some(x=>x.packageId===target.packageId)){ElMessage.warning('包裹不属于当前任务，已停止发货');return}
  const seq=detailSeq,id=task.fulfillmentId,packageId=target.packageId
  const ctx=waybillVisible.value&&activeParcel.value?.packageId===packageId?waybillCtx(packageId):null
  const wSeq=waybillSeq
  try{await ElMessageBox.confirm('确认该包裹已交给快递员，并且面单打印完成？确认后将记录该包裹发货。','确认包裹发货')}catch{return}
  if(!isCurrent(seq,id)||(ctx&&!waybillCurrent(ctx))){ElMessage.warning('任务或包裹已切换，已中止发货');return}
  beginWaybillBusy(wSeq)
  try{
    const {data}=await http.post<ApiResponse<Waybill>>(
      base+'/'+id+'/packages/'+packageId+'/ship')
    if(data.code!=='SUCCESS')throw new Error(data.message)
    if(data.data.fulfillmentId!==id||data.data.packageId!==packageId)throw new Error('发货结果与所选包裹不一致，请刷新核实')
    if(!isCurrent(seq,id))return
    ElMessage.success('包裹已确认发货')
    const refreshed=await refreshCurrent(id,seq,!!ctx)
    if(refreshed&&ctx&&waybillVisible.value&&activeParcel.value?.packageId===packageId){
      // refreshCurrent 已递增 detailSeq，按新序号刷新面单数据
      await refreshWaybillData({seq:detailSeq,id,packageId,wSeq:waybillSeq})
    }
  }catch(e){if(isCurrent(seq,id))ElMessage.error(getErrorMessage(e))}
  finally{endWaybillBusy(wSeq)}
}
async function refreshCurrent(id:number,seq=detailSeq,preserveSubDialogs=false):Promise<boolean>{
  await load()
  if(!isCurrent(seq,id))return false
  await open(id,preserveSubDialogs)
  return detailId.value===id&&visible.value
}
function formatStatus(status:string){return statusLabels[status]||status}
function tagType(status:string):'success'|'warning'|'info'|'danger'{
  if(status==='PACKED')return 'success'
  if(status==='PICKING'||status==='DRAFT')return 'warning'
  if(status==='CANCELLED')return 'danger'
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
      title="一个仓库履约任务可以拆分成多个包裹。商品数量按原仓库分配量控制；只有所有商品数量完整分配且所有有效包裹均完成打包，仓库任务才会变为已打包。"
      type="info" :closable="false" show-icon
    />
    <el-form inline style="margin-top:16px" @submit.prevent="search">
      <el-form-item label="任务状态">
        <el-select v-model="state" style="width:140px" @change="search">
          <el-option label="待拣货" value="WAITING"/>
          <el-option label="拣货中" value="PICKING"/>
          <el-option label="全部包裹已打包" value="PACKED"/>
          <el-option label="部分包裹已发货" value="PARTIALLY_SHIPPED"/>
          <el-option label="全部已发货" value="SHIPPED"/>
          <el-option label="已签收" value="SIGNED"/>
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
      <el-table-column label="包裹进度" width="115"><template #default="{row}">{{row.packedPackageCount}} / {{row.packageCount}}</template></el-table-column>
      <el-table-column label="任务状态" width="150"><template #default="{row}"><el-tag :type="tagType(row.status)">{{formatStatus(row.status)}}</el-tag></template></el-table-column>
      <el-table-column label="订单状态" width="110"><template #default="{row}">{{orderLabel(row.orderStatus)}}</template></el-table-column>
      <el-table-column prop="createdAt" label="生成时间" min-width="175"/>
      <el-table-column prop="startedAt" label="开始拣货" min-width="175"/>
      <el-table-column prop="packedAt" label="打包时间" min-width="175"/>
      <el-table-column label="操作" width="90" fixed="right"><template #default="{row}"><el-button link type="primary" @click="open(row.fulfillmentId)">详情 / 包裹</el-button></template></el-table-column>
    </el-table>
    <el-pagination
      v-model:current-page="page" :page-size="20" :total="total"
      layout="total,prev,pager,next" style="margin-top:16px" @current-change="load"
    />

    <el-dialog v-model="visible" title="仓库履约与包裹管理" width="min(1100px,96vw)" @closed="closeDetail">
      <template v-if="detail&&workspace">
        <el-descriptions :column="2" border>
          <el-descriptions-item label="订单号">{{detail.task.orderNo}}</el-descriptions-item>
          <el-descriptions-item label="履约仓库">{{detail.task.warehouseName}}</el-descriptions-item>
          <el-descriptions-item label="仓库任务状态"><el-tag :type="tagType(detail.task.status)">{{formatStatus(detail.task.status)}}</el-tag></el-descriptions-item>
          <el-descriptions-item label="订单状态">{{orderLabel(detail.task.orderStatus)}}</el-descriptions-item>
          <el-descriptions-item label="订单支付状态">{{orderLabel(detail.task.paymentStatus)}}</el-descriptions-item>
          <el-descriptions-item label="商品种类">{{detail.task.itemCount}}</el-descriptions-item>
          <el-descriptions-item label="本仓分配总数量">{{detail.task.totalQuantity}}</el-descriptions-item>
        </el-descriptions>
        <el-alert v-if="!orderOperable(detail.task.orderStatus,detail.task.paymentStatus,detail.task.fulfillmentBlocked)" :title="'该订单当前状态为'+orderLabel(detail.task.orderStatus)+'，不可拣货、打包、申请面单或发货；以下仅为历史任务与包裹记录。'" type="error" :closable="false" style="margin-top:12px"/>
        <h3>收货信息</h3>
        <el-button v-if="auth.hasPermission('ORDER_READ')&&auth.hasPermission('ORDER_ADDRESS_READ')&&!address" :loading="busy" @click="revealAddress">查看历史收货地址（记录审计）</el-button>
        <div v-if="address" style="margin:8px 0;color:#606266">
          {{address.recipientName}} {{address.phone}}
          {{address.province}}{{address.city}}{{address.district}}{{address.detailAddress}}
        </div>

        <div style="display:flex;align-items:center;justify-content:space-between;margin-top:20px">
          <h3 style="margin:0">本仓商品分配及包裹数量</h3>
          <el-button v-if="detail.task.status==='PICKING'&&orderOperable(detail.task.orderStatus,detail.task.paymentStatus,detail.task.fulfillmentBlocked)&&auth.hasPermission('SHIPPING_PREPARE')" type="primary" @click="openPackageEditor()">新增包裹</el-button>
        </div>
        <el-table :data="workspace.allocations" border style="margin-top:10px">
          <el-table-column prop="productName" label="商品名称" min-width="140"/>
          <el-table-column prop="styleCode" label="款式编号" min-width="110"/>
          <el-table-column prop="skuCode" label="SKU编号" min-width="145"/>
          <el-table-column prop="specification" label="规格快照" min-width="150"/>
          <el-table-column prop="allocatedQuantity" label="本仓分配" width="95"/>
          <el-table-column prop="assignedQuantity" label="已分配包裹" width="105"/>
          <el-table-column prop="packedQuantity" label="已打包数量" width="105"/>
          <el-table-column prop="remainingQuantity" label="待分配" width="90"/>
        </el-table>

        <h3>本仓物流包裹</h3>
        <el-table :data="workspace.packages" row-key="packageId" border>
          <el-table-column type="expand">
            <template #default="{row}">
              <el-table :data="row.items" size="small">
                <el-table-column prop="productName" label="商品名称" min-width="150"/>
                <el-table-column prop="styleCode" label="款式编号" min-width="120"/>
                <el-table-column prop="skuCode" label="SKU编号" min-width="150"/>
                <el-table-column prop="specification" label="规格" min-width="150"/>
                <el-table-column prop="quantity" label="包裹数量" width="100"/>
              </el-table>
            </template>
          </el-table-column>
          <el-table-column prop="packageNo" label="包裹编号" min-width="250"/>
          <el-table-column label="状态" width="110"><template #default="{row}"><el-tag :type="tagType(row.status)">{{packageStatusLabel(row.status)}}</el-tag></template></el-table-column>
          <el-table-column prop="itemCount" label="商品种类" width="95"/>
          <el-table-column prop="totalQuantity" label="商品总数" width="95"/>
          <el-table-column label="重量(kg)" width="100"><template #default="{row}">{{row.weightKg??'—'}}</template></el-table-column>
          <el-table-column prop="packedAt" label="打包时间" min-width="175"/>
          <el-table-column label="操作" min-width="330" fixed="right">
            <template #default="{row}">
              <el-button v-if="row.status==='DRAFT'&&detail.task.status==='PICKING'&&orderOperable(detail.task.orderStatus,detail.task.paymentStatus,detail.task.fulfillmentBlocked)&&auth.hasPermission('SHIPPING_PREPARE')" link type="primary" @click="openPackageEditor(row)">编辑</el-button>
              <el-button v-if="row.status==='DRAFT'&&detail.task.status==='PICKING'&&orderOperable(detail.task.orderStatus,detail.task.paymentStatus,detail.task.fulfillmentBlocked)&&auth.hasPermission('SHIPPING_PREPARE')" link type="success" :loading="busy" @click="packPackage(row)">完成打包</el-button>
              <el-button v-if="row.status==='DRAFT'&&detail.task.status==='PICKING'&&orderOperable(detail.task.orderStatus,detail.task.paymentStatus,detail.task.fulfillmentBlocked)&&auth.hasPermission('SHIPPING_PREPARE')" link type="danger" :loading="busy" @click="cancelPackage(row)">取消草稿</el-button>
              <el-button v-if="['PACKED','SHIPPED','SIGNED'].includes(row.status)&&auth.hasPermission('SHIPPING_READ')" link type="primary" @click="openWaybillManager(row)">面单 / 物流</el-button>
              <el-button v-if="row.status==='PACKED'&&orderOperable(detail.task.orderStatus,detail.task.paymentStatus,detail.task.fulfillmentBlocked)&&auth.hasPermission('SHIPPING_READ')&&auth.hasPermission('LOGISTICS_PACKAGE_SHIP')" link type="success" @click="shipPackage(row)">确认发货</el-button>
            </template>
          </el-table-column>
        </el-table>
        <el-alert v-if="detail.task.status==='PICKING'" title="仓库任务仍在处理中。请先把每件商品的分配数量全部放入包裹，再逐个完成包裹打包；草稿包裹不会计入已打包数量。" type="warning" :closable="false" style="margin-top:12px"/>
        <el-alert v-if="detail.task.status==='PACKED'" title="本仓库所有商品数量已完整分配到包裹，且所有有效包裹均已完成打包。V40 尚未申请快递100面单或确认发货。" type="success" :closable="false" style="margin-top:12px"/>
        <div v-if="detail.task.status==='WAITING'&&orderOperable(detail.task.orderStatus,detail.task.paymentStatus,detail.task.fulfillmentBlocked)&&auth.hasPermission('SHIPPING_PREPARE')" style="margin-top:18px">
          <el-button type="primary" :loading="busy" @click="startPicking">开始拣货</el-button>
        </div>
        <h3>任务操作记录</h3>
        <el-table :data="detail.events" size="small">
          <el-table-column label="操作来源" width="100"><template #default="{row}">{{row.actorType==='SYSTEM'?'系统':'员工'}}</template></el-table-column>
          <el-table-column prop="operatorId" label="操作人ID" width="100"/>
          <el-table-column label="操作" width="160"><template #default="{row}">{{eventLabel(row.action)}}</template></el-table-column>
          <el-table-column prop="note" label="说明" min-width="220"/>
          <el-table-column prop="createdAt" label="时间" min-width="175"/>
        </el-table>
      </template>
    </el-dialog>

    <el-dialog v-model="waybillVisible" title="包裹电子面单与发货" width="min(1050px,96vw)" append-to-body @closed="closeWaybill">
      <template v-if="activeParcel&&detail">
        <el-descriptions :column="2" border>
          <el-descriptions-item label="包裹编号">{{activeParcel.packageNo}}</el-descriptions-item>
          <el-descriptions-item label="包裹状态">{{packageStatusLabel(activeParcel.status)}}</el-descriptions-item>
          <el-descriptions-item label="订单号">{{detail.task.orderNo}}</el-descriptions-item>
          <el-descriptions-item label="发货仓库">{{detail.task.warehouseName}}</el-descriptions-item>
        </el-descriptions>
        <el-form v-if="activeParcel.status==='PACKED'&&orderOperable(detail.task.orderStatus,detail.task.paymentStatus,detail.task.fulfillmentBlocked)&&auth.hasPermission('LOGISTICS_PACKAGE_LABEL_CREATE')" inline style="margin-top:16px">
          <el-form-item label="快递公司">
            <el-select v-model="selectedCarrier" clearable filterable placeholder="按仓库优先级自动选择" style="width:230px">
              <el-option v-for="carrier in carriers" :key="carrier.carrierCode" :label="carrier.carrierName" :value="carrier.carrierCode"/>
            </el-select>
          </el-form-item>
          <el-form-item label="重量(kg)">
            <el-input-number v-model="labelWeight" :min="0.001" :max="1000" :precision="3"/>
          </el-form-item>
          <el-form-item label="货物名称"><el-input v-model="labelCargo" maxlength="96" style="width:120px"/></el-form-item>
          <el-form-item label="备注"><el-input v-model="labelRemark" maxlength="255" style="width:160px"/></el-form-item>
          <el-form-item><el-button type="primary" :loading="waybillBusy" @click="applyPackageLabel">申请电子面单</el-button></el-form-item>
        </el-form>
        <h3>面单申请记录</h3>
        <el-table :data="labelAttempts" size="small" border>
          <el-table-column prop="carrierCode" label="快递公司" min-width="110"/>
          <el-table-column prop="status" label="申请状态" width="100"/>
          <el-table-column prop="trackingNo" label="运单号" min-width="150"/>
          <el-table-column prop="providerMessage" label="返回信息" min-width="180"/>
          <el-table-column prop="createdAt" label="申请时间" min-width="170"/>
          <el-table-column label="操作" width="100">
            <template #default="{row}">
              <el-button v-if="['PENDING','UNKNOWN'].includes(row.status)&&auth.hasPermission('LOGISTICS_PACKAGE_LABEL_CREATE')" link type="warning" :loading="waybillBusy" @click="reconcilePackageLabel(row)">核对结果</el-button>
            </template>
          </el-table-column>
        </el-table>
        <h3>包裹运单</h3>
        <el-table :data="waybills" size="small" border>
          <el-table-column prop="carrierCode" label="快递公司" min-width="105"/>
          <el-table-column prop="trackingNo" label="运单号" min-width="155"/>
          <el-table-column prop="status" label="运单状态" width="90"/>
          <el-table-column prop="printStatus" label="打印状态" width="90"/>
          <el-table-column prop="subscriptionStatus" label="订阅任务" width="105"/>
          <el-table-column prop="syncStatus" label="轨迹同步" width="95"/>
          <el-table-column label="最近物流轨迹" min-width="220" show-overflow-tooltip>
            <template #default="{row}">{{formatTrackSummary(row.trackJson)}}</template>
          </el-table-column>
          <el-table-column prop="providerErrorMessage" label="异常信息" min-width="180" show-overflow-tooltip/>
          <el-table-column label="面单" width="80">
            <template #default="{row}"><a v-if="row.labelUrl" :href="row.labelUrl" target="_blank" rel="noopener">打开面单</a><span v-else>—</span></template>
          </el-table-column>
          <el-table-column label="操作" min-width="310">
            <template #default="{row}">
              <el-button v-if="row.status==='ACTIVE'&&activeParcel.status==='PACKED'&&['IMAGE','HTML'].includes(labelAttempts.find(x=>x.labelOrderId===row.labelOrderId)?.printType??'')&&row.printStatus!=='SUCCESS'&&row.printStatus!=='UNKNOWN'&&orderOperable(detail.task.orderStatus,detail.task.paymentStatus,detail.task.fulfillmentBlocked)&&auth.hasPermission('LOGISTICS_PACKAGE_LABEL_PRINT')" link type="success" @click="confirmPackagePrint(row,false)">确认本地打印</el-button>
              <el-button v-if="row.status==='ACTIVE'&&activeParcel.status==='PACKED'&&labelAttempts.find(x=>x.labelOrderId===row.labelOrderId)?.printType==='NON'&&row.printStatus!=='UNKNOWN'&&orderOperable(detail.task.orderStatus,detail.task.paymentStatus,detail.task.fulfillmentBlocked)&&auth.hasPermission('LOGISTICS_PACKAGE_LABEL_PRINT')" link type="success" @click="confirmPackagePrint(row,true)">确认网点打印</el-button>
              <el-button v-if="row.status==='ACTIVE'&&activeParcel.status==='PACKED'&&['CLOUD','ORDERFIRST'].includes(labelAttempts.find(x=>x.labelOrderId===row.labelOrderId)?.printType??'')&&!['PENDING','UNKNOWN'].includes(row.printStatus??'')&&orderOperable(detail.task.orderStatus,detail.task.paymentStatus,detail.task.fulfillmentBlocked)&&auth.hasPermission('LOGISTICS_PACKAGE_LABEL_PRINT')" link type="primary" @click="reprintPackageWaybill(row)">云打印复打</el-button>
              <el-button v-if="row.status==='ACTIVE'&&activeParcel.status==='PACKED'&&(row.printStatus==='UNKNOWN'||(['CLOUD','ORDERFIRST'].includes(labelAttempts.find(x=>x.labelOrderId===row.labelOrderId)?.printType??'')&&row.printStatus==='PENDING'))&&auth.hasPermission('LOGISTICS_PACKAGE_LABEL_PRINT')" link type="warning" @click="openWaybillResolution(row,'PRINT')">核对打印结果</el-button>
              <el-button v-if="row.status==='ACTIVE'&&activeParcel.status==='PACKED'&&row.cancelStatus==='UNKNOWN'&&auth.hasPermission('LOGISTICS_PACKAGE_LABEL_CANCEL')" link type="warning" @click="openWaybillResolution(row,'CANCEL')">核对取消结果</el-button>
              <el-button v-if="row.status==='ACTIVE'&&activeParcel.status==='PACKED'&&row.cancelStatus!=='PENDING'&&row.cancelStatus!=='UNKNOWN'&&row.printStatus!=='UNKNOWN'&&!(['CLOUD','ORDERFIRST'].includes(labelAttempts.find(x=>x.labelOrderId===row.labelOrderId)?.printType??'')&&row.printStatus==='PENDING')&&auth.hasPermission('LOGISTICS_PACKAGE_LABEL_CANCEL')" link type="danger" @click="cancelPackageWaybill(row)">取消面单</el-button>
              <el-button v-if="row.status==='ACTIVE'&&activeParcel.status==='PACKED'&&row.printStatus==='SUCCESS'&&row.cancelStatus!=='PENDING'&&row.cancelStatus!=='UNKNOWN'&&orderOperable(detail.task.orderStatus,detail.task.paymentStatus,detail.task.fulfillmentBlocked)&&auth.hasPermission('LOGISTICS_PACKAGE_SHIP')" link type="primary" @click="shipPackage()">确认发货</el-button>
              <el-button v-if="row.status==='ACTIVE'&&['SHIPPED','SIGNED'].includes(activeParcel.status)&&auth.hasPermission('LOGISTICS_SYNC')" link type="primary" @click="syncPackageTracking(row)">查询物流轨迹</el-button>
              <el-button v-if="row.status==='ACTIVE'&&['SHIPPED','SIGNED'].includes(activeParcel.status)&&row.subscriptionStatus==='DEAD'&&auth.hasPermission('LOGISTICS_SYNC')" link type="warning" @click="retryPackageTracking(row)">重试轨迹订阅</el-button>
            </template>
          </el-table-column>
        </el-table>
        <el-alert title="申请结果未知时必须核对原请求；面单未打印确认成功前不能确认发货。一个包裹只允许有一个有效运单。" type="info" :closable="false" style="margin-top:12px"/>
      </template>
      <template #footer><el-button @click="waybillVisible=false">关闭</el-button></template>
    </el-dialog>

    <el-dialog v-model="resolutionVisible" :title="resolutionIssue==='CANCEL'?'人工核对面单取消结果':'人工核对面单打印结果'" width="min(560px,94vw)" append-to-body @closed="resolutionSeq++;resolutionWaybill=null">
      <el-alert title="必须先在快递100后台或实际打印设备核实结果，再录入外部凭证。系统会记录操作人、核对结论和说明；不得凭猜测解除未知状态。" type="warning" :closable="false"/>
      <el-form label-width="105px" style="margin-top:16px">
        <el-form-item label="核对结论">
          <el-select v-model="resolutionDecision" style="width:100%">
            <template v-if="resolutionIssue==='CANCEL'">
              <el-option label="快递100确认已取消" value="CONFIRMED_CANCELLED"/>
              <el-option label="快递100确认仍有效" value="CONFIRMED_ACTIVE"/>
            </template>
            <template v-else>
              <el-option label="确认已经打印成功" value="CONFIRMED_PRINTED"/>
              <el-option label="确认尚未打印成功" value="CONFIRMED_NOT_PRINTED"/>
            </template>
          </el-select>
        </el-form-item>
        <el-form-item label="外部凭证编号">
          <el-input v-model="resolutionEvidence" maxlength="128" placeholder="填写快递100后台记录编号或工单号"/>
        </el-form-item>
        <el-form-item label="核实说明">
          <el-input v-model="resolutionNote" type="textarea" :rows="3" maxlength="255" show-word-limit placeholder="说明核对来源、结果和操作依据，至少8个字"/>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="resolutionVisible=false">取消</el-button>
        <el-button type="primary" :loading="resolutionBusy" :disabled="resolutionEvidence.trim().length<6||resolutionNote.trim().length<8" @click="submitWaybillResolution">提交核对结果</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="packageEditorVisible" :title="editingPackageId===null?'新增包裹草稿':'编辑包裹草稿'" width="min(850px,94vw)" append-to-body @closed="packageSeq++">
      <el-alert title="每件商品的可分配上限为本仓原分配数量减去其他未取消包裹已占用数量。数量填 0 表示本包裹不装该商品。" type="info" :closable="false"/>
      <el-form label-width="110px" style="margin-top:14px">
        <el-form-item label="包裹重量(kg)">
          <el-input-number v-model="packageWeight" :min="0.001" :max="9999999.999" :precision="3" controls-position="right" @change="refreshCreateRequestKey"/>
        </el-form-item>
      </el-form>
      <el-table v-if="workspace" :data="workspace.allocations" border max-height="420">
        <el-table-column prop="productName" label="商品名称" min-width="145"/>
        <el-table-column prop="skuCode" label="SKU编号" min-width="150"/>
        <el-table-column prop="specification" label="规格" min-width="130"/>
        <el-table-column prop="allocatedQuantity" label="本仓分配" width="90"/>
        <el-table-column prop="remainingQuantity" label="剩余未分配" width="125"/>
        <el-table-column label="本包裹数量" width="155">
          <template #default="{row}">
            <el-input-number v-model="packageQuantities[row.orderItemId]" :min="0" :max="maxPackageQuantity(row.orderItemId)" :precision="0" controls-position="right" @change="refreshCreateRequestKey"/>
          </template>
        </el-table-column>
      </el-table>
      <template #footer>
        <el-button @click="packageEditorVisible=false">取消</el-button>
        <el-button type="primary" :loading="packageSaving" @click="savePackage">保存包裹草稿</el-button>
      </template>
    </el-dialog>
  </el-card>
</template>
