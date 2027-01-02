const { getOrder, startWechatPayment, getPaymentStatus, aftersale, cancelOrder } = require('../../api/order')
const {getAccessToken,getSessionEpoch}=require('../../utils/request')
const {payload,productUrl}=require('../../utils/catalog')
const env=require('../../config/env')
const {view,remaining,countdown,validLaunch}=require('../../utils/payment-state')
const {trackTime}=require('../../utils/shipment')
const {decorateCase,canCancelOrder,cancelBlockedHint}=require('../../utils/aftersale')
const {moneyText,currencySymbol}=require('../../utils/money')
function decorateMoney(order){
 const o={...order,currencySymbol:currencySymbol(order.currency)}
 for(const k of ['payableAmount','itemAmount','shippingFee','paidAmount','discountAmount'])o[k+'Text']=moneyText(order[k])
 o.items=(order.items||[]).map(i=>({...i,unitPriceText:moneyText(i.unitPrice),lineAmountText:moneyText(i.lineAmount)}))
 o.hasDiscount=Number(order.discountAmount)>0
 return o
}

const STATUS_LABELS = {
  PENDING_PAYMENT: '待付款',
  PAYMENT_REVIEW: '已付款，待人工核实',
  CLOSED: '已关闭',
  REFUNDED: '已全额退款',
  PAID: '已付款',
  PROCESSING: '处理中',
  SHIPPED: '已发货',
  COMPLETED: '已完成'
}


function requestWechatPayment(params) {
  return new Promise((resolve, reject) => {
    wx.requestPayment({
      timeStamp: params.timeStamp,
      nonceStr: params.nonceStr,
      package: params.package,
      signType: params.signType,
      paySign: params.paySign,
      success: resolve,
      fail: reject
    })
  })
}

