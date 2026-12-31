const {listOrders}=require('../../api/order')
const {listMyShareOrders,confirmSharePrice,cancelShareOrder}=require('../../api/share-order')
const {getAccessToken,getSessionEpoch}=require('../../utils/request')
const {payload}=require('../../utils/catalog')
const {tabs,filter,merge,mergeShares,buildDisplay}=require('../../utils/order-list')
const {shareOrderView}=require('../../utils/share-order')
const {payShareOrder,paymentMessage}=require('../../utils/share-payment')
// Share history pages 20 at a time (requesting one extra row to know
// whether more remain) so entries past the legacy latest-50 cap stay
// reachable (F11).
const SHARE_PAGE_SIZE=20
Page({
 data:{tabs,filter:'ALL',items:[],displayItems:[],loading:false,error:'',moreError:'',loginRequired:false,loaded:false,hasMore:false,shareOrders:[],shareBusyId:null,shareError:'',shareLoading:false,shareLoaded:false,shareHasMore:false,bothFailed:false,showAllLoaded:false,showEmpty:false,showMoreHint:false},
 onLoad(o){this.setData({filter:filter(o?.filter)})},
 onShow(){this._hidden=false;return this.refresh()},
 onHide(){
  this._hidden=true
  this._seq=(this._seq||0)+1;this._shareSeq=(this._shareSeq||0)+1
  this._cursor=null;this._shareCursor=null;this._token=null;this._epoch=null
  this._formalState='idle';this._shareState='idle'
  this.setData({items:[],shareOrders:[],displayItems:[],loading:false,shareLoading:false,loaded:false,shareLoaded:false,hasMore:false,shareHasMore:false,error:'',moreError:'',shareError:'',shareBusyId:null,bothFailed:false,showAllLoaded:false,showEmpty:false,showMoreHint:false})
 },
 onUnload(){this.onHide()},
 onPullDownRefresh(){this.refresh().finally(()=>wx.stopPullDownRefresh())},
 onReachBottom(){this.loadMore()},
 // Session guard (F05, same pattern as share-detail): a response is
 // current only while visible, latest in its stream, and in the same
 // session generation. Same-account token rotation keeps the epoch and
 // is accepted; logout / account switch bumps it and makes late
 // responses inert -- they never write, never clear the new loading.
 _isCurrent(seq,epoch,share){
  if(this._hidden)return false
  if(share?seq!==this._shareSeq:seq!==this._seq)return false
  return epoch===getSessionEpoch()
 },
 // The displayed data was loaded under this._epoch. Rotation adopts the
 // new token; a different epoch means the data belongs to a previous
 // account and must not be acted on or navigated from.
 _sessionOwnsData(){
  if(this._epoch==null){this._epoch=getSessionEpoch();this._token=getAccessToken();return true}
  if(this._epoch!==getSessionEpoch())return false
  this._token=getAccessToken()
  return !!this._token
 },
 selectFilter(e){
  const next=filter(e.currentTarget.dataset.filter)
  if(next===this.data.filter)return Promise.resolve()
  if(!this._sessionOwnsData()){this.setData({filter:next});return this.refresh()}
  // Share history is unfiltered and already paged in; only the formal
  // stream refetches for the new category, shares re-filter locally.
  this.setData({filter:next,moreError:''})
  this.rebuild()
  if(!this._token)return Promise.resolve()
  const seq=(this._seq||0)+1;this._seq=seq;this._cursor=null
  this._formalState='loading'
  this.setData({items:[],loaded:false,hasMore:false,loading:true})
  this._syncBanners()
  this.rebuild()
  return this.fetch(seq,null,this._epoch)
 },
 refresh(){
  const epoch=getSessionEpoch(),token=getAccessToken()
  const seq=(this._seq||0)+1;this._seq=seq
  const shareSeq=(this._shareSeq||0)+1;this._shareSeq=shareSeq
  this._epoch=epoch;this._token=token;this._cursor=null;this._shareCursor=null
  this._formalState=token?'loading':'idle';this._shareState=token?'loading':'idle'
  this.setData({items:[],shareOrders:[],displayItems:[],loading:!!token,shareLoading:!!token,error:'',moreError:'',shareError:'',loaded:false,shareLoaded:false,hasMore:false,shareHasMore:false,loginRequired:!token,bothFailed:false,showAllLoaded:false,showEmpty:false,showMoreHint:false})
  if(!token)return Promise.resolve()
  return Promise.all([this.fetch(seq,null,epoch),this.loadShareOrders(shareSeq)])
 },
 rebuild(){this._syncBanners()},
 // Partial-failure wording and footer/empty states (F09 v2/v3): each
 // stream is idle/loading/ok/failed and every banner is recomputed from
 // both states plus the cards actually visible after filtering and
 // cross-stream deduplication (buildDisplay), never from the raw
 // pre-filter item/share counts. A failure therefore never claims the
 // other side is shown while it is still loading, succeeded empty,
 // failed too, or is merely hidden by the current category filter.
 // Both failed sets bothFailed: WXML shows one combined state with a
 // reload-both entry instead of either single-side banner. The
 // "all loaded" footer (showAllLoaded) requires both streams ok and
 // both paginations exhausted; a single-side failure keeps its retry
 // banner and the other side's load-more footer. showEmpty likewise
 // requires both ok with no next page on either side, so a category
 // with no visible card but a next page shows showMoreHint instead of
 // asserting there are no such orders. _syncBanners rebuilds
 // displayItems itself, so callers may invoke it before/after data
 // changes without reading a stale list.
 _syncBanners(){
  const f=this._formalState||'idle',s=this._shareState||'idle'
  const displayItems=buildDisplay(this.data.items,this.data.shareOrders,this.data.filter)
  const visibleFormal=displayItems.some(x=>x.kind==='ORDER')
  const visibleShare=displayItems.some(x=>x.kind==='SHARE')
  const bothFailed=f==='failed'&&s==='failed'
  let error='',shareError=''
  if(bothFailed){
   error='正式订单与分享单均加载失败'
   shareError='正式订单与分享单均加载失败'
  }else if(s==='failed'){
   shareError='分享单加载失败，'+(
    visibleFormal?'正式订单已显示，可单独重试'
    :visibleShare?'已加载的分享单已显示，可单独重试'
    :f==='loading'?'正式订单加载中，可单独重试'
    :this.data.hasMore?'当前分类暂无已显示订单，可加载更多或单独重试'
    :this.data.items.length?'正式订单在当前分类暂无显示，可单独重试'
    :'正式订单暂无数据，可单独重试')
  }else if(f==='failed'){
   error='正式订单加载失败，'+(
    visibleShare?'分享单已显示，可单独重试'
    :visibleFormal?'已加载的正式订单已显示，可单独重试'
    :s==='loading'?'分享单加载中，可单独重试'
    :this.data.shareHasMore?'当前分类暂无已显示订单，可加载更多或单独重试'
    :this.data.shareOrders.length?'分享单在当前分类暂无显示，可单独重试'
    :'分享单暂无数据，可单独重试')
  }
  const settled=f==='ok'&&s==='ok'
  const paging=this.data.hasMore||this.data.shareHasMore
  this.setData({displayItems,error,shareError,bothFailed,
   showAllLoaded:settled&&!paging&&displayItems.length>0,
   showEmpty:settled&&!paging&&!displayItems.length,
   showMoreHint:settled&&paging&&!displayItems.length})
 },
 // Share stream: failure keeps the formal list (and any share pages
 // already loaded), marks the partial failure and can retry alone with
 // the same cursor (F09). loadShareOrders(seq) loads the first page;
 // the cursor form pages deeper into the history (F11).
 async loadShareOrders(seq,cursor){
  if(seq==null)seq=this._shareSeq
  const epoch=this._epoch==null?getSessionEpoch():this._epoch
  this._epoch=epoch
  const beforeId=cursor===undefined?null:cursor
  if(beforeId==null)this._shareCursor=null
  this._shareState='loading'
  this.setData({shareLoading:true})
  this._syncBanners()
  try{
   const result=payload(await listMyShareOrders(beforeId,SHARE_PAGE_SIZE+1))
   if(!this._isCurrent(seq,epoch,true)){
    if(!this._hidden&&seq===this._shareSeq&&epoch!==getSessionEpoch())return this.refresh()
    return
   }
   const rows=Array.isArray(result)?result:(result&&Array.isArray(result.items)?result.items:null)
   if(!rows||rows.some(x=>!x||x.id==null||!/^\d+$/.test(String(x.id))))throw Error('分享单列表数据无效')
   this._token=getAccessToken()
   if(rows.length>SHARE_PAGE_SIZE+1){
    // Legacy backend ignoring pagination: keep its whole latest-50
    // response instead of trimming and looping on the same page.
    this._shareCursor=null
    this.setData({shareOrders:mergeShares(beforeId?this.data.shareOrders:[],rows.map(shareOrderView).filter(Boolean)),shareLoaded:true,shareHasMore:false})
   }else{
    const hasMore=rows.length>SHARE_PAGE_SIZE
    const pageRows=hasMore?rows.slice(0,SHARE_PAGE_SIZE):rows
    const nextCursor=pageRows.length?String(pageRows[pageRows.length-1].id):null
    const merged=mergeShares(beforeId?this.data.shareOrders:[],pageRows.map(shareOrderView).filter(Boolean))
    // A cursor that does not advance would page forever; stop instead.
    const stuck=hasMore&&(!nextCursor||nextCursor===String(beforeId))
    this._shareCursor=hasMore&&!stuck?nextCursor:null
    this.setData({shareOrders:merged,shareLoaded:true,shareHasMore:hasMore&&!stuck})
   }
   this._shareState='ok'
   this._syncBanners()
   this.rebuild()
  }catch(e){
   if(!this._isCurrent(seq,epoch,true)){
    if(!this._hidden&&seq===this._shareSeq&&epoch!==getSessionEpoch())return this.refresh()
    return
   }
   if(e&&(e.authExpired||e.statusCode===401)&&!getAccessToken())return this.refresh()
   this._shareState='failed'
   this.setData({shareLoaded:true})
   this._syncBanners()
   this.rebuild()
  }finally{
   if(seq===this._shareSeq&&!this._hidden)this.setData({shareLoading:false})
  }
 },
 retryShare(){
  if(this.data.shareLoading)return Promise.resolve()
  if(!this._sessionOwnsData())return this.refresh()
  if(!this._token)return this.refresh()
  return this.loadShareOrders(this._shareSeq,this._shareCursor)
 },
 // Formal-only retry: refetch the formal stream without discarding
 // share pages already loaded (mirror of retryShare).
 retryFormal(){
  if(this.data.loading)return Promise.resolve()
  if(!this._sessionOwnsData())return this.refresh()
  if(!this._token)return this.refresh()
  const seq=(this._seq||0)+1;this._seq=seq;this._cursor=null
  this._formalState='loading'
  this.setData({items:[],loaded:false,hasMore:false,loading:true,moreError:''})
  this._syncBanners()
  this.rebuild()
  return this.fetch(seq,null,this._epoch)
 },
 // Write guard: capture the epoch before any modal/API step and re-check
 // after every await. A switch aborts the write (never replayed under
 // the new account) and re-reads the list; rotation proceeds.
 _beginWrite(id){
  if(this.data.shareBusyId!=null)return null
  if(!this._sessionOwnsData()){this.refresh();return null}
  const epoch=getSessionEpoch()
  this._busyToken=(this._busyToken||0)+1
  this.setData({shareBusyId:id})
  return {epoch,token:this._busyToken}
 },
 _writeStillCurrent(write){return !this._hidden&&write.epoch===getSessionEpoch()},
 _endWrite(write){
  if(this._busyToken===write.token&&!this._hidden)this.setData({shareBusyId:null})
 },
 _handleWriteError(err,write,fallback){
  if(this._hidden)return
  if(err&&err.authExpired&&!getAccessToken()
   &&(err.sessionEpoch===undefined||err.sessionEpoch===write.epoch)){
   wx.showModal({title:'登录状态已失效',content:'操作未自动重试。请重新登录后核对订单状态，再决定是否再次操作。',confirmText:'去登录',success:r=>{if(r.confirm)wx.navigateTo({url:'/pages/account/index'})}})
   this.refresh()
   return
  }
  if(!this._writeStillCurrent(write)){this.refresh();return}
  wx.showToast({title:(err&&err.message)||fallback,icon:'none'})
 },
 async confirmPrice(e){
  const id=e.currentTarget.dataset.id,accept=e.currentTarget.dataset.accept==='true'
  const write=this._beginWrite(id);if(!write)return
  try{
   const current=this.data.shareOrders.find(x=>String(x.id)===String(id))
   if(!current||!current.canConfirmPrice)return
   const confirmed=await new Promise(resolve=>wx.showModal({
    title:accept?'确认补差付款':'拒绝改价并取消订单',
    content:accept?[
     current.productName,current.reviewRemark||'',
     '含运费合计 ¥'+current.payableText+'，已付 ¥'+current.paidAmountText,
     '本次补差 ¥'+current.amountDueText
    ].filter(Boolean).join('\n'):'取消后已付金额将原路退回。',
    confirmText:accept?'确认补差':'拒绝改价',success:r=>resolve(r.confirm),fail:()=>resolve(false)
   }))
   if(!confirmed)return
   if(!this._writeStillCurrent(write))return this.refresh()
   const order=shareOrderView(payload(await (accept?confirmSharePrice(id):cancelShareOrder(id))))
   if(!this._writeStillCurrent(write))return this.refresh()
   if(accept){
    if(!order||String(order.id)!==String(id)||order.amountDueText!==current.amountDueText||!order.canPay){
     await this.refresh()
     throw Error('订单已变化，请重新核对')
    }
    const status=await payShareOrder(id,order.amountDueText,order.status)
    if(!this._writeStillCurrent(write))return this.refresh()
    wx.showToast({title:paymentMessage(status),icon:'none'})
   }else wx.showToast({title:'已拒绝改价，已付金额将退回',icon:'success'})
   await this.refresh()
  }catch(err){this._handleWriteError(err,write,'操作失败，请重试')}
  finally{this._endWrite(write)}
 },
 async cancelShare(e){
  const id=e.currentTarget.dataset.id
  const write=this._beginWrite(id);if(!write)return
  try{
   const confirmed=await new Promise(resolve=>wx.showModal({title:'取消分享单',content:'确定取消这张分享单吗？已付金额将原路退回。',success:r=>resolve(!!r.confirm),fail:()=>resolve(false)}))
   if(!confirmed)return
   if(!this._writeStillCurrent(write))return this.refresh()
   payload(await cancelShareOrder(id))
   if(!this._writeStillCurrent(write))return this.refresh()
   wx.showToast({title:'已取消',icon:'success'})
   await this.refresh()
  }catch(err){this._handleWriteError(err,write,'取消失败，请重试')}
  finally{this._endWrite(write)}
 },
 async payShare(e){
  const id=e.currentTarget.dataset.id
  const write=this._beginWrite(id);if(!write)return
  try{
   const order=this.data.shareOrders.find(x=>String(x.id)===String(id))
   if(!order||!order.canPay)return
   const status=await payShareOrder(id,order.amountDueText,order.status)
   if(!this._writeStillCurrent(write))return this.refresh()
   wx.showToast({title:paymentMessage(status),icon:'none'})
   await this.refresh()
  }catch(err){this._handleWriteError(err,write,'请先核实订单状态')}
  finally{this._endWrite(write)}
 },
 loadMore(){
  if(this.data.loading||this.data.shareLoading)return Promise.resolve()
  if(!this._sessionOwnsData())return this.refresh()
  if(!this._token)return this.refresh()
  const jobs=[]
  if(this.data.hasMore&&this._cursor){
   this.setData({loading:true,moreError:''})
   jobs.push(this.fetch(this._seq,this._cursor,this._epoch))
  }
  if(this.data.shareHasMore&&this._shareCursor)jobs.push(this.loadShareOrders(this._shareSeq,this._shareCursor))
  return Promise.all(jobs)
 },
 async fetch(seq,cursor,epoch){
  if(epoch==null)epoch=this._epoch==null?getSessionEpoch():this._epoch
  const category=this.data.filter
  try{
   const result=payload(await listOrders(category,cursor))
   if(!this._isCurrent(seq,epoch,false)){
    if(!this._hidden&&seq===this._seq&&epoch!==getSessionEpoch())return this.refresh()
    return
   }
   if(!result||!Array.isArray(result.items)||typeof result.hasMore!=='boolean'||(result.hasMore&&(!/^\d+$/.test(result.nextCursor||'')||result.nextCursor===cursor)))throw Error('订单分页响应无效')
   this._token=getAccessToken()
   const items=merge(cursor?this.data.items:[],result.items)
   this._cursor=result.hasMore?result.nextCursor:null
   this.setData({items,loaded:true,hasMore:result.hasMore,loginRequired:false})
   this._formalState='ok'
   this._syncBanners()
   this.rebuild()
  }catch(e){
   if(!this._isCurrent(seq,epoch,false)){
    if(!this._hidden&&seq===this._seq&&epoch!==getSessionEpoch())return this.refresh()
    return
   }
   if(e&&(e.authExpired||e.statusCode===401)&&!getAccessToken())return this.refresh()
   // Formal failure keeps any share cards already shown. A paging
   // (cursor) failure only marks moreError; the first-page failure
   // flips the stream state so banners recompute against the share side.
   if(cursor)this.setData({moreError:(e&&e.message)||'加载失败'})
   else{this._formalState='failed';this.setData({loaded:true});this._syncBanners()}
   this.rebuild()
  }finally{
   if(seq===this._seq&&!this._hidden)this.setData({loading:false})
  }
 },
 openShare(e){
  if(!this._sessionOwnsData())return this.refresh()
  const id=e.currentTarget.dataset.id
  if(this.data.shareOrders.some(x=>String(x.id)===String(id)))wx.navigateTo({url:'/pages/share-detail/index?id='+encodeURIComponent(id)})
 },
 openOrder(e){
  if(!this._sessionOwnsData())return this.refresh()
  const no=e.currentTarget.dataset.no
  if(this.data.items.some(x=>x.orderNo===no))wx.navigateTo({url:'/pages/order-detail/index?orderNo='+encodeURIComponent(no)})
 },
 // Converted share card whose formal order is not on the current page:
 // the formal detail is still reachable by order number.
 openFormal(e){
  if(!this._sessionOwnsData())return this.refresh()
  const no=e.currentTarget.dataset.no
  if(no&&this.data.shareOrders.some(x=>x.salesOrderNo===no))wx.navigateTo({url:'/pages/order-detail/index?orderNo='+encodeURIComponent(no)})
 },
 goLogin(){wx.navigateTo({url:'/pages/account/index'})},
 goHome(){wx.reLaunch({url:'/pages/index/index'})}
})
