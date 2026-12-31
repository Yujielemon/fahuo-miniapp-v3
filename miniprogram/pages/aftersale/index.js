const {getOrder,aftersale,getAftersaleEvents}=require('../../api/order')
const {getAccessToken,getSessionEpoch}=require('../../utils/request')
const {payload}=require('../../utils/catalog')
const {decorateCase,decorateEvents,canApply,applyLabel}=require('../../utils/aftersale')
const RETURN_CODES=['SF','ZTO','YTO','STO','YUNDA','JD','EMS','JT']
const RETURN_NAMES=['顺丰速运','中通快递','圆通速递','申通快递','韵达快递','京东物流','邮政EMS','极兔速递']
Page({
 data:{loading:true,error:'',order:null,caseData:null,events:[],timelineError:'',canApply:false,applyText:'申请售后',busy:false,
  returnCodes:RETURN_CODES,returnNames:RETURN_NAMES,returnIndex:0,returnTracking:'',refreshing:false},
 onLoad(o){this.orderNo=o.orderNo||''},
 onShow(){this._hidden=false;return this.load(false)},
 onHide(){this._hidden=true;this._seq=(this._seq||0)+1;this._writeSeq=(this._writeSeq||0)+1;this.setData({busy:false})},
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
  this._token=null;this._epoch=null
  this.setData({order:null,caseData:null,events:[],canApply:false,applyText:'申请售后',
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
  const quiet=silent===true
  this.setData({loading:!quiet,error:'',timelineError:''})
  const stale=()=>seq!==this._seq||this._hidden
  try{
   const order=payload(await getOrder(this.orderNo))
   if(stale())return
   if(epoch!==getSessionEpoch())return this._sessionChanged(seq,quiet)
   if(order.orderNo!==this.orderNo)throw Error('订单已变化，请重新读取')
   if(order.paymentStatus!=='PAID')throw Error('当前订单尚未确认付款，暂不能申请售后')
   const response=await aftersale(this.orderNo)
   if(stale())return
   if(epoch!==getSessionEpoch())return this._sessionChanged(seq,quiet)
   if(!response||response.code!=='SUCCESS')throw Error(response&&response.message||'售后信息读取失败')
   const c=decorateCase(response.data||null)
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
   const index=c?RETURN_CODES.indexOf(c.returnCarrier):-1
   this._token=getAccessToken();this._epoch=epoch
   this.setData({order,caseData:c,events,canApply:canApply(order,c),applyText:applyLabel(order),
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
  let succeeded=false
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
   wx.showToast({title:e.message||'操作失败，请刷新核实',icon:'none'})
  }
  finally{
   if(writeSeq===this._activeWriteSeq){this._writeInFlight=false;this._writeEpoch=null}
   if(writeSeq===this._activeWriteSeq&&!this._hidden)this.setData({busy:false})
   // Drain only this session's queued refreshes. Reload when a queued
   // same-session refresh still needs post-write truth (success already
   // reloaded it), or when the session changed and nobody has read under
   // the new session yet, so old-account data never stays up. If the new
   // session already read, settling the old write must not reload over
   // it. Never replay the write.
   const entries=this._queuedRefreshResolvers||[]
   const mine=entries.filter(e=>e.epoch===epoch)
   this._queuedRefreshResolvers=entries.filter(e=>e.epoch!==epoch)
   this._refreshQueued=this._queuedRefreshResolvers.length>0
   const resolveMine=()=>mine.forEach(e=>e.resolve())
   const needReload=!this._hidden&&((mine.length>0&&!succeeded&&epoch===getSessionEpoch())
    ||(epoch!==getSessionEpoch()&&this._lastLoadEpoch!==getSessionEpoch()))
   if(needReload)this.load(false).then(resolveMine,resolveMine)
   else resolveMine()
  }
 },
 async submit(){
  if(!this.data.canApply||this.data.busy)return
  const r=await new Promise(resolve=>wx.showModal({title:this.data.applyText,content:'本申请针对整笔订单，金额以服务器订单及支付记录核验为准。',editable:true,placeholderText:'请输入售后原因（最多255字）',success:resolve,fail:()=>resolve({confirm:false})}))
  if(!r.confirm)return
  const reason=String(r.content||'').trim()
  if(!reason||reason.length>255){wx.showToast({title:'请填写1至255字售后原因',icon:'none'});return}
  await this.action('',{reason},'售后申请已提交')
 },
 async cancel(){
  const c=this.data.caseData;if(!c||c.status!=='PENDING'||this.data.busy)return
  const r=await new Promise(resolve=>wx.showModal({title:'撤销售后申请',content:'仅待商家审核的申请可以撤销，是否继续？',success:resolve,fail:()=>resolve({confirm:false})}))
  if(r.confirm)await this.action('/'+c.id+'/cancel',{},'已撤销售后申请')
 },
 changeCarrier(e){this.setData({returnIndex:Number(e.detail.value)})},
 changeTracking(e){this.setData({returnTracking:e.detail.value})},
 async sendReturn(){
  const c=this.data.caseData,t=String(this.data.returnTracking||'').trim()
  if(!c||c.type!=='RETURN_REFUND'||c.status!=='ACCEPTED'||this.data.busy)return
  if(!/^[A-Za-z0-9-]{5,64}$/.test(t)){wx.showToast({title:'请输入5至64位真实退货单号',icon:'none'});return}
  await this.action('/'+c.id+'/return',{carrier:RETURN_CODES[this.data.returnIndex],tracking:t},'退货物流已登记')
 },
 copyReturnTracking(){if(this.data.caseData?.returnTracking)wx.setClipboardData({data:this.data.caseData.returnTracking})},
 retryLoad(){return this.load(false)},
 goOrder(){wx.navigateBack({delta:1,fail:()=>wx.redirectTo({url:'/pages/order-detail/index?orderNo='+encodeURIComponent(this.orderNo)})})},
 goLogin(){wx.navigateTo({url:'/pages/account/index'})}
})
