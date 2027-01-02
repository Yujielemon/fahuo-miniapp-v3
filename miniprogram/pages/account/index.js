const {
  loginWithWechatCode,
  logoutWechatSession,
  getConsumerProfile,
  updateConsumerProfile,
  uploadConsumerAvatar,
  bindConsumerWechatPhone
}=require('../../api/auth')
const {getOrderSummary}=require('../../api/order')
const {createAddress}=require('../../api/address')
const {storeAuthSession,clearAuthSession,getAccessToken,getRefreshToken,getSessionEpoch}=require('../../utils/request')
const {payload}=require('../../utils/catalog')
const {summary,filter}=require('../../utils/order-list')
const {clearHistory}=require('../../utils/catalog')

function loginCode(){return new Promise((resolve,reject)=>wx.login({timeout:10000,success:r=>r?.code?resolve(r.code):reject(Error('微信未返回登录凭证')),fail:e=>reject(Error(e.errMsg||'微信登录失败'))}))}
const mask=v=>typeof v==='string'&&v.length>=7?v.slice(0,3)+'****'+v.slice(-4):'未绑定或不可显示'
function formatDate(value){return typeof value==='string'&&value?value.replace('T',' ').slice(0,16):'—'}
function profileView(value){return {
 displayName:value.displayName||'微信用户',
 customerNo:value.customerNo||'待生成',
 avatarUrl:value.avatarUrl||'',
 phoneMasked:mask(value.phone),
 phoneBound:!!value.phone,
 createdAtLabel:formatDate(value.createdAt)
}}

