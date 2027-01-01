const api=require('../../api/address')
const {getAccessToken,getSessionEpoch}=require('../../utils/request')
const {payload}=require('../../utils/catalog')
const {parseAddressText}=require('../../utils/addressParse')
const empty=()=>({recipientName:'',phone:'',province:'',city:'',district:'',detailAddress:'',postalCode:'',isDefault:false})
const limits={recipientName:64,phone:24,province:64,city:64,district:64,detailAddress:255,postalCode:16}
Page({
 data:{loading:true,saving:false,error:'',addresses:[],formVisible:false,editingId:null,form:empty(),parseText:'',selectMode:false,loginRequired:false},
 onLoad(o){this.setData({selectMode:o?.select==='1'})},
 onShow(){this._hidden=false;this.loadAddresses()},
 onHide(){this._hidden=true;this._seq=(this._seq||0)+1;this._writeSeq=(this._writeSeq||0)+1},
 onUnload(){this.onHide()},
 onPullDownRefresh(){this.loadAddresses().finally(()=>wx.stopPullDownRefresh())},
 async loadAddresses(){
  if(this.data.saving)return
  const token=getAccessToken(),epoch=getSessionEpoch(),seq=(this._seq||0)+1;this._seq=seq
  if(!token){this._token=null;this._epoch=null;this.setData({loading:false,loginRequired:true,addresses:[],formVisible:false,form:empty(),editingId:null,error:''});return}
  if(this._epoch!==epoch)this.setData({addresses:[],formVisible:false,form:empty(),editingId:null,parseText:''})
  this.setData({loading:this.data.addresses.length===0,error:'',loginRequired:false})
  try{
   const list=payload(await api.getAddresses());if(seq!==this._seq||this._hidden)return
   if(epoch!==getSessionEpoch())return this._sessionChanged(seq)
   if(!Array.isArray(list))throw Error('地址列表数据无效')
   this._token=getAccessToken();this._epoch=epoch
   this.setData({addresses:list,loading:false,error:'',loginRequired:false})
  }catch(e){
   if(seq!==this._seq||this._hidden)return
   if(epoch!==getSessionEpoch()){
    if(e&&e.authExpired&&!getAccessToken()){this._token=null;this._epoch=null;this.setData({loading:false,addresses:[],formVisible:false,form:empty(),editingId:null,loginRequired:true,error:'登录状态已失效，请重新登录'});return}
    return this._sessionChanged(seq)
   }
   this.setData({loading:false,addresses:[],loginRequired:e.statusCode===401,error:e.message||'地址读取失败'})
  }
 },
 _sessionChanged(seq){
  if(seq!==this._seq||this._hidden)return
  this._token=null;this._epoch=null
  this.setData({addresses:[],formVisible:false,form:empty(),editingId:null,parseText:'',loading:false,loginRequired:!getAccessToken(),error:getAccessToken()?'':'请先微信登录'})
  if(getAccessToken())return this.loadAddresses()
 },
 ready(){return !this.data.saving&&!this.data.loading&&!!getAccessToken()&&this._epoch!=null&&getSessionEpoch()===this._epoch&&!this._hidden},
 showCreateForm(){if(this.ready())this.setData({formVisible:true,editingId:null,form:empty(),parseText:'',error:''})},
 editAddress(e){if(!this.ready())return;const x=this.data.addresses.find(a=>String(a.id)===String(e.currentTarget.dataset.id));if(!x)return;const form=empty();Object.keys(form).forEach(k=>{form[k]=k==='isDefault'?!!x[k]:x[k]||''});this.setData({formVisible:true,editingId:x.id,form,parseText:'',error:''})},
 inputField(e){const k=e.currentTarget.dataset.field;if(!this.data.saving&&Object.prototype.hasOwnProperty.call(limits,k))this.setData({form:{...this.data.form,[k]:e.detail.value}})},
 pickRegion(e){if(this.data.saving)return;const a=e.detail.value;if(Array.isArray(a)&&a.length===3)this.setData({form:{...this.data.form,province:a[0],city:a[1],district:a[2]}})},
 toggleDefault(e){if(!this.data.saving)this.setData({form:{...this.data.form,isDefault:!!e.detail.value}})},
 cancelForm(){if(!this.data.saving)this.setData({formVisible:false,editingId:null,form:empty(),parseText:'',error:''})},
 inputParseText(e){if(!this.data.saving)this.setData({parseText:String(e.detail.value||'').slice(0,500)})},
 parseAddress(){
  if(this.data.saving)return
  const text=(this.data.parseText||'').trim()
  if(!text){wx.showToast({title:'请先粘贴地址文本',icon:'none'});return}
  const r=parseAddressText(text)
  const form={...this.data.form}
  ;['recipientName','phone','province','city','district','detailAddress'].forEach(k=>{if(r[k])form[k]=r[k]})
  this.setData({form})
  const names={recipientName:'姓名',phone:'手机号',province:'省份',city:'城市',district:'区县',detailAddress:'详细地址'}
  if(!r.missing.length)wx.showToast({title:'识别成功，请核对后保存',icon:'success'})
  else wx.showToast({title:'只识别出部分信息，请补全'+r.missing.map(k=>names[k]).join('、'),icon:'none'})
 },
 importWechat(){
  if(!this.ready())return
  if(typeof wx.chooseAddress!=='function'){wx.showToast({title:'当前微信版本不支持导入，请手动添加',icon:'none'});return}
  const epoch=getSessionEpoch()
  const choose=()=>wx.chooseAddress({success:r=>{
   // V48 根因修复：这里原来用 this.ready() 做守卫，但调起微信地址选择器会使本页触发
   // onHide（_hidden=true），返回时 onShow 又触发 loadAddresses()（loading=true），
   // 无论成功回调先于还是后于 onShow，ready() 在此时都为 false，预填被静默丢弃，
   // 表现为“选完地址什么也没出现”。setData 在页面隐藏时仍可执行，数据会在页面
   // 重新显示时渲染；且 loadAddresses 只在会话代次变化时才重置表单（见 loadAddresses），
   // 不会覆盖本次预填。所以这里只校验登录状态是否变化，不再要求 ready()。
   if(epoch!==getSessionEpoch()||!getAccessToken()){wx.showToast({title:'登录状态已变化，请重新导入',icon:'none'});return}
   this.setData({formVisible:true,editingId:null,error:'',form:{...empty(),recipientName:r.userName||'',phone:r.telNumber||'',province:r.provinceName||'',city:r.cityName||'',district:r.countyName||'',detailAddress:r.detailInfo||'',postalCode:r.postalCode||''}})
  },fail:()=>{wx.showToast({title:'未导入地址，可手动填写',icon:'none'})}})
  if(typeof wx.requirePrivacyAuthorize==='function')wx.requirePrivacyAuthorize({success:()=>{if(epoch===getSessionEpoch())choose()},fail:()=>wx.showToast({title:'未授权，可手动填写',icon:'none'})})
  else choose()
 },
 validate(form){for(const k of Object.keys(limits)){if(k!=='postalCode'&&!form[k])return '请完整填写收货人、电话及地址';if(form[k].length>limits[k])return '地址字段长度超限'}if(!/^[0-9+() -]{6,24}$/.test(form.phone)||form.phone.replace(/\D/g,'').length<6)return '联系电话格式不正确';return ''},
 choose(e){if(!this.ready()||!this.data.selectMode)return;const id=e.currentTarget.dataset.id;const x=this.data.addresses.find(a=>String(a.id)===String(id));if(x)this.returnAddress(x)},
 returnAddress(x){
  const channel=typeof this.getOpenerEventChannel==='function'?this.getOpenerEventChannel():null
  if(channel&&typeof channel.emit==='function'){channel.emit('addressSelected',{id:x.id});wx.navigateBack();return}
  // No opener (direct entry / stack rebuilt): never silently swallow
  // the tap (V7-038). The address is saved; send the user to checkout
  // where it can be picked, with an explanation.
  wx.showToast({title:'地址已保存，请在结算页选择该地址',icon:'none',duration:2500})
  wx.navigateTo({url:'/pages/checkout/index?addressId='+x.id,fail:()=>wx.reLaunch({url:'/pages/index/index'})})
 },
 async saveAddress(){
  if(!this.ready()||!this.data.formVisible)return
  const form={...this.data.form};for(const k of Object.keys(limits))form[k]=String(form[k]||'').trim()
  const invalid=this.validate(form);if(invalid){wx.showToast({title:invalid,icon:'none'});return}
  const epoch=getSessionEpoch(),writeSeq=(this._writeSeq||0)+1;this._writeSeq=writeSeq;this._activeWriteSeq=writeSeq
  this._token=getAccessToken();this.setData({saving:true,error:''})
  try{
   const saved=payload(await(this.data.editingId?api.updateAddress(this.data.editingId,form):api.createAddress(form)))
   if(epoch!==getSessionEpoch()||this._hidden)return
   this.setData({saving:false,formVisible:false,editingId:null,form:empty(),parseText:''})
   if(this.data.selectMode)this.returnAddress(saved);else{await this.loadAddresses();if(epoch===getSessionEpoch()&&!this._hidden)wx.showToast({title:'地址已保存',icon:'success'})}
  }catch(e){
   if(this._hidden)return
   if(epoch!==getSessionEpoch()){
    if(e&&e.authExpired&&!getAccessToken())this.setData({error:'登录状态已失效，表单已保留。请重新登录后核对地址列表，再决定是否保存。'})
    return
   }
   // P1-5: never throw away the form or the loaded list on failure. On
   // 5xx/no-response the save may still have landed, so keep the form for
   // comparison and ask the user to refresh the list before re-saving
   // (the backend duplicate check also guards a blind re-save).
   if(e.statusCode===401)this.setData({error:'登录已过期，表单已保留。请点上方“微信登录”重新登录后再保存。'})
   else if(!e.statusCode||e.statusCode>=500)this.setData({error:'保存结果未确认，表单已保留。请先刷新地址列表核实是否已保存，再决定是否重新保存。'})
   else this.setData({error:e.message||'地址保存失败，请核对后重试'})
  }
  finally{
   if(writeSeq===this._activeWriteSeq)this.setData({saving:false})
   if(!this._hidden&&epoch!==getSessionEpoch())this.loadAddresses()
  }
 },
 async mutate(action){
  if(!this.ready())return
  const epoch=getSessionEpoch(),writeSeq=(this._writeSeq||0)+1;this._writeSeq=writeSeq;this._activeWriteSeq=writeSeq
  this._token=getAccessToken();this.setData({saving:true,error:''})
  try{const r=await action();if(!r||r.code!=='SUCCESS')throw Error(r?.message||'地址操作失败')}
  catch(e){
   if(this._hidden)return
   if(epoch!==getSessionEpoch()){
    if(e&&e.authExpired&&!getAccessToken())this.setData({error:'登录状态已失效，请重新登录后核对地址列表'})
    return
   }
   this.setData({error:e.message||'地址操作未确认'})
  }
  finally{
   if(writeSeq===this._activeWriteSeq)this.setData({saving:false})
   if(!this._hidden)this.loadAddresses()
  }
 },
 makeDefault(e){const id=e.currentTarget.dataset.id;return this.mutate(()=>api.setDefaultAddress(id))},
 removeAddress(e){if(!this.ready())return;const id=e.currentTarget.dataset.id;wx.showModal({title:'删除收货地址',content:'已创建订单的历史地址不受影响，确定删除？',confirmText:'删除',confirmColor:'#DC2626',success:r=>{if(r.confirm)this.mutate(()=>api.deleteAddress(id))}})},
 goLogin(){wx.navigateTo({url:'/pages/account/index'})}
})
