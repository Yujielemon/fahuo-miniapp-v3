<script setup lang="ts">
import { onMounted, ref, reactive } from 'vue'
import { newRequestKey } from '../../utils/requestKey'
import { ElMessage, ElMessageBox } from 'element-plus'
import { http } from '../../api/http'
import type { ApiResponse } from '../../api/types'
import { getErrorMessage } from '../../api/error'
import { useAuthStore } from '../../stores/auth'
import { canReviewInventoryOperation } from '../../utils/exportFeedback'
const auth=useAuthStore(),base='/v1/admin/warehouse'
interface Warehouse {id:number;code:string;name:string;address:string|null;status:number;isDefault:boolean;sortOrder:number}
interface Stock {warehouseId:number;warehouseName:string;skuId:number;skuCode:string;productName:string;colorName:string|null;sizeName:string|null;onHand:number;reserved:number;available:number;warningQty:number|null}
interface SkuOption {skuId:number;skuCode:string;productName:string;styleCode:string;colorName:string|null;sizeName:string|null;skuStatus:number;productStatus:number}
interface Operation {id:number;type:string;warehouseId:number;targetWarehouseId:number|null;skuId:number;quantity:number;reason:string;status:string;submitterId:number;reviewerId:number|null;reviewNote:string|null;createdAt:string}
interface Flow {id:number;warehouseId:number;skuId:number;type:string;onHandDelta:number;reservedDelta:number;referenceType:string;referenceId:number;createdAt:string}
interface Page<T>{items:T[];total:number}
const warehouses=ref<Warehouse[]>([]),stocks=ref<Stock[]>([]),operations=ref<Operation[]>([]),flows=ref<Flow[]>([])
const skuOptions=ref<SkuOption[]>([]),skuOptionsLoading=ref(false)
const tab=ref('stocks'),busy=ref(false),warehouseId=ref<number>(),skuId=ref<number>(),warningOnly=ref(false),opStatus=ref('PENDING')
const page=ref(1),total=ref(0),loading=ref(false)
const warehouseDialog=ref(false),operationDialog=ref(false),editingId=ref<number|null>(null)
const wh=reactive({code:'',name:'',address:'',status:1,isDefault:false,sortOrder:0})
const op=reactive<{requestKey:string;type:string;warehouseId:number|undefined;targetWarehouseId:number|undefined;skuId:number|undefined;quantity:number;reason:string}>({requestKey:'',type:'INBOUND',warehouseId:undefined,targetWarehouseId:undefined,skuId:undefined,quantity:1,reason:''})
const types:Record<string,string>={INBOUND:'入库',OUTBOUND:'非销售出库',TRANSFER:'仓库调拨',STOCKTAKE:'账面盘点',PENDING:'待审批',APPROVED:'已通过',REJECTED:'已驳回'}
let seq=0,skuSeq=0
function skuSpecText(row:SkuOption):string{
  const parts=[row.colorName,row.sizeName].filter((value):value is string=>Boolean(value))
  return parts.join(' / ')||row.styleCode
}
function skuLabel(row:SkuOption):string{return `${row.productName} · ${skuSpecText(row)}`}
async function loadSkuOptions(query=''):Promise<void>{
  const request=++skuSeq;skuOptionsLoading.value=true
  try{
    const {data}=await http.get<ApiResponse<Page<SkuOption>>>(base+'/skus',{params:{q:query.trim()||undefined,page:1,pageSize:100}})
    if(data.code!=='SUCCESS')throw new Error(data.message)
    if(request!==skuSeq)return
    const selectedIds=new Set<number>()
    if(typeof skuId.value==='number')selectedIds.add(skuId.value)
    if(typeof op.skuId==='number')selectedIds.add(op.skuId)
    const retained=skuOptions.value.filter(item=>selectedIds.has(item.skuId))
    const merged=new Map<number,SkuOption>()
    for(const item of [...retained,...data.data.items])merged.set(item.skuId,item)
    skuOptions.value=Array.from(merged.values())
  }catch(e){if(request===skuSeq)ElMessage.error(getErrorMessage(e))}
  finally{if(request===skuSeq)skuOptionsLoading.value=false}
}
async function listWarehouses(){const {data}=await http.get<ApiResponse<Warehouse[]>>(base);if(data.code!=='SUCCESS')throw new Error(data.message);warehouses.value=data.data}
async function load(){
  const n=++seq;loading.value=true
  try{
    if(tab.value==='warehouses'){await listWarehouses();return}
    const params={warehouseId:warehouseId.value,skuId:skuId.value,page:page.value,pageSize:20}
    if(tab.value==='stocks'){const {data}=await http.get<ApiResponse<Page<Stock>>>(base+'/stocks',{params:{...params,warningOnly:warningOnly.value}});if(data.code!=='SUCCESS')throw new Error(data.message);if(n===seq){stocks.value=data.data.items;total.value=data.data.total}}
    if(tab.value==='operations'){const {data}=await http.get<ApiResponse<Page<Operation>>>(base+'/operations',{params:{page:page.value,pageSize:20,status:opStatus.value||undefined}});if(data.code!=='SUCCESS')throw new Error(data.message);if(n===seq){operations.value=data.data.items;total.value=data.data.total}}
    if(tab.value==='flows'){const {data}=await http.get<ApiResponse<Page<Flow>>>(base+'/flows',{params});if(data.code!=='SUCCESS')throw new Error(data.message);if(n===seq){flows.value=data.data.items;total.value=data.data.total}}
  }catch(e){if(n===seq){stocks.value=[];operations.value=[];flows.value=[];total.value=0;ElMessage.error(getErrorMessage(e))}}
  finally{if(n===seq)loading.value=false}
}
function search(){page.value=1;void load()}
function editWarehouse(row?:Warehouse){editingId.value=row?.id??null;Object.assign(wh,row?{code:row.code,name:row.name,address:row.address||'',status:row.status,isDefault:row.isDefault,sortOrder:row.sortOrder}:{code:'',name:'',address:'',status:1,isDefault:false,sortOrder:0});warehouseDialog.value=true}
async function saveWarehouse(){
  if(busy.value)return;busy.value=true
  try{const {data}=editingId.value?await http.put<ApiResponse<Warehouse>>(base+'/'+editingId.value,wh):await http.post<ApiResponse<Warehouse>>(base,wh);if(data.code!=='SUCCESS')throw new Error(data.message);warehouseDialog.value=false;ElMessage.success('仓库已保存');await listWarehouses();await load()}
  catch(e){ElMessage.error(getErrorMessage(e))}finally{busy.value=false}
}
async function newOperation(){
  try{
    if(!warehouses.value.length)await listWarehouses()
    if(!warehouses.value.some(w=>w.status===1)){
      await ElMessageBox.confirm('还没有启用的仓库，库存操作必须先有仓库。是否现在去「仓库资料」新建仓库？','提示',{confirmButtonText:'去建仓库',cancelButtonText:'取消',type:'warning'})
      tab.value='warehouses';search();editWarehouse();return
    }
    Object.assign(op,{requestKey:newRequestKey(),type:'INBOUND',warehouseId:warehouseId.value??warehouses.value.find(w=>w.isDefault&&w.status===1)?.id??warehouses.value.find(w=>w.status===1)?.id,targetWarehouseId:undefined,skuId:skuId.value,quantity:1,reason:''})
    operationDialog.value=true
    void loadSkuOptions()
  }catch(e){if(e!=='cancel'&&e!=='close')ElMessage.error(getErrorMessage(e))}
}
async function submit(){
  if(busy.value)return
  if(op.warehouseId==null){ElMessage.warning('请选择仓库');return}
  if(op.skuId==null){ElMessage.warning('请选择商品规格');return}
  if(op.type==='TRANSFER'&&(op.targetWarehouseId==null||op.targetWarehouseId===op.warehouseId)){ElMessage.warning('请选择不同的目标仓库');return}
  if(!Number.isInteger(op.quantity)||(op.type==='STOCKTAKE'?op.quantity<0:op.quantity<=0)){ElMessage.warning('请输入有效的库存数量');return}
  if(!op.reason.trim()){ElMessage.warning('请填写业务说明');return}
  busy.value=true
  try{const {data}=await http.post<ApiResponse<Operation>>(base+'/operations',{...op,reason:op.reason.trim(),targetWarehouseId:op.type==='TRANSFER'?op.targetWarehouseId:null});if(data.code!=='SUCCESS')throw new Error(data.message);operationDialog.value=false;ElMessage.success('库存操作单已提交，库存尚未变动');tab.value='operations';search()}
  catch(e){ElMessage.error(getErrorMessage(e))}finally{busy.value=false}
}
async function review(row:Operation,approve:boolean){
  if(busy.value)return;busy.value=true
  try{const result=await ElMessageBox.prompt(approve?'审批通过后将立即更新账面库存。请核实数量与业务凭证。':'填写驳回说明','库存审批',{inputValidator:v=>!!v?.trim()&&v.length<=255||'请输入1至255字'});const {data}=await http.post<ApiResponse<Operation>>(base+'/operations/'+row.id+'/review',{approve,note:result.value});if(data.code!=='SUCCESS')throw new Error(data.message);ElMessage.success('审批已记录');await load()}
  catch(e){if(e!=='cancel'&&e!=='close')ElMessage.error(getErrorMessage(e))}finally{busy.value=false}
}
async function warning(row:Stock){
  if(busy.value)return;busy.value=true
  try{const result=await ElMessageBox.prompt('输入非负整数，留空关闭预警','可用库存预警',{inputValue:row.warningQty==null?'':String(row.warningQty),inputValidator:v=>!v||(/^\d+$/.test(v)&&Number(v)<=1000000000)||'请输入有效数量'});const {data}=await http.put<ApiResponse<boolean>>(base+'/stocks/'+row.warehouseId+'/'+row.skuId+'/warning',{quantity:result.value?Number(result.value):null});if(data.code!=='SUCCESS')throw new Error(data.message);await load()}
  catch(e){if(e!=='cancel'&&e!=='close')ElMessage.error(getErrorMessage(e))}finally{busy.value=false}
}
onMounted(async()=>{try{await listWarehouses()}catch(e){ElMessage.error(getErrorMessage(e))}await Promise.all([load(),loadSkuOptions()])})
</script>
<template>
  <el-card>
    <template #header><strong>仓库及库存管理中心</strong></template>
    <el-alert title="账面库存已在订单支付成功时扣减。非销售出库不得用于重复扣减销售订单；人工库存操作须经审批后生效，不得占用订单预占量。" type="warning" :closable="false"/>
    <el-tabs v-model="tab" @tab-change="search">
      <el-tab-pane label="SKU库存" name="stocks"/><el-tab-pane label="仓库资料" name="warehouses"/><el-tab-pane label="库存操作单" name="operations"/><el-tab-pane label="库存流水" name="flows"/>
    </el-tabs>
    <el-form inline>
      <template v-if="tab==='stocks'||tab==='flows'">
        <el-form-item label="仓库"><el-select v-model="warehouseId" clearable style="width:180px"><el-option v-for="w in warehouses" :key="w.id" :label="w.name" :value="w.id"/></el-select></el-form-item>
        <el-form-item label="商品规格">
          <el-select v-model="skuId" filterable remote clearable :remote-method="loadSkuOptions" :loading="skuOptionsLoading" placeholder="搜索商品名称或规格编号" style="width:260px">
            <el-option v-for="s in skuOptions" :key="s.skuId" :value="s.skuId" :label="skuLabel(s)">
              <div class="sku-option">
                <div class="sku-option-main">
                  <span>{{skuLabel(s)}}</span>
                  <el-tag v-if="s.skuStatus!==1" size="small" type="info">规格停用</el-tag>
                  <el-tag v-else-if="s.productStatus!==1" size="small" type="warning">商品下架</el-tag>
                </div>
                <small :title="s.skuCode">{{s.skuCode}}</small>
              </div>
            </el-option>
          </el-select>
        </el-form-item>
        <el-form-item v-if="tab==='stocks'"><el-checkbox v-model="warningOnly">仅预警</el-checkbox></el-form-item>
      </template>
      <el-form-item v-if="tab==='operations'" label="状态"><el-select v-model="opStatus" clearable style="width:130px"><el-option v-for="s in ['PENDING','APPROVED','REJECTED']" :key="s" :value="s" :label="types[s]"/></el-select></el-form-item>
      <el-form-item><el-button @click="search">刷新/查询</el-button><el-button v-if="tab==='warehouses'&&auth.hasPermission('WAREHOUSE_MANAGE')" type="primary" @click="editWarehouse()">新增仓库</el-button><el-button v-if="auth.hasPermission('INVENTORY_SUBMIT')" type="primary" @click="newOperation">新增库存操作</el-button></el-form-item>
    </el-form>
    <el-table v-if="tab==='stocks'" :data="stocks" v-loading="loading" stripe>
      <el-table-column prop="warehouseName" label="仓库" min-width="120"/>
      <el-table-column prop="skuId" label="SKU ID" width="85"/>
      <el-table-column label="商品规格" min-width="170">
        <template #default="{row}">
          <div class="sku-stock-cell">
            <strong>{{row.productName}}</strong>
            <span>{{[row.colorName,row.sizeName].filter(Boolean).join(' / ')||'未设置规格'}}</span>
          </div>
        </template>
      </el-table-column>
      <el-table-column label="SKU编码" width="175">
        <template #default="{row}">
          <el-tooltip :content="row.skuCode" placement="top">
            <span class="sku-code-text">{{row.skuCode}}</span>
          </el-tooltip>
        </template>
      </el-table-column><el-table-column prop="onHand" label="账面库存"/><el-table-column prop="reserved" label="预占库存"/><el-table-column prop="available" label="可用库存"/><el-table-column prop="warningQty" label="预警阈值"/>
      <el-table-column label="预警" width="90"><template #default="{row}"><el-tag v-if="row.warningQty!=null&&row.available<=row.warningQty" type="warning">库存低</el-tag></template></el-table-column>
      <el-table-column v-if="auth.hasPermission('WAREHOUSE_MANAGE')" label="操作" width="110"><template #default="{row}"><el-button link @click="warning(row)">设置预警</el-button></template></el-table-column>
    </el-table>
    <el-table v-if="tab==='warehouses'" :data="warehouses" v-loading="loading">
      <el-table-column prop="id" label="ID" width="75"/><el-table-column prop="code" label="编码"/><el-table-column prop="name" label="名称"/><el-table-column prop="address" label="地址" min-width="180"/><el-table-column label="状态"><template #default="{row}">{{row.status===1?'启用':'停用'}}</template></el-table-column><el-table-column label="默认"><template #default="{row}">{{row.isDefault?'是':'否'}}</template></el-table-column><el-table-column prop="sortOrder" label="排序"/><el-table-column v-if="auth.hasPermission('WAREHOUSE_MANAGE')" label="操作"><template #default="{row}"><el-button link @click="editWarehouse(row)">编辑</el-button></template></el-table-column>
    </el-table>
    <el-table v-if="tab==='operations'" :data="operations" v-loading="loading">
      <el-table-column prop="id" label="库存单" width="80"/><el-table-column label="类型" min-width="115"><template #default="{row}">{{types[row.type]||row.type}}</template></el-table-column><el-table-column prop="warehouseId" label="仓库ID"/><el-table-column prop="targetWarehouseId" label="目标仓ID"/><el-table-column prop="skuId" label="SKU ID"/><el-table-column prop="quantity" label="数量"/><el-table-column prop="reason" label="业务说明" min-width="170"/><el-table-column label="状态"><template #default="{row}">{{types[row.status]||row.status}}</template></el-table-column><el-table-column prop="submitterId" label="提交人"/><el-table-column prop="reviewerId" label="审批人"/><el-table-column prop="reviewNote" label="审批说明" min-width="160"/><el-table-column label="操作" width="150"><template #default="{row}"><template v-if="row.status==='PENDING'&&auth.hasPermission('INVENTORY_APPROVE')&&canReviewInventoryOperation(auth.user, row.submitterId)"><el-button link :disabled="busy" @click="review(row,true)">通过</el-button><el-button link :disabled="busy" @click="review(row,false)">驳回</el-button></template><span v-else-if="row.status==='PENDING'&&auth.hasPermission('INVENTORY_APPROVE')">本人提交，须他人复核</span></template></el-table-column>
    </el-table>
    <el-table v-if="tab==='flows'" :data="flows" v-loading="loading">
      <el-table-column prop="id" label="流水ID"/><el-table-column prop="warehouseId" label="仓库ID"/><el-table-column prop="skuId" label="SKU ID"/><el-table-column prop="type" label="变更类型" min-width="135"/><el-table-column prop="onHandDelta" label="账面增减"/><el-table-column prop="reservedDelta" label="预占增减"/><el-table-column prop="referenceType" label="来源" min-width="170"/><el-table-column prop="referenceId" label="来源ID"/><el-table-column prop="createdAt" label="时间" min-width="180"/>
    </el-table>
    <el-pagination v-if="tab!=='warehouses'" v-model:current-page="page" :page-size="20" :total="total" layout="total, prev, pager, next" @current-change="load"/>
    <el-dialog v-model="warehouseDialog" title="仓库资料" width="min(600px,95vw)"><el-form label-width="100px"><el-form-item label="编码"><el-input v-model="wh.code" maxlength="48"/></el-form-item><el-form-item label="名称"><el-input v-model="wh.name" maxlength="128"/></el-form-item><el-form-item label="地址"><el-input v-model="wh.address" maxlength="255"/></el-form-item><el-form-item label="状态"><el-select v-model="wh.status"><el-option label="启用" :value="1"/><el-option label="停用" :value="0"/></el-select></el-form-item><el-form-item label="默认仓"><el-checkbox v-model="wh.isDefault"/></el-form-item><el-form-item label="排序"><el-input-number v-model="wh.sortOrder" :min="0"/></el-form-item></el-form><template #footer><el-button type="primary" :loading="busy" @click="saveWarehouse">保存</el-button></template></el-dialog>
    <el-dialog v-model="operationDialog" title="提交库存操作" width="min(620px,95vw)"><el-form label-width="105px"><el-form-item label="操作类型"><el-select v-model="op.type"><el-option v-for="t in ['INBOUND','OUTBOUND','TRANSFER','STOCKTAKE']" :key="t" :value="t" :label="types[t]"/></el-select></el-form-item><el-form-item label="仓库"><el-select v-model="op.warehouseId"><el-option v-for="w in warehouses.filter(w=>w.status===1)" :key="w.id" :value="w.id" :label="w.name"/></el-select></el-form-item><el-form-item v-if="op.type==='TRANSFER'" label="目标仓库"><el-select v-model="op.targetWarehouseId"><el-option v-for="w in warehouses.filter(w=>w.status===1&&w.id!==op.warehouseId)" :key="w.id" :value="w.id" :label="w.name"/></el-select></el-form-item><el-form-item label="商品规格">
        <el-select v-model="op.skuId" filterable remote clearable :remote-method="loadSkuOptions" :loading="skuOptionsLoading" placeholder="搜索商品名称或规格编号" style="width:100%">
          <el-option v-for="s in skuOptions" :key="s.skuId" :value="s.skuId" :label="skuLabel(s)">
            <div class="sku-option">
              <div class="sku-option-main">
                <span>{{skuLabel(s)}}</span>
                <el-tag v-if="s.skuStatus!==1" size="small" type="info">规格停用</el-tag>
                <el-tag v-else-if="s.productStatus!==1" size="small" type="warning">商品下架</el-tag>
              </div>
              <small :title="s.skuCode">{{s.skuCode}}</small>
            </div>
          </el-option>
        </el-select>
      </el-form-item><el-form-item :label="op.type==='STOCKTAKE'?'盘点目标数量':'变动数量'"><el-input-number v-model="op.quantity" :min="op.type==='STOCKTAKE'?0:1" :max="1000000000" :precision="0"/></el-form-item><el-form-item label="业务说明"><el-input v-model="op.reason" type="textarea" maxlength="255"/></el-form-item></el-form><template #footer><el-button type="primary" :loading="busy" @click="submit">提交库存操作</el-button></template></el-dialog>
  </el-card>
</template>

<style scoped lang="scss">
.sku-option,.sku-stock-cell{display:flex;flex-direction:column;gap:4px;min-width:0}
.sku-option-main{display:flex;align-items:center;gap:8px;min-width:0}
.sku-option-main span{overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.sku-option small{display:block;max-width:100%;overflow:hidden;color:#929dad;font-size:11px;text-overflow:ellipsis;white-space:nowrap}
.sku-stock-cell strong{overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.sku-stock-cell span{color:#929dad;font-size:12px}
.sku-code-text{display:block;max-width:155px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
</style>