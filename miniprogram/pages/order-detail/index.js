const { getOrder, startWechatPayment, getPaymentStatus, aftersale, cancelOrder } = require('../../api/order')
const {getAccessToken}=require('../../utils/request')
const {payload}=require('../../utils/catalog')
const env=require('../../config/env')
const {view,remaining,countdown,validLaunch}=require('../../utils/payment-state')
const {trackTime}=require('../../utils/shipment')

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

const CASE_LABELS = { PENDING:'待商家审核', ACCEPTED:'商家已同意', RETURN_SENT:'已登记退货物流', INSPECTED:'已验收，待财务审批', APPROVED:'退款已批准，待支付平台确认', REJECTED:'申请已驳回', CANCELLED:'已撤销' }
const REFUND_LABELS = { CREATING:'待执行退款', UNKNOWN:'退款结果待核实', PROCESSING:'退款处理中', SUCCESS:'微信退款成功', CLOSED:'退款关闭，需联系商家', ABNORMAL:'退款异常，需联系商家' }
const RETURN_CARRIERS = ['SF','ZTO','YTO','STO','YUNDA','JD','EMS','JT']
const RETURN_NAMES = ['顺丰','中通','圆通','申通','韵达','京东','邮政EMS','极兔']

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
  data: {
    loading: true,
    error: '',
    order: null,
    statusLabel: '',
    paying: false,
    paymentChecking:false,paymentView:null,remainingText:'--:--',paymentNotice:'',paymentError:'',
    aftersaleCase: null,
    aftersaleError: '',
    aftersaleBusy: false,
    cancelling: false,
    aftersaleLoaded: false,
    merchantWechatId: env.merchantWechatId||'',
    returnNames: RETURN_NAMES,
    returnIndex: 0,
    returnTracking: ''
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
    const seq=(this._seq||0)+1;this._seq=seq;const token=getAccessToken()
    this.stopTimers();this._status=null
    this.setData({loading:true,error:'',order:null,paymentView:null,paymentError:'',remainingText:'--:--',aftersaleCase:null,aftersaleLoaded:false})
    if(!this.orderNo||!token){this.setData({loading:false,error:!token?'请先微信登录':'缺少订单编号'});return}
    try{
      const order=payload(await getOrder(this.orderNo))
      if(seq!==this._seq||this._hidden)return
      if(token!==getAccessToken()||order.orderNo!==this.orderNo)throw Error('登录状态或订单已变化，请刷新')
      const shipment=order.shipment
      // Illegal/empty/out-of-range track times degrade to 时间待同步
      // (shared trackTime); they must never throw and blank the order.
      if(shipment&&Array.isArray(shipment.tracks))shipment.tracks=shipment.tracks.map((t,i)=>{const row=t&&typeof t==='object'?t:{};return {...row,key:i,displayTime:trackTime(row.time)}})
      this._token=token
      this.setData({order,statusLabel:STATUS_LABELS[order.orderStatus]||order.orderStatus,loading:false})
      if(order.orderStatus==='PENDING_PAYMENT')await this.checkPayment()
      if(seq===this._seq&&!this._hidden&&this.data.order?.paymentStatus==='PAID')await this.loadAftersale()
    }catch(e){if(seq===this._seq)this.setData({loading:false,order:null,error:e.message||'读取订单失败'})}
  },
  applyStatus(status,elapsed){
    if(!status||status.orderNo!==this.orderNo||!Number.isFinite(Number(status.remainingSeconds)))throw Error('支付状态响应不匹配')
    this._status=status;this._clockStart=Date.now();this._seconds=remaining(status.remainingSeconds,elapsed)
    const order={...this.data.order,orderStatus:status.orderStatus,paymentStatus:status.paymentStatus,paidAmount:status.paidAmount}
    this.setData({order,statusLabel:STATUS_LABELS[order.orderStatus]||order.orderStatus,paymentError:''})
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
    const seq=this._seq,token=getAccessToken(),started=Date.now()
    this.setData({paymentChecking:true,paymentView:null,paymentError:''})
    try{
      const status=payload(await getPaymentStatus(this.orderNo))
      if(seq!==this._seq||this._hidden)return
      if(!token||token!==this._token||token!==getAccessToken())throw Error('登录状态已变化，请刷新订单')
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
    if(!this._token||this._token!==getAccessToken()){await this.loadOrder();return}
    this.stopTimers()
    const token=this._token
    this.setData({paying:true,paymentNotice:'',paymentError:''})
    try{
      // Fresh server check before the launch; the server repeats this gate.
      const status=await this.checkPayment()
      if(!status||!this.data.paymentView?.canPay||this._hidden||token!==getAccessToken())return
      const payment=payload(await startWechatPayment(this.orderNo))
      if(this._hidden||token!==getAccessToken())return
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
    const seq=this._seq,token=getAccessToken()
    this.setData({ aftersaleLoaded: false, aftersaleError: '' })
    try {
      const r = await aftersale(this.orderNo)
      if (!r || r.code !== 'SUCCESS') throw new Error((r && r.message) || '售后读取失败')
      if(seq!==this._seq||this._hidden||token!==getAccessToken())return
      const c = r.data || null
      if (c) {
        c.statusLabel = CASE_LABELS[c.status] || c.status
        c.refundLabel = REFUND_LABELS[c.refundStatus] || ''
      }
      this.setData({ aftersaleCase: c, aftersaleLoaded: true })
    } catch (e) {
      if(seq===this._seq&&!this._hidden)this.setData({ aftersaleCase: null, aftersaleError: e.message || '售后读取失败' })
    }
  },

  async submitAftersale() {
    if (this.data.aftersaleBusy || !this.data.aftersaleLoaded) return
    this.setData({ aftersaleBusy: true })
    try {
      const r = await new Promise((resolve,reject) => wx.showModal({ title:'整单全额售后申请', editable:true, placeholderText:'请输入售后原因（最多255字）', success:resolve, fail:reject }))
      if (!r.confirm) return
      const reason = (r.content || '').trim()
      if (!reason || reason.length > 255) throw new Error('请填写1至255字原因')
      await this.aftersaleAction('', { reason })
    } catch(e) { wx.showToast({title:e.message || '提交失败，请刷新核实',icon:'none'}) }
    finally { this.setData({ aftersaleBusy:false }) }
  },
  async aftersaleAction(suffix,data) {
    const r = await aftersale(this.orderNo,'POST',data,suffix)
    if (!r || r.code !== 'SUCCESS') throw new Error((r && r.message) || '操作失败')
    await this.loadAftersale()
  },
  cancelOrderTap(){
    const o=this.data.order
    if(!o||this.data.cancelling)return
    const paid=o.paymentStatus==='PAID'
    wx.showModal({title:'取消订单',content:paid?'已付款未发货订单将自动审核并原路退款，确认取消？':'确认取消该订单？',success:async r=>{
      if(!r.confirm)return
      this.setData({cancelling:true})
      try{const res=payload(await cancelOrder(this.orderNo));wx.showToast({title:res&&res.message?res.message:'已取消',icon:'none'});await this.loadOrder()}
      catch(e){wx.showToast({title:e.message||'取消失败，请刷新后重试',icon:'none'})}
      finally{this.setData({cancelling:false})}
    }})
  },
  async cancelAftersale() {
    const c=this.data.aftersaleCase
    if (!c || this.data.aftersaleBusy) return
    this.setData({aftersaleBusy:true})
    try { await this.aftersaleAction('/'+c.id+'/cancel',{}) }
    catch(e) {wx.showToast({title:e.message||'撤销失败',icon:'none'})}
    finally {this.setData({aftersaleBusy:false})}
  },
  changeReturnCarrier(e) {this.setData({returnIndex:Number(e.detail.value)})},
  changeReturnTracking(e) {this.setData({returnTracking:e.detail.value})},
  async sendReturn() {
    const c=this.data.aftersaleCase
    if(!c || this.data.aftersaleBusy)return
    this.setData({aftersaleBusy:true})
    try {await this.aftersaleAction('/'+c.id+'/return',{carrier:RETURN_CARRIERS[this.data.returnIndex],tracking:this.data.returnTracking.trim()})}
    catch(e){wx.showToast({title:e.message||'登记失败',icon:'none'})}
    finally{this.setData({aftersaleBusy:false})}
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
  goHome(){wx.reLaunch({url:'/pages/index/index'})},
  goCart() {
    wx.redirectTo({ url: '/pages/cart/index' })
  }
})
