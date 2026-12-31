const tabs=[['ALL','全部'],['UNPAID','待付款'],['WAIT_SHIP','待发货'],['SHIPPED','已发货'],['AFTERSALE','退款/售后']].map(([key,label])=>({key,label}))
const categoryLabels={ALL:'全部',UNPAID:'待付款',WAIT_SHIP:'待发货',SHIPPED:'已发货',AFTERSALE:'退款/售后',COMPLETED:'已完成',CLOSED:'已关闭',REVIEW:'付款核实',OTHER:'其他'}
const filter=v=>tabs.some(t=>t.key===v)?v:'ALL'
// Full-precision sort key: keep seconds and fractional seconds so two
// orders in the same minute order by their original time (F07), with the
// fraction padded so string comparison matches numeric order.
function sortKey(value){
 const text=String(value||'').replace('T',' ').trim()
 const m=text.match(/^(\d{4}-\d{2}-\d{2})[ ](\d{2}:\d{2}(?::\d{2})?)(?:\.(\d+))?/)
 if(!m)return text
 const time=m[2].length===5?m[2]+':00':m[2]
 return m[1]+' '+time+'.'+(m[3]||'').padEnd(9,'0')
}
function decorate(row){
 if(!row||typeof row.orderNo!=='string'||!row.orderNo||typeof row.cursor!=='string'||!/^\d+$/.test(row.cursor))throw Error('订单列表数据无效')
 const money=v=>v!=null&&v!==''&&Number.isFinite(Number(v))?Number(v).toFixed(2):'—'
 let status=categoryLabels[row.category]||'状态待核实'
 if(row.orderStatus==='REFUNDED')status='已全额退款'
 if(row.category==='UNPAID'&&row.deadlineElapsed)status='付款时限已到，待核实'
 if(row.category==='AFTERSALE'&&row.orderStatus!=='REFUNDED')status='退款/售后记录'
 return {...row,statusLabel:status,payableText:money(row.payableAmount),paidText:money(row.paidAmount),dateText:String(row.createdAt||'').replace('T',' ').slice(0,19),createdAtFull:String(row.createdAt||'').replace('T',' ')}
}
function merge(old,rows){const seen=new Set(old.map(x=>x.orderNo));return [...old,...rows.map(decorate).filter(x=>{if(seen.has(x.orderNo))return false;seen.add(x.orderNo);return true})]}
function mergeShares(old,rows){
 const byId=new Map(old.map(x=>[String(x.id),x]))
 for(const row of rows)if(row&&row.id!=null&&!byId.has(String(row.id)))byId.set(String(row.id),row)
 return [...byId.values()]
}
// A converted share card follows its formal order (F06): the backend
// joins the formal order and returns its category, so a shipped /
// cancelled / refunded formal order is never shown as wait-ship. An old
// backend without the category yields null (unknown) instead of a guess.
function shareCategory(share){
 if(!share)return null
 if(share.salesOrderNo){
  return categoryLabels[share.formalCategory]&&share.formalCategory!=='ALL'?share.formalCategory:null
 }
 switch(share.status){
  case 'PENDING_PAYMENT':case 'APPROVED':return 'UNPAID'
  case 'PENDING_REVIEW':case 'PRICE_CONFIRMING':case 'PAID':return 'WAIT_SHIP'
  case 'REJECTED':return 'AFTERSALE'
  case 'CANCELLED':case 'EXPIRED':
   return share.refundStatus||Number(share.refundAmount)>0?'AFTERSALE':'CLOSED'
  default:return null
 }
}
function shareStatusLabel(share){
 if(share&&share.salesOrderNo){
  if(!shareCategory(share))return '已生成正式订单，状态待核实'
  if(share.formalOrderStatus==='REFUNDED')return '已全额退款'
  if(share.formalCategory==='AFTERSALE')return '退款/售后记录'
  if(share.formalCategory==='WAIT_SHIP')return '已付款，待发货'
  return categoryLabels[share.formalCategory]||'状态待核实'
 }
 return (share&&share.statusLabel)||'处理中'
}
// One mixed list from both streams. A displayed converted share card is
// the single representative of its formal order (the formal duplicate is
// suppressed, never double-counted); when the formal order is not on the
// current page the share card still carries its real category, so it is
// neither hardcoded wait-ship nor lost. Unknown-category legacy shares
// yield to the formal card when that is present. Sorting is by original
// creation time at full precision, then a stable kind/id key, so the
// result does not depend on which stream answered first.
function buildDisplay(items,shareOrders,filterKey){
 const formalByNo=new Map((items||[]).map(x=>[x.orderNo,x]))
 const displayedShareNos=new Set()
 const shares=[]
 for(const share of shareOrders||[]){
  const category=shareCategory(share)
  const unknownConverted=!!share.salesOrderNo&&!category
  if(unknownConverted&&formalByNo.has(share.salesOrderNo))continue
  if(filterKey!=='ALL'&&category!==filterKey)continue
  if(share.salesOrderNo)displayedShareNos.add(share.salesOrderNo)
  shares.push({...share,kind:'SHARE',key:'S'+share.id,category,
   shareStatusLabel:share.statusLabel,statusLabel:shareStatusLabel(share),
   sortTime:sortKey(share.createdAtFull||share.createdAtText||'')})
 }
 const orders=(items||[])
  .filter(x=>!displayedShareNos.has(x.orderNo))
  .map(x=>({...x,kind:'ORDER',key:'O'+x.orderNo,sortTime:sortKey(x.createdAtFull||x.dateText||'')}))
 return [...shares,...orders].sort((a,b)=>{
  if(a.sortTime!==b.sortTime)return a.sortTime<b.sortTime?1:-1
  if(a.kind!==b.kind)return a.kind==='SHARE'?-1:1
  const ai=Number(a.kind==='SHARE'?a.id:a.cursor),bi=Number(b.kind==='SHARE'?b.id:b.cursor)
  if(Number.isFinite(ai)&&Number.isFinite(bi)&&ai!==bi)return bi-ai
  return a.key<b.key?1:a.key>b.key?-1:0
 })
}
function summary(raw){return tabs.map(t=>({...t,count:Number.isSafeInteger(raw?.[t.key])&&raw[t.key]>=0?raw[t.key]:null}))}
module.exports={tabs,filter,decorate,merge,mergeShares,summary,sortKey,shareCategory,shareStatusLabel,buildDisplay}
