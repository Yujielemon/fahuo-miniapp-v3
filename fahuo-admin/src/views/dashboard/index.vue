<script setup lang="ts">
import {computed,onMounted,ref} from 'vue'
import {ElMessage} from 'element-plus'
import {http} from '../../api/http'
import type {ApiResponse} from '../../api/types'
import {getErrorMessage} from '../../api/error'
import {useAuthStore} from '../../stores/auth'
import NumberFlow from '@number-flow/vue'
import SpinLoading from '../../components/SpinLoading.vue'
const auth=useAuthStore(),base='/v1/admin/analytics'
interface Day{date:string;created:number;paidCreated:number;normalPaid:number;successTransactions:number;receipts:number;orderPaid:number;cohortRefunds:number;refundedOrders:number;shipped:number;purchaseReceived:number;purchaseReturned:number}
interface Dashboard{from:string;to:string;asOf:string;daily:Day[];created:number;paidCreated:number;normalPaid:number;successTransactions:number;receipts:number;orderPaid:number;cohortRefunds:number;refundedOrders:number;shipped:number;shipping:{measuredOrders:number;averageHours:number|null};customers:{buyers:number;repeatBuyers:number};inventory:{rows:number;onHand:number;reserved:number;lowStock:number;unknownCost:number};noSalesStock:number;waitingShipment:number;blockedShipment:number;pendingRefunds:number;paymentReview:number;purchaseReceived:number;purchaseReturned:number}
interface Rank{id:number;label:string;quantity:number;amount:number;orders:number}
interface Source{source:string;quantity:number;amount:number;orders:number}
interface Customer{customerId:number;orders:number;paid:number;refunded:number}
interface Supplier{supplierId:number;name:string;receivedQty:number;received:number;returned:number}
interface Rankings{products:Rank[];skus:Rank[];priceSources:Source[];customers:Customer[];suppliers:Supplier[]}
interface CostReport{orders:number;knownOrders:number;excludedOrders:number;knownNetReceipts:number;knownNetCost:number;knownContribution:number;periodRecordedExpenses:number}
const dashboard=ref<Dashboard|null>(null),ranks=ref<Rankings|null>(null),cost=ref<CostReport|null>(null)
const loading=ref(false),exporting=ref(false),error=ref(''),costError=ref(''),grain=ref('day'),rankTab=ref('products'),dailyPage=ref(1)
const day=(d:Date)=>{const p=new Intl.DateTimeFormat('en-CA',{timeZone:'Asia/Shanghai',year:'numeric',month:'2-digit',day:'2-digit'}).formatToParts(d);const v=(t:string)=>p.find(x=>x.type===t)?.value||'';return v('year')+'-'+v('month')+'-'+v('day')}
const range=ref<[string,string]>([day(new Date()),day(new Date())])
const activePreset=ref<number|null>(1)
const loadedRange=ref<[string,string]|null>(null)
const money=(v:number)=>Number(v).toLocaleString('zh-CN',{style:'currency',currency:'CNY',maximumFractionDigits:2})
const percentage=(a:number,b:number)=>b>0?(a/b*100).toFixed(2)+'%':'—'
const intFmt={maximumFractionDigits:0} as const
const moneyFmt={style:'currency',currency:'CNY',maximumFractionDigits:2} as const
const pctFmt={style:'percent',minimumFractionDigits:2,maximumFractionDigits:2} as const
const ratio=(a:number,b:number)=>b>0?a/b:null
const cards=computed(()=>{const d=dashboard.value;if(!d)return [];return [
 {label:'创建订单',num:d.created,format:intFmt,hint:'按创建日期'},
 {label:'创建订单付款率',num:ratio(d.paidCreated,d.created),format:pctFmt,hint:'截至当前已付款 '+d.paidCreated+' 笔'},
 {label:'成功支付交易额',num:Number(d.receipts),format:moneyFmt,hint:'含异常及重复收款'},
 {label:'正常付款订单实付',num:Number(d.orderPaid),format:moneyFmt,hint:'按付款日期'},
 {label:'付款群组累计退款',num:Number(d.cohortRefunds),format:moneyFmt,hint:'截至查询时，非当期退款额'},
 {label:'正常付款订单数',num:d.normalPaid,format:intFmt,hint:'异常付款不归属销售'},
 {label:'群组退款订单率',num:ratio(d.refundedOrders,d.normalPaid),format:pctFmt,hint:'已有成功退款 '+d.refundedOrders+' 笔'},
 {label:'群组退款金额率',num:ratio(d.cohortRefunds,d.orderPaid),format:pctFmt,hint:'累计退款 / 正常付款实付'},
 {label:'确认发货单数',num:d.shipped,format:intFmt,hint:'按确认发货日期'},
 {label:'平均付款至发货',num:d.shipping.averageHours===null?null:Number(d.shipping.averageHours),format:{minimumFractionDigits:2,maximumFractionDigits:2} as const,suffix:' 小时',hint:'有效样本 '+d.shipping.measuredOrders+' 笔'},
 {label:'付款客户数',num:d.customers.buyers,format:intFmt,hint:'期间正常付款订单客户去重'},
 {label:'期间复购客户率',num:ratio(d.customers.repeatBuyers,d.customers.buyers),format:pctFmt,hint:'期间至少2笔正常付款订单'},
 {label:'采购验收金额',num:Number(d.purchaseReceived),format:moneyFmt,hint:'按验收复核日期'},
 {label:'采购退货金额',num:Number(d.purchaseReturned),format:moneyFmt,hint:'按退货复核日期'}
]})
const backlog=computed(()=>{const d=dashboard.value;if(!d)return [];return [
 {label:'待发货正常状态订单',value:d.waitingShipment},{label:'其中有售后/退款记录',value:d.blockedShipment},
 {label:'退款待执行/核实',value:d.pendingRefunds},{label:'付款异常订单',value:d.paymentReview},
 {label:'低库存仓库SKU',value:d.inventory.lowStock},{label:'未知成本仓库SKU',value:d.inventory.unknownCost},
 {label:'当前有库存、期间无正常付款销售的仓库SKU',value:d.noSalesStock},{label:'现有库存件数',value:d.inventory.onHand},{label:'预占库存件数',value:d.inventory.reserved}
]})
function groupKey(s:string){if(grain.value==='month')return s.slice(0,7);if(grain.value==='week'){const d=new Date(s+'T00:00:00Z');d.setUTCDate(d.getUTCDate()-((d.getUTCDay()+6)%7));return d.toISOString().slice(0,10)}return s}
const trend=computed(()=>{const map=new Map<string,{label:string;receipts:number;orderPaid:number;refunds:number;orders:number}>();for(const d of dashboard.value?.daily||[]){const k=groupKey(d.date);const r=map.get(k)||{label:k,receipts:0,orderPaid:0,refunds:0,orders:0};r.receipts+=Number(d.receipts);r.orderPaid+=Number(d.orderPaid);r.refunds+=Number(d.cohortRefunds);r.orders+=d.normalPaid;map.set(k,r)}return [...map.values()]})
const maxTrend=computed(()=>{const raw=Math.max(1,...trend.value.map(d=>Math.max(d.receipts,d.orderPaid,d.refunds)));const step=Math.pow(10,Math.floor(Math.log10(raw)));const unit=raw/step<=2?step/2:raw/step<=5?step:step*2;return Math.ceil(raw/unit)*unit})
const ticks=[1,0.75,0.5,0.25,0]
const axisMoney=(v:number)=>v>=10000?'¥'+(v/10000).toFixed(v%10000?1:0)+'万':'¥'+Math.round(v).toLocaleString('zh-CN')
const barLabel=(v:number)=>v>0?axisMoney(v):''
const dailyRows=computed(()=>dashboard.value?.daily.slice((dailyPage.value-1)*20,dailyPage.value*20)||[])
let seq=0
async function get<T>(url:string,params:Record<string,unknown>){const {data}=await http.get<ApiResponse<T>>(url,{params});if(data.code!=='SUCCESS')throw new Error(data.message);return data.data}
async function load(){
 if(!auth.hasPermission('ANALYTICS_READ'))return
 const n=++seq;loading.value=true;error.value='';costError.value='';dashboard.value=null;ranks.value=null;cost.value=null;loadedRange.value=null;dailyPage.value=1
 try{
  if(!range.value?.[0]||!range.value?.[1])throw new Error('请选择日期范围')
  const from=range.value[0],to=range.value[1],params={from,to}
  const [d,r]=await Promise.all([get<Dashboard>(base+'/dashboard',params),get<Rankings>(base+'/rankings',params)])
  if(n!==seq)return
  dashboard.value=d;ranks.value=r;loadedRange.value=[from,to]
  if(auth.hasPermission('COST_READ'))try{const c=await get<CostReport>('/v1/admin/finance/cost/report',params);if(n===seq)cost.value=c}catch(e){if(n===seq)costError.value=getErrorMessage(e)}
 }catch(e){if(n===seq)error.value=getErrorMessage(e)}finally{if(n===seq)loading.value=false}
}
function preset(days:number){activePreset.value=days;range.value=[day(new Date(Date.now()-(days-1)*86400000)),day(new Date())];void load()}
async function exportDaily(){if(exporting.value||!loadedRange.value)return;exporting.value=true;const [from,to]=loadedRange.value
 try{const r=await http.get<Blob>(base+'/export',{params:{from,to},responseType:'blob'});if(!String(r.headers['content-type']).includes('application/vnd.openxmlformats-officedocument.spreadsheetml.sheet'))throw new Error('导出响应无效');const url=URL.createObjectURL(r.data);const a=document.createElement('a');a.href=url;a.download='analytics-'+from+'-'+to+'.xlsx';a.click();setTimeout(()=>URL.revokeObjectURL(url),1000);ElMessage.success('经营日报已下载')}
 catch(e){ElMessage.error(getErrorMessage(e))}finally{exporting.value=false}}
