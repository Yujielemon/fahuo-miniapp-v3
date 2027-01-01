<script setup lang="ts">
import {onMounted,ref,reactive} from 'vue'
import {ElMessage,ElMessageBox} from 'element-plus'
import {http} from '../../api/http'
import type {ApiResponse} from '../../api/types'
import {getErrorMessage} from '../../api/error'
import {useAuthStore} from '../../stores/auth'
import {canApproveAftersaleFinance} from '../../utils/exportFeedback'
const auth=useAuthStore(),base='/v1/admin/aftersale/cases'
interface Case{id:number;orderId:number;orderNo:string;customerId:number;type:string;status:string;reason:string;amount:number;reviewedBy:number|null;reviewNote:string|null;returnInstruction:string|null;returnCarrier:string|null;returnTracking:string|null;inspectedBy:number|null;inspectionNote:string|null;disposition:string|null;financeBy:number|null;financeNote:string|null;refundNo:string|null;refundStatus:string|null;refundChannel:string|null;refundNos:string[];createdAt:string;orderStatus:string}
interface Page{items:Case[];total:number}
interface AuditEvent{actorType:string;actorId:number;action:string;createdAt:string}
const events=ref<AuditEvent[]>([])
const rows=ref<Case[]>([]),total=ref(0),page=ref(1),status=ref('PENDING'),busy=ref(false),loading=ref(false),visible=ref(false),detail=ref<Case|null>(null)
const reviewVisible=ref(false),inspectVisible=ref(false)
const reviewForm=reactive({approve:true,note:'',instruction:''})
const inspectForm=reactive({disposition:'SELLABLE',allReceived:false,note:''})
const labels:Record<string,string>={PENDING:'待审核',ACCEPTED:'已同意',RETURN_SENT:'已登记退货',INSPECTED:'已验收',APPROVED:'资金已批准',REJECTED:'已驳回',CANCELLED:'已撤销',REFUND_ONLY:'仅退款',RETURN_REFUND:'退货退款',SELLABLE:'全部可售',QUARANTINE:'整单隔离',CREATING:'待执行退款',UNKNOWN:'结果待核实',PROCESSING:'退款中',SUCCESS:'退款成功',CLOSED:'退款关闭待处理',ABNORMAL:'退款异常待人工',PAYMENT:'普通支付',SHARE:'分享预付',PARTIAL_REFUND:'部分退款',EXCHANGE:'换货',REFUNDED:'已退款结案'}
const refundLabels:Record<string,string>={...labels,PENDING:'待执行退款'}
let seq=0,detailSeq=0
async function get<T>(path:string,params?:Record<string,unknown>){const {data}=await http.get<ApiResponse<T>>(base+path,{params});if(data.code!=='SUCCESS')throw new Error(data.message);return data.data}
async function post<T>(path:string,body:unknown){const {data}=await http.post<ApiResponse<T>>(base+path,body);if(data.code!=='SUCCESS')throw new Error(data.message);return data.data}
async function load(){const n=++seq;loading.value=true;try{const r=await get<Page>('',{status:status.value||undefined,page:page.value,pageSize:20});if(n===seq){rows.value=r.items;total.value=r.total}}catch(e){if(n===seq){rows.value=[];total.value=0;ElMessage.error(getErrorMessage(e))}}finally{if(n===seq)loading.value=false}}
function search(){page.value=1;void load()}
async function open(id:number){const n=++detailSeq;visible.value=true;detail.value=null;events.value=[];try{const [r,audit]=await Promise.all([get<Case>('/'+id),get<AuditEvent[]>('/'+id+'/events')]);if(n===detailSeq){detail.value=r;events.value=audit}}catch(e){if(n===detailSeq)ElMessage.error(getErrorMessage(e))}}
async function run(fn:(id:number)=>Promise<void>){const id=detail.value?.id;if(!id||busy.value)return;busy.value=true;try{await fn(id);await load();if(visible.value&&detail.value?.id===id)await open(id)}catch(e){if(e!=='cancel'&&e!=='close')ElMessage.error(getErrorMessage(e))}finally{busy.value=false}}
function beginReview(approve:boolean){Object.assign(reviewForm,{approve,note:'',instruction:''});reviewVisible.value=true}
function saveReview(){void run(async id=>{await post<Case>('/'+id+'/review',reviewForm);reviewVisible.value=false;ElMessage.success('售后审核完成，不代表退款成功')})}
function beginInspect(){Object.assign(inspectForm,{disposition:'SELLABLE',allReceived:false,note:''});inspectVisible.value=true}
function saveInspect(){void run(async id=>{await post<Case>('/'+id+'/inspect',inspectForm);inspectVisible.value=false;ElMessage.success('验收已记录，尚未退款或入库')})}
function approve(){void run(async id=>{const r=await ElMessageBox.prompt('独立核实全额退款、原支付和实物凭证。批准后锁定唯一退款单，尚未调用微信。','资金审批',{inputValidator:v=>!!v?.trim()&&v.length<=255||'填写审批说明'});await post<Case>('/'+id+'/approve',{note:r.value});ElMessage.success('资金已批准，待执行退款')})}
function execute(){void run(async id=>{await ElMessageBox.confirm('将调用微信真实退款接口。若结果未知，先查询原单，重试仍使用同一退款号。','执行已批准退款');const r=await post<{status:string}>('/'+id+'/execute',{});ElMessage.info('退款状态：'+(refundLabels[r.status]||r.status))})}
function syncRefund(){void run(async id=>{const r=await post<{status:string}>('/'+id+'/sync',{});ElMessage.info('退款查询状态：'+(refundLabels[r.status]||r.status))})}
function confirmRebuild(){void run(async()=>{await ElMessageBox.confirm('仅微信确认已关闭（CLOSED）的退款可换新单号重建；异常（ABNORMAL）须走发起异常退款/商户平台处理，处理中/查无结果禁止重建。将先逐笔查单核实。','确认重建已关闭退款');let rebuilt=0;for(const no of detail.value?.refundNos||[]){const {data}=await http.get<ApiResponse<{status:string}>>('/v1/admin/finance/refunds/'+no);if(data.code==='SUCCESS'&&['ABNORMAL','CLOSED'].includes(data.data.status)){const r=await http.post<ApiResponse<{status:string}>>('/v1/admin/finance/refunds/'+no+'/confirm-rebuild',{});if(r.data.code!=='SUCCESS')throw new Error(r.data.message);rebuilt++}}ElMessage.info(rebuilt?'已确认重建 '+rebuilt+' 条已关闭退款':'没有可重建的退款单（异常退款须走异常退款处理）')})}
function closeQuarantine(){void run(async id=>{await ElMessageBox.confirm('核实全额退款及整单隔离，不增加可售库存。','隔离结案');await post<Case>('/'+id+'/close-quarantine',{});ElMessage.success('隔离结案完成')})}
onMounted(load)
</script>
<template>
 <el-card>
  <template #header><strong>售后及退款审批中心</strong></template>
  <el-alert title="仅正常整单全额售后；申请即阻止未发货订单履约。资金审批独立于商家审核和退货验收，批准不等于退款成功。部分退款及异常收款人工核实。" type="warning" :closable="false"/>
  <el-form inline style="margin-top:12px"><el-form-item label="状态"><el-select v-model="status" clearable style="width:150px"><el-option v-for="s in ['PENDING','ACCEPTED','RETURN_SENT','INSPECTED','APPROVED','REJECTED','CANCELLED']" :key="s" :value="s" :label="labels[s]"/></el-select></el-form-item><el-form-item><el-button @click="search">查询</el-button></el-form-item></el-form>
  <el-table :data="rows" v-loading="loading"><el-table-column prop="id" label="售后ID"/><el-table-column prop="orderNo" label="订单号" min-width="210"/><el-table-column label="类型"><template #default="{row}">{{labels[row.type]}}</template></el-table-column><el-table-column prop="amount" label="退款申请额"/><el-table-column prop="reason" label="原因" min-width="150"/><el-table-column label="售后状态" min-width="130"><template #default="{row}">{{labels[row.status]}}</template></el-table-column><el-table-column label="微信退款" min-width="135"><template #default="{row}">{{refundLabels[row.refundStatus]||'—'}}</template></el-table-column><el-table-column prop="createdAt" label="时间" min-width="160"/><el-table-column label="操作"><template #default="{row}"><el-button link @click="open(row.id)">详情</el-button></template></el-table-column></el-table>
  <el-pagination v-model:current-page="page" :page-size="20" :total="total" layout="total,prev,pager,next" @current-change="load"/>
  <el-dialog v-model="visible" title="售后详情" width="min(850px,96vw)" @closed="detailSeq++;detail=null">
   <template v-if="detail">
    <el-descriptions :column="2" border><el-descriptions-item label="订单">{{detail.orderNo}}</el-descriptions-item><el-descriptions-item label="客户ID">{{detail.customerId}}</el-descriptions-item><el-descriptions-item label="类型">{{labels[detail.type]}}</el-descriptions-item><el-descriptions-item label="状态">{{labels[detail.status]}}</el-descriptions-item><el-descriptions-item label="金额">{{detail.amount}}</el-descriptions-item><el-descriptions-item label="原因">{{detail.reason}}</el-descriptions-item><el-descriptions-item label="审核人">{{detail.reviewedBy||'—'}}</el-descriptions-item><el-descriptions-item label="审核说明">{{detail.reviewNote||'—'}}</el-descriptions-item><el-descriptions-item label="退货指引">{{detail.returnInstruction||'—'}}</el-descriptions-item><el-descriptions-item label="退货物流">{{detail.returnCarrier||''}} {{detail.returnTracking||'—'}}</el-descriptions-item><el-descriptions-item label="验收人">{{detail.inspectedBy||'—'}}</el-descriptions-item><el-descriptions-item label="验收结论">{{detail.disposition?labels[detail.disposition]:'—'}}</el-descriptions-item><el-descriptions-item label="验收说明">{{detail.inspectionNote||'—'}}</el-descriptions-item><el-descriptions-item label="资金审批人">{{detail.financeBy||'—'}}</el-descriptions-item><el-descriptions-item label="资金审批说明">{{detail.financeNote||'—'}}</el-descriptions-item><el-descriptions-item label="退款通道">{{detail.refundChannel?labels[detail.refundChannel]:'—'}}</el-descriptions-item><el-descriptions-item label="退款单号">{{detail.refundNos?.length?detail.refundNos.join('、'):(detail.refundNo||'—')}}</el-descriptions-item><el-descriptions-item label="退款状态">{{detail.refundStatus?refundLabels[detail.refundStatus]:'—'}}</el-descriptions-item><el-descriptions-item label="订单状态">{{labels[detail.orderStatus]||detail.orderStatus}}</el-descriptions-item></el-descriptions>
    <template v-if="detail.status==='PENDING'&&auth.hasPermission('AFTERSALE_CASE_REVIEW')"><el-button type="primary" :disabled="busy" @click="beginReview(true)">同意售后</el-button><el-button :disabled="busy" @click="beginReview(false)">驳回</el-button></template>
    <el-button v-if="detail.status==='RETURN_SENT'&&auth.hasPermission('AFTERSALE_INSPECT')" :disabled="busy" @click="beginInspect">验收整单退货</el-button>
    <el-button v-if="((detail.type==='REFUND_ONLY'&&detail.status==='ACCEPTED')||detail.status==='INSPECTED')&&auth.hasPermission('AFTERSALE_FINANCE_APPROVE')&&canApproveAftersaleFinance(auth.user, detail.reviewedBy, detail.inspectedBy)" :disabled="busy" @click="approve">独立资金审批</el-button>
    <el-alert v-if="((detail.type==='REFUND_ONLY'&&detail.status==='ACCEPTED')||detail.status==='INSPECTED')&&auth.hasPermission('AFTERSALE_FINANCE_APPROVE')&&!canApproveAftersaleFinance(auth.user, detail.reviewedBy, detail.inspectedBy)" title="资金审批须独立于商家审核与退货验收，本人不能审批" type="info" :closable="false"/>
    <el-button v-if="detail.status==='APPROVED'&&['CREATING','UNKNOWN','PENDING','PROCESSING'].includes(detail.refundStatus||'')&&auth.hasPermission('REFUND_MANAGE')" type="danger" :disabled="busy" @click="execute">执行已批准退款</el-button>
    <el-button v-if="(detail.refundNo||detail.refundNos?.length)&&auth.hasPermission('REFUND_MANAGE')" :disabled="busy" @click="syncRefund">查询微信原退款</el-button>
    <el-button v-if="['ABNORMAL','CLOSED'].includes(detail.refundStatus||'')&&auth.hasPermission('REFUND_MANAGE')" type="warning" :disabled="busy" @click="confirmRebuild">核实关闭后重建退款</el-button>
    <el-alert v-if="detail.refundStatus==='SUCCESS'&&detail.orderStatus!=='REFUNDED'&&detail.disposition!=='QUARANTINE'" title="退款已成功，请在退款库存恢复页面提交独立实物复核；不要手工重复入库。" type="info" :closable="false"/>
    <el-button v-if="detail.refundStatus==='SUCCESS'&&detail.disposition==='QUARANTINE'&&detail.orderStatus!=='REFUNDED'&&auth.hasPermission('AFTERSALE_APPROVE')" :disabled="busy" @click="closeQuarantine">隔离结案（不入可售库存）</el-button>
    <h3>售后操作记录</h3><el-table :data="events"><el-table-column prop="actorType" label="身份"/><el-table-column prop="actorId" label="操作人ID"/><el-table-column prop="action" label="动作"/><el-table-column prop="createdAt" label="时间" min-width="180"/></el-table>
   </template>
  </el-dialog>
  <el-dialog v-model="reviewVisible" title="商家售后审核" width="min(600px,96vw)"><el-form label-width="110px"><el-form-item label="审核说明"><el-input v-model="reviewForm.note" type="textarea" maxlength="255"/></el-form-item><el-form-item v-if="reviewForm.approve&&detail?.type==='RETURN_REFUND'" label="退货指引"><el-input v-model="reviewForm.instruction" type="textarea" maxlength="500" placeholder="填写实际退货地址、收件方式及联系信息"/></el-form-item></el-form><template #footer><el-button type="primary" :loading="busy" @click="saveReview">提交审核</el-button></template></el-dialog>
  <el-dialog v-model="inspectVisible" title="仓库实物验收" width="min(600px,96vw)"><el-form label-width="110px"><el-form-item><el-checkbox v-model="inspectForm.allReceived">全部订单商品已实物核对并收回原仓</el-checkbox></el-form-item><el-form-item label="质量处置"><el-select v-model="inspectForm.disposition"><el-option label="全部可售" value="SELLABLE"/><el-option label="整单隔离（不增加可售库存）" value="QUARANTINE"/></el-select></el-form-item><el-form-item label="验收凭证"><el-input v-model="inspectForm.note" type="textarea" maxlength="255"/></el-form-item></el-form><template #footer><el-button type="primary" :disabled="!inspectForm.allReceived" :loading="busy" @click="saveInspect">确认验收</el-button></template></el-dialog>
 </el-card>
</template>
