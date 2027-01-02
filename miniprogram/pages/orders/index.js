const {listOrders,getOrderSummary}=require('../../api/order')
const {listMyShareOrders,confirmSharePrice,cancelShareOrder}=require('../../api/share-order')
const {getAccessToken,getSessionEpoch}=require('../../utils/request')
const {payload}=require('../../utils/catalog')
const {badges,tabs,filter,merge,mergeShares,buildDisplay}=require('../../utils/order-list')
const {shareOrderView}=require('../../utils/share-order')
const {payShareOrder,paymentMessage}=require('../../utils/share-payment')
// Share history pages 20 at a time (requesting one extra row to know
// whether more remain) so entries past the legacy latest-50 cap stay
// reachable (F11).
const SHARE_PAGE_SIZE=20
// V7-022: items/shareOrders are logic-only state -- the WXML binds
// displayItems alone -- so they are retained by direct assignment and
// never sent through setData. At the 900-row retained cap the old
// whole-list setData({items}) + setData({shareOrders}) + repeated
// whole displayItems resends cost ~1.26MB of bridge payload per
// load-more page (measured, synthetic rows); now one page sends the
// rendered displayItems once, and _syncBanners resends nothing when
// neither the display inputs nor the banner state changed.
Page({
 data:{tabs,badgeCounts:{},filter:'ALL',items:[],displayItems:[],loading:false,error:'',moreError:'',loginRequired:false,loaded:false,hasMore:false,shareOrders:[],shareBusyId:null,shareError:'',shareLoading:false,shareLoaded:false,shareHasMore:false,bothFailed:false,showAllLoaded:false,showEmpty:false,showMoreHint:false},
 onLoad(o){this.setData({filter:filter(o?.filter)})},
 onShow(){this._hidden=false;return this.refresh()},
 onHide(){
  this._hidden=true
  this._seq=(this._seq||0)+1;this._shareSeq=(this._shareSeq||0)+1
  // Keep the loaded lists for a same-session return (V7-031): no
  // whole-page loading flash, scroll position survives. refresh()
  // clears synchronously when the session generation has changed, so
  // a previous account's orders are never shown or acted on.
  this._formalInFlight=null;this._shareInFlight=null
  // In-flight write locks (R25/R31) deliberately survive hide/show:
  // clearing shareBusyId here let a second tap after onShow submit the
  // same cancel/confirm/pay again. The lock registry is instance state,
  // released only when the write itself settles.
  this.setData({loading:false,shareLoading:false})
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
  this.data.items=[]
  this.setData({loaded:false,hasMore:false,loading:true})
  this._syncBanners()
  return this.fetch(seq,null,this._epoch)
 },
 refresh(){
  const epoch=getSessionEpoch(),token=getAccessToken()
  const seq=(this._seq||0)+1;this._seq=seq
  const shareSeq=(this._shareSeq||0)+1;this._shareSeq=shareSeq
  const keep=!!token&&this._epoch===epoch&&(this.data.items.length>0||this.data.shareOrders.length>0)
  this._epoch=epoch;this._token=token;this._cursor=null;this._shareCursor=null
  this._formalState=token?'loading':'idle';this._shareState=token?'loading':'idle'
  // Restore the busy marker from a write still in flight under this
  // session (hide/show, pull-down); a previous account's lock never
  // disables the new account's buttons.
  const busy=this._busyLockFor(epoch)
  if(busy)this._busyToken=busy.token
  if(keep){
   this.setData({loading:true,shareLoading:true,error:'',moreError:'',shareError:'',loginRequired:false,shareBusyId:busy?busy.id:null,bothFailed:false})
   this._syncBanners()
  }else{this.data.items=[];this.data.shareOrders=[];this._displayCache=null;this._bannerCache=null;this.setData({displayItems:[],loading:!!token,shareLoading:!!token,error:'',moreError:'',shareError:'',loaded:false,shareLoaded:false,hasMore:false,shareHasMore:false,loginRequired:!token,shareBusyId:busy?busy.id:null,bothFailed:false,showAllLoaded:false,showEmpty:false,showMoreHint:false})}
  this._counts=null
  this._badgeRequest=(this._badgeRequest||0)+1
  this.setData({badgeCounts:{}})
  if(!token)return Promise.resolve()
  this.loadCounts(this._badgeRequest,epoch)
  // One concurrent first read = one round for both streams (R24): the
  // formal row wins a same-round conflict, so a converted WAIT_SHIP
  // card cannot downgrade a formal SHIPPED order from this refresh,
  // whichever response arrives first. No verification re-read is made.
  const round=this._nextStreamRound()
  return Promise.all([this.fetch(seq,null,epoch,round),this.loadShareOrders(shareSeq,undefined,round)])
 },
 async loadCounts(request,epoch){
  try{
   const counts=payload(await getOrderSummary()).counts
   if(this._hidden||request!==this._badgeRequest||epoch!==getSessionEpoch())return
   this._counts=counts
   this.updateBadges()
  }catch(_){ /* Counts are optional; list reads remain independent. */ }
 },
 updateBadges(){
  if(!this._counts)return
  const next=badges(this._counts,this.data.shareOrders,this.data.shareHasMore||this._shareState!=='ok')
  if(JSON.stringify(next)!==JSON.stringify(this.data.badgeCounts))this.setData({badgeCounts:next})
 },
 rebuild(){this._syncBanners()},
 // Read rounds across both streams (R24). Rows are stamped with the
 // round that produced them; buildDisplay and _reconcileShares let the
 // formal row win a same round and a later re-read (higher round) win
 // over the other stream's older round, so a late older response never
 // rolls a newer state back. A single-stream re-read started while the
 // other stream is still in flight joins that in-flight round instead
 // of claiming to be newer: overlapping snapshots have no order, and
 // the formal row stays authoritative for the pair.
 _nextStreamRound(){this._streamRound=(this._streamRound||0)+1;return this._streamRound},
 _roundForReread(share){
  const other=share?this._formalInFlight:this._shareInFlight
  return other?other.round:this._nextStreamRound()
 },
 // Persist a same-round-or-newer formal state into the retained share
 // cards: share
 // history survives category switches while formal items are refetched,
 // so without this a share cached as WAIT_SHIP would reappear under
 // 待发货 after the formal retry already returned SHIPPED.
 _reconcileShares(){
  const formalByNo=new Map((this.data.items||[]).map(x=>[x.orderNo,x]))
  let changed=false
  const shareOrders=(this.data.shareOrders||[]).map(share=>{
   const formal=share.salesOrderNo?formalByNo.get(share.salesOrderNo):null
   if(!formal||!formal.category)return share
   const formalRound=Number(formal.streamRound),shareRound=Number(share.streamRound)
   if(Number.isFinite(formalRound)&&Number.isFinite(shareRound)&&formalRound<shareRound)return share
   const next={...share,formalCategory:formal.category,
    formalOrderStatus:formal.orderStatus||share.formalOrderStatus,
    formalPaymentStatus:formal.paymentStatus||share.formalPaymentStatus,
    formalFulfillmentStatus:formal.fulfillmentStatus||share.formalFulfillmentStatus,
    streamRound:Number.isFinite(formalRound)?formalRound:share.streamRound}
   if(next.formalCategory!==share.formalCategory||next.formalOrderStatus!==share.formalOrderStatus
    ||next.formalPaymentStatus!==share.formalPaymentStatus
    ||next.formalFulfillmentStatus!==share.formalFulfillmentStatus
    ||next.streamRound!==share.streamRound)changed=true
   return next
  })
  if(changed)this.data.shareOrders=shareOrders
 },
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
  this.updateBadges()
  const f=this._formalState||'idle',s=this._shareState||'idle'
  // Display memo (V7-022): merge/mergeShares/_reconcileShares always
  // retain a fresh array when rows change, so reference equality of
  // the two retained lists plus the filter proves the display list
  // is unchanged; rebuilding and resending it whole on every loading
  // transition (refresh-keep, share-start, duplicate rebuild) was
  // the repeated cost. Banner-only changes send banner fields alone.
  const cache=this._displayCache
  let displayItems
  if(cache&&cache.items===this.data.items&&cache.shareOrders===this.data.shareOrders&&cache.filter===this.data.filter)displayItems=cache.displayItems
  else{
   displayItems=buildDisplay(this.data.items,this.data.shareOrders,this.data.filter)
   this._displayCache={items:this.data.items,shareOrders:this.data.shareOrders,filter:this.data.filter,displayItems}
  }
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
  const banner={error,shareError,bothFailed,
   showAllLoaded:settled&&!paging&&displayItems.length>0,
   showEmpty:settled&&!paging&&!displayItems.length,
   showMoreHint:settled&&paging&&!displayItems.length}
  const prev=this._bannerCache
  const displayChanged=!prev||prev.displayItems!==displayItems
  const bannerChanged=!prev||Object.keys(banner).some(k=>prev[k]!==banner[k])
  if(!displayChanged&&!bannerChanged)return
  this._bannerCache={...banner,displayItems}
  this.setData(displayChanged?{displayItems,...banner}:banner)
 },
 // Share stream: failure keeps the formal list (and any share pages
 // already loaded), marks the partial failure and can retry alone with
 // the same cursor (F09). loadShareOrders(seq) loads the first page;
 // the cursor form pages deeper into the history (F11).
 async loadShareOrders(seq,cursor,round){
  if(seq==null)seq=this._shareSeq
  const epoch=this._epoch==null?getSessionEpoch():this._epoch
  this._epoch=epoch
  if(round==null)round=this._roundForReread(true)
  const inFlight={round};this._shareInFlight=inFlight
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
    this.data.shareOrders=mergeShares(beforeId?this.data.shareOrders:[],rows.map(r=>{const v=shareOrderView(r);return v?{...v,streamRound:round}:null}).filter(Boolean))
    this.setData({shareLoaded:true,shareHasMore:false})
   }else{
    const hasMore=rows.length>SHARE_PAGE_SIZE
    const pageRows=hasMore?rows.slice(0,SHARE_PAGE_SIZE):rows
    const nextCursor=pageRows.length?String(pageRows[pageRows.length-1].id):null
    const merged=mergeShares(beforeId?this.data.shareOrders:[],pageRows.map(r=>{const v=shareOrderView(r);return v?{...v,streamRound:round}:null}).filter(Boolean))
    // A cursor that does not advance would page forever; stop instead.
    const stuck=hasMore&&(!nextCursor||nextCursor===String(beforeId))
    this._shareCursor=hasMore&&!stuck?nextCursor:null
    this.data.shareOrders=merged
    this.setData({shareLoaded:true,shareHasMore:hasMore&&!stuck})
   }
   this._reconcileShares()
   this._shareState='ok'
   this._syncBanners()
  }catch(e){
   if(!this._isCurrent(seq,epoch,true)){
    if(!this._hidden&&seq===this._shareSeq&&epoch!==getSessionEpoch())return this.refresh()
    return
   }
   if(e&&(e.authExpired||e.statusCode===401)&&!getAccessToken())return this.refresh()
   this._shareState='failed'
   this.setData({shareLoaded:true})
   this._syncBanners()
  }finally{
   if(this._shareInFlight===inFlight)this._shareInFlight=null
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
  this.data.items=[]
  this.setData({loaded:false,hasMore:false,loading:true,moreError:''})
  this._syncBanners()
  return this.fetch(seq,null,this._epoch)
 },
 // Write guard (R25/R31): locks live in an instance registry keyed by
 // session epoch + order id, not in page data, so onHide/onShow (which
 // clear and reload the lists) cannot drop a lock while its request is
 // still in flight -- a second tap on cancel / confirm-price / pay after
 // returning is refused and the API is called exactly once. Any action
 // on the same order under the same session is mutually exclusive (the
 // busy marker also serialises other orders in this session, matching
 // the disabled buttons); a previous account's lock does not block the
 // new account, and its late completion neither writes back nor
 // releases the new account's lock. The lock is released only when the
 // write settles -- success, failure, or the user cancelling the modal
 // -- including while hidden, after which onShow re-reads the state.
 // Writes are never auto-replayed.
 _writeLocks(){if(!this._locks)this._locks=new Map();return this._locks},
 _busyLockFor(epoch){
  for(const lock of this._writeLocks().values())if(lock.epoch===epoch)return lock
  return null
 },
 _beginWrite(id,action){
  if(this._hidden)return null
  const epoch=getSessionEpoch()
  if(this._busyLockFor(epoch))return null
  if(!this._sessionOwnsData()){this.refresh();return null}
  this._busyToken=(this._busyToken||0)+1
  const write={epoch,id,action,token:this._busyToken}
  this._writeLocks().set(epoch+'|'+String(id),write)
  this.setData({shareBusyId:id})
  return write
 },
 _writeStillCurrent(write){return !this._hidden&&write.epoch===getSessionEpoch()},
 // A write that settles after an account switch must not toast, refresh
 // over, or unlock the new session. Re-read only when visible and no
 // new-session write is in flight (that write re-reads on completion).
 _staleWriteReturn(write){
  if(this._hidden)return Promise.resolve()
  if(this._busyLockFor(getSessionEpoch()))return Promise.resolve()
  return this.refresh()
 },
 _endWrite(write){
  const locks=this._writeLocks(),key=write.epoch+'|'+String(write.id)
  if(locks.get(key)===write)locks.delete(key)
  if(this._busyToken===write.token)this.setData({shareBusyId:null})
 },
 _handleWriteError(err,write,fallback){
  if(this._hidden)return
  if(err&&err.authExpired&&!getAccessToken()
   &&(err.sessionEpoch===undefined||err.sessionEpoch===write.epoch)){
   wx.showModal({title:'登录状态已失效',content:'操作未自动重试。请重新登录后核对订单状态，再决定是否再次操作。',confirmText:'去登录',success:r=>{if(r.confirm)wx.navigateTo({url:'/pages/account/index'})}})
   this.refresh()
   return
  }
  if(write.epoch!==getSessionEpoch()){this._staleWriteReturn(write);return}
  wx.showToast({title:(err&&err.message)||fallback,icon:'none'})
 },
 async confirmPrice(e){
  const id=e.currentTarget.dataset.id,accept=e.currentTarget.dataset.accept==='true'
  const write=this._beginWrite(id,accept?'confirm-price':'reject-price');if(!write)return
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
   if(!this._writeStillCurrent(write))return this._staleWriteReturn(write)
   const order=shareOrderView(payload(await (accept?confirmSharePrice(id):cancelShareOrder(id))))
   if(!this._writeStillCurrent(write))return this._staleWriteReturn(write)
   if(accept){
    if(!order||String(order.id)!==String(id)||order.amountDueText!==current.amountDueText||!order.canPay){
     await this.refresh()
     throw Error('订单已变化，请重新核对')
    }
    const status=await payShareOrder(id,order.amountDueText,order.status,()=>this._writeLocks().get(write.epoch+'|'+String(id))===write)
    if(!this._writeStillCurrent(write))return this._staleWriteReturn(write)
    wx.showToast({title:paymentMessage(status),icon:'none'})
   }else wx.showToast({title:'已拒绝改价，已付金额将退回',icon:'success'})
   await this.refresh()
  }catch(err){this._handleWriteError(err,write,'操作失败，请重试')}
  finally{this._endWrite(write)}
 },
 async cancelShare(e){
  const id=e.currentTarget.dataset.id
  const write=this._beginWrite(id,'cancel');if(!write)return
  try{
   const confirmed=await new Promise(resolve=>wx.showModal({title:'取消分享单',content:'确定取消这张分享单吗？已付金额将原路退回。',success:r=>resolve(!!r.confirm),fail:()=>resolve(false)}))
   if(!confirmed)return
   if(!this._writeStillCurrent(write))return this._staleWriteReturn(write)
   payload(await cancelShareOrder(id))
   if(!this._writeStillCurrent(write))return this._staleWriteReturn(write)
   wx.showToast({title:'已取消',icon:'success'})
   await this.refresh()
  }catch(err){this._handleWriteError(err,write,'取消失败，请重试')}
  finally{this._endWrite(write)}
 },
 async payShare(e){
  const id=e.currentTarget.dataset.id
  const write=this._beginWrite(id,'pay');if(!write)return
  try{
   const order=this.data.shareOrders.find(x=>String(x.id)===String(id))
   if(!order||!order.canPay||order.formalCategory==='REVIEW'||this.data.displayItems.some(x=>x.kind==='SHARE'&&String(x.id)===String(id)&&x.category==='REVIEW'))return
   const status=await payShareOrder(id,order.amountDueText,order.status,()=>this._writeLocks().get(write.epoch+'|'+String(id))===write)
   if(!this._writeStillCurrent(write))return this._staleWriteReturn(write)
   wx.showToast({title:paymentMessage(status),icon:'none'})
   await this.refresh()
  }catch(err){this._handleWriteError(err,write,'请先核实订单状态')}
  finally{this._endWrite(write)}
 },
 loadMore(){
  if(this.data.loading||this.data.shareLoading)return Promise.resolve()
  // Retained-list cap (V7-022): beyond this, whole-list setData and
  // rendering degrade low-end devices; filtering narrows the list.
  if(this.data.items.length+this.data.shareOrders.length>=900){
   this.setData({moreError:'已加载较多订单，可切换分类或下拉刷新查看最新订单'})
   return Promise.resolve()
  }
  if(!this._sessionOwnsData())return this.refresh()
  if(!this._token)return this.refresh()
  const jobs=[]
  // Concurrent paging is one round too: a formal page row wins over a
  // converted card from the same paging round, while either stream's
  // paging row still wins over the other stream's older first page.
  const round=this._nextStreamRound()
  if(this.data.hasMore&&this._cursor){
   this.setData({loading:true,moreError:''})
   jobs.push(this.fetch(this._seq,this._cursor,this._epoch,round))
  }
  if(this.data.shareHasMore&&this._shareCursor)jobs.push(this.loadShareOrders(this._shareSeq,this._shareCursor,round))
  return Promise.all(jobs)
 },
 async fetch(seq,cursor,epoch,round){
  if(epoch==null)epoch=this._epoch==null?getSessionEpoch():this._epoch
  const category=this.data.filter
  if(round==null)round=this._roundForReread(false)
  const inFlight={round};this._formalInFlight=inFlight
  try{
   const result=payload(await listOrders(category,cursor))
   if(!this._isCurrent(seq,epoch,false)){
    if(!this._hidden&&seq===this._seq&&epoch!==getSessionEpoch())return this.refresh()
    return
   }
   if(!result||!Array.isArray(result.items)||typeof result.hasMore!=='boolean'||(result.hasMore&&(!/^\d+$/.test(result.nextCursor||'')||result.nextCursor===cursor)))throw Error('订单分页响应无效')
   this._token=getAccessToken()
   const items=merge(cursor?this.data.items:[],result.items.map(x=>({...x,streamRound:round})))
   this._cursor=result.hasMore?result.nextCursor:null
   this.data.items=items
   this.setData({loaded:true,hasMore:result.hasMore,loginRequired:false})
   this._reconcileShares()
   this._formalState='ok'
   this._syncBanners()
  }catch(e){
   if(!this._isCurrent(seq,epoch,false)){
    if(!this._hidden&&seq===this._seq&&epoch!==getSessionEpoch())return this.refresh()
    return
   }
   if(e&&(e.authExpired||e.statusCode===401)&&!getAccessToken())return this.refresh()
   // Formal failure keeps any share cards already shown. A paging
   // (cursor) failure only marks moreError; the first-page failure
   // flips the stream state so banners recompute against the share side.
   // No trailing rebuild(): the first-page branch already synced the
   // banners, and a paging failure changes neither rows nor stream
   // state, so a second whole-list rebuild/resend bought nothing
   // (V7-022; _syncBanners memo also guards the other callers).
   if(cursor)this.setData({moreError:(e&&e.message)||'加载失败'})
   else{this._formalState='failed';this.setData({loaded:true});this._syncBanners()}
  }finally{
   if(this._formalInFlight===inFlight)this._formalInFlight=null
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
