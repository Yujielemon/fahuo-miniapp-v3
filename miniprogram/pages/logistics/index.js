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
 onShow(){if(this._unloaded)return; this._hidden=false;this.syncSession();return this.load(false)},
 // --- Session sync ---------------------------------------------------------
 // Displayed packages / waybill / tracks / cooldowns / in-flight locks were
 // loaded under this._epoch. Same-session token rotation keeps the epoch;
 // logout and account switch bump it. Every entry point (show, pull-down,
 // refresh taps, copy, retry, countdown tick, a delayed result landing)
 // must sync BEFORE reading any of that state: a guard that consults the
 // previous account's cooldown or in-flight lock first would silently keep
 // showing (and acting on) the old account. Syncing clears the old state
 // synchronously and invalidates in-flight work by sequence, so a delayed
 // old-account result can neither write into nor unlock the new account.
 // Returns true when the session had changed and state was cleared.
 syncSession(){
  const epoch=getSessionEpoch()
  if(this._epoch==null){this._epoch=epoch;return false}
  if(epoch===this._epoch)return false
  this._epoch=epoch;this._token=''
  this._seq=(this._seq||0)+1;this._refreshSeq=(this._refreshSeq||0)+1
  for(const state of this.pkgStates().values()){state.seq++;state.refreshing=false}
  this._pkgState=new Map();this._cooldownUntil=0;this._autoRefreshed=false
  this.stopCountdown()
  this.setData({loading:!!getAccessToken(),error:'',order:null,shipment:null,packageShipments:[],tracks:[],refreshing:false,refreshError:'',cooldown:0,providerText:'',syncText:'',eta:null,mapNodes:[]})
  return true
 },
 // A definitive 401 clears the session and bumps the epoch exactly once;
 // that terminal state (no token, epoch+1) is still this request's outcome
 // to report. Once a new login lands (further epoch bump, token present)
 // the same delayed error is an old-account result and must stay inert.
 sessionClearedBy(epoch,e){
  return !!(e&&e.authExpired&&e.sessionEpoch===epoch&&getSessionEpoch()===epoch+1&&!getAccessToken())
 },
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
 updatePackage(key,patch,stateRef){
  // A refresh closure carries the state object it started with; after a
  // session sync the map holds a different object for the same package id,
  // and the detached old state must not write into the new account's row.
  if(stateRef&&this.pkgStates().get(key)!==stateRef)return false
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
  if(this.syncSession()){this.load(false);return}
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
 // --- Coordinated re-reads ------------------------------------------------
 // Concurrent refreshes (auto-refresh fires every package at once) each
 // finish with a silent re-read. Running those re-reads in parallel made
 // the earlier one look superseded and its package reported a false
 // "list refresh failed" even though both queries succeeded. Re-reads are
 // therefore serialised: a caller arriving while one is in flight joins a
 // single trailing re-read that starts after its own query finished, so
 // its result is never older than its query and never a false failure.
 // A genuine re-read failure still resolves false for its batch.
 load(silent){
  this.syncSession()
  return new Promise((resolve)=>{
   const batch={silent:silent===true,waiters:[resolve],epoch:getSessionEpoch()}
   if(this._loadFlight&&this._loadFlight.epoch===batch.epoch){(this._loadQueue=this._loadQueue||[]).push(batch);return}
   if(this._loadFlight){
    // The in-flight read belongs to the previous session: it is already
    // invalidated by sequence, and the new session's read must not queue
    // behind it (it may be hung). Supersede it; its late completion only
    // resolves its own waiters and touches neither queue nor flight.
    for(const queued of this._loadQueue||[])for(const resolveQueued of queued.waiters)resolveQueued(false)
    this._loadQueue=[]
   }
   this._runLoad(batch)
  })
 },
 async _runLoad(batch){
  this._loadFlight=batch
  let result=false
  try{result=await this._loadOnce(batch.silent)}catch(_){result=false}
  if(this._loadFlight!==batch){for(const resolve of batch.waiters)resolve(false);return}
  const queue=this._loadQueue||[];this._loadQueue=[]
  this._loadFlight=null
  for(const resolve of batch.waiters)resolve(result)
  if(!queue.length)return
  const merged={silent:queue.every((b)=>b.silent),waiters:queue.flatMap((b)=>b.waiters),epoch:queue[queue.length-1].epoch}
  if(this._hidden||this._unloaded){for(const resolve of merged.waiters)resolve(false);return}
  this._runLoad(merged)
 },
 async _loadOnce(silent){
  // A queued batch may only start after a switch: sync again here so the
  // previous account's rows are cleared before this read seeds any state
  // (a failed read must not let a retry seed from stale rows either).
  const epochChanged=this.syncSession()
  const seq=(this._seq||0)+1;this._seq=seq
  const token=getAccessToken(),epoch=getSessionEpoch(),quiet=silent===true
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
   if(epoch!==getSessionEpoch()){
    // Session changed under this read (switch, logout, or a definitive
    // 401 clearing it): clear the old account, then read the new one or
    // ask for login. Never surface the old read's error on the new state.
    const cleared=this.sessionClearedBy(epoch,e)
    this.syncSession()
    if(cleared||!getAccessToken()){this.setData({loading:false,error:cleared?(e.message||'登录状态已失效，请重新登录'):'请先微信登录'});return false}
    this.load(false)
    return false
   }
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
  if(this._autoRefreshed||this._hidden||this._unloaded||(this._epoch!=null&&this._epoch!==getSessionEpoch()))return
  this._autoRefreshed=true
  // Bounded-concurrency queue (V7-021): firing every package at once
  // stampeded the provider and the server rate limit. At most two
  // queries run together, unfinished parcels first; cooldown and
  // in-flight guards inside refresh()/refreshPackage() still apply
  // when each queued task actually starts.
  const tasks=[]
  if(this.data.shipment&&this.data.shipment.refreshSupported&&!this.data.refreshing&&this.topCooldownSeconds()<=0&&this.data.cooldown<=0)tasks.push(()=>this.refresh(true))
  const parcels=[...this.data.packageShipments].sort((a,b)=>(a.status==='SIGNED'?1:0)-(b.status==='SIGNED'?1:0))
  for(const parcel of parcels){
   const state=this.pkgState(this.pkgKey(parcel),parcel)
   if(parcel.refreshSupported&&!state.refreshing&&this.cooldownSeconds(state)<=0){
    const packageId=parcel.packageId!=null?parcel.packageId:this.pkgKey(parcel)
    tasks.push(()=>this.refreshPackage({currentTarget:{dataset:{packageId}}},true))
   }
  }
  let running=0
  const pump=()=>{
   while(running<2&&tasks.length){
    if(this._hidden||this._unloaded)return
    running++
    const task=tasks.shift();let result;try{result=task()}catch(_){result=null}Promise.resolve(result).catch(()=>{}).finally(()=>{running--;pump()})
   }
  }
  pump()
 },
 // --- Refresh failure classification --------------------------------------
 // The server claims the 60s query slot (sync_at) before calling the
 // provider, so only some failures actually consumed a query:
 // - not-accepted: the request was definitively rejected before the claim
 //   (401 with session recovered/expired/transient, other 4xx business
 //   rejections). No local cooldown may be fabricated for these.
 // - limited: rejected by the server rate limit; a previous claim's
 //   cooldown is real and its remaining seconds come from the re-read.
 // - unknown: offline/timeout/5xx; the claim may or may not have happened,
 //   so state is re-read first and the server remaining seconds decide.
 // When the re-read also fails, unknown/limited keep a conservative 60s
 // local cooldown; not-accepted never gains one.
 refreshFailureKind(e){
  if(e&&(e.sessionRecovered||e.authExpired||e.authTransient))return 'not-accepted'
  if(e&&(e.code==='LOGISTICS_SYNC_LIMIT'||e.code==='PACKAGE_TRACK_QUERY_LIMIT'||e.statusCode===429))return 'limited'
  if(e&&e.networkFailure)return 'unknown'
  if(e&&e.statusCode>=500)return 'unknown'
  if(e&&e.statusCode>=400&&e.statusCode<500)return 'not-accepted'
  return 'unknown'
 },
 // After a successful re-read the server remaining seconds are
 // authoritative for that shipment/package: they may shorten a local
 // overestimate, and zero proves no claim stands (unless the query was
 // accepted, where a zero is stale and the local deadline is kept).
 reconcilePackageCooldown(key,kind,stateRef){
  if(stateRef&&this.pkgStates().get(key)!==stateRef)return
  const state=this.pkgState(key)
  const row=this.data.packageShipments.find((p)=>this.pkgKey(p)===key)
  if(!row){if(kind==='not-accepted')state.cooldownUntil=0;return}
  const remaining=Math.max(0,Math.floor(Number(row.refreshRemainingSeconds)||0))
  if(remaining>0)state.cooldownUntil=Date.now()+remaining*1000
  else if(kind!=='accepted')state.cooldownUntil=0
 },
 reconcileTopCooldown(kind){
  if(!this.data.shipment){if(kind==='not-accepted')this._cooldownUntil=0;return}
  const remaining=Math.max(0,Math.floor(Number(this.data.shipment.refreshRemainingSeconds)||0))
  if(remaining>0)this._cooldownUntil=Date.now()+remaining*1000
  else if(kind!=='accepted')this._cooldownUntil=0
 },
 async refresh(silent){
  silent=silent===true
  if(this._hidden||this._unloaded)return
  // Sync before consulting refreshing/cooldown: those may be the previous
  // account's. A tap on the old row only loads the new account, never
  // writes under it.
  if(this.syncSession()||!getAccessToken()){await this.load(false);return}
  if(this.data.refreshing||this.data.loading||this.data.cooldown>0||this.topCooldownSeconds()>0)return
  if(!this.data.shipment||!this.data.shipment.refreshSupported)return
  const epoch=getSessionEpoch()
  const refreshSeq=(this._refreshSeq||0)+1;this._refreshSeq=refreshSeq
  const current=()=>!this._hidden&&!this._unloaded&&refreshSeq===this._refreshSeq&&epoch===getSessionEpoch()
  // A definitively dead session bumps the epoch while clearing itself;
  // that is still this request's outcome to report, unlike an account
  // switch, whose late responses must stay inert.
  const reportable=(e)=>!this._hidden&&!this._unloaded&&refreshSeq===this._refreshSeq&&(epoch===getSessionEpoch()||this.sessionClearedBy(epoch,e))
  const startedAt=Date.now()
  this.setData({refreshing:true,refreshError:''})
  try{
   const result=payload(await refreshShipment(this.orderNo))
   // A returned result means the server claimed the query slot. Record it
   // only under the same session: after a switch the page-level deadline
   // belongs to the new account and must not inherit this cooldown.
   if(epoch===getSessionEpoch())this._cooldownUntil=Math.max(this._cooldownUntil||0,startedAt+REFRESH_COOLDOWN_MS)
   if(!current())return
   // V49: ETA + map-track nodes ride on the refresh response (best-effort;
   // the backend returns them as null when the provider call fails).
   if(result.eta||result.mapNodes){
    const nodes=Array.isArray(result.mapNodes)?result.mapNodes.map((n,i)=>({key:'map-'+i,description:n.description||'',location:n.location||'',displayTime:trackTime(n.time)})):[]
    this.setData({eta:result.eta||null,mapNodes:nodes})
   }
   const loaded=await this.load(true)
   if(!current())return
   if(loaded)this.reconcileTopCooldown('accepted')
   if(result.syncStatus!=='SUCCESS'){
    this.setData({refreshError:result.syncStatus==='SUPERSEDED'?'物流查询已被更新，请刷新页面':'物流平台暂未返回有效轨迹，请稍后重试'})
    return
   }
   if(!loaded){this.setData({refreshError:'物流已查询，但列表刷新失败，请稍后重试'});return}
   if(!silent)wx.showToast({title:'物流信息已更新',icon:'success'})
  }catch(e){
   const kind=this.refreshFailureKind(e)
   if(kind!=='not-accepted'&&epoch===getSessionEpoch())this._cooldownUntil=Math.max(this._cooldownUntil||0,startedAt+REFRESH_COOLDOWN_MS)
   if(this.sessionClearedBy(epoch,e)&&!this._hidden&&!this._unloaded&&refreshSeq===this._refreshSeq){
    this.syncSession();this.setData({loading:false,error:e.message||'登录状态已失效，请重新登录'})
   }else if(reportable(e)){
    // Re-read state before deciding the cooldown, except when there is
    // no session left to read with or its renewal is transiently down.
    if(!e.authExpired&&!e.authTransient){
     const loaded=await this.load(true)
     if(loaded&&reportable(e))this.reconcileTopCooldown(kind)
    }
    if(reportable(e))this.setData({refreshError:e.message||'物流查询失败，请稍后重试'})
   }
  }finally{
   if(!this._hidden&&!this._unloaded&&epoch!==getSessionEpoch()){
    // Delayed old-account result landed while visible: clear its state
    // and read the current account instead of leaving old rows on screen.
    if(this.syncSession())this.load(false)
   }else if(refreshSeq===this._refreshSeq&&!this._hidden&&!this._unloaded){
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
  if(this._hidden||this._unloaded)return
  // Sync before looking the tapped package up or consulting its lock /
  // cooldown: those may be the previous account's. A tap on the old row
  // only loads the new account, never writes under it.
  if(this.syncSession()||!getAccessToken()){await this.load(false);return}
  const datasetId=e&&e.currentTarget&&e.currentTarget.dataset.packageId
  const parcel=this.data.packageShipments.find((p)=>String(p.packageId)===String(datasetId)||this.pkgKey(p)===String(datasetId))
  if(!parcel||this.data.loading)return
  const key=this.pkgKey(parcel),state=this.pkgState(key,parcel)
  if(parcel.refreshing)state.refreshing=true
  if(parcel.cooldown>0)state.cooldownUntil=Math.max(state.cooldownUntil,Date.now()+Math.floor(parcel.cooldown)*1000)
  // Same package: never duplicate while in flight or cooling down. The
  // state lock is taken synchronously below, before any await, so a
  // double-tap or a list reload cannot slip a second request through.
  if(state.refreshing||this.cooldownSeconds(state)>0)return
  if(!parcel.refreshSupported)return
  const epoch=getSessionEpoch()
  const packageId=parcel.packageId
  const seq=++state.seq
  const current=()=>!this._hidden&&!this._unloaded&&state.seq===seq&&epoch===getSessionEpoch()
  const reportable=(err)=>!this._hidden&&!this._unloaded&&state.seq===seq&&this.pkgStates().get(key)===state&&(epoch===getSessionEpoch()||this.sessionClearedBy(epoch,err))
  const startedAt=Date.now()
  state.refreshing=true;state.refreshError=''
  this.updatePackage(key,{refreshing:true,refreshError:''},state)
  try{
   const result=payload(await refreshPackageShipment(this.orderNo,packageId))
   // A returned result means the server claimed this package's query
   // slot; the cooldown runs from the request start even if the
   // follow-up re-read fails or the list is reordered/removed first.
   if(epoch===getSessionEpoch())state.cooldownUntil=Math.max(state.cooldownUntil,startedAt+REFRESH_COOLDOWN_MS)
   if(!current())return
   if(result.eta||result.mapNodes){
    const nodes=Array.isArray(result.mapNodes)?result.mapNodes.map((n,i)=>({key:'map-'+packageId+'-'+i,description:n.description||'',location:n.location||'',displayTime:trackTime(n.time)})):[]
    this.updatePackage(key,{eta:result.eta||null,mapNodes:nodes,cooldown:this.cooldownSeconds(state)},state)
   }
   const loaded=await this.load(true)
   if(!current())return
   if(loaded)this.reconcilePackageCooldown(key,'accepted',state)
   if(result.syncStatus!=='SUCCESS'){
    this.updatePackage(key,{refreshError:'物流平台暂未返回有效轨迹，请稍后重试',cooldown:this.cooldownSeconds(state)},state)
    return
   }
   if(!loaded){this.updatePackage(key,{refreshError:'包裹物流已查询，但列表刷新失败，请稍后重试',cooldown:this.cooldownSeconds(state)},state);return}
   if(!silent)wx.showToast({title:'包裹物流已更新',icon:'success'})
  }catch(err){
   const kind=this.refreshFailureKind(err)
   if(kind!=='not-accepted'&&epoch===getSessionEpoch())state.cooldownUntil=Math.max(state.cooldownUntil,startedAt+REFRESH_COOLDOWN_MS)
   if(this.sessionClearedBy(epoch,err)&&!this._hidden&&!this._unloaded&&state.seq===seq&&this.pkgStates().get(key)===state){
    this.syncSession();this.setData({loading:false,error:err.message||'登录状态已失效，请重新登录'})
   }else if(reportable(err)){
    if(!err.authExpired&&!err.authTransient){
     const loaded=await this.load(true)
     if(loaded&&reportable(err))this.reconcilePackageCooldown(key,kind,state)
    }
    if(reportable(err))this.updatePackage(key,{refreshError:err.message||'物流查询失败，请稍后重试',cooldown:this.cooldownSeconds(state)},state)
   }
  }finally{
   if(!this._hidden&&!this._unloaded&&epoch!==getSessionEpoch()){
    if(this.syncSession())this.load(false)
   }else if(state.seq===seq&&this.pkgStates().get(key)===state){
    state.refreshing=false
    if(!this._hidden&&!this._unloaded){
     this.updatePackage(key,{refreshing:false,cooldown:this.cooldownSeconds(state)},state)
     this.ensureCountdown()
    }
   }
  }
 },
 copyTracking(){
  if(this.syncSession()||!getAccessToken()){this.load(false);return}
  if(this.data.shipment?.trackingNo)wx.setClipboardData({data:this.data.shipment.trackingNo})
 },
 retryLoad(){return this.load(false)},
 goOrder(){wx.navigateBack({delta:1,fail:()=>wx.redirectTo({url:'/pages/order-detail/index?orderNo='+encodeURIComponent(this.orderNo)})})},
 goLogin(){wx.navigateTo({url:'/pages/account/index'})}
})
