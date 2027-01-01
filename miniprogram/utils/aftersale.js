const CASE_LABELS={PENDING:'待商家审核',ACCEPTED:'商家已同意',RETURN_SENT:'已登记退货物流',INSPECTED:'已验收，待财务审批',APPROVED:'退款已批准，待支付平台确认',REJECTED:'申请已驳回',CANCELLED:'已撤销'}
const REFUND_LABELS={CREATING:'待执行退款',UNKNOWN:'退款结果待核实',PROCESSING:'退款处理中',SUCCESS:'微信退款成功',CLOSED:'退款关闭，请联系商家',ABNORMAL:'退款异常，请联系商家'}
const ACTION_LABELS={SUBMIT:'提交售后申请',SUBMIT_PARTIAL:'提交按商品部分退款申请',SUBMIT_EXCHANGE:'提交换货申请',CANCEL:'撤销售后申请',ACCEPT:'商家同意申请',REJECT:'商家驳回申请',RETURN_SENT:'登记退货物流',INSPECT:'商家完成退货验收',INSPECT_ITEMS:'商家完成退货验收',FINANCE_APPROVE:'财务独立批准退款',QUARANTINE_CLOSE:'售后隔离处理完成',SUPPLEMENT_PAID:'商家确认已收到补差价',SUPPLEMENT_DISPOSITION:'补差价待商家财务核实',AUTO_CANCEL:'订单取消自动售后',SYSTEM_CREATE:'系统创建售后申请'}
// Single source for the return carriers the mini program can register.
// The backend accepts more carrier codes; anything outside this list must
// be confirmed with the merchant before shipping the return.
const RETURN_CARRIERS=['SF','ZTO','YTO','STO','YUNDA','JD','EMS','JT']
const RETURN_NAMES=['顺丰速运','中通快递','圆通速递','申通快递','韵达快递','京东物流','邮政EMS','极兔速递']
function money(v){const n=Number(v);return Number.isFinite(n)?n.toFixed(2):'—'}
function typeLabel(c){
 if(!c)return ''
 if(c.type==='RETURN_REFUND')return '退货退款'
 if(c.type==='EXCHANGE')return '换货'
 if(c.type==='PARTIAL_REFUND')return c.hasItems?'按商品部分退款':'未发部分退款'
 return '仅退款'
}
function supplementLabel(c){
 if(!c||c.type!=='EXCHANGE')return ''
 const diff=Number(c.exchangeDiffAmount)
 const abs=Number.isFinite(diff)?Math.abs(diff).toFixed(2):'—'
 if(c.supplementStatus==='PENDING')return '待补差价 ¥'+abs+'，请按商家指引补差（补差确认后商家再处理换货）'
 if(c.supplementStatus==='PAID')return '已补差价 ¥'+abs
 if(c.supplementStatus==='REFUND')return '差价 ¥'+abs+' 将按退款流程原路退回'
 if(c.supplementStatus==='NONE')return '换货无差价，无需补差'
 return ''
}
function decorateCase(c){
 if(!c)return null
 return {...c,typeLabel:typeLabel(c),statusLabel:CASE_LABELS[c.status]||'状态待核实',
  refundLabel:REFUND_LABELS[c.refundStatus]||(c.status==='APPROVED'&&c.type!=='EXCHANGE'?'退款已批准，等待执行结果':''),
  amountLabel:money(c.amount),supplementLabel:supplementLabel(c),
  canSendReturn:c.canSendReturn===true,
  createdText:String(c.createdAt||'').replace('T',' ').slice(0,19)}
}
function decorateEvents(rows){
 if(!Array.isArray(rows))return []
 return rows.slice(0,100).map((e,i)=>({key:String(i)+'-'+String(e.action),action:e.action,
  actionLabel:ACTION_LABELS[e.action]||'售后进度更新',actorLabel:e.actorType==='STAFF'?'商家处理':e.actorType==='CONSUMER'?'消费者操作':'系统更新',
  timeText:String(e.createdAt||'').replace('T',' ').slice(0,19)}))
}
// An APPROVED per-line partial refund no longer occupies the single
// active-case slot (backend V44), so other lines may be applied for again,
// capped by the cumulative refund quota. Every other non-terminal case
// still occupies the slot.
function slotFree(c){
 return !c||['REJECTED','CANCELLED'].includes(c.status)
  ||(c.type==='PARTIAL_REFUND'&&c.status==='APPROVED')
}
function paidOrder(order){
 return !!order&&order.paymentStatus==='PAID'
  &&['PAID','SHIPPED','COMPLETED'].includes(order.orderStatus)
}
// eligibility (optional) is the server-computed gate: return window,
// prior successful refunds and remaining quota cannot be derived on the
// client, so when present it decides; the backend re-checks on submit.
function canApply(order,c,eligibility){
 if(!paidOrder(order)||!slotFree(c))return false
 if(eligibility)return eligibility.canApply===true
 return true
}
// Per-line partial refund is a physical return: backend only accepts it
// once shipped/signed. Unshipped orders cancel whole-order; partially
// shipped orders refund the unshipped part through the whole-order entry.
function canApplyPartial(order,c,eligibility){
 if(!paidOrder(order)||!slotFree(c))return false
 if(!['SHIPPED','SIGNED'].includes(order.fulfillmentStatus))return false
 if(eligibility)return eligibility.canApplyPartial===true
 return true
}
// Exchange is accepted unshipped, in transit and signed, but not while
// partially shipped (backend validatePayment rejects that state).
function canApplyExchange(order,c,eligibility){
 if(!paidOrder(order)||!slotFree(c))return false
 if(!['UNFULFILLED','PACKED','SHIPPED','SIGNED'].includes(order.fulfillmentStatus))return false
 if(eligibility)return eligibility.canApplyExchange===true
 return true
}
function applyLabel(order){if(order&&order.fulfillmentStatus==='PARTIALLY_SHIPPED')return '提交未发部分退款申请';return order&&['SHIPPED','COMPLETED'].includes(order.orderStatus)?'提交退货退款申请':'提交仅退款申请'}
// Mirrors ConsumerPaymentService.cancelOrder: unpaid orders may cancel;
// paid orders only while nothing has shipped (PACKED included). Partially
// shipped orders must go through aftersale for the unshipped part.
function canCancelOrder(order){
 if(!order)return false
 if(order.orderStatus==='PENDING_PAYMENT')return order.paymentStatus==='UNPAID'||!order.paymentStatus
 return order.orderStatus==='PAID'&&order.paymentStatus==='PAID'
  &&['UNFULFILLED','PACKED'].includes(order.fulfillmentStatus)
}
function cancelBlockedHint(order){
 if(!order)return ''
 if(order.fulfillmentStatus==='PARTIALLY_SHIPPED')return '订单已部分发货，不能直接取消；未发部分可申请未发部分退款，已发商品可申请售后。'
 if(['SHIPPED','COMPLETED'].includes(order.orderStatus))return '已发货订单不能取消，可申请售后退货退款。'
 return ''
}
module.exports={decorateCase,decorateEvents,canApply,canApplyPartial,canApplyExchange,applyLabel,
 canCancelOrder,cancelBlockedHint,RETURN_CARRIERS,RETURN_NAMES,CASE_LABELS,REFUND_LABELS}
