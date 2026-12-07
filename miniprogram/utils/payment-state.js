// Only server state may enable payment or declare settlement.
function view(status,seconds){
 const pending=status?.orderStatus==='PENDING_PAYMENT'&&status.paymentStatus==='UNPAID'
 if(!status)return {label:'正在核实付款状态',message:'请刷新订单确认付款结果',canPay:false,poll:false}
 if(status.orderStatus==='PAYMENT_REVIEW')return {label:'付款待商家核实',message:'请勿再次付款，联系商家核实订单。',canPay:false,poll:false}
 if(status.orderStatus==='REFUNDED')return {label:'已全额退款',message:'请查看售后记录。',canPay:false,poll:false}
 if(status.orderStatus==='CLOSED')return {label:'订单已关闭',message:'该订单不能再付款，请重新选购。',canPay:false,poll:false}
 if(status.paymentStatus==='PAID')return {label:'付款已确认',message:'付款结果已由服务器确认。',canPay:false,poll:false}
 if(!pending)return {label:'订单状态待核实',message:'请刷新或联系商家。',canPay:false,poll:false}
 if(seconds<=0)return {label:'付款期限已到',message:'等待服务器核实支付和关单，请勿再次付款。',canPay:false,poll:true}
 if(Number(status.payableAmount)<=0)return {label:'订单金额暂不可支付',message:'请联系商家核实订单金额。',canPay:false,poll:false}
 if(!status.paymentEnabled)return {label:'微信支付暂不可用',message:'商家尚未开启或已暂停支付，请稍后刷新。',canPay:false,poll:false}
 if(status.canStartPayment===true)return {label:'等待付款',message:'请核对金额后使用微信支付。',canPay:true,poll:false}
 return {label:'支付结果待核实',message:'正在核实原支付单，请勿重复付款。',canPay:false,poll:true}
}
function remaining(seconds,elapsedMs){return Math.max(0,Math.floor(Number(seconds)||0)-Math.max(0,Math.floor(elapsedMs/1000)))}
function countdown(seconds){return String(Math.floor(seconds/60)).padStart(2,'0')+':'+String(seconds%60).padStart(2,'0')}
function validLaunch(p,no){return !!p&&p.orderNo===no&&p.paymentReady===true&&p.orderStatus==='PENDING_PAYMENT'&&p.paymentStatus==='UNPAID'&&typeof p.timeStamp==='string'&&/^\d+$/.test(p.timeStamp)&&typeof p.nonceStr==='string'&&!!p.nonceStr&&typeof p.package==='string'&&/^prepay_id=.+/.test(p.package)&&p.signType==='RSA'&&typeof p.paySign==='string'&&!!p.paySign}
module.exports={view,remaining,countdown,validLaunch}
