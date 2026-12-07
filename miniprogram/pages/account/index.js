const {loginWithWechatCode,logoutWechatSession,getConsumerProfile}=require('../../api/auth')
const {getOrderSummary}=require('../../api/order')
const {storeAuthSession,clearAuthSession,getAccessToken,getRefreshToken}=require('../../utils/request')
const {payload}=require('../../utils/catalog')
const {summary,filter}=require('../../utils/order-list')
const versionInfo=require('../../utils/app-version')
function loginCode(){return new Promise((resolve,reject)=>wx.login({timeout:10000,success:r=>r?.code?resolve(r.code):reject(Error('微信未返回登录凭证')),fail:e=>reject(Error(e.errMsg||'微信登录失败'))}))}
const mask=v=>typeof v==='string'&&v.length>=7?v.slice(0,3)+'****'+v.slice(-4):'未绑定或不可显示'
Page({
 data:{loading:false,busy:false,loggedIn:false,profile:null,error:'',summaryError:'',counts:summary(null),versionInfo},
 onShow(){this._hidden=false;return this.loadProfile()},
 onHide(){this._hidden=true;this._seq=(this._seq||0)+1;this.setData({profile:null,loggedIn:false,counts:summary(null)})},
 onUnload(){this.onHide()},
 onPullDownRefresh(){this.loadProfile().finally(()=>wx.stopPullDownRefresh())},
 async loadProfile(){
  if(this.data.busy)return
  const seq=(this._seq||0)+1;this._seq=seq;const token=getAccessToken()
  this.setData({loading:!!token,loggedIn:false,profile:null,counts:summary(null),error:'',summaryError:''})
  if(!token)return
  try{const profile=payload(await getConsumerProfile());if(seq!==this._seq||this._hidden)return
   if(token!==getAccessToken())throw Error('登录状态已更新，请刷新')
   this.setData({loggedIn:true,profile:{displayName:profile.displayName,customerId:profile.customerId,phoneMasked:mask(profile.phone)},loading:false})
   try{const r=payload(await getOrderSummary());if(seq===this._seq&&!this._hidden&&token===getAccessToken())this.setData({counts:summary(r.counts)})}
   catch(e){if(seq===this._seq)this.setData({summaryError:'订单数量暂不可用，可进入订单列表查看'})}
  }catch(e){if(seq===this._seq)this.setData({loading:false,error:e.message||'读取账号失败',loggedIn:false,profile:null})}
 },
 async login(){
  if(this.data.busy||this.data.loading)return
  const seq=(this._seq||0)+1;this._seq=seq;this.setData({busy:true,error:''})
  try{const session=payload(await loginWithWechatCode(await loginCode()));if(seq!==this._seq||this._hidden)return;storeAuthSession(session);wx.showToast({title:'登录成功',icon:'success'})}
  catch(e){if(seq===this._seq)this.setData({error:e.message||'登录失败'})}
  finally{this.setData({busy:false});if(!this._hidden&&getAccessToken())this.loadProfile()}
 },
 logout(){
  if(this.data.busy||this.data.loading)return
  wx.showModal({title:'退出登录',content:'退出后本机不再显示当前客户的订单和地址。',success:r=>{if(r.confirm)this.doLogout()}})
 },
 async doLogout(){
  if(this.data.busy)return
  this._seq=(this._seq||0)+1;const refresh=getRefreshToken(),access=getAccessToken();clearAuthSession()
  this.setData({busy:true,loggedIn:false,profile:null,counts:summary(null),error:'',summaryError:''})
  try{if(refresh&&access)await logoutWechatSession(refresh,access)}catch(_){}
  finally{this.setData({busy:false});wx.showToast({title:'已退出本机登录',icon:'success'})}
 },
 goOrders(e){wx.navigateTo({url:'/pages/orders/index?filter='+filter(e?.currentTarget?.dataset?.filter)})},
 goAddress(){wx.navigateTo({url:'/pages/address/index'})},
 goCart(){wx.navigateTo({url:'/pages/cart/index'})},
 goHome(){wx.reLaunch({url:'/pages/index/index'})}
})