onMounted(load)
</script>
<template>
 <div class="dashboard">
  <el-card shadow="never"><div class="welcome"><div><h2>欢迎回来，{{auth.user?.displayName||'管理员'}}</h2><span>经营数据工作台 · 北京时间 {{day(new Date())}}</span></div><el-tag type="success">已登录</el-tag></div></el-card>
  <el-card v-if="!auth.hasPermission('ANALYTICS_READ')" shadow="never"><el-empty description="当前账号无经营分析权限，请从左侧菜单进入授权业务模块。"/></el-card>
  <template v-else>
   <el-card shadow="never"><el-form inline><el-form-item label="统计日期"><el-date-picker v-model="range" type="daterange" value-format="YYYY-MM-DD" :clearable="false" @change="activePreset=null"/></el-form-item><el-form-item><el-button type="primary" :loading="loading" @click="load">查询</el-button><el-button :type="activePreset===1?'primary':'default'" :disabled="loading" @click="preset(1)">今日</el-button><el-button :type="activePreset===7?'primary':'default'" :disabled="loading" @click="preset(7)">近7日</el-button><el-button :type="activePreset===30?'primary':'default'" :disabled="loading" @click="preset(30)">近30日</el-button><el-button v-if="auth.hasPermission('ANALYTICS_EXPORT')" :loading="exporting" :disabled="loading||!loadedRange" @click="exportDaily">导出经营日报 XLSX</el-button></el-form-item></el-form>
    <el-alert v-if="error" :title="error" type="error" :closable="false"/><div v-if="dashboard" class="hint">数据查询时间：{{dashboard.asOf}}；所选范围 {{dashboard.from}} 至 {{dashboard.to}}。经营指标并非会计利润或银行余额，群组退款为截至当前累计。</div>
   </el-card>
   <el-card v-if="loading&&!dashboard" shadow="never"><SpinLoading text="正在读取经营数据"/></el-card>
   <template v-if="dashboard">
    <el-row :gutter="12"><el-col v-for="c in cards" :key="c.label" :xs="12" :sm="8" :xl="6" class="metric"><el-card shadow="never"><div class="hint">{{c.label}}</div><strong class="value"><template v-if="c.num===null">—</template><NumberFlow v-else :value="c.num" :format="c.format" :suffix="c.suffix||''" locales="zh-CN"/></strong><div class="hint">{{c.hint}}</div></el-card></el-col></el-row>
    <el-card shadow="never"><template #header><div class="welcome"><strong>销售趋势（人民币）</strong><el-radio-group v-model="grain"><el-radio-button value="day">日</el-radio-button><el-radio-button value="week">周</el-radio-button><el-radio-button value="month">月</el-radio-button></el-radio-group></div></template>
      <div class="legend"><span>■ 成功交易额</span><span>■ 正常订单实付</span><span>■ 群组累计退款</span></div>
      <div class="trend-wrap"><div class="yaxis"><span v-for="t in ticks" :key="t">{{axisMoney(maxTrend*t)}}</span></div><div class="trend" role="img" aria-label="按所选日期粒度展示成功支付交易额、正常付款订单实付及群组累计退款的柱状图"><div class="grid"><i v-for="t in ticks" :key="t" :style="{bottom:(t*100)+'%'}"/></div><div v-for="d in trend" :key="d.label" class="group"><div class="bars"><div v-for="(s,i) in [{n:'成功交易额',v:d.receipts},{n:'正常订单实付',v:d.orderPaid},{n:'群组累计退款',v:d.refunds}]" :key="i" class="bar-col"><span class="bar-label">{{barLabel(s.v)}}</span><el-tooltip :content="d.label+' '+s.n+'：'+money(s.v)" placement="top"><div class="bar" :class="'c'+i" :style="{height:Math.max(s.v>0?1.5:0,s.v/maxTrend*100)+'%'}"/></el-tooltip></div></div><small>{{d.label}}</small></div></div></div>
      <el-table :data="dailyRows" size="small"><el-table-column prop="date" label="日期" min-width="110"/><el-table-column prop="created" label="创建订单"/><el-table-column prop="paidCreated" label="已付款创建单"/><el-table-column prop="normalPaid" label="正常付款单"/><el-table-column prop="receipts" label="成功交易额" min-width="110"/><el-table-column prop="orderPaid" label="正常实付" min-width="110"/><el-table-column prop="cohortRefunds" label="群组累计退款" min-width="120"/><el-table-column prop="refundedOrders" label="群组退款单数" min-width="120"/><el-table-column prop="shipped" label="确认发货"/><el-table-column prop="purchaseReceived" label="采购验收" min-width="110"/><el-table-column prop="purchaseReturned" label="采购退货" min-width="110"/></el-table><el-pagination v-model:current-page="dailyPage" :page-size="20" :total="dashboard.daily.length" layout="total,prev,pager,next"/>
    </el-card>
    <el-card shadow="never"><template #header><strong>当前业务待办及库存快照</strong></template><el-row :gutter="12"><el-col v-for="b in backlog" :key="b.label" :xs="12" :sm="8" :lg="6" class="metric"><div class="snapshot"><div class="hint">{{b.label}}</div><strong><NumberFlow :value="b.value" locales="zh-CN"/></strong></div></el-col></el-row><div class="hint">库存无销售仅为所选期间无正常付款记录的筛选参考，不是库存库龄或周转率。待发货数量不是可直接履约数量，须通过发货安全校验。</div></el-card>
    <el-card v-if="ranks" shadow="never"><template #header><strong>商品、客户及采购分析</strong></template><el-alert title="商品/SKU及价格来源按正常付款订单历史商品行统计，未冲减退款、不含运费；客户为期间正常订单实付及截至当前退款。排名最多20条，价格来源全部显示。" type="info" :closable="false"/>
     <el-tabs v-model="rankTab"><el-tab-pane label="商品排行" name="products"/><el-tab-pane label="SKU排行" name="skus"/><el-tab-pane label="价格来源" name="sources"/><el-tab-pane label="客户排行" name="customers"/><el-tab-pane label="供应商排行" name="suppliers"/></el-tabs>
     <el-table v-if="rankTab==='products'||rankTab==='skus'" :data="rankTab==='products'?ranks.products:ranks.skus"><el-table-column prop="id" label="ID"/><el-table-column prop="label" label="历史名称/编号" min-width="150"/><el-table-column prop="quantity" label="原付款数量"/><el-table-column prop="amount" label="商品行金额"/><el-table-column prop="orders" label="订单数"/></el-table>
     <el-table v-else-if="rankTab==='sources'" :data="ranks.priceSources"><el-table-column prop="source" label="实际价格来源" min-width="160"/><el-table-column prop="quantity" label="原付款数量"/><el-table-column prop="amount" label="商品行金额"/><el-table-column prop="orders" label="涉及订单数"/></el-table>
     <el-table v-else-if="rankTab==='customers'" :data="ranks.customers"><el-table-column prop="customerId" label="客户ID"/><el-table-column prop="orders" label="正常订单数"/><el-table-column prop="paid" label="实付"/><el-table-column prop="refunded" label="群组累计退款"/></el-table>
     <el-table v-else :data="ranks.suppliers"><el-table-column prop="supplierId" label="供应商ID"/><el-table-column prop="name" label="供应商名称"/><el-table-column prop="receivedQty" label="验收件数"/><el-table-column prop="received" label="验收金额"/><el-table-column prop="returned" label="退货金额"/></el-table>
    </el-card>
    <el-card v-if="auth.hasPermission('COST_READ')" shadow="never"><template #header><strong>成本核算及订单贡献</strong></template><el-alert v-if="costError" :title="costError" type="error" :closable="false"/><el-descriptions v-if="cost" :column="2" border><el-descriptions-item label="成本覆盖率">{{percentage(cost.knownOrders,cost.orders)}}</el-descriptions-item><el-descriptions-item label="成本可核算/排除">{{cost.knownOrders}} / {{cost.excludedOrders}}</el-descriptions-item><el-descriptions-item label="可核算净收款">{{money(cost.knownNetReceipts)}}</el-descriptions-item><el-descriptions-item label="净商品成本">{{money(cost.knownNetCost)}}</el-descriptions-item><el-descriptions-item label="可核算订单贡献">{{money(cost.knownContribution)}}</el-descriptions-item><el-descriptions-item label="期间已复核其他费用（独立口径）">{{money(cost.periodRecordedExpenses)}}</el-descriptions-item></el-descriptions><div class="hint">独立成本权限，数据来自V26。未知成本不按零计；成本群组与正常销售排名的排除条件不完全相同，不能直接当作正式利润表。</div></el-card>
   </template>
  </template>
 </div>
