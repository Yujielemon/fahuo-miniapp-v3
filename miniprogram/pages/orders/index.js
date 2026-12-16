const {listOrders}=require('../../api/order')
const {listMyShareOrders,confirmSharePrice,cancelShareOrder}=require('../../api/share-order')
const {getAccessToken}=require('../../utils/request')
const {payload}=require('../../utils/catalog')
const {tabs,filter,merge}=require('../../utils/order-list')
const {shareOrderView}=require('../../utils/share-order')
Page({
 data:{tabs,filter:'ALL',items:[],loading:false,error:'',moreError:'',loginRequired:false,loaded:false,hasMore:false,shareOrders:[],shareBusyId:null},
 onLoad(o){this.setData({filter:filter(o?.filter)})},
 onShow(){this._hidden=false;return this.refresh()},
 onHide(){this._hidden=true;this._seq=(this._seq||0)+1;this._cursor=null;this._token=null;this.setData({items:[],shareOrders:[],loading:false,loaded:false,hasMore:false})},
 onUnload(){this.onHide()},
 onPullDownRefresh(){this.refresh().finally(()=>wx.stopPullDownRefresh())},
 onReachBottom(){this.loadMore()},
 selectFilter(e){const next=filter(e.currentTarget.dataset.filter);if(next!==this.data.filter){this.setData({filter:next});return this.refresh()}},
 refresh(){const seq=(this._seq||0)+1;this._seq=seq;this._cursor=null;this._token=getAccessToken();this.setData({items:[],loading:!!this._token,error:'',moreError:'',loaded:false,hasMore:false,loginRequired:!this._token});if(this._token)this.loadShareOrders(seq);return this._token?this.fetch(seq,null):Promise.resolve()},
 // 分享单审核状态（待审核/改价待确认/已通过待付款/驳回/过期）；拉取失败不阻断正式订单列表
 async loadShareOrders(seq){
  try{
   const result=payload(await listMyShareOrders())
   if(seq!==this._seq||this._hidden)return
   const rows=Array.isArray(result)?result:(result.items||[])
   this.setData({shareOrders:rows.map(shareOrderView).filter(Boolean)})
  }catch(_){if(seq===this._seq)this.setData({shareOrders:[]})}
 },
 async confirmPrice(e){
  const id=e.currentTarget.dataset.id,accept=e.currentTarget.dataset.accept==='true'
  if(this.data.shareBusyId!=null)return
  this.setData({shareBusyId:id})
  try{payload(await (accept?confirmSharePrice(id):cancelShareOrder(id)));wx.showToast({title:accept?'已确认新价格':'已拒绝改价',icon:'success'});await this.loadShareOrders(this._seq)}
  catch(err){wx.showToast({title:err.message||'操作失败，请重试',icon:'none'})}
  finally{this.setData({shareBusyId:null})}
 },
 async cancelShare(e){
  const id=e.currentTarget.dataset.id
  if(this.data.shareBusyId!=null)return
  const confirmed=await new Promise(resolve=>wx.showModal({title:'取消分享单',content:'确定取消这张待审核单吗？',success:r=>resolve(!!r.confirm),fail:()=>resolve(false)}))
  if(!confirmed)return
  this.setData({shareBusyId:id})
  try{payload(await cancelShareOrder(id));wx.showToast({title:'已取消',icon:'success'});await this.loadShareOrders(this._seq)}
  catch(err){wx.showToast({title:err.message||'取消失败，请重试',icon:'none'})}
  finally{this.setData({shareBusyId:null})}
 },
 payShareOrder(e){const no=e.currentTarget.dataset.no;if(no)wx.navigateTo({url:'/pages/order-detail/index?orderNo='+encodeURIComponent(no)})},
 loadMore(){if(this.data.loading||!this.data.hasMore||!this._cursor)return Promise.resolve();if(this._token!==getAccessToken())return this.refresh();this.setData({loading:true,moreError:''});return this.fetch(this._seq,this._cursor)},
 async fetch(seq,cursor){
  const token=this._token,category=this.data.filter
  try{const result=payload(await listOrders(category,cursor))
   if(seq!==this._seq||this._hidden)return
   if(!token||token!==getAccessToken())throw Error('登录状态已变化，请刷新')
   if(!Array.isArray(result.items)||typeof result.hasMore!=='boolean'||(result.hasMore&&(!/^\d+$/.test(result.nextCursor||'')||result.nextCursor===cursor)))throw Error('订单分页响应无效')
   const items=merge(cursor?this.data.items:[],result.items)
   this._cursor=result.hasMore?result.nextCursor:null
   this.setData({items,loaded:true,hasMore:result.hasMore})
  }catch(e){if(seq===this._seq){if(token!==getAccessToken()||e.statusCode===401){this._cursor=null;this.setData({items:[],hasMore:false,loaded:false,loginRequired:!getAccessToken()||e.statusCode===401,error:'登录状态已变化，请重新读取'})}else this.setData(cursor?{moreError:e.message||'加载失败'}:{error:e.message||'订单读取失败'})}}
  finally{if(seq===this._seq)this.setData({loading:false})}
 },
 openOrder(e){if(this._token!==getAccessToken())return this.refresh();const no=e.currentTarget.dataset.no;if(this.data.items.some(x=>x.orderNo===no))wx.navigateTo({url:'/pages/order-detail/index?orderNo='+encodeURIComponent(no)})},
 goLogin(){wx.navigateTo({url:'/pages/account/index'})},
 goHome(){wx.reLaunch({url:'/pages/index/index'})}
})
