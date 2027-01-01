const {getOrder,aftersale,getAftersaleEvents,getAftersaleEligibility}=require('../../api/order')
const {getProduct}=require('../../api/product')
const {getAccessToken,getSessionEpoch}=require('../../utils/request')
const {payload}=require('../../utils/catalog')
const {decorateCase,decorateEvents,canApply,canApplyPartial,canApplyExchange,applyLabel,RETURN_CARRIERS,RETURN_NAMES}=require('../../utils/aftersale')
function money(v){const n=Number(v);return Number.isFinite(n)?n.toFixed(2):''}
Page({
 data:{loading:true,error:'',order:null,caseData:null,events:[],timelineError:'',canApply:false,canApplyPartial:false,canApplyExchange:false,
  canSendReturn:false,applyText:'申请售后',applyBlockedReason:'',remainingRefundableLabel:'',unshippedAmountLabel:'',returnWindowText:'',
  partialLines:[],exchangeItemId:null,exchangeSkus:[],exchangeSkuId:null,exchangeQuantity:1,exchangeError:'',busy:false,
  returnCodes:RETURN_CARRIERS,returnNames:RETURN_NAMES,returnIndex:0,returnTracking:'',refreshing:false},
 onLoad(o){this.orderNo=o.orderNo||''},
 onShow(){this._hidden=false;return this.load(false)},
 onHide(){this._hidden=true;this._seq=(this._seq||0)+1;this._writeSeq=(this._writeSeq||0)+1;this._modalInFlight=false;this.setData({busy:false})},
 onUnload(){this.onHide()},
 onPullDownRefresh(){this.load(false).finally(()=>wx.stopPullDownRefresh())},
 // Same-session 401 rotation keeps the epoch: accept the current result
 // and adopt the rotated token. Switch/logout bump the epoch: discard
 // old-account data, end loading, and re-read under the new session.
 // Synchronously drop everything that belongs to a previous session:
 // order, case, timeline and the return-carrier/tracking inputs. Runs
 // before any queueing, so a switch/logout never leaves the old account
 // on screen while an old write is still in flight.
 _clearSessionData(extra){
  this._token=null;this._epoch=null;this._eligibility=null
  this.setData({order:null,caseData:null,events:[],canApply:false,canApplyPartial:false,canApplyExchange:false,canSendReturn:false,
   applyText:'申请售后',applyBlockedReason:'',remainingRefundableLabel:'',unshippedAmountLabel:'',returnWindowText:'',
   partialLines:[],exchangeItemId:null,exchangeSkus:[],exchangeSkuId:null,exchangeQuantity:1,exchangeError:'',
   timelineError:'',returnIndex:0,returnTracking:'',...(extra||{})})
 },
 _isolateStaleSession(){
  if(this._epoch!=null&&(this._epoch!==getSessionEpoch()||!getAccessToken())){
   this._clearSessionData({busy:false})
   return true
  }
  return false
 },
 _sessionChanged(seq,silent){
  if(seq!==this._seq||this._hidden)return
  this._clearSessionData({busy:false,loading:false,error:getAccessToken()?'':'请先微信登录'})
  if(getAccessToken())return this.load(silent)
 },
 async load(silent,fromAction){
  // Session isolation first, synchronously, before any queueing: after a
  // switch/logout the old account's data is gone even if its write has
  // not settled yet, and the new session reads immediately.
  this._isolateStaleSession()
  // A refresh requested while a same-session write is in flight must not
  // read pre-write state and then swallow the write result. Queue it; the
  // action drains its own session's queue after it settles (success
  // already reloads fresh state). A write from a previous session never
  // queues the new session behind it: that is what deadlocked the
  // post-submit reload, whose _sessionChanged re-read queued behind the
  // very action awaiting it.
  if(!fromAction&&this._writeInFlight&&this._writeEpoch===getSessionEpoch()){
   const epoch=getSessionEpoch()
   return new Promise(resolve=>{
    (this._queuedRefreshResolvers=this._queuedRefreshResolvers||[]).push({epoch,resolve})
    this._refreshQueued=true
   })
  }
  const seq=(this._seq||0)+1;this._seq=seq;const token=getAccessToken(),epoch=getSessionEpoch()
  this._lastLoadEpoch=epoch
  if(!this.orderNo||!token){this._clearSessionData({loading:false,error:!token?'请先微信登录':'缺少订单编号'});return}
  const quiet=silent===true||!!this.data.order
  this.setData({loading:!quiet,error:'',timelineError:''})
  const stale=()=>seq!==this._seq||this._hidden
  try{
   // Order and aftersale case are independent reads: fetch them in
   // parallel (V7-023) instead of serialising two round trips. Events
   // still wait for the case id they depend on.
   const [order,response]=await Promise.all([getOrder(this.orderNo).then(payload),aftersale(this.orderNo)])
   if(stale())return
   if(epoch!==getSessionEpoch())return this._sessionChanged(seq,quiet)
   if(order.orderNo!==this.orderNo)throw Error('订单已变化，请重新读取')
   if(order.paymentStatus!=='PAID')throw Error('当前订单尚未确认付款，暂不能申请售后')
   if(stale())return
   if(epoch!==getSessionEpoch())return this._sessionChanged(seq,quiet)
   if(!response||response.code!=='SUCCESS')throw Error(response&&response.message||'售后信息读取失败')
   const c=decorateCase(response.data||null)
   // Server eligibility (return window / prior refunds / remaining quota /
   // per-line claimed quantities). If it cannot be read, fall back to the
   // local state gate; the backend still re-checks every submit.
   let eligibility=null
   try{
    const er=await getAftersaleEligibility(this.orderNo)
    if(stale())return
    if(epoch!==getSessionEpoch())return this._sessionChanged(seq,quiet)
    if(er&&er.code==='SUCCESS'&&er.data)eligibility=er.data
   }catch(e){
    if(stale())return
    if(epoch!==getSessionEpoch())return this._sessionChanged(seq,quiet)
   }
   this._eligibility=eligibility
   let events=[]
   if(c){
    try{
     const ev=await getAftersaleEvents(this.orderNo,c.id)
     if(stale())return
     if(epoch!==getSessionEpoch())return this._sessionChanged(seq,quiet)
     if(!ev||ev.code!=='SUCCESS'||!Array.isArray(ev.data))throw Error(ev&&ev.message||'售后进度暂不可用')
     events=decorateEvents(ev.data)
    }catch(e){
     if(stale())return
     if(epoch!==getSessionEpoch())return this._sessionChanged(seq,quiet)
     this.setData({timelineError:e.message||'售后进度读取失败'})
    }
   }
   if(stale())return
   if(epoch!==getSessionEpoch())return this._sessionChanged(seq,quiet)
   const index=c?RETURN_CARRIERS.indexOf(c.returnCarrier):-1
   this._token=getAccessToken();this._epoch=epoch
   const claimed=new Map((eligibility&&Array.isArray(eligibility.lines)?eligibility.lines:[])
    .map(l=>[Number(l.orderItemId),l]))
   const partialLines=(Array.isArray(order.items)?order.items:[]).map(item=>{
    const line=claimed.get(Number(item.itemId))
    const returnable=line?Math.max(0,Number(line.returnableQuantity)||0):item.quantity
    const spec=item.specificationSnapshot||{}
    return {itemId:item.itemId,productId:item.productId,skuId:item.skuId,productName:item.productName,
     skuCode:item.skuCode,specText:[spec.colorName,spec.sizeName].filter(Boolean).join(' '),
     quantity:item.quantity,unitPriceLabel:money(item.unitPrice),returnableQuantity:returnable,selectedQuantity:0}
   })
   const blocked=eligibility&&eligibility.blockedReason?String(eligibility.blockedReason):''
   this.setData({order,caseData:c,events,
    canApply:canApply(order,c,eligibility),
    canApplyPartial:canApplyPartial(order,c,eligibility),
    canApplyExchange:canApplyExchange(order,c,eligibility),
    canSendReturn:!!(c&&c.canSendReturn),
    applyText:applyLabel(order),
    applyBlockedReason:canApply(order,c,eligibility)?'':blocked,
    remainingRefundableLabel:eligibility?money(eligibility.remainingRefundableAmount):'',
    unshippedAmountLabel:eligibility&&eligibility.unshippedAmount!=null?money(eligibility.unshippedAmount):'',
    returnWindowText:eligibility&&eligibility.returnWindowEndsAt
     ?'退货申请期限至 '+String(eligibility.returnWindowEndsAt).replace('T',' ').slice(0,16):'',
    partialLines,exchangeItemId:null,exchangeSkus:[],exchangeSkuId:null,exchangeQuantity:1,exchangeError:'',
    returnIndex:index>=0?index:0,returnTracking:c&&c.returnTracking||'',loading:false,error:''})
  }catch(e){
   if(stale())return
   if(epoch!==getSessionEpoch()){
    if(e&&e.authExpired&&!getAccessToken()){this._clearSessionData({busy:false,loading:false,error:'登录状态已失效，请重新登录'});return}
    return this._sessionChanged(seq,quiet)
   }
   this.setData({loading:false,error:e.message||'售后信息读取失败'})
  }
 },
 async action(suffix,data,successText){
  // Data was loaded under this._epoch; rotation keeps it, switch/logout
  // must never submit the old account's case under the new session.
  if(this.data.busy||(this._writeInFlight&&this._writeEpoch===getSessionEpoch())||!this.data.order||this._epoch==null||this._epoch!==getSessionEpoch()||!getAccessToken())return
  const epoch=getSessionEpoch(),writeSeq=(this._writeSeq||0)+1;this._writeSeq=writeSeq;this._activeWriteSeq=writeSeq
  this._writeInFlight=true;this._writeEpoch=epoch
  this._token=getAccessToken()
  this.setData({busy:true})
  let succeeded=false,verifyAfter=false
  try{
   const r=await aftersale(this.orderNo,'POST',data,suffix)
   if(!r||r.code!=='SUCCESS')throw Error(r&&r.message||'操作失败')
   if(this._hidden||epoch!==getSessionEpoch())return
   succeeded=true
   wx.showToast({title:successText,icon:'success'})
   await this.load(true,true)
  }catch(e){
   if(this._hidden)return
   if(epoch!==getSessionEpoch()){
    if(e&&e.authExpired&&!getAccessToken())wx.showToast({title:'登录状态已失效，请重新登录后核对售后状态',icon:'none'})
    return
   }
   // 401 with a recovered session and network timeouts (unknown result)
   // are never replayed automatically: re-read the original state first
   // and let the user explicitly decide whether to act again.
   if(e&&(e.sessionRecovered||e.networkFailure||e.authTransient)){
    verifyAfter=true
    wx.showToast({title:e.sessionRecovered?'登录状态已恢复，请核对售后状态后重新操作':'操作结果未确认，请先核实售后状态',icon:'none'})
   }else{
    wx.showToast({title:e.message||'操作失败，请刷新核实',icon:'none'})
   }
  }
  finally{
   if(writeSeq===this._activeWriteSeq){this._writeInFlight=false;this._writeEpoch=null}
   if(writeSeq===this._activeWriteSeq&&!this._hidden)this.setData({busy:false})
   // Drain only this session's queued refreshes. Reload when a queued
   // same-session refresh still needs post-write truth (success already
   // reloaded it), when the write result is unknown / the session was
   // recovered (verify original state, never replay), or when the
   // session changed and nobody has read under the new session yet.
   const entries=this._queuedRefreshResolvers||[]
   const mine=entries.filter(e=>e.epoch===epoch)
   this._queuedRefreshResolvers=entries.filter(e=>e.epoch!==epoch)
   this._refreshQueued=this._queuedRefreshResolvers.length>0
   const resolveMine=()=>mine.forEach(e=>e.resolve())
   const needReload=!this._hidden&&(((mine.length>0&&!succeeded)||verifyAfter)&&epoch===getSessionEpoch()
    ||(epoch!==getSessionEpoch()&&this._lastLoadEpoch!==getSessionEpoch()))
   if(needReload)this.load(true).then(resolveMine,resolveMine)
   else resolveMine()
  }
 },
 // One modal at a time: concurrent taps must not stack reason prompts or
 // submit twice. The write itself is additionally guarded in action().
 async _askReason(title,content){
  if(this._modalInFlight||this.data.busy)return null
  this._modalInFlight=true
  try{
   const r=await new Promise(resolve=>wx.showModal({title,content,editable:true,placeholderText:'请输入售后原因（最多255字）',success:resolve,fail:()=>resolve({confirm:false})}))
   if(!r.confirm)return null
   const reason=String(r.content||'').trim()
   if(!reason||reason.length>255){wx.showToast({title:'请填写1至255字售后原因',icon:'none'});return null}
   return reason
  }finally{this._modalInFlight=false}
 },
 async submit(){
  if(!this.data.canApply||this.data.busy)return
  const reason=await this._askReason(this.data.applyText,'本申请针对整笔订单，金额以服务器订单及支付记录核验为准。')
  if(reason==null)return
  await this.action('',{reason},'售后申请已提交')
 },
 changePartialQty(e){
  const itemId=Number(e.currentTarget.dataset.itemId)
  const lines=this.data.partialLines.map(l=>{
   if(Number(l.itemId)!==itemId)return l
   const qty=Math.max(0,Math.min(l.returnableQuantity,Math.floor(Number(e.detail.value)||0)))
   return {...l,selectedQuantity:qty}
  })
  this.setData({partialLines:lines})
 },
 stepPartialQty(e){
  const itemId=Number(e.currentTarget.dataset.itemId),delta=Number(e.currentTarget.dataset.delta)||0
  const line=this.data.partialLines.find(l=>Number(l.itemId)===itemId)
  if(!line)return
  this.changePartialQty({currentTarget:{dataset:{itemId}},detail:{value:line.selectedQuantity+delta}})
 },
 async submitPartial(){
  if(!this.data.canApplyPartial||this.data.busy)return
  const items=this.data.partialLines.filter(l=>l.selectedQuantity>0)
   .map(l=>({orderItemId:l.itemId,quantity:l.selectedQuantity}))
  if(!items.length){wx.showToast({title:'请选择要退的商品和数量',icon:'none'});return}
  const reason=await this._askReason('按商品部分退款','已发货商品需按商家指引寄回，验收后按实收数量退款；原运费不退，金额以服务器核验为准。')
  if(reason==null)return
  await this.action('/partial',{reason,items},'部分退款申请已提交')
 },
 async selectExchangeItem(e){
  if(!this.data.canApplyExchange||this.data.busy)return
  const itemId=Number(e.currentTarget.dataset.itemId)
  const line=this.data.partialLines.find(l=>Number(l.itemId)===itemId)
  if(!line||line.returnableQuantity<=0){wx.showToast({title:'该商品已无可换数量',icon:'none'});return}
  const epoch=getSessionEpoch()
  this.setData({exchangeItemId:itemId,exchangeSkuId:null,exchangeSkus:[],exchangeQuantity:1,exchangeError:''})
  try{
   const product=payload(await getProduct(line.productId))
   if(this._hidden||epoch!==getSessionEpoch()||this.data.exchangeItemId!==itemId)return
   const skus=(Array.isArray(product.skus)?product.skus:[])
    .filter(s=>Number(s.id)!==Number(line.skuId))
    .map(s=>({id:s.id,skuCode:s.skuCode,label:[s.colorName,s.sizeName].filter(Boolean).join(' ')+'（'+s.skuCode+'）'}))
   this.setData({exchangeSkus:skus,exchangeError:skus.length?'':'该商品暂无其他可换规格，请联系商家处理'})
  }catch(err){
   if(this._hidden||epoch!==getSessionEpoch())return
   this.setData({exchangeSkus:[],exchangeError:'可换规格读取失败，请联系商家处理换货'})
  }
 },
 selectExchangeSku(e){this.setData({exchangeSkuId:Number(e.currentTarget.dataset.skuId)})},
 changeExchangeQty(e){
  const line=this.data.partialLines.find(l=>Number(l.itemId)===Number(this.data.exchangeItemId))
  const max=line?line.returnableQuantity:1
  this.setData({exchangeQuantity:Math.max(1,Math.min(max,Math.floor(Number(e.detail.value)||1)))})
 },
 stepExchangeQty(e){
  const delta=Number(e.currentTarget.dataset.delta)||0
  this.changeExchangeQty({detail:{value:this.data.exchangeQuantity+delta}})
 },
 async submitExchange(){
  if(!this.data.canApplyExchange||this.data.busy)return
  if(!this.data.exchangeItemId||!this.data.exchangeSkuId){wx.showToast({title:'请选择要换的商品和目标规格',icon:'none'});return}
  const reason=await this._askReason('申请换货','换货差价多退少补：差价为负时原路退回，为正时按商家指引补差；已发货商品需先寄回验收。')
  if(reason==null)return
  await this.action('/exchange',{reason,orderItemId:this.data.exchangeItemId,
   exchangeSkuId:this.data.exchangeSkuId,quantity:this.data.exchangeQuantity},'换货申请已提交')
 },
 async cancel(){
  const c=this.data.caseData;if(!c||c.status!=='PENDING'||this.data.busy||this._modalInFlight)return
  this._modalInFlight=true
  let r
  try{
   r=await new Promise(resolve=>wx.showModal({title:'撤销售后申请',content:'仅待商家审核的申请可以撤销，是否继续？',success:resolve,fail:()=>resolve({confirm:false})}))
  }finally{this._modalInFlight=false}
  if(r.confirm)await this.action('/'+c.id+'/cancel',{},'已撤销售后申请')
 },
 changeCarrier(e){this.setData({returnIndex:Number(e.detail.value)})},
 changeTracking(e){this.setData({returnTracking:e.detail.value})},
 async sendReturn(){
  const c=this.data.caseData,t=String(this.data.returnTracking||'').trim()
  // Server-computed gate: only cases the backend will accept a return
  // registration for (return-refund / exchange / shipped per-line
  // partial) show and submit this; type alone never opens it.
  if(!c||!this.data.canSendReturn||this.data.busy)return
  if(!/^[A-Za-z0-9-]{5,64}$/.test(t)){wx.showToast({title:'请输入5至64位真实退货单号',icon:'none'});return}
  await this.action('/'+c.id+'/return',{carrier:RETURN_CARRIERS[this.data.returnIndex],tracking:t},'退货物流已登记')
 },
 copyReturnTracking(){if(this.data.caseData?.returnTracking)wx.setClipboardData({data:this.data.caseData.returnTracking})},
 retryLoad(){return this.load(false)},
 goOrder(){wx.navigateBack({delta:1,fail:()=>wx.redirectTo({url:'/pages/order-detail/index?orderNo='+encodeURIComponent(this.orderNo)})})},
 goLogin(){wx.navigateTo({url:'/pages/account/index'})}
})
