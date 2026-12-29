const tabs=[['ALL','全部'],['UNPAID','待付款'],['WAIT_SHIP','待发货'],['SHIPPED','已发货'],['AFTERSALE','退款/售后']].map(([key,label])=>({key,label}))
const categoryLabels={ALL:'全部',UNPAID:'待付款',WAIT_SHIP:'待发货',SHIPPED:'已发货',AFTERSALE:'退款/售后',COMPLETED:'已完成',CLOSED:'已关闭',REVIEW:'付款核实',OTHER:'其他'}
const filter=v=>tabs.some(t=>t.key===v)?v:'ALL'
function decorate(row){
 if(!row||typeof row.orderNo!=='string'||!row.orderNo||typeof row.cursor!=='string'||!/^\d+$/.test(row.cursor))throw Error('订单列表数据无效')
 const money=v=>v!=null&&v!==''&&Number.isFinite(Number(v))?Number(v).toFixed(2):'—'
 let status=categoryLabels[row.category]||'状态待核实'
 if(row.orderStatus==='REFUNDED')status='已全额退款'
 if(row.category==='UNPAID'&&row.deadlineElapsed)status='付款时限已到，待核实'
 if(row.category==='AFTERSALE'&&row.orderStatus!=='REFUNDED')status='退款/售后记录'
 return {...row,statusLabel:status,payableText:money(row.payableAmount),paidText:money(row.paidAmount),dateText:String(row.createdAt||'').replace('T',' ').slice(0,19)}
}
function merge(old,rows){const seen=new Set(old.map(x=>x.orderNo));return [...old,...rows.map(decorate).filter(x=>{if(seen.has(x.orderNo))return false;seen.add(x.orderNo);return true})]}
function summary(raw){return tabs.map(t=>({...t,count:Number.isSafeInteger(raw?.[t.key])&&raw[t.key]>=0?raw[t.key]:null}))}
module.exports={tabs,filter,decorate,merge,summary}
