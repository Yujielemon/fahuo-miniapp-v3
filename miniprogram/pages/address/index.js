const api=require('../../api/address')
const {getAccessToken}=require('../../utils/request')
const {payload}=require('../../utils/catalog')
const empty=()=>({recipientName:'',phone:'',province:'',city:'',district:'',detailAddress:'',postalCode:'',isDefault:false})
const limits={recipientName:64,phone:24,province:64,city:64,district:64,detailAddress:255,postalCode:16}
Page({
 data:{loading:true,saving:false,error:'',addresses:[],formVisible:false,editingId:null,form:empty(),selectMode:false,loginRequired:false},
 onLoad(o){this.setData({selectMode:o?.select==='1'})},
 onShow(){this._hidden=false;this.loadAddresses()},
 onHide(){this._hidden=true;this._seq=(this._seq||0)+1},
 onUnload(){this.onHide()},
 onPullDownRefresh(){this.loadAddresses().finally(()=>wx.stopPullDownRefresh())},
 async loadAddresses(){
  if(this.data.saving)return
  const token=getAccessToken(),seq=(this._seq||0)+1;this._seq=seq
  if(!token){this._token=null;this.setData({loading:false,loginRequired:true,addresses:[],formVisible:false,form:empty(),error:''});return}
  if(this._token!==token)this.setData({addresses:[],formVisible:false,form:empty(),editingId:null})
  this.setData({loading:true,error:'',loginRequired:false})
  try{
   const list=payload(await api.getAddresses());if(seq!==this._seq)return
   if(token!==getAccessToken())throw Error('登录状态已变化，请刷新')
   if(!Array.isArray(list))throw Error('地址列表数据无效')
   this._token=token;this.setData({addresses:list,loading:false})
  }catch(e){if(seq===this._seq)this.setData({loading:false,addresses:[],loginRequired:e.statusCode===401,error:e.message||'地址读取失败'})}
 },
 ready(){return !this.data.saving&&!this.data.loading&&!!getAccessToken()&&getAccessToken()===this._token&&!this._hidden},
 showCreateForm(){if(this.ready())this.setData({formVisible:true,editingId:null,form:empty(),error:''})},
 editAddress(e){if(!this.ready())return;const x=this.data.addresses.find(a=>String(a.id)===String(e.currentTarget.dataset.id));if(!x)return;const form=empty();Object.keys(form).forEach(k=>{form[k]=k==='isDefault'?!!x[k]:x[k]||''});this.setData({formVisible:true,editingId:x.id,form,error:''})},
 inputField(e){const k=e.currentTarget.dataset.field;if(!this.data.saving&&Object.prototype.hasOwnProperty.call(limits,k))this.setData({form:{...this.data.form,[k]:e.detail.value}})},
 pickRegion(e){if(this.data.saving)return;const a=e.detail.value;if(Array.isArray(a)&&a.length===3)this.setData({form:{...this.data.form,province:a[0],city:a[1],district:a[2]}})},
 toggleDefault(e){if(!this.data.saving)this.setData({form:{...this.data.form,isDefault:!!e.detail.value}})},
 cancelForm(){if(!this.data.saving)this.setData({formVisible:false,editingId:null,form:empty(),error:''})},
 importWechat(){
  if(!this.ready())return
  if(typeof wx.chooseAddress!=='function'){wx.showToast({title:'当前微信版本不支持导入，请手动添加',icon:'none'});return}
  const token=this._token
  const choose=()=>wx.chooseAddress({success:r=>{
   if(token!==getAccessToken()||!this.ready())return
   this.setData({formVisible:true,editingId:null,error:'',form:{...empty(),recipientName:r.userName||'',phone:r.telNumber||'',province:r.provinceName||'',city:r.cityName||'',district:r.countyName||'',detailAddress:r.detailInfo||'',postalCode:r.postalCode||''}})
  },fail:()=>{wx.showToast({title:'未导入地址，可手动填写',icon:'none'})}})
  if(typeof wx.requirePrivacyAuthorize==='function')wx.requirePrivacyAuthorize({success:()=>{if(token===getAccessToken())choose()},fail:()=>wx.showToast({title:'未授权，可手动填写',icon:'none'})})
  else choose()
 },
 validate(form){for(const k of Object.keys(limits)){if(k!=='postalCode'&&!form[k])return '请完整填写收货人、电话及地址';if(form[k].length>limits[k])return '地址字段长度超限'}if(!/^[0-9+() -]{6,24}$/.test(form.phone)||form.phone.replace(/\D/g,'').length<6)return '联系电话格式不正确';return ''},
 choose(e){if(!this.ready()||!this.data.selectMode)return;const id=e.currentTarget.dataset.id;const x=this.data.addresses.find(a=>String(a.id)===String(id));if(x)this.returnAddress(x)},
 returnAddress(x){const channel=this.getOpenerEventChannel();if(channel&&typeof channel.emit==='function'){channel.emit('addressSelected',{id:x.id});wx.navigateBack()}},
 async saveAddress(){
  if(!this.ready()||!this.data.formVisible)return
  const form={...this.data.form};for(const k of Object.keys(limits))form[k]=String(form[k]||'').trim()
  const invalid=this.validate(form);if(invalid){wx.showToast({title:invalid,icon:'none'});return}
  const token=this._token;this.setData({saving:true,error:''})
  try{
   const saved=payload(await(this.data.editingId?api.updateAddress(this.data.editingId,form):api.createAddress(form)))
   if(token!==getAccessToken()||this._hidden)return
   this.setData({saving:false,formVisible:false,editingId:null,form:empty()})
   if(this.data.selectMode)this.returnAddress(saved);else{await this.loadAddresses();wx.showToast({title:'地址已保存',icon:'success'})}
  }catch(e){if(!this._hidden){
    if(!e.statusCode||e.statusCode>=500)this.setData({formVisible:false,editingId:null,form:empty(),addresses:[]})
    this.setData({error:(e.message||'保存结果未确认')+'，请先刷新地址列表核实'})
  }}
  finally{this.setData({saving:false});if(!this._hidden&&token!==getAccessToken())this.loadAddresses()}
 },
 async mutate(action){
  if(!this.ready())return
  const token=this._token;this.setData({saving:true,error:''})
  try{const r=await action();if(!r||r.code!=='SUCCESS')throw Error(r?.message||'地址操作失败')}
  catch(e){if(!this._hidden)this.setData({error:e.message||'地址操作未确认'})}
  finally{this.setData({saving:false});if(!this._hidden&&token===getAccessToken())this.loadAddresses()}
 },
 makeDefault(e){const id=e.currentTarget.dataset.id;return this.mutate(()=>api.setDefaultAddress(id))},
 removeAddress(e){if(!this.ready())return;const id=e.currentTarget.dataset.id;wx.showModal({title:'删除收货地址',content:'已创建订单的历史地址不受影响，确定删除？',confirmText:'删除',confirmColor:'#A63830',success:r=>{if(r.confirm)this.mutate(()=>api.deleteAddress(id))}})},
 goLogin(){wx.navigateTo({url:'/pages/account/index'})}
})
