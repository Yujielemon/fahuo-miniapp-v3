<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { http } from '../../api/http'
import type { ApiResponse } from '../../api/types'
import { getErrorMessage } from '../../api/error'
import { useAuthStore } from '../../stores/auth'

const props=defineProps<{fulfillmentId:number;packageId:number;packageStatus:string}>()
const emit=defineEmits<{changed:[]}>()
const auth=useAuthStore()
const base=computed(()=>'/v1/admin/fulfillments/'+props.fulfillmentId+'/packages/'+props.packageId+'/logistics')

interface CarrierOption {
  carrierCode:string;carrierName:string;accountId:number;accountName:string
  priorityNo:number;autoSelect:boolean;enabled:boolean;printType:string;expType:string|null;defaultWeight:number|null
}
interface Track {time:number;type:number;description:string}
interface Waybill {
  id:number;provider:string;carrierCode:string;carrierName:string;trackingNo:string;labelUrl:string|null
  labelOrderStatus:string;printStatus:string|null;cancelStatus:string|null;providerTaskId:string|null;supportsCancel:boolean
  providerErrorMessage:string|null;printType:string;supportsLabelTemplate:boolean;createdAt:string
  syncStatus:string|null;tracks:Track[];trackAt:string|null
}
interface LabelAttempt {
  id:number;carrierCode:string;status:string;trackingNo:string|null;labelUrl:string|null
  providerCode:string|null;providerMessage:string|null;printType:string;printStatus:string|null
  createdAt:string;waybillId:number|null
}
interface PackageView {
  fulfillmentId:number;packageId:number;packageNo:string;orderNo:string;warehouseId:number
  packageStatus:string;fulfillmentStatus:string;selectionMode:string;carrierCode:string|null;accountId:number|null
  carrierOptions:CarrierOption[];waybill:Waybill|null;attempts:LabelAttempt[];canShip:boolean
}
const loading=ref(false),busy=ref(false),view=ref<PackageView|null>(null)
const selectionMode=ref<'AUTO'|'MANUAL'>('AUTO'),selectedPolicyKey=ref('')
const weight=ref<number|undefined>(undefined),cargo=ref('服装'),remark=ref('')

const manualPolicies=computed(()=>view.value?.carrierOptions.filter(x=>x.enabled)||[])
const selectedPolicy=computed(()=>manualPolicies.value.find(x=>x.carrierCode+':'+x.accountId===selectedPolicyKey.value)||null)
const canSelectCarrier=computed(()=>Boolean(view.value)&&props.packageStatus==='PACKED'&&!view.value?.waybill
  &&!view.value?.attempts.some(x=>['PENDING','UNKNOWN'].includes(x.status))&&auth.hasPermission('SHIPPING_PREPARE'))
const canCreateLabel=computed(()=>Boolean(view.value)&&props.packageStatus==='PACKED'&&!view.value?.waybill
  &&!view.value?.attempts.some(x=>['PENDING','UNKNOWN'].includes(x.status))&&auth.hasPermission('LOGISTICS_LABEL_CREATE'))
const canShip=computed(()=>Boolean(view.value?.canShip)&&auth.hasPermission('SHIPPING_CONFIRM'))
const canTrack=computed(()=>Boolean(view.value?.waybill)&&['SHIPPED','SIGNED'].includes(props.packageStatus)&&auth.hasPermission('LOGISTICS_SYNC'))

