const {getOrder,refreshShipment,refreshPackageShipment}=require('../../api/order')
const {getAccessToken}=require('../../utils/request')
const {payload}=require('../../utils/catalog')
const {localTime,decorateTracks,providerLabel,syncLabel,trackTime}=require('../../utils/shipment')
Page({
 data:{loading:true,error:'',order:null,shipment:null,packageShipments:[],tracks:[],refreshing:false,refreshError:'',cooldown:0,providerText:'',syncText:'',eta:null,mapNodes:[]},
 onLoad(o){this.orderNo=o.orderNo||''},
 onShow(){this._hidden=false;return this.load(false)},
 onHide(){this._hidden=true;this._seq=(this._seq||0)+1;this._refreshSeq=(this._refreshSeq||0)+1;this._pkgSeq={};this.stopCountdown();this.setData({refreshing:false})},
 onPullDownRefresh(){this.load(false).finally(()=>wx.stopPullDownRefresh())},
 onUnload(){this.onHide()},
 stopCountdown(){clearInterval(this._cooldownTimer);this._cooldownTimer=null},
 startCountdown(value){
  this.stopCountdown();this._cooldown=Math.max(0,Math.floor(Number(value)||0));this.setData({cooldown:this._cooldown})
  const ticking=()=>this._cooldown>0||this.data.packageShipments.some((p)=>p.cooldown>0)
  if(ticking())this._cooldownTimer=setInterval(()=>{
   this._cooldown=Math.max(0,this._cooldown-1)
   const patch={cooldown:this._cooldown}
   if(this.data.packageShipments.some((p)=>p.cooldown>0))patch.packageShipments=this.data.packageShipments.map((p)=>({...p,cooldown:Math.max(0,(p.cooldown||0)-1)}))
   this.setData(patch)
   if(!ticking())this.stopCountdown()
  },1000)
 },
 updatePackage(packageId,patch){
  this.setData({packageShipments:this.data.packageShipments.map((p)=>p.packageId===packageId?{...p,...patch}:p)})
 },
 async load(silent){
  const seq=(this._seq||0)+1;this._seq=seq;const token=getAccessToken()
  if(!this.orderNo||!token){this.setData({loading:false,error:!token?'请先微信登录':'缺少订单编号'});return}
  const quiet=silent===true
  this.setData({loading:!quiet,error:'',refreshError:''})
  try{
   const order=payload(await getOrder(this.orderNo))
   if(seq!==this._seq||this._hidden)return
   if(token!==getAccessToken()||order.orderNo!==this.orderNo)throw Error('登录状态或订单已变化，请重新读取')
   const shipment=order.shipment?{...order.shipment,shippedText:localTime(order.shipment.shippedAt),trackText:localTime(order.shipment.trackAt)}:null
   const tracks=decorateTracks(shipment&&shipment.tracks)
   // Per-package ETA/map nodes only ride on the refresh response, so keep
   // them across silent reloads keyed by packageId.
   const previous=new Map(this.data.packageShipments.map((p)=>[p.packageId,p]))
   const packageShipments=Array.isArray(order.packageShipments)?order.packageShipments.map((parcel)=>{
    const before=previous.get(parcel.packageId)
    return {...parcel,shippedText:localTime(parcel.shippedAt),trackText:localTime(parcel.trackAt),tracks:decorateTracks(parcel.tracks),syncText:parcel.syncStatus==='PENDING'?'正在查询':syncLabel(parcel.syncStatus),cooldown:Math.max(0,Math.floor(Number(parcel.refreshRemainingSeconds)||0)),refreshing:false,refreshError:'',eta:before?before.eta||null:null,mapNodes:before?before.mapNodes||[]:[]}
   }):[]
   this._token=token
   this.setData({order,shipment,packageShipments,tracks,providerText:shipment?providerLabel(shipment.provider):'',syncText:shipment?syncLabel(shipment.syncStatus):'',loading:false})
   this.startCountdown(shipment&&shipment.refreshRemainingSeconds)
   this.autoRefreshOnce()
  }catch(e){if(seq===this._seq)this.setData({loading:false,error:e.message||'物流信息读取失败'})}
 },
 // P1-6: ETA/map nodes only ride on the refresh response, so trigger one
 // silent refresh on first entry instead of making the user tap refresh.
 // Respects the server cooldown (refresh()/refreshPackage() no-op while
 // cooling down) and runs at most once per page instance.
 autoRefreshOnce(){
  if(this._autoRefreshed||this._hidden)return
  this._autoRefreshed=true
  if(this.data.shipment&&this.data.shipment.refreshSupported&&this.data.cooldown<=0)this.refresh(true)
  for(const parcel of this.data.packageShipments){
   if(parcel.refreshSupported&&parcel.cooldown<=0)this.refreshPackage({currentTarget:{dataset:{packageId:parcel.packageId}}},true)
  }
 },
 async refresh(silent){
  silent=silent===true
  if(this.data.refreshing||this.data.loading||this.data.cooldown>0||this._hidden)return
  if(!this.data.shipment||!this.data.shipment.refreshSupported)return
  if(!this._token||this._token!==getAccessToken()){await this.load(false);return}
  const token=this._token,refreshSeq=(this._refreshSeq||0)+1;this._refreshSeq=refreshSeq
  this.setData({refreshing:true,refreshError:''})
  try{
   const result=payload(await refreshShipment(this.orderNo))
   if(this._hidden||refreshSeq!==this._refreshSeq||token!==getAccessToken())return
   // V49: ETA + map-track nodes ride on the refresh response (best-effort;
   // the backend returns them as null when the provider call fails).
   if(result.eta||result.mapNodes){
    const nodes=Array.isArray(result.mapNodes)?result.mapNodes.map((n,i)=>({key:'map-'+i,description:n.description||'',location:n.location||'',displayTime:trackTime(n.time)})):[]
    this.setData({eta:result.eta||null,mapNodes:nodes})
   }
   if(result.syncStatus!=='SUCCESS'){
    await this.load(true)
    throw Error(result.syncStatus==='SUPERSEDED'?'物流查询已被更新，请刷新页面':'物流平台暂未返回有效轨迹，请稍后重试')
   }
   await this.load(true)
   if(this._hidden||refreshSeq!==this._refreshSeq)return
   if(!silent)wx.showToast({title:'物流信息已更新',icon:'success'})
  }catch(e){
   if(!this._hidden&&refreshSeq===this._refreshSeq&&token===getAccessToken()){
    if(e.code==='LOGISTICS_SYNC_LIMIT')await this.load(true)
    this.setData({refreshError:e.message||'物流查询失败，请稍后重试'})
   }
  }finally{if(!this._hidden&&refreshSeq===this._refreshSeq)this.setData({refreshing:false})}
 },
 async refreshPackage(e,silent){
  silent=silent===true
  const packageId=Number(e&&e.currentTarget&&e.currentTarget.dataset.packageId)
  const parcel=this.data.packageShipments.find((p)=>p.packageId===packageId)
  if(!parcel||parcel.refreshing||this.data.loading||parcel.cooldown>0||this._hidden)return
  if(!parcel.refreshSupported)return
  if(!this._token||this._token!==getAccessToken()){await this.load(false);return}
  const token=this._token
  this._pkgSeq=this._pkgSeq||{}
  const refreshSeq=(this._pkgSeq[packageId]||0)+1;this._pkgSeq[packageId]=refreshSeq
  const current=()=>!this._hidden&&this._pkgSeq&&this._pkgSeq[packageId]===refreshSeq&&token===getAccessToken()
  this.updatePackage(packageId,{refreshing:true,refreshError:''})
  try{
   const result=payload(await refreshPackageShipment(this.orderNo,packageId))
   if(!current())return
   if(result.eta||result.mapNodes){
    const nodes=Array.isArray(result.mapNodes)?result.mapNodes.map((n,i)=>({key:'map-'+packageId+'-'+i,description:n.description||'',location:n.location||'',displayTime:trackTime(n.time)})):[]
    this.updatePackage(packageId,{eta:result.eta||null,mapNodes:nodes})
   }
   if(result.syncStatus!=='SUCCESS'){
    await this.load(true)
    throw Error('物流平台暂未返回有效轨迹，请稍后重试')
   }
   await this.load(true)
   if(!current())return
   if(!silent)wx.showToast({title:'包裹物流已更新',icon:'success'})
  }catch(err){
   if(current()){
    if(err.code==='PACKAGE_TRACK_QUERY_LIMIT'||err.code==='LOGISTICS_SYNC_LIMIT')await this.load(true)
    if(current())this.updatePackage(packageId,{refreshError:err.message||'物流查询失败，请稍后重试'})
   }
  }finally{if(current())this.updatePackage(packageId,{refreshing:false})}
 },
 copyTracking(){if(this.data.shipment?.trackingNo)wx.setClipboardData({data:this.data.shipment.trackingNo})},
 retryLoad(){return this.load(false)},
 goOrder(){wx.navigateBack({delta:1,fail:()=>wx.redirectTo({url:'/pages/order-detail/index?orderNo='+encodeURIComponent(this.orderNo)})})},
 goLogin(){wx.navigateTo({url:'/pages/account/index'})}
})
