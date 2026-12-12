const CASE_LABELS={PENDING:'待商家审核',ACCEPTED:'商家已同意',RETURN_SENT:'已登记退货物流',INSPECTED:'已验收，待财务审批',APPROVED:'退款已批准，待支付平台确认',REJECTED:'申请已驳回',CANCELLED:'已撤销'}
const REFUND_LABELS={CREATING:'待执行退款',UNKNOWN:'退款结果待核实',PROCESSING:'退款处理中',SUCCESS:'微信退款成功',CLOSED:'退款关闭，请联系商家',ABNORMAL:'退款异常，请联系商家'}
const ACTION_LABELS={SUBMIT:'提交售后申请',CANCEL:'撤销售后申请',ACCEPT:'商家同意申请',REJECT:'商家驳回申请',RETURN_SENT:'登记退货物流',INSPECT:'商家完成退货验收',FINANCE_APPROVE:'财务独立批准退款',QUARANTINE_CLOSE:'售后隔离处理完成'}
function decorateCase(c){
 if(!c)return null
 const n=Number(c.amount)
 return {...c,typeLabel:c.type==='RETURN_REFUND'?'退货退款':c.type==='PARTIAL_REFUND'?'未发部分退款':'仅退款',statusLabel:CASE_LABELS[c.status]||'状态待核实',
  refundLabel:REFUND_LABELS[c.refundStatus]||(c.status==='APPROVED'?'退款已批准，等待执行结果':''),amountLabel:Number.isFinite(n)?n.toFixed(2):'—',
  createdText:String(c.createdAt||'').replace('T',' ').slice(0,19)}
}
function decorateEvents(rows){
 if(!Array.isArray(rows))return []
 return rows.slice(0,100).map((e,i)=>({key:String(i)+'-'+String(e.action),action:e.action,
  actionLabel:ACTION_LABELS[e.action]||'售后进度更新',actorLabel:e.actorType==='STAFF'?'商家处理':e.actorType==='CONSUMER'?'消费者操作':'系统更新',
  timeText:String(e.createdAt||'').replace('T',' ').slice(0,19)}))
}
function canApply(order,c){
 return !!order&&order.paymentStatus==='PAID'&&['PAID','SHIPPED','COMPLETED'].includes(order.orderStatus)&&(!c||['REJECTED','CANCELLED'].includes(c.status))
}
function applyLabel(order){if(order&&order.fulfillmentStatus==='PARTIALLY_SHIPPED')return '提交未发部分退款申请';return order&&['SHIPPED','COMPLETED'].includes(order.orderStatus)?'提交退货退款申请':'提交仅退款申请'}
module.exports={decorateCase,decorateEvents,canApply,applyLabel}
