<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { http } from '../../api/http'
import type { ApiResponse } from '../../api/types'
import { getErrorMessage } from '../../api/error'
import { useAuthStore } from '../../stores/auth'

const auth=useAuthStore()
const base='/v1/admin/logistics/kuaidi100'
interface Warehouse {id:number;code:string;name:string;status:number;isDefault:boolean}
interface CredentialField {fieldCode:string;fieldLabel:string;required:boolean;defaultValue:string|null;sortOrder:number}
interface Carrier {carrierCode:string;carrierName:string;supportsCod:boolean;supportsPayOnDelivery:boolean;supportsInsurance:boolean;supportsCancel:boolean;supportsChildWaybill:boolean;supportsReturnReceipt:boolean;supportsLabelTemplate:boolean;productTypes:string[];credentialFields:CredentialField[]}
interface Account {id:number;warehouseId:number;carrierCode:string;carrierName:string;accountName:string;enabled:boolean;credentialConfigured:boolean}
interface Policy {_key:string;id?:number;warehouseId?:number;carrierCode:string;carrierName?:string;accountId:number;accountName?:string;priorityNo:number;autoSelect:boolean;enabled:boolean;payType:string;expType:string|null;printType:string;templateId:string|null;childTemplateId:string|null;backTemplateId:string|null;printerSiid:string|null;defaultCargo:string;defaultWeight:number|null}
interface Status {queryEnabled:boolean;subscriptionEnabled:boolean;trackCallbackReady:boolean;electronicWaybillApiEnabled:boolean;accountEncryptionKeyConfigured:boolean}
interface Sender {warehouseId:number;senderName:string;senderMobile:string;senderCompany:string;province:string;city:string;district:string;detailAddress:string}
const loading=ref(false),saving=ref(false),activeTab=ref('accounts')
// 当前表单数据实际所属仓库；与选中仓库不一致（含加载中/加载失败）时禁止保存
const loadedWarehouseId=ref<number|null>(null)
let loadSeq=0,policyKeySeq=0
function nextPolicyKey(){return 'policy-'+(++policyKeySeq)}
function blankSender(warehouseId:number):Sender{return {warehouseId,senderName:'',senderMobile:'',senderCompany:'',province:'',city:'',district:'',detailAddress:''}}
function dataReady(){return !loading.value&&selectedWarehouseId.value!==null&&loadedWarehouseId.value===selectedWarehouseId.value}
const warehouses=ref<Warehouse[]>([]),carriers=ref<Carrier[]>([]),accounts=ref<Account[]>([]),policies=ref<Policy[]>([])
const selectedWarehouseId=ref<number|null>(null),status=ref<Status|null>(null)
const accountDialog=ref(false),editingAccountId=ref<number|null>(null)
const accountForm=reactive({warehouseId:0,carrierCode:'',accountName:'',enabled:true,
  credentials:{partnerId:'',partnerKey:'',partnerSecret:'',partnerName:'',net:'',tbNet:'',code:'',checkMan:''}})
const sender=reactive<Sender>({warehouseId:0,senderName:'',senderMobile:'',senderCompany:'',province:'',city:'',district:'',detailAddress:''})
const selectedCarrier = computed(()=>carriers.value.find(c=>c.carrierCode===accountForm.carrierCode)||null)
function productsForCarrier(code:string){return carriers.value.find(c=>c.carrierCode===code)?.productTypes||[]}
function carrierSupportsTemplate(code:string){return carriers.value.find(c=>c.carrierCode===code)?.supportsLabelTemplate??true}
function credentialField(code:string){return selectedCarrier.value?.credentialFields.find(f=>f.fieldCode===code)||null}
function credentialLabel(code:string,fallback:string){return credentialField(code)?.fieldLabel||fallback}
function credentialDefault(code:string){return credentialField(code)?.defaultValue||''}
function carrierChanged(code:string){
  const carrier=carriers.value.find(c=>c.carrierCode===code)
  if(!carrier)return
  const credentials=accountForm.credentials as unknown as Record<string,string>
  for(const field of carrier.credentialFields){
    if(field.defaultValue&&!credentials[field.fieldCode])credentials[field.fieldCode]=field.defaultValue
  }
}
const canManage= computed(()=>auth.hasPermission('LOGISTICS_ACCOUNT_MANAGE'))
const canPolicy= computed(()=>auth.hasPermission('LOGISTICS_POLICY_MANAGE'))

