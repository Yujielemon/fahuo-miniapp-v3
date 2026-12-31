const {getOrder,refreshShipment,refreshPackageShipment}=require('../../api/order')
const {getAccessToken,getSessionEpoch}=require('../../utils/request')
const {payload}=require('../../utils/catalog')
const {localTime,decorateTracks,providerLabel,syncLabel,trackTime}=require('../../utils/shipment')
// Server rate limit for one logistics query (see ConsumerLogisticsService /
// PackageWaybillService): a claimed query blocks the next one for 60s.
const REFRESH_COOLDOWN_MS=60000
Page({
 data:{loading:true,error:'',order:null,shipment:null,packageShipments:[],tracks:[],refreshing:false,refreshError:'',cooldown:0,providerText:'',syncText:'',eta:null,mapNodes:[]},
 onLoad(o){this.orderNo=o.orderNo||''},
 onShow(){if(!this._unloaded)this._hidden=false;return this.load(false)},
 onHide(){
  this._hidden=true;this._seq=(this._seq||0)+1;this._refreshSeq=(this._refreshSeq||0)+1
  // Invalidate in-flight package requests and release their visible locks.
  // Their late responses carry the old seq, so they can neither write data
  // nor unlock a request started after returning to the page. Cooldown
  // deadlines and failure messages survive in the per-package state.
  for(const state of this.pkgStates().values()){state.seq++;state.refreshing=false}
  this.stopCountdown()
  const patch={}
  if(this.data.refreshing)patch.refreshing=false
  this.data.packageShipments.forEach((p,i)=>{if(p.refreshing)patch['packageShipments['+i+'].refreshing']=false})
  if(Object.keys(patch).length)this.setData(patch)
 },
 onPullDownRefresh(){this.load(false).finally(()=>wx.stopPullDownRefresh())},
 onUnload(){
  this._unloaded=true;this._hidden=true;this._seq=(this._seq||0)+1;this._refreshSeq=(this._refreshSeq||0)+1
  for(const state of this.pkgStates().values()){state.seq++;state.refreshing=false}
  this.stopCountdown()
 },
 // --- Per-package refresh state, keyed by stable package identity -------
 // The rendered list is replaced on every reload and may be reordered or
 // lose/gain packages; refreshing / refreshError / cooldown deadline / seq
 // / eta / mapNodes therefore live here, not only in the list rows, so a
 // reload can neither clear another package's in-flight lock or error nor
 // move state to whichever package now sits at the same index.
 pkgStates(){if(!this._pkgState)this._pkgState=new Map();return this._pkgState},
 pkgKey(parcel){
  if(!parcel||typeof parcel!=='object')return String(parcel==null?'':parcel)
  const id=parcel.packageId!=null?parcel.packageId:(parcel.packageNo||parcel.trackingNo||'')
  return String(id)
 },
 pkgState(key,seed){
  const states=this.pkgStates()
  let state=states.get(key)
  if(!state){
   state={refreshing:!!(seed&&seed.refreshing),refreshError:(seed&&seed.refreshError)||'',
    cooldownUntil:seed&&seed.cooldown>0?Date.now()+Math.floor(seed.cooldown)*1000:0,
    seq:0,eta:(seed&&seed.eta)||null,mapNodes:(seed&&seed.mapNodes)||[]}
   states.set(key,state)
  }
  return state
 },
 cooldownSeconds(state){return Math.max(0,Math.ceil((((state&&state.cooldownUntil)||0)-Date.now())/1000))},
 // Field-level update of one package row: resolves the row index from the
 // stable key at write time and setData only fields that actually changed.
 // A package currently absent from the list keeps its state without any
 // setData, so a late response cannot resurrect it.
 updatePackage(key,patch){
  const state=this.pkgState(key)
  if('refreshing'in patch)state.refreshing=!!patch.refreshing
  if('refreshError'in patch)state.refreshError=patch.refreshError||''
  if('eta'in patch)state.eta=patch.eta||null
  if('mapNodes'in patch)state.mapNodes=patch.mapNodes||[]
  if('cooldown'in patch&&patch.cooldown>0)state.cooldownUntil=Math.max(state.cooldownUntil,Date.now()+Math.floor(patch.cooldown)*1000)
  const index=this.data.packageShipments.findIndex((p)=>this.pkgKey(p)===key)
  if(index<0)return false
  const parcel=this.data.packageShipments[index],dataPatch={}
  for(const field of Object.keys(patch)){
   if(parcel[field]!==patch[field])dataPatch['packageShipments['+index+'].'+field]=patch[field]
  }
  if(Object.keys(dataPatch).length)this.setData(dataPatch)
  return true
 },
 // --- Countdown timer: field-level patches only --------------------------
 stopCountdown(){clearInterval(this._cooldownTimer);this._cooldownTimer=null},
 topCooldownSeconds(){return Math.max(0,Math.ceil(((this._cooldownUntil||0)-Date.now())/1000))},
 ensureCountdown(){
  if(this._cooldownTimer||this._hidden||this._unloaded)return
  const ticking=this.topCooldownSeconds()>0||this.data.packageShipments.some((p)=>this.cooldownSeconds(this.pkgState(this.pkgKey(p),p))>0)
  if(ticking)this._cooldownTimer=setInterval(()=>this.tickCountdown(),1000)
 },
 tickCountdown(){
  if(this._hidden||this._unloaded){this.stopCountdown();return}
  const patch={},top=this.topCooldownSeconds()
  if(top!==this.data.cooldown)patch.cooldown=top
  let active=top>0
  this.data.packageShipments.forEach((p,i)=>{
   const seconds=this.cooldownSeconds(this.pkgState(this.pkgKey(p),p))
   if(seconds>0)active=true
   if(seconds!==p.cooldown)patch['packageShipments['+i+'].cooldown']=seconds
  })
  if(Object.keys(patch).length)this.setData(patch)
  if(!active)this.stopCountdown()
 },
 startCountdown(value){
  const seconds=Math.max(0,Math.floor(Number(value)||0))
  // A reload reporting a shorter/zero remaining time must not shorten a
  // deadline already known locally; only a later deadline extends it.
  if(seconds>0)this._cooldownUntil=Math.max(this._cooldownUntil||0,Date.now()+seconds*1000)
  const derived=this.topCooldownSeconds()
  if(derived!==this.data.cooldown)this.setData({cooldown:derived})
  this.ensureCountdown()
 },
 async load(silent){
  const seq=(this._seq||0)+1;this._seq=seq
  const token=getAccessToken(),epoch=getSessionEpoch(),quiet=silent===true
  const epochChanged=this._epoch!=null&&epoch!==this._epoch
  if(epochChanged){
   // Account switch: drop the previous account's package state wholesale.
   this._pkgState=new Map();this._cooldownUntil=0;this._autoRefreshed=false;this._refreshSeq=(this._refreshSeq||0)+1
   this.stopCountdown()
   // Clear rendered rows too: if this load fails, a retry must not seed
   // package state back from the previous account's stale rows.
   this.setData({order:null,shipment:null,packageShipments:[],tracks:[],refreshing:false,refreshError:'',cooldown:0,providerText:'',syncText:'',eta:null,mapNodes:[]})
  }
  this._epoch=epoch
  if(!this.orderNo||!token){this.setData({loading:false,error:!token?'请先微信登录':'缺少订单编号'});return false}
  const headPatch={}
  if(this.data.loading!==!quiet)headPatch.loading=!quiet
  if(this.data.error)headPatch.error=''
  if(this.data.refreshError)headPatch.refreshError=''
  if(Object.keys(headPatch).length)this.setData(headPatch)
  try{
   const order=payload(await getOrder(this.orderNo))
   if(seq!==this._seq||this._hidden||this._unloaded)return false
   if(epoch!==getSessionEpoch()||order.orderNo!==this.orderNo)throw Error('登录状态或订单已变化，请重新读取')
   const shipment=order.shipment?{...order.shipment,shippedText:localTime(order.shipment.shippedAt),trackText:localTime(order.shipment.trackAt)}:null
   const tracks=decorateTracks(shipment&&shipment.tracks)
   const previous=new Map(this.data.packageShipments.map((p)=>[this.pkgKey(p),p]))
   const packageShipments=Array.isArray(order.packageShipments)?order.packageShipments.map((parcel)=>{
    const key=this.pkgKey(parcel),state=this.pkgState(key,epochChanged?null:previous.get(key))
    const remaining=Math.max(0,Math.floor(Number(parcel.refreshRemainingSeconds)||0))
    if(remaining>0)state.cooldownUntil=Math.max(state.cooldownUntil,Date.now()+remaining*1000)
    return {...parcel,shippedText:localTime(parcel.shippedAt),trackText:localTime(parcel.trackAt),tracks:decorateTracks(parcel.tracks),syncText:parcel.syncStatus==='PENDING'?'正在查询':syncLabel(parcel.syncStatus),cooldown:this.cooldownSeconds(state),refreshing:state.refreshing,refreshError:state.refreshError,eta:state.eta,mapNodes:state.mapNodes}
   }):[]
   this._token=getAccessToken()
   const patch={order,shipment,packageShipments,tracks,providerText:shipment?providerLabel(shipment.provider):'',syncText:shipment?syncLabel(shipment.syncStatus):'',loading:false}
   if(epochChanged){patch.eta=null;patch.mapNodes=[];patch.refreshing=false}
   this.setData(patch)
   this.startCountdown(shipment&&shipment.refreshRemainingSeconds)
   this.autoRefreshOnce()
   return true
  }catch(e){
   if(seq!==this._seq||this._hidden||this._unloaded)return false
   // A silent reload failing behind a refresh must not replace the whole
   // page (and the per-package errors on it) with a page-level error; the
   // refresh caller reports the failure on its own row.
   if(quiet){if(this.data.loading)this.setData({loading:false});return false}
   this.setData({loading:false,error:e.message||'物流信息读取失败'})
   return false
  }
 },
 // P1-6: ETA/map nodes only ride on the refresh response, so trigger one
 // silent refresh on first entry instead of making the user tap refresh.
 // Respects the server cooldown (refresh()/refreshPackage() no-op while
 // cooling down) and runs at most once per page instance.
 autoRefreshOnce(){
  if(this._autoRefreshed||this._hidden||this._unloaded)return
  this._autoRefreshed=true
  if(this.data.shipment&&this.data.shipment.refreshSupported&&!this.data.refreshing&&this.topCooldownSeconds()<=0&&this.data.cooldown<=0)this.refresh(true)
  for(const parcel of this.data.packageShipments){
   const state=this.pkgState(this.pkgKey(parcel),parcel)
   if(parcel.refreshSupported&&!state.refreshing&&this.cooldownSeconds(state)<=0)this.refreshPackage({currentTarget:{dataset:{packageId:parcel.packageId!=null?parcel.packageId:this.pkgKey(parcel)}}},true)
  }
 },
 async refresh(silent){
  silent=silent===true
  if(this.data.refreshing||this.data.loading||this.data.cooldown>0||this.topCooldownSeconds()>0||this._hidden||this._unloaded)return
  if(!this.data.shipment||!this.data.shipment.refreshSupported)return
  const epoch=getSessionEpoch()
  if(!getAccessToken()||(this._epoch!=null&&epoch!==this._epoch)){await this.load(false);return}
  this._epoch=epoch
  const refreshSeq=(this._refreshSeq||0)+1;this._refreshSeq=refreshSeq
  const current=()=>!this._hidden&&!this._unloaded&&refreshSeq===this._refreshSeq&&epoch===getSessionEpoch()
  const startedAt=Date.now()
  this.setData({refreshing:true,refreshError:''})
  try{
   const result=payload(await refreshShipment(this.orderNo))
   this._cooldownUntil=Math.max(this._cooldownUntil||0,startedAt+REFRESH_COOLDOWN_MS)
   if(!current())return
   // V49: ETA + map-track nodes ride on the refresh response (best-effort;
   // the backend returns them as null when the provider call fails).
   if(result.eta||result.mapNodes){
    const nodes=Array.isArray(result.mapNodes)?result.mapNodes.map((n,i)=>({key:'map-'+i,description:n.description||'',location:n.location||'',displayTime:trackTime(n.time)})):[]
    this.setData({eta:result.eta||null,mapNodes:nodes})
   }
   if(result.syncStatus!=='SUCCESS'){
    await this.load(true)
    if(!current())return
    throw Error(result.syncStatus==='SUPERSEDED'?'物流查询已被更新，请刷新页面':'物流平台暂未返回有效轨迹，请稍后重试')
   }
   const loaded=await this.load(true)
   if(!current())return
   if(!loaded)throw Error('物流已查询，但列表刷新失败，请稍后重试')
   if(!silent)wx.showToast({title:'物流信息已更新',icon:'success'})
  }catch(e){
   this._cooldownUntil=Math.max(this._cooldownUntil||0,startedAt+REFRESH_COOLDOWN_MS)
   if(current()){
    if(e.code==='LOGISTICS_SYNC_LIMIT')await this.load(true)
    if(current())this.setData({refreshError:e.message||'物流查询失败，请稍后重试'})
   }
  }finally{
   if(refreshSeq===this._refreshSeq&&!this._hidden&&!this._unloaded){
    const patch={},derived=this.topCooldownSeconds()
    if(this.data.refreshing)patch.refreshing=false
    if(derived!==this.data.cooldown)patch.cooldown=derived
    if(Object.keys(patch).length)this.setData(patch)
    this.ensureCountdown()
   }
  }
 },
 async refreshPackage(e,silent){
  silent=silent===true
  const datasetId=e&&e.currentTarget&&e.currentTarget.dataset.packageId
  const parcel=this.data.packageShipments.find((p)=>String(p.packageId)===String(datasetId)||this.pkgKey(p)===String(datasetId))
  if(!parcel||this.data.loading||this._hidden||this._unloaded)return
  const key=this.pkgKey(parcel),state=this.pkgState(key,parcel)
  if(parcel.refreshing)state.refreshing=true
  if(parcel.cooldown>0)state.cooldownUntil=Math.max(state.cooldownUntil,Date.now()+Math.floor(parcel.cooldown)*1000)
  // Same package: never duplicate while in flight or cooling down. The
  // state lock is taken synchronously below, before any await, so a
  // double-tap or a list reload cannot slip a second request through.
  if(state.refreshing||this.cooldownSeconds(state)>0)return
  if(!parcel.refreshSupported)return
  const epoch=getSessionEpoch()
  if(!getAccessToken()||(this._epoch!=null&&epoch!==this._epoch)){await this.load(false);return}
  this._epoch=epoch
  const packageId=parcel.packageId
  const seq=++state.seq
  const current=()=>!this._hidden&&!this._unloaded&&state.seq===seq&&epoch===getSessionEpoch()
  const startedAt=Date.now()
  state.refreshing=true;state.refreshError=''
  this.updatePackage(key,{refreshing:true,refreshError:''})
  try{
   const result=payload(await refreshPackageShipment(this.orderNo,packageId))
   // The server claimed this package's query slot; the 60s cooldown runs
   // from the request start even if the follow-up reload fails or the
   // list is reordered/removed before it lands.
   state.cooldownUntil=Math.max(state.cooldownUntil,startedAt+REFRESH_COOLDOWN_MS)
   if(!current())return
   if(result.eta||result.mapNodes){
    const nodes=Array.isArray(result.mapNodes)?result.mapNodes.map((n,i)=>({key:'map-'+packageId+'-'+i,description:n.description||'',location:n.location||'',displayTime:trackTime(n.time)})):[]
    this.updatePackage(key,{eta:result.eta||null,mapNodes:nodes,cooldown:this.cooldownSeconds(state)})
   }
   if(result.syncStatus!=='SUCCESS'){
    await this.load(true)
    if(!current())return
    throw Error('物流平台暂未返回有效轨迹，请稍后重试')
   }
   const loaded=await this.load(true)
   if(!current())return
   if(!loaded)throw Error('包裹物流已查询，但列表刷新失败，请稍后重试')
   if(!silent)wx.showToast({title:'包裹物流已更新',icon:'success'})
  }catch(err){
   state.cooldownUntil=Math.max(state.cooldownUntil,startedAt+REFRESH_COOLDOWN_MS)
   if(current()){
    if(err.code==='PACKAGE_TRACK_QUERY_LIMIT'||err.code==='LOGISTICS_SYNC_LIMIT')await this.load(true)
    if(current())this.updatePackage(key,{refreshError:err.message||'物流查询失败，请稍后重试',cooldown:this.cooldownSeconds(state)})
   }
  }finally{
   if(state.seq===seq){
    state.refreshing=false
    if(!this._hidden&&!this._unloaded){
     this.updatePackage(key,{refreshing:false,cooldown:this.cooldownSeconds(state)})
     this.ensureCountdown()
    }
   }
  }
 },
 copyTracking(){if(this.data.shipment?.trackingNo)wx.setClipboardData({data:this.data.shipment.trackingNo})},
 retryLoad(){return this.load(false)},
 goOrder(){wx.navigateBack({delta:1,fail:()=>wx.redirectTo({url:'/pages/order-detail/index?orderNo='+encodeURIComponent(this.orderNo)})})},
 goLogin(){wx.navigateTo({url:'/pages/account/index'})}
})
