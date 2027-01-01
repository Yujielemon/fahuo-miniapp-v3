const api=require('../../api/order')
const {getAccessToken,getSessionEpoch}=require('../../utils/request')
const {payload}=require('../../utils/catalog')
const {readPending,getOrCreatePending,clearPending,decorate}=require('../../utils/checkout-safety')
const {currentMotionLevel,shouldAnimate}=require('../../utils/motion')
const messages={ORDER_ITEM_LIMIT_REACHED:'一次最多购买 50 种规格，请返回购物车取消勾选部分商品',CART_EMPTY:'购物车没有已选商品',SKU_UNAVAILABLE:'商品已下架或规格停用',PRICE_UNAVAILABLE:'部分商品没有有效价格',ORDER_STOCK_NOT_ENOUGH:'没有一个仓库能满足全部商品库存',ADDRESS_REQUIRED:'请选择收货地址',SHIPPING_FEE_NOT_CONFIGURED:'商家尚未配置运费'}
Page({
 data:{loading:true,submitting:false,recovering:false,error:'',notice:'',confirmation:null,selectedAddressId:null,remark:'',blockingMessages:[],pendingKey:'',pendingUnknown:false,retryReady:false,orderNo:'',showSuccess:false},
 onLoad(o){this._motionLevel=currentMotionLevel();const id=Number(o&&o.addressId);if(Number.isSafeInteger(id)&&id>0)this.setData({selectedAddressId:id})},
 onShow(){this._hidden=false;if(!this.data.submitting)this.loadConfirmation()},
 onHide(){this._hidden=true;this._seq=(this._seq||0)+1;this._writeSeq=(this._writeSeq||0)+1;clearTimeout(this._successTimer);if(this.data.showSuccess)this.setData({showSuccess:false})},
 onUnload(){this.onHide()},
 onPullDownRefresh(){this.loadConfirmation().finally(()=>wx.stopPullDownRefresh())},
 async loadConfirmation(){
  if(this.data.submitting||this.data.recovering)return
  const seq=(this._seq||0)+1;this._seq=seq
  const token=getAccessToken(),epoch=getSessionEpoch()
  // The remark / address selection draft belongs to the session
  // generation that typed it (C01): logout or an account switch bumps
  // the epoch, so drop the draft before it can display or submit
  // under the new account. Same-account rotation keeps the epoch.
  if(this._draftEpoch!=null&&this._draftEpoch!==epoch)this.setData({remark:'',notice:'',selectedAddressId:null})
  // Keep the previous confirmation on screen while re-reading (V7-031);
  // submit stays blocked by loading until the fresh fingerprint lands.
  // A different session generation clears it immediately instead.
  if(this._epoch!=null&&this._epoch!==epoch)this.setData({confirmation:null})
  this.setData({loading:true,error:'',retryReady:false,orderNo:'',pendingKey:'',pendingUnknown:false})
  if(!token){this._token=null;this._epoch=null;this._owner=null;this._draftEpoch=null;this.setData({loading:false,remark:'',notice:'',selectedAddressId:null,error:'请先微信登录后确认订单'});return}
  try{
   let raw
   try{raw=payload(await api.getOrderConfirmation(this.data.selectedAddressId))}
   catch(e){
    if(e.code!=='CUSTOMER_ADDRESS_NOT_FOUND')throw e
    if(seq!==this._seq||this._hidden)return
    if(epoch!==getSessionEpoch())return this._sessionChanged(seq)
    this.setData({selectedAddressId:null,notice:'原收货地址已不存在，请重新选择并确认'})
    raw=payload(await api.getOrderConfirmation(null))
   }
   if(seq!==this._seq||this._hidden)return
   if(epoch!==getSessionEpoch())return this._sessionChanged(seq)
   const c=decorate(raw)
   if(this._owner&&this._owner!==c.checkoutOwner)this.setData({remark:'',notice:''})
   this._owner=c.checkoutOwner;this._token=getAccessToken();this._epoch=epoch;this._draftEpoch=epoch
   const pending=readPending(c.checkoutOwner)
   const blocking=(c.blockingReasons||[]).map(x=>messages[x]||x)
   if(c.overLimit&&!(c.blockingReasons||[]).includes('ORDER_ITEM_LIMIT_REACHED'))blocking.push(messages.ORDER_ITEM_LIMIT_REACHED)
   this.setData({confirmation:c,selectedAddressId:c.selectedAddress?.id??null,blockingMessages:blocking,loading:false,error:'',pendingKey:pending||'',pendingUnknown:!!pending})
   if(pending)await this.recover()
  }catch(e){
   if(seq!==this._seq||this._hidden)return
   if(epoch!==getSessionEpoch()){
    if(e&&e.authExpired&&!getAccessToken()){this._token=null;this._epoch=null;this._owner=null;this._draftEpoch=null;this.setData({loading:false,confirmation:null,remark:'',notice:'',selectedAddressId:null,error:'登录状态已失效，请重新登录'});return}
    return this._sessionChanged(seq)
   }
   this.setData({loading:false,confirmation:null,error:e.message||'订单确认信息读取失败'})
  }
 },
 _sessionChanged(seq){
  if(seq!==this._seq||this._hidden)return
  this._token=null;this._epoch=null;this._owner=null;this._draftEpoch=null
  this.setData({loading:false,confirmation:null,remark:'',notice:'',selectedAddressId:null,pendingKey:'',pendingUnknown:false,retryReady:false,error:getAccessToken()?'':'请先微信登录后确认订单'})
  if(getAccessToken())return this.loadConfirmation()
 },
 selectAddress(e){if(this.data.submitting||this.data.recovering||this.data.loading||this.data.orderNo)return;const id=Number(e.currentTarget.dataset.id);if(!Number.isSafeInteger(id)||id<=0)return;this._draftEpoch=getSessionEpoch();this.setData({selectedAddressId:id});this.loadConfirmation()},
 manageAddresses(){if(!this.data.submitting&&!this.data.recovering&&!this.data.orderNo)wx.navigateTo({url:'/pages/address/index?select=1',events:{addressSelected:address=>{if(address&&address.id){this._draftEpoch=getSessionEpoch();this.setData({selectedAddressId:address.id})}}}})},
 inputRemark(e){if(!this.data.submitting&&!this.data.recovering){this._draftEpoch=getSessionEpoch();this.setData({remark:e.detail.value})}},
 imageError(e){const c=this.data.confirmation;if(!c)return;const i=c.items.findIndex(x=>String(x.cartItemId)===String(e.currentTarget.dataset.id));if(i>=0)this.setData({['confirmation.items['+i+'].imageFailed']:true})},
 goLogin(){wx.navigateTo({url:'/pages/account/index'})},
 goCart(){if(!this.data.submitting&&!this.data.recovering)wx.navigateBack({delta:1,fail:()=>wx.reLaunch({url:'/pages/cart/index'})})},
 async recover(){
  if(this.data.submitting||this.data.recovering||!this.data.pendingKey||!this._owner)return
  const epoch=getSessionEpoch(),owner=this._owner,key=this.data.pendingKey,seq=this._seq
  if(!getAccessToken()||this._epoch==null||epoch!==this._epoch){this.setData({error:'登录状态已变化，请重新读取结算信息'});return}
  this._token=getAccessToken()
  const writeSeq=(this._writeSeq||0)+1;this._writeSeq=writeSeq;this._activeWriteSeq=writeSeq
  this.setData({recovering:true,pendingUnknown:true,retryReady:false})
  try{
   const order=payload(await api.findOrderByRequest(key))
   if(seq===this._seq&&!this._hidden&&epoch===getSessionEpoch())this.showOrder(order,owner,key)
  }catch(e){
   if(seq!==this._seq||this._hidden)return
   if(epoch!==getSessionEpoch()){
    if(e&&e.authExpired&&!getAccessToken())this.setData({error:'登录状态已失效，请重新登录后查询原提交结果（提交编号已保留，不会重复下单）'})
    return
   }
   if(e.code==='ORDER_REQUEST_NOT_FOUND'&&e.statusCode===404)this.setData({retryReady:true,notice:'暂未查到原订单。如需继续，请核对当前内容后使用同一提交编号重试。'})
   else if(e.statusCode===401)this.setData({error:'登录已过期，请重新登录后查询原提交结果（提交编号已保留，不会重复下单）'})
   else this.setData({error:e.message||'订单查询失败，请稍后重试'})
  }finally{if(writeSeq===this._activeWriteSeq)this.setData({recovering:false})}
 },
 showOrder(order,owner,key){
  if(!order||typeof order.orderNo!=='string'||!order.orderNo)throw Error('订单返回信息无效')
  this.setData({orderNo:order.orderNo,pendingUnknown:false,retryReady:false,error:'',notice:'已找到订单，不会再次提交'})
  this._created={owner,key,orderNo:order.orderNo}
  if(shouldAnimate(this._motionLevel,'check')&&!this._hidden){
   this.setData({showSuccess:true})
   clearTimeout(this._successTimer)
   this._successTimer=setTimeout(()=>{this.setData({showSuccess:false});this.openOrder()},this._motionLevel==='full'?980:650)
  }else this.openOrder()
 },
 openOrder(){
  const created=this._created;if(!created)return
  wx.redirectTo({url:'/pages/order-detail/index?orderNo='+encodeURIComponent(created.orderNo),
   success:()=>{try{clearPending(created.owner,created.key)}catch(_){}},
   fail:()=>{this.setData({error:'订单已创建，请点击查看订单'})}})
 },
 async submitOrder(){
  const c=this.data.confirmation
  if(this.data.loading||this.data.submitting||this.data.recovering||this.data.orderNo||!c?.ready||(this.data.pendingUnknown&&!this.data.retryReady))return
  if(!getAccessToken()||this._epoch==null||getSessionEpoch()!==this._epoch){this.loadConfirmation();return}
  const epoch=getSessionEpoch(),writeSeq=(this._writeSeq||0)+1;this._writeSeq=writeSeq;this._activeWriteSeq=writeSeq
  this._token=getAccessToken()
  let key
  try{key=getOrCreatePending(c.checkoutOwner)}catch(e){this.setData({error:e.message||'无法保存提交编号，请重试'});return}
  const command={addressId:c.selectedAddress.id,idempotencyKey:key,remark:this.data.remark,confirmationFingerprint:c.confirmationFingerprint}
  this.setData({submitting:true,error:'',pendingKey:key,pendingUnknown:true,retryReady:false})
  try{
   const order=payload(await api.createOrder(command))
   if(epoch!==getSessionEpoch()||this._hidden)return
   this.showOrder(order,c.checkoutOwner,key)
  }catch(e){
   if(this._hidden)return
   if(epoch!==getSessionEpoch()){
    if(e&&e.authExpired&&!getAccessToken())this.setData({error:'登录状态已失效，本次提交未被服务器受理。请重新登录后使用原提交编号重试（编号已保留，不会重复下单）',confirmation:null,notice:'重新登录后再次提交仍使用原编号'})
    return
   }
   if(e.statusCode===401)this.setData({error:'登录已过期，本次提交未被服务器受理。请重新登录后使用原提交编号重试（编号已保留，不会重复下单）',confirmation:null,notice:'重新登录后再次提交仍使用原编号'})
   else if((e.statusCode===400||e.statusCode===422)&&e.code!=='ORDER_REQUEST_CONFLICT'){
    // Definitive business rejection (V7-010): the server did not create
    // an order, so the pending key must not trap the user in a
    // query-original loop. Clear it and re-read the confirmation so
    // the blocking reason (e.g. over 50 lines) is shown for editing.
    try{clearPending(c.checkoutOwner,key)}catch(_){}
    this.setData({pendingKey:'',pendingUnknown:false,retryReady:false,notice:(e.message||'提交被拒绝')+'。请按提示修改后重新提交。'})
    await this.loadConfirmation()
   }
   else this.setData({error:(e.message||'订单结果未确认')+'；请先查询原提交结果',confirmation:null,notice:'再次提交仍使用原编号，不会自动创建新编号'})
  }finally{
   if(writeSeq===this._activeWriteSeq)this.setData({submitting:false})
   if(!this._hidden&&epoch!==getSessionEpoch())this.loadConfirmation()
  }
 }

})