async function request<T>(url:string,method:'get'|'post'|'put',body?:unknown):Promise<T>{
  const response=method==='get'?await http.get<ApiResponse<T>>(url):method==='post'?await http.post<ApiResponse<T>>(url,body):await http.put<ApiResponse<T>>(url,body)
  if(response.data.code!=='SUCCESS')throw new Error(response.data.message)
  return response.data.data
}
async function loadWarehouses(){
  warehouses.value=await request<Warehouse[]>('/v1/admin/warehouse','get')
  if(!selectedWarehouseId.value)selectedWarehouseId.value=warehouses.value.find(w=>w.status===1&&w.isDefault)?.id||warehouses.value.find(w=>w.status===1)?.id||null
}
async function load(){
  if(!selectedWarehouseId.value)return
  const seq=++loadSeq
  const id=selectedWarehouseId.value
  // 切仓立即清空旧仓表单，避免旧数据在新仓界面上被保存
  loading.value=true
  loadedWarehouseId.value=null
  accounts.value=[]
  policies.value=[]
  Object.assign(sender,blankSender(id))
  accountDialog.value=false
  const current=()=>seq===loadSeq&&selectedWarehouseId.value===id
  try{
    const [accountRows,policyRows,senderRow,statusRow]=await Promise.all([
      request<Account[]>(base+'/accounts?warehouseId='+id,'get'),
      request<Policy[]>(base+'/policies?warehouseId='+id,'get'),
      request<Sender|null>(base+'/sender?warehouseId='+id,'get'),
      request<Status>(base+'/status','get')
    ])
    if(!current())return
    // 响应数据必须属于所选仓库，否则整批丢弃、保持禁保存
    if(accountRows.some(a=>a.warehouseId!==id)||policyRows.some(p=>p.warehouseId!=null&&p.warehouseId!==id)||(senderRow&&senderRow.warehouseId!==id)){
      throw new Error('仓库数据归属不一致，已停止载入，请重新选择仓库')
    }
    accounts.value=accountRows
    policies.value=policyRows.map(p=>({...p,_key:p.id!=null?'policy-id-'+p.id:nextPolicyKey()}))
    Object.assign(sender,senderRow||blankSender(id))
    status.value=statusRow
    loadedWarehouseId.value=id
  }catch(e){
    if(!current())return
    loadedWarehouseId.value=null
    ElMessage.error(getErrorMessage(e))
  }
  finally{if(seq===loadSeq)loading.value=false}
}
function resetAccount(){
  editingAccountId.value=null
  Object.assign(accountForm,{warehouseId:selectedWarehouseId.value||0,carrierCode:'',accountName:'',enabled:true,
    credentials:{partnerId:'',partnerKey:'',partnerSecret:'',partnerName:'',net:'',tbNet:'',code:'',checkMan:''}})
}
function openCreateAccount(){if(!dataReady()){ElMessage.warning('仓库数据尚未载入完成');return}resetAccount();accountDialog.value=true}
function openEditAccount(row:Account){
  if(!dataReady()||row.warehouseId!==selectedWarehouseId.value){ElMessage.warning('账号不属于当前仓库，已停止打开');return}
  editingAccountId.value=row.id
  Object.assign(accountForm,{warehouseId:row.warehouseId,carrierCode:row.carrierCode,accountName:row.accountName,enabled:row.enabled,
    credentials:{partnerId:'',partnerKey:'',partnerSecret:'',partnerName:'',net:'',tbNet:'',code:'',checkMan:''}})
  accountDialog.value=true
}
async function saveAccount(){
  if(!canManage.value||saving.value)return
  if(!dataReady()||accountForm.warehouseId!==selectedWarehouseId.value){ElMessage.warning('仓库已切换或数据未载入，已停止保存');return}
  saving.value=true
  try{
    const payload={warehouseId:accountForm.warehouseId,carrierCode:accountForm.carrierCode,accountName:accountForm.accountName,
      enabled:accountForm.enabled,credentials:accountForm.credentials}
    if(editingAccountId.value)await request<Account>(base+'/accounts/'+editingAccountId.value,'put',payload)
    else await request<Account>(base+'/accounts','post',payload)
    accountDialog.value=false;ElMessage.success('快递网点账号已安全保存');await load()
  }catch(e){ElMessage.error(getErrorMessage(e))}
  finally{saving.value=false}
}
async function disableAccount(row:Account){
  if(!canManage.value)return
  if(!dataReady()||row.warehouseId!==selectedWarehouseId.value){ElMessage.warning('账号不属于当前仓库，已停止操作');return}
  try{
    await ElMessageBox.confirm('停用后，该账号不再参与快递自动选择；已生成的运单仍保留。','停用快递账号')
    if(!dataReady()||row.warehouseId!==selectedWarehouseId.value){ElMessage.warning('仓库已切换，已停止停用');return}
    await request<void>(base+'/accounts/'+row.id+'/disable','post')
    ElMessage.success('账号已停用');await load()
  }catch(e){if(e!=='cancel'&&e!=='close')ElMessage.error(getErrorMessage(e))}
}
async function saveSender(){
  if(!canManage.value||saving.value)return
  if(!dataReady()||sender.warehouseId!==selectedWarehouseId.value){ElMessage.warning('仓库数据尚未载入完成，已停止保存');return}
  const warehouseId=loadedWarehouseId.value
  saving.value=true
  try{
    await request<Sender>(base+'/sender','put',{...sender,warehouseId})
    ElMessage.success('仓库寄件人资料已保存');await load()
  }catch(e){ElMessage.error(getErrorMessage(e))}
  finally{saving.value=false}
}
function addPolicy(){
  if(!dataReady()){ElMessage.warning('仓库数据尚未载入完成');return}
  const account=accounts.value.find(a=>a.enabled&&a.warehouseId===selectedWarehouseId.value)
  if(!account){ElMessage.warning('请先为该仓库新增并启用快递网点账号');return}
  const productTypes=productsForCarrier(account.carrierCode)
  policies.value.push({_key:nextPolicyKey(),warehouseId:selectedWarehouseId.value||0,carrierCode:account.carrierCode,accountId:account.id,
    priorityNo:policies.value.length+1,autoSelect:true,enabled:true,payType:'SHIPPER',expType:productTypes[0]||'标准快递',
    printType:carrierSupportsTemplate(account.carrierCode)?'IMAGE':'NON',templateId:'',childTemplateId:'',backTemplateId:'',printerSiid:'',
    defaultCargo:'服装',defaultWeight:null})
}
function accountChanged(row:Policy){
  const account=accounts.value.find(a=>a.id===row.accountId)
  if(account){
    row.carrierCode=account.carrierCode
    const products=productsForCarrier(row.carrierCode)
    if(products.length&&!products.includes(row.expType||''))row.expType=products[0]
    if(!carrierSupportsTemplate(row.carrierCode))row.printType='NON'
  }
}
async function savePolicies(){
  if(!canPolicy.value||saving.value)return
  if(!dataReady()){ElMessage.warning('仓库数据尚未载入完成，已停止保存');return}
  const warehouseId=loadedWarehouseId.value
  if(policies.value.some(p=>(p.warehouseId!=null&&p.warehouseId!==warehouseId)||!accounts.value.some(a=>a.id===p.accountId&&a.warehouseId===warehouseId))){
    ElMessage.warning('策略或快递账号不属于当前仓库，已停止保存');return
  }
  saving.value=true
  try{
    const payload={warehouseId,policies:policies.value.map(p=>({
      accountId:p.accountId,carrierCode:p.carrierCode,priorityNo:p.priorityNo,autoSelect:p.autoSelect,enabled:p.enabled,
      payType:p.payType,expType:p.expType,printType:p.printType,templateId:p.templateId,
      childTemplateId:p.childTemplateId,backTemplateId:p.backTemplateId,printerSiid:p.printerSiid,
      defaultCargo:p.defaultCargo,defaultWeight:p.defaultWeight
    }))}
    const saved=await request<Policy[]>(base+'/policies','put',payload)
    // 保存期间切了仓库：返回的旧仓策略不能覆盖新仓表单
    if(selectedWarehouseId.value===warehouseId&&loadedWarehouseId.value===warehouseId){
      policies.value=saved.map(p=>({...p,_key:p.id!=null?'policy-id-'+p.id:nextPolicyKey()}))
    }
    ElMessage.success('仓库快递优先级已保存')
  }catch(e){ElMessage.error(getErrorMessage(e))}
  finally{saving.value=false}
}
onMounted(async()=>{try{carriers.value=await request<Carrier[]>(base+'/carriers','get');await loadWarehouses();await load()}catch(e){ElMessage.error(getErrorMessage(e))}})
</script>

