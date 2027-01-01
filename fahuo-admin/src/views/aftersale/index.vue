<script setup lang="ts">
import {onMounted,reactive,ref} from 'vue'
import { newRequestKey } from '../../utils/requestKey'
import {ElMessage,ElMessageBox} from 'element-plus'
import {http} from '../../api/http'
import type {ApiResponse} from '../../api/types'
import {getErrorMessage} from '../../api/error'
import {useAuthStore} from '../../stores/auth'
const auth=useAuthStore(),base='/v1/admin/aftersale/restocks'
interface Restock{id:number;orderId:number;orderNo:string;reason:string;status:string;createdBy:number;reviewedBy:number|null;reviewNote:string|null;createdAt:string}
interface Page{items:Restock[];total:number}
const rows=ref<Restock[]>([]),page=ref(1),total=ref(0),status=ref('PENDING'),dialog=ref(false),busy=ref(false),loading=ref(false)
const form=reactive({orderNo:'',requestKey:'',reason:'',physicalChecked:false})
const labels:Record<string,string>={PENDING:'待复核',APPROVED:'已恢复库存',REJECTED:'已驳回'}
let seq=0
async function load(){const n=++seq;loading.value=true;try{const {data}=await http.get<ApiResponse<Page>>(base,{params:{status:status.value||undefined,page:page.value,pageSize:20}});if(data.code!=='SUCCESS')throw new Error(data.message);if(n===seq){rows.value=data.data.items;total.value=data.data.total}}catch(e){if(n===seq){rows.value=[];total.value=0;ElMessage.error(getErrorMessage(e))}}finally{if(n===seq)loading.value=false}}
function search(){page.value=1;void load()}
function begin(){Object.assign(form,{orderNo:'',requestKey:newRequestKey(),reason:'',physicalChecked:false});dialog.value=true}
async function post(path:string,body:unknown){const {data}=await http.post<ApiResponse<Restock>>(base+path,body);if(data.code!=='SUCCESS')throw new Error(data.message);return data.data}
async function submit(){if(busy.value||!form.physicalChecked)return;busy.value=true;try{await post('',form);dialog.value=false;ElMessage.success('待独立复核，尚未恢复库存');await load()}catch(e){ElMessage.error(getErrorMessage(e))}finally{busy.value=false}}
async function review(row:Restock,approve:boolean){if(busy.value)return;busy.value=true;try{if(approve)await ElMessageBox.confirm('确认全额退款成功、未发货或已完整退回，全部实物已回原仓且可售，没有通过其他途径恢复过库存。','独立实物复核');const r=await ElMessageBox.prompt('填写核实凭证及说明','售后复核',{inputValidator:v=>!!v?.trim()&&v.length<=255||'请输入1至255字'});await post('/'+row.id+'/review',{approve,physicalChecked:approve,note:r.value});ElMessage.success('复核完成');await load()}catch(e){if(e!=='cancel'&&e!=='close')ElMessage.error(getErrorMessage(e))}finally{busy.value=false}}
onMounted(load)
</script>
<template>
 <el-card>
  <template #header><strong>全额退款库存恢复</strong></template>
  <el-alert title="仅已验证全额退款的正常订单。未发货须取消发货任务及有效运单；已发货须有整单可售退货验收。全部商品须在原仓且可售，不得重复人工入库。隔离商品禁止恢复可售库存。该功能不发起退款。" type="warning" :closable="false"/>
  <el-form inline style="margin-top:12px"><el-form-item label="状态"><el-select v-model="status" clearable style="width:150px"><el-option v-for="s in ['PENDING','APPROVED','REJECTED']" :key="s" :value="s" :label="labels[s]"/></el-select></el-form-item><el-form-item><el-button @click="search">查询</el-button><el-button v-if="auth.hasPermission('AFTERSALE_SUBMIT')" type="primary" @click="begin">提交库存恢复</el-button></el-form-item></el-form>
  <el-table :data="rows" v-loading="loading"><el-table-column prop="id" label="恢复单ID"/><el-table-column prop="orderNo" label="订单号" min-width="210"/><el-table-column prop="reason" label="实物核实说明" min-width="180"/><el-table-column label="状态" min-width="120"><template #default="{row}">{{labels[row.status]}}</template></el-table-column><el-table-column prop="createdBy" label="提交人"/><el-table-column prop="reviewedBy" label="复核人"/><el-table-column prop="reviewNote" label="复核说明" min-width="150"/><el-table-column prop="createdAt" label="时间" min-width="160"/><el-table-column label="操作" width="150"><template #default="{row}"><template v-if="row.status==='PENDING'&&auth.hasPermission('AFTERSALE_APPROVE')"><el-button link :disabled="busy" @click="review(row,true)">通过</el-button><el-button link :disabled="busy" @click="review(row,false)">驳回</el-button></template></template></el-table-column></el-table>
  <el-pagination v-model:current-page="page" :page-size="20" :total="total" layout="total,prev,pager,next" @current-change="load"/>
  <el-dialog v-model="dialog" title="全额退款库存恢复申请" width="min(620px,96vw)"><el-form label-width="105px"><el-form-item label="订单号"><el-input v-model="form.orderNo" maxlength="32"/></el-form-item><el-form-item label="实物凭证说明"><el-input v-model="form.reason" type="textarea" maxlength="255"/></el-form-item><el-form-item><el-checkbox v-model="form.physicalChecked">已确认全部商品回到原仓、可售且没有重复入库</el-checkbox></el-form-item></el-form><template #footer><el-button type="primary" :loading="busy" :disabled="!form.physicalChecked" @click="submit">提交复核</el-button></template></el-dialog>
 </el-card>
</template>