</template>
<style scoped>
.dashboard{display:flex;flex-direction:column;gap:16px}.welcome{display:flex;align-items:center;justify-content:space-between;gap:12px;flex-wrap:wrap}.welcome h2{margin:0 0 8px;font-size:22px}.metric{margin-bottom:12px}.value{display:block;font-size:23px;margin:10px 0;overflow-wrap:anywhere}.hint{color:#707b8c;font-size:12px;line-height:1.6}.snapshot{padding:10px;border:1px solid #e6e9ef;border-radius:6px;min-height:65px}.snapshot strong{font-size:20px}.legend{display:flex;gap:16px;flex-wrap:wrap;font-size:12px;margin-bottom:8px}.legend span:nth-child(1){color:#2563eb}.legend span:nth-child(2){color:#16a34a}.legend span:nth-child(3){color:#d97706}.trend-wrap{display:flex;gap:8px;margin-bottom:12px;border-bottom:1px solid #e6e9ef;padding:12px 4px 16px}.yaxis{display:flex;flex-direction:column;justify-content:space-between;height:180px;padding-bottom:18px;font-size:11px;color:#94a3b8;text-align:right;min-width:52px}.trend{position:relative;flex:1;display:flex;justify-content:center;gap:24px;overflow-x:auto}.grid{position:absolute;left:0;right:0;top:0;height:180px;pointer-events:none}.grid i{position:absolute;left:0;right:0;border-top:1px dashed #e2e8f0}.group{width:150px;max-width:220px;flex:1 1 90px;text-align:center;position:relative}.bars{display:flex;justify-content:center;align-items:flex-end;gap:6px;height:180px;border-bottom:1px solid #cbd5e1}.bar-col{display:flex;flex-direction:column;justify-content:flex-end;align-items:center;height:100%;width:36px;max-width:36px}.bar-label{font-size:11px;color:#475569;white-space:nowrap;margin-bottom:3px;min-height:14px}.bar{width:100%;max-width:36px;border-radius:4px 4px 0 0;transition:height .3s}.bar:hover{filter:brightness(1.15)}.bar.c0{background:#2563eb}.bar.c1{background:#16a34a}.bar.c2{background:#d97706}.group small{display:block;margin-top:4px;font-size:11px;color:#64748b;white-space:nowrap}
</style>