<template>
  <el-card v-loading="loading">
    <template #header><div style="display:flex;align-items:center;justify-content:space-between;gap:12px;flex-wrap:wrap"><strong>快递100账号与仓库策略</strong><el-select v-model="selectedWarehouseId" placeholder="选择仓库" style="width:220px" @change="load"><el-option v-for="w in warehouses.filter(x=>x.status===1)" :key="w.id" :label="w.name+'（'+w.code+'）'" :value="w.id"/></el-select></div></template>
    <el-alert v-if="status" :closable="false" type="info" style="margin-bottom:14px">
      <template #title>接口状态（不显示密钥原文）</template>
      <div style="display:flex;gap:8px;flex-wrap:wrap">
        <el-tag :type="status.queryEnabled?'success':'info'">轨迹查询：{{status.queryEnabled?'已启用':'未启用'}}</el-tag>
        <el-tag :type="status.subscriptionEnabled?'success':'info'">轨迹订阅：{{status.subscriptionEnabled?'已启用':'未启用'}}</el-tag>
        <el-tag :type="status.electronicWaybillApiEnabled?'success':'warning'">电子面单API：{{status.electronicWaybillApiEnabled?'已启用':'未启用/缺少企业授权凭证'}}</el-tag>
        <el-tag :type="status.accountEncryptionKeyConfigured?'success':'danger'">账号加密密钥：{{status.accountEncryptionKeyConfigured?'已配置':'未配置'}}</el-tag>
      </div>
    </el-alert>
    <el-alert type="warning" :closable="false" title="快递网点账号（partnerId / partnerKey / partnerSecret）与快递100 API Key / Secret 是两套凭证。所有网点账号密钥只以 AES-256-GCM 密文存储；修改时留空的凭证字段保持原值。"/>
    <el-tabs v-model="activeTab" style="margin-top:12px">
      <el-tab-pane label="快递网点账号" name="accounts">
        <div style="display:flex;justify-content:flex-end;margin-bottom:10px"><el-button v-if="canManage" type="primary" :disabled="loading||loadedWarehouseId!==selectedWarehouseId" @click="openCreateAccount">新增快递账号</el-button></div>
        <el-table :data="accounts" row-key="id">
          <el-table-column prop="carrierName" label="快递公司" min-width="140"/>
          <el-table-column prop="accountName" label="账号名称" min-width="160"/>
          <el-table-column label="网点凭证" min-width="130"><template #default="{row}"><el-tag :type="row.credentialConfigured?'success':'danger'">{{row.credentialConfigured?'已加密保存':'未配置'}}</el-tag></template></el-table-column>
          <el-table-column label="状态"><template #default="{row}"><el-tag :type="row.enabled?'success':'info'">{{row.enabled?'启用':'停用'}}</el-tag></template></el-table-column>
          <el-table-column label="操作" width="180"><template #default="{row}"><el-button v-if="canManage" link type="primary" @click="openEditAccount(row)">修改</el-button><el-button v-if="canManage&&row.enabled" link type="danger" @click="disableAccount(row)">停用</el-button></template></el-table-column>
        </el-table>
      </el-tab-pane>
      <el-tab-pane label="承运商字典" name="dictionary">
        <el-alert type="info" :closable="false" title="产品类型、账号字段和业务能力来自快递100参数字典。字典表示平台支持范围，不代表当前网点账号已授权；下单仍以账号配置及快递100实际响应为准。"/>
        <el-table :data="carriers" row-key="carrierCode" style="margin-top:10px">
          <el-table-column prop="carrierName" label="快递公司" min-width="130"/>
          <el-table-column prop="carrierCode" label="编码" min-width="150"/>
          <el-table-column label="产品类型 expType" min-width="280"><template #default="{row}">{{row.productTypes?.join('、')||'按网点协议填写'}}</template></el-table-column>
          <el-table-column label="代收货款" width="95"><template #default="{row}"><el-tag :type="row.supportsCod?'success':'info'">{{row.supportsCod?'支持':'未列明'}}</el-tag></template></el-table-column>
          <el-table-column label="到付" width="80"><template #default="{row}"><el-tag :type="row.supportsPayOnDelivery?'success':'info'">{{row.supportsPayOnDelivery?'支持':'未列明'}}</el-tag></template></el-table-column>
          <el-table-column label="保价" width="80"><template #default="{row}"><el-tag :type="row.supportsInsurance?'success':'info'">{{row.supportsInsurance?'支持':'未列明'}}</el-tag></template></el-table-column>
          <el-table-column label="取消" width="80"><template #default="{row}"><el-tag :type="row.supportsCancel?'success':'info'">{{row.supportsCancel?'支持':'未列明'}}</el-tag></template></el-table-column>
          <el-table-column label="子母单" width="90"><template #default="{row}">{{row.supportsChildWaybill?'支持':'未列明'}}</template></el-table-column>
          <el-table-column label="回单" width="80"><template #default="{row}">{{row.supportsReturnReceipt?'支持':'未列明'}}</template></el-table-column>
          <el-table-column label="面单模板" width="110"><template #default="{row}"><el-tag :type="row.supportsLabelTemplate?'success':'warning'">{{row.supportsLabelTemplate?'接口返回':'网点打印'}}</el-tag></template></el-table-column>
        </el-table>
      </el-tab-pane>
      <el-tab-pane label="仓库寄件人" name="sender">
        <el-form label-width="125px" style="max-width:760px">
          <el-form-item label="寄件人姓名"><el-input v-model="sender.senderName" maxlength="64"/></el-form-item>
          <el-form-item label="寄件手机号"><el-input v-model="sender.senderMobile" maxlength="24"/></el-form-item>
          <el-form-item label="公司名称"><el-input v-model="sender.senderCompany" maxlength="128"/></el-form-item>
          <el-form-item label="省份"><el-input v-model="sender.province" maxlength="64"/></el-form-item>
          <el-form-item label="城市"><el-input v-model="sender.city" maxlength="64"/></el-form-item>
          <el-form-item label="区县"><el-input v-model="sender.district" maxlength="64"/></el-form-item>
          <el-form-item label="详细地址"><el-input v-model="sender.detailAddress" maxlength="255"/></el-form-item>
          <el-form-item><el-button type="primary" :disabled="!canManage||loading||loadedWarehouseId!==selectedWarehouseId" :loading="saving" @click="saveSender">保存寄件资料</el-button></el-form-item>
        </el-form>
      </el-tab-pane>
      <el-tab-pane label="快递优先级" name="policies">
        <el-alert type="info" :closable="false" title="优先级数字越小越先尝试。自动模式按优先级逐家尝试；只有快递100明确返回拒绝下单时才会切换下一家，网络超时或结果未知时会暂停，避免重复生成运单。指定快递公司时不会自动切换。"/>
        <div style="display:flex;justify-content:flex-end;gap:8px;margin:12px 0"><el-button :disabled="!canPolicy||loading||loadedWarehouseId!==selectedWarehouseId" @click="addPolicy">添加策略</el-button><el-button type="primary" :disabled="!canPolicy||loading||loadedWarehouseId!==selectedWarehouseId" :loading="saving" @click="savePolicies">保存优先级</el-button></div>
        <el-table :data="policies" row-key="_key">
          <el-table-column label="优先级" width="90"><template #default="{row}"><el-input-number v-model="row.priorityNo" :min="1" :max="99" :disabled="!canPolicy" controls-position="right" style="width:76px"/></template></el-table-column>
          <el-table-column label="快递账号" min-width="200"><template #default="{row}"><el-select v-model="row.accountId" :disabled="!canPolicy" style="width:100%" @change="accountChanged(row)"><el-option v-for="a in accounts.filter(x=>x.enabled)" :key="a.id" :value="a.id" :label="a.carrierName+' - '+a.accountName"/></el-select></template></el-table-column>
          <el-table-column label="自动备选" width="100"><template #default="{row}"><el-switch v-model="row.autoSelect" :disabled="!canPolicy"/></template></el-table-column>
          <el-table-column label="启用" width="80"><template #default="{row}"><el-switch v-model="row.enabled" :disabled="!canPolicy"/></template></el-table-column>
          <el-table-column label="付款方式" width="125"><template #default="{row}"><el-select v-model="row.payType" :disabled="!canPolicy"><el-option label="寄方付" value="SHIPPER"/><el-option label="到付" value="CONSIGNEE"/><el-option label="月结" value="MONTHLY"/><el-option label="第三方付" value="THIRDPARTY"/></el-select></template></el-table-column>
          <el-table-column label="产品类型 expType" min-width="180"><template #default="{row}"><el-select v-model="row.expType" :disabled="!canPolicy" filterable allow-create default-first-option placeholder="选择或填写产品类型" style="width:100%"><el-option v-for="v in productsForCarrier(row.carrierCode)" :key="v" :label="v" :value="v"/></el-select></template></el-table-column>
          <el-table-column label="打印模式" width="145"><template #default="{row}"><el-select v-model="row.printType" :disabled="!canPolicy"><el-option label="图片/本地" value="IMAGE" :disabled="!carrierSupportsTemplate(row.carrierCode)"/><el-option label="HTML/本地" value="HTML" :disabled="!carrierSupportsTemplate(row.carrierCode)"/><el-option label="云打印" value="CLOUD" :disabled="!carrierSupportsTemplate(row.carrierCode)"/><el-option label="先下单后打印" value="ORDERFIRST" :disabled="!carrierSupportsTemplate(row.carrierCode)"/><el-option label="只下单/网点打印" value="NON"/></el-select></template></el-table-column>
          <el-table-column label="模板ID" min-width="150"><template #default="{row}"><el-input v-model="row.templateId" :disabled="!canPolicy" placeholder="快递100模板ID"/></template></el-table-column>
          <el-table-column label="打印机SIID" min-width="140"><template #default="{row}"><el-input v-model="row.printerSiid" :disabled="!canPolicy" placeholder="云打印设备"/></template></el-table-column>
          <el-table-column label="默认货物" min-width="110"><template #default="{row}"><el-input v-model="row.defaultCargo" :disabled="!canPolicy"/></template></el-table-column>
          <el-table-column label="默认重量KG" min-width="120"><template #default="{row}"><el-input-number v-model="row.defaultWeight" :min="0.001" :precision="3" :disabled="!canPolicy"/></template></el-table-column>
          <el-table-column label="操作" width="75"><template #default="{ $index }"><el-button link type="danger" :disabled="!canPolicy" @click="policies.splice($index,1)">删除</el-button></template></el-table-column>
        </el-table>
      </el-tab-pane>
    </el-tabs>
  </el-card>

  <el-dialog v-model="accountDialog" :title="editingAccountId?'修改快递网点账号':'新增快递网点账号'" width="min(680px,95vw)">
    <el-form label-width="135px">
      <el-form-item label="快递公司"><el-select v-model="accountForm.carrierCode" filterable :disabled="!!editingAccountId" style="width:100%" @change="carrierChanged"><el-option v-for="c in carriers" :key="c.carrierCode" :label="c.carrierName+'（'+c.carrierCode+'）'" :value="c.carrierCode"/></el-select></el-form-item>
      <el-alert v-if="selectedCarrier" type="info" :closable="false" :title="'本公司账号字段：'+selectedCarrier.credentialFields.map(f=>f.fieldLabel+(f.required?'（必填）':'')).join('、')"/>
      <el-form-item label="账号名称"><el-input v-model="accountForm.accountName" maxlength="96" placeholder="例如：顺丰华东仓月结账号"/></el-form-item>
      <el-form-item :label="credentialLabel('partnerId','partnerId')" :required="!!credentialField('partnerId')?.required"><el-input v-model="accountForm.credentials.partnerId" maxlength="128" show-password :placeholder="credentialDefault('partnerId')?'固定值：'+credentialDefault('partnerId')+'；可留空自动填入':'快递网点提供；修改时留空保留原值'"/></el-form-item>
      <el-form-item :label="credentialLabel('partnerKey','partnerKey')" :required="!!credentialField('partnerKey')?.required"><el-input v-model="accountForm.credentials.partnerKey" maxlength="256" show-password placeholder="按快递公司要求填写"/></el-form-item>
      <el-form-item :label="credentialLabel('partnerSecret','partnerSecret')" :required="!!credentialField('partnerSecret')?.required"><el-input v-model="accountForm.credentials.partnerSecret" maxlength="256" show-password placeholder="按快递公司要求填写"/></el-form-item>
      <el-form-item :label="credentialLabel('partnerName','partnerName')" :required="!!credentialField('partnerName')?.required"><el-input v-model="accountForm.credentials.partnerName" maxlength="256"/></el-form-item>
      <el-form-item :label="credentialLabel('net','net 网点/授权')" :required="!!credentialField('net')?.required"><el-input v-model="accountForm.credentials.net" maxlength="256" placeholder="taobao/cainiao/jdalpha等平台授权，或网点名称"/></el-form-item>
      <el-form-item label="tbNet 网点信息"><el-input v-model="accountForm.credentials.tbNet" maxlength="256" placeholder="多网点授权时：网点名称,网点编号"/></el-form-item>
      <el-form-item :label="credentialLabel('code','code 承载编号')" :required="!!credentialField('code')?.required"><el-input v-model="accountForm.credentials.code" maxlength="256" :placeholder="credentialDefault('code')?'固定值：'+credentialDefault('code')+'；可留空自动填入':''"/></el-form-item>
      <el-form-item :label="credentialLabel('checkMan','checkMan 快递员')" :required="!!credentialField('checkMan')?.required"><el-input v-model="accountForm.credentials.checkMan" maxlength="256"/></el-form-item>
      <el-form-item label="启用账号"><el-switch v-model="accountForm.enabled"/></el-form-item>
    </el-form>
    <template #footer><el-button @click="accountDialog=false">取消</el-button><el-button type="primary" :loading="saving" @click="saveAccount">保存（密文存储）</el-button></template>
  </el-dialog>
</template>