Page({
 data:{
  loading:false,busy:false,loggedIn:false,editingProfile:false,profile:null,error:'',summaryError:'',
  profileSaving:false,avatarUploading:false,phoneBinding:false,addressImporting:false,privacyNeedAuth:false,profileSetupVisible:false,nicknameDraft:'',
  counts:summary(null),sharePending:0
 },
 onShow(){this._hidden=false;return this.loadProfile()},
 onHide(){this._hidden=true;this._seq=(this._seq||0)+1;this.setData({nicknameDraft:''})},
 onUnload(){this.onHide()},
 onPullDownRefresh(){this.loadProfile().finally(()=>wx.stopPullDownRefresh())},
 applyProfile(value){
  const view=profileView(value||{})
  const dismissed=!!wx.getStorageSync('consumerProfileSetupDismissed:'+view.customerNo)
  const incomplete=!view.avatarUrl||view.displayName==='微信用户'||!view.phoneBound
  this.setData({loggedIn:true,profile:view,nicknameDraft:view.displayName,profileSetupVisible:incomplete&&!dismissed})
  const epoch=getSessionEpoch()
  if(typeof wx.getPrivacySetting==='function')wx.getPrivacySetting({success:r=>{if(epoch===getSessionEpoch()&&!this._hidden)this.setData({privacyNeedAuth:!!r.needAuthorization})}})
 },
 async loadProfile(){
  if(this.data.busy)return
  const seq=(this._seq||0)+1;this._seq=seq;const token=getAccessToken(),epoch=getSessionEpoch()
  // Same-session return keeps the profile on screen (V7-031); a new
  // session generation or logout clears it before anything renders.
  const keep=!!token&&this._epoch===epoch&&!!this.data.profile
  this._epoch=epoch
  if(keep)this.setData({loading:false,error:'',summaryError:''})
  else this.setData({loading:!!token,loggedIn:false,editingProfile:false,profile:null,nicknameDraft:'',counts:summary(null),sharePending:0,error:'',summaryError:''})
  if(!token)return
  try{
   const profile=payload(await getConsumerProfile())
   if(seq!==this._seq||this._hidden)return
   // Same-account rotation keeps the epoch: a refreshed token is the
   // same identity, not an account change. Only logout / switch (epoch
   // bump) discards the result.
   if(epoch!==getSessionEpoch())throw Error('登录状态已更新，请刷新')
   this.applyProfile(profile)
   this.setData({loading:false})
   try{
    const r=payload(await getOrderSummary())
    if(seq===this._seq&&!this._hidden&&epoch===getSessionEpoch())this.setData({counts:summary(r.counts),sharePending:(Number(r.counts&&r.counts.SHARE_UNPAID)||0)+(Number(r.counts&&r.counts.SHARE_ACTION_REQUIRED)||0)})
   }catch(e){if(seq===this._seq&&epoch===getSessionEpoch())this.setData({summaryError:'订单数量暂不可用，可进入订单列表查看'})}
  }catch(e){if(seq===this._seq)this.setData({loading:false,error:e.message||'读取账号失败',loggedIn:false,editingProfile:false,profile:null})}
 },
 async login(){
  if(this.data.busy||this.data.loading)return
  const seq=(this._seq||0)+1;this._seq=seq
  const op=(this._busyOp||0)+1;this._busyOp=op
  this.setData({busy:true,error:''})
  try{
   const session=payload(await loginWithWechatCode(await loginCode()))
   if(seq!==this._seq||this._hidden)return
   storeAuthSession(session);clearHistory() // a fresh login must not inherit the previous account's search history (V7-006)
   wx.showToast({title:'登录成功',icon:'success'})
  }catch(e){if(seq===this._seq&&!this._hidden)this.setData({error:e.message||'登录失败'})}
  finally{if(this._busyOp===op)this.setData({busy:false});if(seq===this._seq&&!this._hidden&&getAccessToken())this.loadProfile()}
 },
 toggleProfile(){
  if(!this.data.loggedIn||!this.data.profile)return
  this.setData({editingProfile:!this.data.editingProfile})
 },
 onNicknameInput(e){this.setData({nicknameDraft:e.detail.value||''})},
 dismissProfileSetup(){
  const no=this.data.profile?.customerNo
  if(no)wx.setStorageSync('consumerProfileSetupDismissed:'+no,true)
  this.setData({profileSetupVisible:false})
 },
 async onGetPhoneNumber(e){
  if(this.data.phoneBinding||!this.data.loggedIn)return
  const detail=e?.detail||{}
  if(!detail.code){
   const message=String(detail.errMsg||'').toLowerCase()
   wx.showToast({title:message.includes('deny')||message.includes('cancel')?'你可以稍后再绑定手机号':'手机号授权暂未开通，可稍后再试，不影响下单',icon:'none',duration:2500})
   return
  }
  const epoch=getSessionEpoch()
  const op=(this._phoneOp||0)+1;this._phoneOp=op
  this.setData({phoneBinding:true,error:''})
  try{
   const result=payload(await bindConsumerWechatPhone(detail.code))
   if(epoch!==getSessionEpoch()||this._hidden)return
   const profile={...this.data.profile,phoneMasked:result.phoneMasked||'已绑定',phoneBound:true}
   this.setData({profile})
   wx.showToast({title:'手机号已绑定',icon:'success'})
   if(profile.avatarUrl&&profile.displayName!=='微信用户')this.dismissProfileSetup()
  }catch(err){
   // Split the failure instead of always blaming the feature gate
   // (V7-033), under the epoch/visibility guard so a late callback
   // never toasts for the next account (V7-005).
   if(epoch===getSessionEpoch()&&!this._hidden){
    const title=err.statusCode===409?'该手机号已绑定其他账号，如需更换请联系商家'
      :err.statusCode===401?'登录已过期，请重新登录后再绑定'
      :!err.statusCode?'网络异常，手机号未绑定，请稍后重试'
      :'手机号绑定失败，可稍后再试，不影响下单'
    wx.showToast({title,icon:'none',duration:2500})
   }
  }finally{if(this._phoneOp===op)this.setData({phoneBinding:false})}
 },
 async saveProfile(){
  if(!this.data.loggedIn||this.data.profileSaving||this.data.loading)return
  const displayName=String(this.data.nicknameDraft||'').trim()
  if(!displayName||displayName.length>32){wx.showToast({title:'昵称须为1至32个字符',icon:'none'});return}
  const epoch=getSessionEpoch()
  const op=(this._saveOp||0)+1;this._saveOp=op
  this.setData({profileSaving:true,error:''})
  try{
   const profile=payload(await updateConsumerProfile(displayName))
   if(epoch!==getSessionEpoch()||this._hidden)return
   this.applyProfile(profile)
   wx.showToast({title:'昵称已保存',icon:'success'})
  }catch(e){if(epoch===getSessionEpoch()&&!this._hidden)this.setData({error:e.message||'保存昵称失败'})}
  finally{if(this._saveOp===op)this.setData({profileSaving:false})}
 },
 async onChooseAvatar(e){
  const filePath=e?.detail?.avatarUrl
  if(!filePath||!this.data.loggedIn||this.data.avatarUploading)return
  const epoch=getSessionEpoch()
  const op=(this._avatarOp||0)+1;this._avatarOp=op
  this.setData({avatarUploading:true,error:''})
  try{
   const profile=payload(await uploadConsumerAvatar(filePath))
   if(epoch!==getSessionEpoch()||this._hidden)return
   this.applyProfile(profile)
   wx.showToast({title:'头像已更新',icon:'success'})
  }catch(err){if(epoch===getSessionEpoch()&&!this._hidden)this.setData({error:err.message||'头像上传失败'})}
  finally{if(this._avatarOp===op)this.setData({avatarUploading:false})}
 },
 openPrivacy(){if(typeof wx.openPrivacyContract==='function')wx.openPrivacyContract({fail:()=>wx.showToast({title:'隐私协议暂无法打开',icon:'none'})})},
 importAddress(){
  if(!this.data.loggedIn||this.data.addressImporting)return
  if(typeof wx.chooseAddress!=='function'){wx.showToast({title:'当前微信版本不支持导入，可手动添加地址',icon:'none'});return}
  const epoch=getSessionEpoch()
  const op=(this._importOp||0)+1;this._importOp=op
  this.setData({addressImporting:true})
  const current=()=>epoch===getSessionEpoch()&&!this._hidden
  const done=()=>{if(this._importOp===op)this.setData({addressImporting:false})}
  const choose=()=>wx.chooseAddress({success:async r=>{
   if(epoch!==getSessionEpoch()){done();return}
   try{await createAddress({recipientName:r.userName||'',phone:r.telNumber||'',province:r.provinceName||'',city:r.cityName||'',district:r.countyName||'',detailAddress:r.detailInfo||'',postalCode:r.postalCode||'',isDefault:false});if(current())wx.showToast({title:'地址已导入并保存',icon:'success'})}
   catch(e){if(current())wx.showToast({title:e.statusCode===409?'该地址已存在':'地址保存失败，可到收货地址手动添加',icon:'none',duration:2500})}
   finally{done()}
  },fail:()=>{done();if(current())wx.showToast({title:'未导入地址，可手动添加',icon:'none'})}})
  if(typeof wx.requirePrivacyAuthorize==='function')wx.requirePrivacyAuthorize({success:()=>{if(current())this.setData({privacyNeedAuth:false});choose()},fail:()=>{done();if(current())wx.showToast({title:'未同意隐私协议，可手动添加地址',icon:'none'})}})
  else choose()
 },
 logout(){
  if(this.data.busy||this.data.loading)return
  wx.showModal({title:'退出登录',content:'退出后本机不再显示当前客户的订单和地址。',success:r=>{if(r.confirm)this.doLogout()}})
 },
 async doLogout(){
  if(this.data.busy)return
  this._seq=(this._seq||0)+1
  // Invalidate every in-flight write callback (save / avatar / phone /
  // import): their catch/finally/toast paths must stay inert for the
  // next account, and their busy flags reset here instead.
  this._saveOp=(this._saveOp||0)+1;this._avatarOp=(this._avatarOp||0)+1
  this._phoneOp=(this._phoneOp||0)+1;this._importOp=(this._importOp||0)+1
  const op=(this._busyOp||0)+1;this._busyOp=op
  const refresh=getRefreshToken(),access=getAccessToken();clearAuthSession();clearHistory();this._epoch=null
  this.setData({busy:true,loggedIn:false,editingProfile:false,profile:null,profileSetupVisible:false,nicknameDraft:'',counts:summary(null),sharePending:0,error:'',summaryError:'',profileSaving:false,avatarUploading:false,phoneBinding:false,addressImporting:false})
  // The refresh token alone is the logout credential (V7-003): an
  // expired access token must not skip the server-side revocation.
  try{if(refresh)await logoutWechatSession(refresh,access)}catch(_){}
  finally{if(this._busyOp===op)this.setData({busy:false});if(!this._hidden)wx.showToast({title:'已退出本机登录',icon:'success'})}
 },
 goOrders(e){wx.navigateTo({url:'/pages/orders/index?filter='+filter(e?.currentTarget?.dataset?.filter)})},
 goAddress(){wx.navigateTo({url:'/pages/address/index'})},
 goCart(){wx.navigateTo({url:'/pages/cart/index'})},
 goHome(){wx.reLaunch({url:'/pages/index/index'})}
})