Page({
  openProduct(e){
    const {productId,skuId}=e.currentTarget.dataset
    if(productId)wx.navigateTo({url:productUrl(productId,skuId)})
  },
  data: {
    loading: true,
    error: '',
    order: null,
    statusLabel: '',
    paying: false,
    paymentChecking:false,paymentView:null,remainingText:'--:--',paymentNotice:'',paymentError:'',
    aftersaleCase: null,
    aftersaleError: '',
    cancelling: false,
    canCancel: false,
    cancelBlockedHint: '',
    aftersaleLoaded: false,
    merchantWechatId: env.merchantWechatId||''
  },

  onLoad(options) {
    this.orderNo = options.orderNo || ''
  },

  onShow() {
    this._hidden=false
    if(!this.data.paying){this._pollCount=0;this.loadOrder()}
  },
  onHide(){this._hidden=true;this._seq=(this._seq||0)+1;this.stopTimers();this._status=null;this.setData({paymentChecking:false,paymentView:null})},
  onUnload(){this.onHide();this._destroyed=true},
  stopTimers(){clearInterval(this._ticker);clearTimeout(this._pollTimer);this._ticker=null;this._pollTimer=null},
  onPullDownRefresh(){this.manualRefresh().finally(()=>wx.stopPullDownRefresh())},
  manualRefresh(){
    if(this.data.paying||this.data.paymentChecking||this.data.loading)return Promise.resolve()
    this._pollCount=0;return this.loadOrder()
  },
  async loadOrder(){
    if(this.data.paying||this._destroyed)return
    const seq=(this._seq||0)+1;this._seq=seq;const token=getAccessToken(),epoch=getSessionEpoch()
    this.stopTimers();this._status=null
    // Same order + same session: keep it on screen while re-reading
    // (V7-031). Payment actions stay blocked: paymentView is cleared
    // and only a fresh checkPayment can re-enable paying.
    const keep=!!this.data.order&&this.data.order.orderNo===this.orderNo&&this._epoch===getSessionEpoch()
    this._epoch=getSessionEpoch()
    if(keep)this.setData({loading:false,error:'',paymentView:null,paymentError:'',remainingText:'--:--'})
    else this.setData({loading:true,error:'',order:null,paymentView:null,paymentError:'',remainingText:'--:--',aftersaleCase:null,aftersaleLoaded:false,canCancel:false,cancelBlockedHint:''})
    if(!this.orderNo||!token){this.setData({loading:false,error:!token?'请先微信登录':'缺少订单编号'});return}
    try{
      const order=payload(await getOrder(this.orderNo))
      if(seq!==this._seq||this._hidden)return
      // Same-account rotation keeps the epoch: accept the renewed
      // session's result. Logout / switch bumps the epoch and the old
      // account's order is discarded.
      if(epoch!==getSessionEpoch()||order.orderNo!==this.orderNo)throw Error('登录状态或订单已变化，请刷新')
      const shipment=order.shipment
      // Illegal/empty/out-of-range track times degrade to 时间待同步
      // (shared trackTime); they must never throw and blank the order.
      if(shipment&&Array.isArray(shipment.tracks))shipment.tracks=shipment.tracks.map((t,i)=>{const row=t&&typeof t==='object'?t:{};return {...row,key:i,displayTime:trackTime(row.time)}})
      this._token=token;this._epoch=epoch
      this.setData({order:decorateMoney(order),statusLabel:STATUS_LABELS[order.orderStatus]||'状态待核实',loading:false,canCancel:canCancelOrder(order),cancelBlockedHint:cancelBlockedHint(order)})
      if(order.orderStatus==='PENDING_PAYMENT')await this.checkPayment()
      if(seq===this._seq&&!this._hidden&&this.data.order?.paymentStatus==='PAID')await this.loadAftersale()
    }catch(e){if(seq===this._seq)this.setData({loading:false,order:null,error:e.message||'读取订单失败'})}
  },
  applyStatus(status,elapsed){
    if(!status||status.orderNo!==this.orderNo||!Number.isFinite(Number(status.remainingSeconds)))throw Error('支付状态响应不匹配')
    this._status=status;this._clockStart=Date.now();this._seconds=remaining(status.remainingSeconds,elapsed)
    const order={...this.data.order,orderStatus:status.orderStatus,paymentStatus:status.paymentStatus,paidAmount:status.paidAmount}
    this.setData({order:decorateMoney(order),statusLabel:STATUS_LABELS[order.orderStatus]||'状态待核实',paymentError:'',canCancel:canCancelOrder(order),cancelBlockedHint:cancelBlockedHint(order)})
    this.tick()
    clearInterval(this._ticker)
    if(order.orderStatus==='PENDING_PAYMENT'&&this._seconds>0)this._ticker=setInterval(()=>this.tick(),1000)
  },
  tick(){
    if(!this._status||this._hidden)return
    const elapsed=Date.now()-this._clockStart
    const seconds=elapsed<0?0:remaining(this._seconds,elapsed)
    const v=view(this._status,seconds)
    this.setData({paymentView:v,remainingText:countdown(seconds)})
    if(seconds===0){clearInterval(this._ticker);this._ticker=null;this.schedulePoll()}
  },
  schedulePoll(){
    clearTimeout(this._pollTimer);this._pollTimer=null
    if(this._hidden||this._destroyed||this.data.paying||this.data.paymentChecking||this._pollCount>=5||!this.data.paymentView?.poll)return
    this._pollTimer=setTimeout(()=>{this._pollCount++;this.checkPayment()},5000)
  },
  async checkPayment(){
    if(this.data.paymentChecking||this._hidden||this._destroyed)return
    clearTimeout(this._pollTimer);this._pollTimer=null
    const seq=this._seq,epoch=getSessionEpoch(),started=Date.now()
    this.setData({paymentChecking:true,paymentView:null,paymentError:''})
    try{
      const status=payload(await getPaymentStatus(this.orderNo))
      if(seq!==this._seq||this._hidden)return
      if(this._epoch==null||epoch!==this._epoch||epoch!==getSessionEpoch()||!getAccessToken())throw Error('登录状态已变化，请刷新订单')
      this._token=getAccessToken()
      this.applyStatus(status,Math.max(0,Date.now()-started))
      return status
    }catch(e){
      if(seq===this._seq&&!this._hidden){this._status=null;clearInterval(this._ticker);this.setData({paymentView:null,paymentError:e.message||'暂时无法核实支付结果',remainingText:'--:--'})}
    }finally{
      if(!this._destroyed&&seq===this._seq){this.setData({paymentChecking:false});if(!this._hidden)this.schedulePoll()}
    }
  },
  async refreshPayment(){
    if(this.data.paying||this.data.paymentChecking)return
    this._pollCount=0
    await this.loadOrder()
  },
  async payNow(){
    if(this.data.paying||this.data.paymentChecking||this.data.loading||!this.data.paymentView?.canPay||this._hidden)return
    if(this._epoch==null||this._epoch!==getSessionEpoch()||!getAccessToken()){await this.loadOrder();return}
    this.stopTimers()
    const epoch=this._epoch
    this.setData({paying:true,paymentNotice:'',paymentError:''})
    try{
      // Fresh server check before the launch; the server repeats this gate.
      const status=await this.checkPayment()
      if(!status||!this.data.paymentView?.canPay||this._hidden||epoch!==getSessionEpoch()||!getAccessToken())return
      const payment=payload(await startWechatPayment(this.orderNo))
      if(this._hidden||epoch!==getSessionEpoch()||!getAccessToken())return
      if(!validLaunch(payment,this.orderNo)){
        this.setData({paymentNotice:'未调起收银台，请核实订单状态。'})
        return
      }
      try{
        await requestWechatPayment(payment)
        this.setData({paymentNotice:'微信收银台已返回，正在核实付款结果。'})
      }catch(e){
        this.setData({paymentNotice:/cancel/i.test(e?.errMsg||'')?'已退出微信收银台，订单保留，正在核实付款状态。':'收银台未确认付款结果，请先核实订单。'})
      }
    }catch(e){this.setData({paymentNotice:'支付请求结果未确认，请先核实订单状态。'})}
    finally{
      if(!this._destroyed){
        this.setData({paying:false,paymentView:null})
        if(!this._hidden){this._pollCount=0;await this.loadOrder()}
      }
    }
  },

  async loadAftersale() {
    const seq=this._seq,epoch=getSessionEpoch()
    this.setData({ aftersaleLoaded: false, aftersaleError: '' })
    try {
      const r = await aftersale(this.orderNo)
      if (!r || r.code !== 'SUCCESS') throw new Error((r && r.message) || '售后读取失败')
      if(seq!==this._seq||this._hidden||epoch!==getSessionEpoch())return
      const c = decorateCase(r.data || null)
      this.setData({ aftersaleCase: c, aftersaleLoaded: true })
    } catch (e) {
      if(seq===this._seq&&!this._hidden)this.setData({ aftersaleCase: null, aftersaleError: e.message || '售后读取失败' })
    }
  },

  cancelOrderTap(){
    const o=this.data.order
    // Partially shipped / shipped orders cannot cancel (backend 409);
    // never promise an automatic refund for them, guide to aftersale.
    if(!o||this.data.cancelling||this._cancelInFlight||!canCancelOrder(o))return
    this._cancelInFlight=true
    const paid=o.paymentStatus==='PAID'
    wx.showModal({title:'取消订单',content:paid?'已付款未发货订单将自动审核并原路退款，确认取消？':'确认取消该订单？',success:async r=>{
      if(!r.confirm){this._cancelInFlight=false;return}
      this.setData({cancelling:true})
      try{
        const res=payload(await cancelOrder(this.orderNo))
        wx.showToast({title:res&&res.message?res.message:'已取消',icon:'none'})
        await this.loadOrder()
      }catch(e){
        // 401 with a recovered session / timeout: the cancel write is
        // never replayed automatically. Re-read the original order state
        // and let the user explicitly decide whether to cancel again.
        if(e&&(e.sessionRecovered||e.networkFailure||e.authTransient)){
          wx.showToast({title:e.sessionRecovered?'登录状态已恢复，请核对订单状态后重新操作':'取消结果未确认，请先核实订单状态',icon:'none'})
          await this.loadOrder()
        }else if(e&&e.authExpired){
          wx.showToast({title:'登录状态已失效，请重新登录后核对订单状态',icon:'none'})
        }else{
          wx.showToast({title:e.message||'取消失败，请刷新后重试',icon:'none'})
        }
      }finally{this._cancelInFlight=false;this.setData({cancelling:false})}
    },fail:()=>{this._cancelInFlight=false}})
  },

  goLogistics() {
    const order=this.data.order
    if(order?.shipment||(Array.isArray(order?.packageShipments)&&order.packageShipments.length))wx.navigateTo({url:'/pages/logistics/index?orderNo='+encodeURIComponent(this.orderNo)})
  },
  goAftersale() {
    // P1-9: PAYMENT_REVIEW orders cannot apply for aftersale (backend
    // rejects them); only let the user view an existing case's progress.
    if(this.data.order?.orderStatus==='PAYMENT_REVIEW'&&!this.data.aftersaleCase)return
    if(this.data.order?.paymentStatus==='PAID')wx.navigateTo({url:'/pages/aftersale/index?orderNo='+encodeURIComponent(this.orderNo)})
  },
  copyMerchantWechat(){if(this.data.merchantWechatId)wx.setClipboardData({data:this.data.merchantWechatId})},
  copyTracking() {
    const shipment = this.data.order && this.data.order.shipment
    if (shipment && shipment.trackingNo) wx.setClipboardData({ data: shipment.trackingNo })
  },

  copyOrderNo(){if(this.data.order?.orderNo)wx.setClipboardData({data:this.data.order.orderNo})},
  goLogin(){wx.navigateTo({url:'/pages/account/index'})},
  goHome(){wx.reLaunch({url:'/pages/index/index'})}
})
