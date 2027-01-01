<script setup lang="ts">
import {onMounted,ref,reactive} from 'vue'
import { newRequestKey } from '../../utils/requestKey'
import {ElMessage,ElMessageBox} from 'element-plus'
import {http} from '../../api/http'
import {getErrorMessage} from '../../api/error'
import type {ApiResponse} from '../../api/types'
import {useAuthStore} from '../../stores/auth'
const auth=useAuthStore(),base='/v1/admin/logistics'
interface Waybill {id:number;orderNo:string;provider:string;providerOrderNo:string;carrierCode:string;trackingNo:string;status:string;labelSha256:string|null;labelUrl:string|null;labelOrderStatus:string|null;printStatus:string|null;cancelStatus:string|null;kuaidi100TaskId:string|null;syncStatus:string|null;trackAt:string|null;taskStatus:string;subscriptionStatus:string|null}
interface Job {id:number;waybillId:number;mode:string;status:string;createdBy:number;claimedBy:number|null;claimAt:string|null;claimStale:boolean;reason:string;resultNote:string|null}
interface Page<T>{items:T[];total:number}
interface KuaidiStatus {queryEnabled:boolean;subscriptionEnabled:boolean;trackCallbackReady:boolean;electronicWaybillApiEnabled:boolean;accountEncryptionKeyConfigured:boolean}
const tab=ref('waybills'),rows=ref<Waybill[]>([]),jobs=ref<Job[]>([]),page=ref(1),total=ref(0),no=ref(''),mode=ref(''),status=ref(''),busy=ref(false),dialog=ref(false),kuaidiStatus=ref<KuaidiStatus|null>(null)
const form=reactive({orderNo:'',provider:'EXTERNAL',providerOrderNo:'',carrierCode:'shunfeng',trackingNo:''})
const recoverDialog=ref(false),recoverJob=ref<Job|null>(null),recoverForm=reactive({outcome:'UNKNOWN',note:''})
const carriers=ref<Record<string,string>>({})
let seq=0
async function load(){
  const n=++seq
  try{
    if(tab.value==='waybills'){const {data}=await http.get<ApiResponse<Page<Waybill>>>(base+'/waybills',{params:{orderNo:no.value||undefined,page:page.value,pageSize:20}});if(data.code!=='SUCCESS')throw new Error(data.message);if(n===seq){rows.value=data.data.items;total.value=data.data.total}}
    else{const {data}=await http.get<ApiResponse<Page<Job>>>(base+'/prints',{params:{mode:mode.value||undefined,status:status.value||undefined,page:page.value,pageSize:20}});if(data.code!=='SUCCESS')throw new Error(data.message);if(n===seq){jobs.value=data.data.items;total.value=data.data.total}}
  }catch(e){if(n===seq){rows.value=[];jobs.value=[];total.value=0;ElMessage.error(getErrorMessage(e))}}
}
function search(){page.value=1;void load()}
async function run(fn:()=>Promise<void>){if(busy.value)return;busy.value=true;try{await fn();await load()}catch(e){if(e!=='cancel'&&e!=='close')ElMessage.error(getErrorMessage(e))}finally{busy.value=false}}
async function post<T>(url:string,payload?:unknown){const {data}=await http.post<ApiResponse<T>>(base+url,payload);if(data.code!=='SUCCESS')throw new Error(data.message);return data.data}
function register(){void run(async()=>{await ElMessageBox.confirm('确认已在外部平台真实取得该运单，单号及订单归属正确。','登记运单');await post<Waybill>('/waybills',form);dialog.value=false;ElMessage.success('已登记外部运单')})}
function upload(row:Waybill,event:Event){
  const input=event.target as HTMLInputElement,file=input.files?.[0];input.value='';if(!file)return
  void run(async()=>{if(file.size>2*1024*1024)throw new Error('文件不得超过2MiB');await ElMessageBox.confirm('仅上传可信快递平台原始PDF，不接受自制标签。文件会含收货隐私。','上传面单');const body=new FormData();body.append('file',file);await post<Waybill>('/waybills/'+row.id+'/pdf',body);ElMessage.success('面单已登记')})
}
function voidWaybill(row:Waybill){void run(async()=>{const r=await ElMessageBox.prompt('仅在外部平台确认取消且销毁已打印旧面单后作废；不会调用快递取消接口。','外部取消确认',{inputValidator:v=>!!v?.trim()&&v.length<=255||'填写取消依据'});await post<Waybill>('/waybills/'+row.id+'/void',{note:r.value});ElMessage.success('本地登记已作废')})}
function cancelKuaidi100(row:Waybill){void run(async()=>{const r=await ElMessageBox.prompt('仅在未交寄、未揽收时取消；如果纸质面单已打印，必须先销毁旧面单，并确认不会重复交寄。','取消快递100电子面单',{inputValidator:v=>!!v?.trim()&&v.length<=255||'填写取消原因'});await post<Waybill>('/kuaidi100/waybills/'+row.id+'/cancel',{note:r.value});ElMessage.success('已向快递100提交取消并登记结果')})}
function reprintKuaidi100(row:Waybill){void run(async()=>{await ElMessageBox.confirm('复打会重新提交平台打印任务，请先确认旧面单是否已输出。','快递100复打');await post<Waybill>('/kuaidi100/waybills/'+row.id+'/reprint');ElMessage.success('复打任务已提交，实际打印结果以平台回调为准')})}
function sync(row:Waybill){void run(async()=>{const r=await post<Waybill>('/waybills/'+row.id+'/sync');if(r.syncStatus==='SUCCESS')ElMessage.success('已同步轨迹');else ElMessage.warning('同步失败，保留上次轨迹')})}
function retrySubscription(row:Waybill){void run(async()=>{const r=await post<{status:string;attemptCount:number;maxAttempts:number}>('/kuaidi100/waybills/'+row.id+'/subscription-retry');ElMessage.success('轨迹订阅已重新排队：'+r.status+'（'+r.attemptCount+'/'+r.maxAttempts+'）');await load()})}
function enqueue(row:Waybill,kind:string){void run(async()=>{const r=await ElMessageBox.prompt('填写打印或补打原因；请先核实旧打印结果。','申请'+(kind==='LOCAL'?'本地':'云端')+'打印',{inputValidator:v=>!!v?.trim()&&v.length<=255||'填写原因'});await post<Job>('/prints',{waybillId:row.id,mode:kind,requestKey:newRequestKey(),reason:r.value});tab.value='prints';mode.value=kind;status.value='';page.value=1;ElMessage.success('任务已入队，尚未打印')})}
function claim(row:Job){void run(async()=>{await post<Job>('/prints/'+row.id+'/claim');ElMessage.success('领取成功，可下载面单')})}
function download(row:Job){void run(async()=>{const r=await http.get<Blob>(base+'/prints/'+row.id+'/pdf',{responseType:'blob'});if(!String(r.headers['content-type']).includes('application/octet-stream'))throw new Error('面单下载失败');const u=URL.createObjectURL(r.data);const a=document.createElement('a');a.href=u;a.download='waybill-'+row.id+'.pdf';a.click();setTimeout(()=>URL.revokeObjectURL(u),1000);ElMessage.info('请使用可信PDF阅读器选择本地打印机，打印后记录结果')})}
function finish(row:Job,result:string){void run(async()=>{const r=await ElMessageBox.prompt('填写实际处理结果；提交打印不等于纸质面单已输出。','打印结果',{inputValidator:v=>!!v?.trim()&&v.length<=255||'填写说明'});if(result==='CANCELLED')await post<Job>('/prints/'+row.id+'/cancel',{note:r.value});else await post<Job>('/prints/'+row.id+'/finish',{status:result,note:r.value})})}
function openRecover(row:Job){recoverJob.value=row;recoverForm.outcome='UNKNOWN';recoverForm.note='';recoverDialog.value=true}
function submitRecover(){const row=recoverJob.value;if(!row)return;if(!recoverForm.note.trim()){ElMessage.warning('填写核实说明');return}void run(async()=>{await post<Job>('/prints/'+row.id+'/recover',{outcome:recoverForm.outcome,note:recoverForm.note.trim()});recoverDialog.value=false;ElMessage.success('已记录人工核实结果')})}
async function loadCarriers(){
  try{const {data}=await http.get<ApiResponse<Record<string,string>>>('/v1/admin/shipping/carriers');if(data.code!=='SUCCESS')throw new Error(data.message);carriers.value=data.data}
  catch(e){ElMessage.error(getErrorMessage(e))}
}
async function loadKuaidiStatus(){
  try{const {data}=await http.get<ApiResponse<KuaidiStatus>>('/v1/admin/logistics/kuaidi100/status');if(data.code!=='SUCCESS')throw new Error(data.message);kuaidiStatus.value=data.data}
  catch(e){kuaidiStatus.value=null;ElMessage.error(getErrorMessage(e))}
}
onMounted(async()=>{await Promise.all([load(),loadKuaidiStatus(),loadCarriers()])})
</script>
<template>
  <el-card>
    <template #header><strong>物流及面单打印中心</strong></template>
    <el-alert title="仅登记外部真实运单与原始PDF；暂不自动申请或取消电子面单，也不自动上报微信发货。云端任务需独立授权打印代理；回执仅为提交打印，不代表纸质输出。" type="warning" :closable="false"/>
    <el-alert v-if="kuaidiStatus" type="info" :closable="false" style="margin-top:12px">
      <template #title>快递100接入状态（仅显示是否配置，不回显任何密钥）</template>
      <div style="display:flex;flex-wrap:wrap;gap:8px;margin-top:6px">
        <el-tag :type="kuaidiStatus.queryEnabled?'success':'info'">物流查询：{{kuaidiStatus.queryEnabled?'已启用':'未启用/缺少凭证'}}</el-tag>
        <el-tag :type="kuaidiStatus.subscriptionEnabled?'success':'info'">订阅推送：{{kuaidiStatus.subscriptionEnabled?'已启用':'未启用/未配置'}}</el-tag>
        <el-tag :type="kuaidiStatus.trackCallbackReady?'success':'info'">轨迹回调验签：{{kuaidiStatus.trackCallbackReady?'已配置':'未配置'}}</el-tag>
        <el-tag :type="kuaidiStatus.electronicWaybillApiEnabled?'success':'warning'">电子面单API：{{kuaidiStatus.electronicWaybillApiEnabled?'已启用':'未启用/缺少企业凭证'}}</el-tag>
        <el-tag :type="kuaidiStatus.accountEncryptionKeyConfigured?'success':'danger'">网点账号加密密钥：{{kuaidiStatus.accountEncryptionKeyConfigured?'已配置':'未配置'}}</el-tag>
      </div>
      <div style="margin-top:8px;color:#909399">电子面单 API 仅在服务器开关和企业凭证齐备时启用；快递100个人版是否具备电子面单权限仍需平台确认。</div>
    </el-alert>
    <el-tabs v-model="tab" @tab-change="search"><el-tab-pane label="电子面单登记" name="waybills"/><el-tab-pane label="打印任务" name="prints"/></el-tabs>
    <el-form inline>
      <el-form-item v-if="tab==='waybills'" label="订单号"><el-input v-model="no" clearable maxlength="32"/></el-form-item>
      <template v-else><el-form-item label="打印模式"><el-select v-model="mode" clearable style="width:120px"><el-option label="本地" value="LOCAL"/><el-option label="云端" value="CLOUD"/></el-select></el-form-item><el-form-item label="任务状态"><el-select v-model="status" clearable style="width:150px"><el-option v-for="s in ['QUEUED','CLAIMED','SUBMITTED','UNKNOWN','CANCELLED']" :key="s" :value="s" :label="s"/></el-select></el-form-item></template>
      <el-form-item><el-button @click="search">查询</el-button><el-button v-if="tab==='waybills'&&auth.hasPermission('LOGISTICS_MANAGE')" type="primary" @click="dialog=true">登记外部运单</el-button></el-form-item>
    </el-form>
    <el-table v-if="tab==='waybills'" :data="rows" row-key="id">
      <el-table-column prop="id" label="ID" width="70"/><el-table-column prop="orderNo" label="订单号" min-width="180"/><el-table-column prop="provider" label="平台"/><el-table-column prop="carrierCode" label="快递"/><el-table-column prop="trackingNo" label="运单号" min-width="150"/><el-table-column prop="status" label="状态"/><el-table-column prop="taskStatus" label="发货状态"/><el-table-column label="电子面单" min-width="110"><template #default="{row}"><el-link v-if="row.labelUrl" :href="row.labelUrl" target="_blank" type="primary">打开面单</el-link><span v-else>{{row.labelSha256?'已上传PDF':'未生成'}}</span></template></el-table-column><el-table-column label="下单/打印" min-width="120"><template #default="{row}">{{row.labelOrderStatus||'-'}} / {{row.printStatus||'-'}}</template></el-table-column><el-table-column prop="syncStatus" label="同步状态"/><el-table-column prop="subscriptionStatus" label="订阅任务" width="115"/><el-table-column prop="trackAt" label="最近轨迹" min-width="170"/>
      <el-table-column label="操作" min-width="320"><template #default="{row}">
        <template v-if="row.status==='ACTIVE'&&row.taskStatus==='PACKED'">
          <label v-if="!row.labelSha256&&auth.hasPermission('LOGISTICS_MANAGE')&&auth.hasPermission('ORDER_ADDRESS_READ')" style="cursor:pointer;color:#409eff">上传PDF<input type="file" accept="application/pdf,.pdf" hidden :disabled="busy" @change="upload(row,$event)"/></label>
          <template v-if="row.labelSha256&&auth.hasPermission('LOGISTICS_PRINT')"><el-button link :disabled="busy" @click="enqueue(row,'LOCAL')">本地打印</el-button><el-button link :disabled="busy" @click="enqueue(row,'CLOUD')">云端任务</el-button></template>
          <el-button v-if="row.provider==='KUAIDI100'&&auth.hasPermission('LOGISTICS_LABEL_CANCEL')" link type="danger" :disabled="busy||row.cancelStatus==='PENDING'||row.cancelStatus==='UNKNOWN'" @click="cancelKuaidi100(row)">在线取消面单</el-button><el-button v-if="row.provider==='KUAIDI100'&&auth.hasPermission('LOGISTICS_LABEL_PRINT')" link :disabled="busy||row.printStatus==='PENDING'||row.printStatus==='UNKNOWN'" @click="reprintKuaidi100(row)">平台复打</el-button><el-button v-if="row.provider!=='KUAIDI100'&&auth.hasPermission('LOGISTICS_MANAGE')" link type="danger" :disabled="busy" @click="voidWaybill(row)">外部取消后作废</el-button>
        </template>
        <el-button v-if="row.status==='ACTIVE'&&row.taskStatus==='SHIPPED'&&auth.hasPermission('LOGISTICS_SYNC')" link :disabled="busy" @click="sync(row)">同步轨迹</el-button><el-button v-if="row.status==='ACTIVE'&&row.taskStatus==='SHIPPED'&&row.provider!=='WECHAT'&&auth.hasPermission('LOGISTICS_SYNC')&&(!row.subscriptionStatus||row.subscriptionStatus==='DEAD')" link :disabled="busy" @click="retrySubscription(row)">重试订阅</el-button>
      </template></el-table-column>
    </el-table>
    <el-table v-else :data="jobs" row-key="id">
      <el-table-column prop="id" label="打印任务"/><el-table-column prop="waybillId" label="运单ID"/><el-table-column prop="mode" label="模式"/><el-table-column prop="status" label="状态"/><el-table-column prop="createdBy" label="申请人"/><el-table-column prop="claimedBy" label="领取人"/><el-table-column prop="claimAt" label="领取时间" min-width="160"/><el-table-column label="提醒" min-width="110"><template #default="{row}"><el-tag v-if="row.claimStale" type="danger">领取超时待核实</el-tag></template></el-table-column><el-table-column prop="reason" label="原因" min-width="150"/><el-table-column prop="resultNote" label="结果" min-width="160"/>
      <el-table-column label="操作" min-width="260"><template #default="{row}">
        <template v-if="row.mode==='LOCAL'&&auth.hasPermission('LOGISTICS_PRINT')">
          <el-button v-if="row.status==='QUEUED'&&auth.hasPermission('ORDER_ADDRESS_READ')" link :disabled="busy" @click="claim(row)">领取</el-button>
          <el-button v-if="row.status==='QUEUED'" link :disabled="busy" @click="finish(row,'CANCELLED')">取消</el-button>
          <template v-if="row.status==='CLAIMED'"><el-button v-if="auth.hasPermission('ORDER_ADDRESS_READ')" link :disabled="busy" @click="download(row)">下载面单</el-button><el-button link :disabled="busy" @click="finish(row,'SUBMITTED')">已提交打印</el-button><el-button link :disabled="busy" @click="finish(row,'UNKNOWN')">结果未知</el-button></template>
        </template><template v-else-if="row.mode==='CLOUD'"><span>由授权代理处理</span><el-button v-if="row.status==='QUEUED'&&auth.hasPermission('LOGISTICS_PRINT')" link :disabled="busy" @click="finish(row,'CANCELLED')">取消</el-button></template>
        <el-button v-if="row.claimStale&&auth.hasPermission('LOGISTICS_PRINT')" link type="warning" :disabled="busy" @click="openRecover(row)">人工核实恢复</el-button>
      </template></el-table-column>
    </el-table>
    <el-pagination v-model:current-page="page" :page-size="20" :total="total" layout="total,prev,pager,next" @current-change="load"/>
    <el-dialog v-model="recoverDialog" title="人工核实恢复已领取打印任务" width="min(620px,95vw)">
      <el-alert type="warning" :closable="false" title="仅在领取满10分钟、且已实际检查打印队列、打印机与纸质面单后使用。恢复不会自动重印或发货；确认未输出后如需补打，请重新申请打印任务。"/>
      <el-form label-width="110px" style="margin-top:14px">
        <el-form-item label="打印任务">{{recoverJob?.id}}（{{recoverJob?.mode}}，领取人 {{recoverJob?.claimedBy}}，领取时间 {{recoverJob?.claimAt}}）</el-form-item>
        <el-form-item label="核实结果"><el-select v-model="recoverForm.outcome" style="width:260px"><el-option label="结果未知（无法确认是否输出）" value="UNKNOWN"/><el-option label="确认未输出（取消本任务）" value="CANCELLED"/><el-option label="确认已输出" value="SUBMITTED"/></el-select></el-form-item>
        <el-form-item label="核实说明"><el-input v-model="recoverForm.note" type="textarea" maxlength="255" show-word-limit placeholder="如：已查CUPS队列无此任务、打印机旁无该面单"/></el-form-item>
      </el-form>
      <template #footer><el-button @click="recoverDialog=false">取消</el-button><el-button type="primary" :loading="busy" @click="submitRecover">确认记录</el-button></template>
    </el-dialog>
    <el-dialog v-model="dialog" title="登记外部平台已取得运单" width="min(620px,95vw)">
      <el-form label-width="125px"><el-form-item label="订单编号"><el-input v-model="form.orderNo" maxlength="32"/></el-form-item><el-form-item label="来源"><el-select v-model="form.provider"><el-option label="外部打单平台" value="EXTERNAL"/><el-option label="微信物流助手" value="WECHAT"/></el-select></el-form-item><el-form-item label="平台订单编号"><el-input v-model="form.providerOrderNo" maxlength="128"/></el-form-item><el-form-item label="快递公司"><el-select v-model="form.carrierCode"><el-option v-for="(name,code) in carriers" :key="code" :value="code" :label="name"/></el-select></el-form-item><el-form-item label="真实运单编号"><el-input v-model="form.trackingNo" maxlength="64"/></el-form-item></el-form><template #footer><el-button type="primary" :loading="busy" @click="register">确认登记</el-button></template>
    </el-dialog>
  </el-card>
</template>
