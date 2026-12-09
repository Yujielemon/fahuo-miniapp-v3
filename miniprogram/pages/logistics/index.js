const {getOrder,refreshShipment,getShipmentPackages,refreshShipmentPackages}=require('../../api/order')
const {getAccessToken}=require('../../utils/request')
const {payload}=require('../../utils/catalog')
const {localTime,decorateTracks,providerLabel,syncLabel}=require('../../utils/shipment')
const PACKAGE_STATUS={DRAFT:'待打包',PACKED:'已打包待发货',SHIPPED:'已发货',SIGNED:'已签收',CANCELLED:'已取消'}
Page({
 data:{loading:true,error:'',order:null,shipment:null,tracks:[],packages:[],multiPackage:false,hasPackageRefresh:false,
  refreshing:false,refreshError:'',cooldown:0,providerText:'',syncText:''},
 onLoad(o){this.orderNo=o.orderNo||''},
 onShow(){this._hidden=false;return this.load(false)},
 onHide(){this._hidden=true;this._seq=(this._seq||0)+1;this._refreshSeq=(this._refreshSeq||0)+1;this.stopCountdown();this.setData({refreshing:false})},
 onPullDownRefresh(){this.load(false).finally(()=>wx.stopPullDownRefresh())},
 onUnload(){this.onHide()},
 stopCountdown(){clearInterval(this._cooldownTimer);this._cooldownTimer=null},
 startCountdown(value){
  this.stopCountdown();this._cooldown=Math.max(0,Math.floor(Number(value)||0));this.setData({cooldown:this._cooldown})
  if(this._cooldown>0)this._cooldownTimer=setInterval(()=>{this._cooldown=Math.max(0,this._cooldown-1);this.setData({cooldown:this._cooldown});if(!this._cooldown)this.stopCountdown()},1000)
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
   let packageRows=[]
   try{packageRows=payload(await getShipmentPackages(this.orderNo))||[]}catch(e){packageRows=[]}
   if(seq!==this._seq||this._hidden)return
   this._token=token
   if(Array.isArray(packageRows)&&packageRows.length){
    const packages=packageRows.map(item=>({
     ...item,packageStatusText:PACKAGE_STATUS[item.packageStatus]||item.packageStatus||'处理中',
     shippedText:localTime(item.shippedAt),trackText:localTime(item.trackAt),
     carrierText:item.carrierName||providerLabel(item.provider),syncText:syncLabel(item.syncStatus),
     tracks:decorateTracks(item.tracks)
    }))
    const refreshable=packages.filter(item=>item.refreshSupported)
    const cooldown=refreshable.length?Math.min(...refreshable.map(item=>Number(item.refreshRemainingSeconds)||0)):0
    this.setData({order,packages,multiPackage:true,hasPackageRefresh:refreshable.length>0,
     shipment:null,tracks:[],providerText:'',syncText:'',loading:false})
    this.startCountdown(cooldown)
    return
   }
   const shipment=order.shipment?{...order.shipment,shippedText:localTime(order.shipment.shippedAt),trackText:localTime(order.shipment.trackAt)}:null
   const tracks=decorateTracks(shipment&&shipment.tracks)
   this.setData({order,shipment,tracks,packages:[],multiPackage:false,hasPackageRefresh:false,
    providerText:shipment?providerLabel(shipment.provider):'',syncText:shipment?syncLabel(shipment.syncStatus):'',loading:false})
   this.startCountdown(shipment&&shipment.refreshRemainingSeconds)
  }catch(e){if(seq===this._seq)this.setData({loading:false,error:e.message||'物流信息读取失败'})}
 },
 async refresh(){
  if(this.data.refreshing||this.data.loading||this.data.cooldown>0||this._hidden)return
  if(this.data.multiPackage){
   if(!this.data.hasPackageRefresh)return
  }else if(!this.data.shipment||!this.data.shipment.refreshSupported)return
  if(!this._token||this._token!==getAccessToken()){await this.load(false);return}
  const token=this._token,refreshSeq=(this._refreshSeq||0)+1;this._refreshSeq=refreshSeq
  this.setData({refreshing:true,refreshError:''})
  try{
   const result=payload(await (this.data.multiPackage?refreshShipmentPackages(this.orderNo):refreshShipment(this.orderNo)))
   if(this._hidden||refreshSeq!==this._refreshSeq||token!==getAccessToken())return
   const state=result.syncStatus
   if(!['SUCCESS','PARTIAL','THROTTLED'].includes(state)){
    await this.load(true)
    throw Error('物流平台暂未返回有效轨迹，请稍后重试')
   }
   await this.load(true)
   if(this._hidden||refreshSeq!==this._refreshSeq)return
   wx.showToast({title:state==='PARTIAL'?'部分包裹已更新':state==='THROTTLED'?'部分包裹仍在限频':'物流信息已更新',icon:'success'})
  }catch(e){
   if(!this._hidden&&refreshSeq===this._refreshSeq&&token===getAccessToken())
    this.setData({refreshError:e.message||'物流查询失败，请稍后重试'})
  }finally{if(!this._hidden&&refreshSeq===this._refreshSeq)this.setData({refreshing:false})}
 },
 copyTracking(e){
  const tracking=e&&e.currentTarget&&e.currentTarget.dataset&&e.currentTarget.dataset.tracking
  const value=tracking||this.data.shipment?.trackingNo
  if(value)wx.setClipboardData({data:value})
 },
 retryLoad(){return this.load(false)},
 goOrder(){wx.navigateBack({delta:1,fail:()=>wx.redirectTo({url:'/pages/order-detail/index?orderNo='+encodeURIComponent(this.orderNo)})})},
 goLogin(){wx.navigateTo({url:'/pages/account/index'})}
})