function responseData<T>(response:{data:ApiResponse<T>}):T{
  if(response.data.code!=='SUCCESS')throw new Error(response.data.message)
  return response.data.data
}
async function load(){
  loading.value=true
  try{
    const response=await http.get<ApiResponse<PackageView>>(base.value)
    view.value=responseData(response)
    selectionMode.value=view.value.selectionMode==='MANUAL'?'MANUAL':'AUTO'
    selectedPolicyKey.value=view.value.carrierCode&&view.value.accountId
      ?view.value.carrierCode+':'+view.value.accountId:''
    weight.value=undefined
  }catch(e){ElMessage.error(getErrorMessage(e))}
  finally{loading.value=false}
}
async function saveCarrier(){
  if(busy.value)return
  if(selectionMode.value==='MANUAL'&&!selectedPolicy.value){
    ElMessage.warning('请选择本仓库已配置的快递公司及对应账号');return
  }
  busy.value=true
  try{
    const command=selectionMode.value==='AUTO'
      ?{selectionMode:'AUTO',carrierCode:null,accountId:null}
      :{selectionMode:'MANUAL',carrierCode:selectedPolicy.value!.carrierCode,accountId:selectedPolicy.value!.accountId}
    const response=await http.put<ApiResponse<PackageView>>(base.value+'/carrier',command)
    view.value=responseData(response)
    ElMessage.success('包裹快递选择已保存')
    await load()
  }catch(e){ElMessage.error(getErrorMessage(e))}
  finally{busy.value=false}
}
async function createLabel(){
  if(busy.value)return
  busy.value=true
  try{
    const requestKey=crypto.randomUUID().replace(/-/g,'')
    const response=await http.post<ApiResponse<PackageView>>(base.value+'/label-orders',{
      requestKey,weight:weight.value??null,cargo:cargo.value.trim()||null,remark:remark.value.trim()||null
    })
    view.value=responseData(response)
    ElMessage.success('快递100面单申请请求已提交')
    await load()
  }catch(e){ElMessage.error(getErrorMessage(e));await load()}
  finally{busy.value=false}
}
async function reconcile(row:LabelAttempt){
  if(busy.value)return
  busy.value=true
  try{
    const response=await http.post<ApiResponse<PackageView>>(base.value+'/label-orders/'+row.id+'/reconcile')
    view.value=responseData(response)
    ElMessage.success('已按原请求编号核对快递100结果')
    await load()
  }catch(e){ElMessage.error(getErrorMessage(e));await load()}
  finally{busy.value=false}
}
async function cancelLabel(){
  const waybill=view.value?.waybill
  if(!waybill||busy.value)return
  let reason=''
  try{
    const result=await ElMessageBox.prompt('取消后才能为该包裹重新选择快递或申请新面单。请填写取消原因。','取消电子面单',{
      inputPlaceholder:'例如：快递选择错误',
      inputValidator:value=>Boolean(value&&value.trim()&&value.trim().length<=255)||'取消原因必填，且不能超过255个字符',
      confirmButtonText:'确认取消',cancelButtonText:'返回'
    })
    reason=result.value.trim()
  }catch{return}
  busy.value=true
  try{
    const response=await http.post<ApiResponse<PackageView>>(base.value+'/waybills/'+waybill.id+'/cancel',{note:reason})
    view.value=responseData(response)
    ElMessage.success('取消请求已处理')
    await load()
  }catch(e){ElMessage.error(getErrorMessage(e));await load()}
  finally{busy.value=false}
}
async function reprint(){
  const waybill=view.value?.waybill
  if(!waybill||busy.value)return
  busy.value=true
  try{
    const response=await http.post<ApiResponse<PackageView>>(base.value+'/waybills/'+waybill.id+'/reprint')
    view.value=responseData(response)
    ElMessage.success('复打请求已提交，实际结果以快递100回调为准')
    await load()
  }catch(e){ElMessage.error(getErrorMessage(e));await load()}
  finally{busy.value=false}
}
async function confirmPrint(provider:boolean){
  const waybill=view.value?.waybill
  if(!waybill||busy.value)return
  try{
    await ElMessageBox.confirm(provider?'确认快递网点已完成纸质面单打印？':'确认本地打印机已成功打印该包裹面单？',
      provider?'确认网点打印':'确认本地打印')
  }catch{return}
  busy.value=true
  try{
    const suffix=provider?'confirm-provider-print':'confirm-local-print'
    const response=await http.post<ApiResponse<PackageView>>(base.value+'/waybills/'+waybill.id+'/'+suffix)
    view.value=responseData(response)
    ElMessage.success('打印状态已确认')
    await load()
  }catch(e){ElMessage.error(getErrorMessage(e))}
  finally{busy.value=false}
}
async function ship(){
  if(!canShip.value||busy.value)return
  try{await ElMessageBox.confirm('确认该包裹已交给快递员或快递网点？确认后将独立更新包裹、仓库任务和订单发货状态。','确认包裹发货')}
  catch{return}
  busy.value=true
  try{
    const response=await http.post<ApiResponse<PackageView>>(base.value+'/ship')
    view.value=responseData(response)
    ElMessage.success('本包裹已确认发货')
    emit('changed')
    await load()
  }catch(e){ElMessage.error(getErrorMessage(e))}
  finally{busy.value=false}
}
async function refreshTrack(){
  if(!view.value?.waybill||busy.value)return
  busy.value=true
  try{
    const response=await http.post<ApiResponse<PackageView>>(base.value+'/track/refresh')
    view.value=responseData(response)
    ElMessage.success('包裹物流轨迹已更新')
  }catch(e){ElMessage.error(getErrorMessage(e))}
  finally{busy.value=false}
}
function openLabel(){
  const url=view.value?.waybill?.labelUrl
  if(url)window.open(url,'_blank','noopener,noreferrer')
}
async function copyTracking(){
  const value=view.value?.waybill?.trackingNo
  if(!value)return
  try{await navigator.clipboard.writeText(value);ElMessage.success('运单号已复制')}
  catch{ElMessage.warning('复制失败，请手动选择运单号')}
}
function statusText(value:string|null|undefined){
  const map:Record<string,string>={PENDING:'处理中',UNKNOWN:'结果未知',SUCCESS:'成功',FAILED:'失败',
    CANCELLED:'已取消',ACTIVE:'有效',VOID:'已作废',QUERYING:'查询中'}
  return value?map[value]||value:'未开始'
}
function printText(value:string|null|undefined){
  const map:Record<string,string>={PENDING:'待打印/回调',UNKNOWN:'打印结果未知',SUCCESS:'打印成功',FAILED:'打印失败'}
  return value?map[value]||value:'待人工确认'
}
function printTypeText(value:string){
  const map:Record<string,string>={IMAGE:'图片面单（本地打印）',HTML:'HTML面单（本地打印）',
    CLOUD:'快递100云打印',ORDERFIRST:'先下单后打印',NON:'快递网点打印'}
  return map[value]||value
}
function trackTime(value:number){return value>0?new Date(value*1000).toLocaleString('zh-CN'):'时间待同步'}
function tagType(value:string):'success'|'warning'|'danger'|'info'{
  if(value==='SUCCESS'||value==='SHIPPED'||value==='SIGNED')return 'success'
  if(value==='PENDING'||value==='UNKNOWN'||value==='QUERYING')return 'warning'
  if(value==='FAILED'||value==='CANCELLED')return 'danger'
  return 'info'
}
onMounted(load)
watch(()=>[props.fulfillmentId,props.packageId],()=>void load())
</script>

<template>
  <el-card class="package-logistics" shadow="never" v-loading="loading">
    <template #header><div class="panel-title">包裹物流与发货</div></template>

    <div v-if="canSelectCarrier" class="carrier-row">
      <el-radio-group v-model="selectionMode" size="small">
        <el-radio-button label="AUTO">自动选择首选/次选</el-radio-button>
        <el-radio-button label="MANUAL">手动指定快递</el-radio-button>
      </el-radio-group>
      <el-select v-if="selectionMode==='MANUAL'" v-model="selectedPolicyKey" filterable placeholder="选择快递公司及账号" style="min-width:280px">
        <el-option v-for="option in manualPolicies" :key="option.carrierCode+':'+option.accountId"
          :label="option.carrierName+' · '+option.accountName" :value="option.carrierCode+':'+option.accountId">
          <span>{{option.carrierName}}</span><span class="option-sub">{{option.accountName}}</span>
        </el-option>
      </el-select>
      <el-button type="primary" plain :loading="busy" @click="saveCarrier">保存快递选择</el-button>
    </div>

    <el-alert v-if="view?.selectionMode==='AUTO'&&!view.waybill" title="自动模式按本仓库已启用的首选、次选策略依次尝试；快递100明确拒绝时才会尝试下一家，超时或结果未知不会自动重复下单。" type="info" :closable="false"/>

    <div v-if="canCreateLabel" class="label-create">
      <el-form inline>
        <el-form-item label="包裹重量(kg)">
          <el-input-number v-model="weight" :min="0.001" :max="1000" :precision="3" controls-position="right" placeholder="沿用包裹/策略重量"/>
        </el-form-item>
        <el-form-item label="货物名称"><el-input v-model="cargo" maxlength="96" style="width:140px"/></el-form-item>
        <el-form-item label="备注"><el-input v-model="remark" maxlength="255" style="width:180px"/></el-form-item>
        <el-form-item><el-button type="primary" :loading="busy" @click="createLabel">申请快递100面单</el-button></el-form-item>
      </el-form>
    </div>

    <template v-if="view?.waybill">
      <el-descriptions :column="3" border size="small">
        <el-descriptions-item label="快递公司">{{view.waybill.carrierName}}</el-descriptions-item>
        <el-descriptions-item label="运单号">
          <span class="tracking">{{view.waybill.trackingNo}}</span>
          <el-button link type="primary" @click="copyTracking">复制</el-button>
        </el-descriptions-item>
        <el-descriptions-item label="面单状态"><el-tag :type="tagType(view.waybill.labelOrderStatus)">{{statusText(view.waybill.labelOrderStatus)}}</el-tag></el-descriptions-item>
        <el-descriptions-item label="打印方式">{{printTypeText(view.waybill.printType)}}</el-descriptions-item>
        <el-descriptions-item label="打印状态"><el-tag :type="tagType(view.waybill.printStatus||'PENDING')">{{printText(view.waybill.printStatus)}}</el-tag></el-descriptions-item>
        <el-descriptions-item label="取消状态">{{statusText(view.waybill.cancelStatus)}}</el-descriptions-item>
      </el-descriptions>
      <div class="action-row">
        <el-button v-if="view.waybill.labelUrl" @click="openLabel">打开电子面单</el-button>
        <el-button v-if="['IMAGE','HTML'].includes(view.waybill.printType)&&view.waybill.labelUrl&&auth.hasPermission('LOGISTICS_LABEL_PRINT')"
          type="success" plain :loading="busy" @click="confirmPrint(false)">确认本地打印完成</el-button>
        <el-button v-if="view.waybill.printType==='NON'&&auth.hasPermission('LOGISTICS_LABEL_PRINT')"
          type="success" plain :loading="busy" @click="confirmPrint(true)">确认网点打印完成</el-button>
        <el-button v-if="['CLOUD','ORDERFIRST'].includes(view.waybill.printType)&&auth.hasPermission('LOGISTICS_LABEL_PRINT')"
          :disabled="['PENDING','UNKNOWN'].includes(view.waybill.printStatus||'')||['PENDING','UNKNOWN'].includes(view.waybill.cancelStatus||'')" :loading="busy" @click="reprint">平台复打</el-button>
        <el-button v-if="props.packageStatus==='PACKED'&&view.waybill.supportsCancel&&auth.hasPermission('LOGISTICS_LABEL_CANCEL')"
          type="danger" plain :disabled="['PENDING','UNKNOWN'].includes(view.waybill.printStatus||'')||['PENDING','UNKNOWN'].includes(view.waybill.cancelStatus||'')" :loading="busy" @click="cancelLabel">取消面单</el-button>
        <el-button v-if="canShip" type="primary" :loading="busy" @click="ship">确认本包裹发货</el-button>
        <el-button v-if="canTrack" :loading="busy" @click="refreshTrack">刷新物流轨迹</el-button>
      </div>
      <el-alert v-if="view.waybill.providerErrorMessage" :title="view.waybill.providerErrorMessage" type="warning" :closable="false"/>
      <div v-if="view.waybill.tracks?.length" class="track-list">
        <div class="sub-title">物流轨迹 · {{statusText(view.waybill.syncStatus)}}</div>
        <div v-for="(track,index) in view.waybill.tracks" :key="track.time+'-'+index" class="track-item">
          <strong>{{track.description}}</strong><span>{{trackTime(track.time)}}</span>
        </div>
      </div>
    </template>

    <el-table v-if="view?.attempts.length" :data="view.attempts" size="small" border style="margin-top:12px">
      <el-table-column prop="carrierCode" label="快递编码" width="130"/>
      <el-table-column label="申请状态" width="110"><template #default="{row}"><el-tag :type="tagType(row.status)">{{statusText(row.status)}}</el-tag></template></el-table-column>
      <el-table-column prop="trackingNo" label="运单号" min-width="150"/>
      <el-table-column prop="providerMessage" label="快递100返回信息" min-width="180"/>
      <el-table-column label="操作" width="120"><template #default="{row}">
        <el-button v-if="['PENDING','UNKNOWN','SUCCESS'].includes(row.status)" link type="primary"
          :loading="busy" @click="reconcile(row)">核对原申请</el-button>
      </template></el-table-column>
    </el-table>
    <div v-if="view?.packageStatus==='SHIPPED'||view?.packageStatus==='SIGNED'" class="shipped-note">
      本包裹已独立发货；其他包裹可继续分别申请面单和发货。
    </div>
  </el-card>
</template>

<style scoped>
.package-logistics{margin-top:14px;background:#fbfcfe}
.panel-title{font-weight:700;color:#303b4c}
.carrier-row,.action-row{display:flex;align-items:center;gap:10px;flex-wrap:wrap;margin:12px 0}
.label-create{margin-top:12px}
.option-sub{margin-left:10px;color:#909399;font-size:12px}
.tracking{font-weight:700;word-break:break-all}
.track-list{margin-top:16px}
.sub-title{font-weight:700;margin-bottom:8px}
.track-item{display:flex;justify-content:space-between;gap:16px;padding:8px 0;border-bottom:1px solid #ebeef5;font-size:13px}
.track-item span{color:#909399;white-space:nowrap}
.shipped-note{margin-top:12px;color:#606266;font-size:13px}
</style>
