const {getProduct,getSku}=require('../../api/product')
const {quotePrices}=require('../../api/pricing')
const {addCartItem,prepareBuyNow}=require('../../api/cart')
const {getAccessToken,getSessionEpoch}=require('../../utils/request')
const {payload}=require('../../utils/catalog')
const {requestKey}=require('../../utils/cart-safety')
const {recordShareEvent}=require('../../api/share')
const {getCart}=require('../../api/cart')
const {createTrackingId,isTrackingId,buildShareQuery}=require('../../utils/share-tracking')
const {norm,stock,hasStock,selection,initial,gallery,extra,quoteMatches,money}=require('../../utils/product-selection')
const {stockLabel}=require('../../utils/stock-level')
const {currentMotionLevel,shouldAnimate,flyGeometry,priceFrames,moneyText}=require('../../utils/motion')
const labels={PRODUCT_BASE:'商品统一价',SKU_BASE:'规格价',CUSTOMER_SPECIAL:'客户专属价',LIVESTREAM_ACTIVITY:'直播活动价',CUSTOMER_AND_LIVESTREAM:'客户专属价 / 直播活动价'}
Page({
 data:{loading:true,error:'',product:null,productId:'',skus:[],gallery:[],galleryIndex:0,failedImages:{},colorOptions:[],sizeOptions:[],candidates:[],showColors:false,showSizes:false,selectedColor:'',selectedSize:'',selectedSku:null,extraSpecs:[],quantity:1,livestreamActivityId:'',priceLoading:false,pricePreview:null,priceQuote:null,priceError:'',activityNotice:'',stockError:'',stockLevel:'UNKNOWN',stockLabel:'库存待确认',quantityAvailable:null,canBuy:false,cartSubmitting:false,buySubmitting:false,skeletonStatic:false,displayUnitPrice:'',displayLineAmount:'',cartBadge:0,badgeBounce:false,fly:null},
 onLoad(o){
  this._motionLevel=currentMotionLevel();this.setData({skeletonStatic:!shouldAnimate(this._motionLevel,'skeleton')})
  if(!o.id){this.setData({loading:false,error:'缺少商品编号'});return}
  const a=Number(o.livestreamActivityId)
  const activityId=Number.isSafeInteger(a)&&a>0?String(a):''
  this._requestedSkuId=o.skuId?String(o.skuId):''
  const source=o.shareSource==='LIVESTREAM'&&activityId?'LIVESTREAM':'PRODUCT_DETAIL'
  const channel=['FRIEND','TIMELINE','LIVE_ROOM'].includes(o.shareChannel)?o.shareChannel:'FRIEND'
  this._shareContext={shareId:isTrackingId(o.shareId)?o.shareId:'',shareSource:source,shareChannel:channel,activityId}
  this.setData({productId:o.id,livestreamActivityId:activityId})
  return this.loadProduct(o.id)
 },
 onShow(){this._hidden=false;this.refreshCartBadge();if(this.data.selectedSku&&!this.data.loading&&!this.data.cartSubmitting)this.loadPriceQuote(this.data.selectedSku.id,this.data.quantity)},
 // Cart badge reflects the existing cart on entry (V7-041); a failed
 // read keeps the last known count instead of flashing zero.
 async refreshCartBadge(){
  if(!getAccessToken()){this.setData({cartBadge:0});return}
  const epoch=getSessionEpoch()
  try{const cart=payload(await getCart());if(!this._hidden&&epoch===getSessionEpoch())this.setData({cartBadge:Number(cart.totalQuantity)||0})}catch(_){}
 },
 onHide(){this._hidden=true;this._quoteSeq=(this._quoteSeq||0)+1;this._writeSeq=(this._writeSeq||0)+1;this.clearMotionTimers();this.setData({canBuy:false,priceQuote:null,pricePreview:null,priceLoading:false,fly:null,badgeBounce:false})},
 onUnload(){this._hidden=true;this._detailSeq=(this._detailSeq||0)+1;this._quoteSeq=(this._quoteSeq||0)+1;this._writeSeq=(this._writeSeq||0)+1;this.clearMotionTimers()},
 async loadProduct(id){
  const seq=(this._detailSeq||0)+1;this._detailSeq=seq;this._quoteSeq=(this._quoteSeq||0)+1
  this.setData({loading:true,error:'',product:null,selectedSku:null,canBuy:false,priceQuote:null,pricePreview:null,priceLoading:false})
  try{
   const product=payload(await getProduct(id))
   if(seq!==this._detailSeq)return
   if(String(product.id)!==String(id))throw Error('商品响应不匹配')
   const skus=Array.isArray(product.skus)?product.skus:[]
   const requested=this._requestedSkuId?skus.find(s=>String(s.id)===this._requestedSkuId):null
   if(this._requestedSkuId&&!requested)throw Error('该规格已停用或不属于此商品，请返回重新搜索编号')
   this.setData({product,skus,loading:false,failedImages:{}})
   this.trackSharedOpen(product,requested)
   await this.applySelection(initial(skus,requested),1)
  }catch(e){if(seq===this._detailSeq)this.setData({loading:false,error:e.message||'商品详情读取失败',selectedSku:null,canBuy:false})}
 },
 applySelection(s,quantity=1){
  const sku=s.selectedSku
  const level=stock(sku)
  // Quantity is only bounded by 1..999 here; the display tier is not a
  // purchase limit and the server validates the picked quantity.
  quantity=Math.max(1,Math.min(999,Number(quantity)||1))
  this.setData({...s,extraSpecs:extra(sku&&sku.specificationJson),gallery:gallery(this.data.product,sku),galleryIndex:0,failedImages:{},quantity,stockLevel:level,stockLabel:stockLabel(level),quantityAvailable:null,canBuy:false,priceQuote:null,priceError:'',stockError:''})
  return this.loadPriceQuote(sku&&sku.id,quantity)
 },
 selectColor(e){
  if(this.data.cartSubmitting)return
  const color=e.currentTarget.dataset.value
  const rows=this.data.skus.filter(s=>norm(s.colorName)===color)
  if(!rows.length)return
  const size=rows.some(s=>norm(s.sizeName)===this.data.selectedSize)?this.data.selectedSize:norm((rows.find(hasStock)||rows[0]).sizeName)
  const preferred=this.data.selectedSku&&this.data.selectedColor===color&&this.data.selectedSize===size?this.data.selectedSku.id:null
  return this.applySelection(selection(this.data.skus,color,size,preferred),this.data.quantity)
 },
 selectSize(e){
  if(this.data.cartSubmitting)return
  const size=e.currentTarget.dataset.value
  if(!this.data.skus.some(s=>norm(s.colorName)===this.data.selectedColor&&norm(s.sizeName)===size))return
  const preferred=this.data.selectedSku&&this.data.selectedSize===size?this.data.selectedSku.id:null
  return this.applySelection(selection(this.data.skus,this.data.selectedColor,size,preferred),this.data.quantity)
 },
 selectSku(e){
  if(this.data.cartSubmitting)return
  const sku=this.data.skus.find(s=>String(s.id)===String(e.currentTarget.dataset.id))
  if(sku)return this.applySelection(selection(this.data.skus,norm(sku.colorName),norm(sku.sizeName),sku.id),this.data.quantity)
 },
 changeQuantity(e){
  if(this.data.cartSubmitting||!this.data.selectedSku)return
  const delta=Number(e.currentTarget.dataset.delta)
  if(delta!==1&&delta!==-1)return
  const quantity=Math.max(1,Math.min(999,this.data.quantity+delta))
  if(quantity===this.data.quantity)return
  const {selectedSku,priceQuote,pricePreview}=this.data
  const epoch=getSessionEpoch()
  const unit=this._quoteEpoch===epoch&&priceQuote?priceQuote.unitPriceText:
   pricePreview&&pricePreview.epoch===epoch&&pricePreview.skuId===selectedSku.id?pricePreview.unit:null
  // Display only. The server may apply a different price for this quantity.
  const preview=unit?{epoch,skuId:selectedSku.id,unit,amount:(Math.round(Number(unit)*100)*quantity/100).toFixed(2)}:null
  return this.loadPriceQuote(selectedSku.id,quantity,preview)
 },
 async loadPriceQuote(skuId,quantity,pricePreview=null){
  const seq=(this._quoteSeq||0)+1;this._quoteSeq=seq
  this._quoteToken=null;this._quoteEpoch=null
  clearInterval(this._priceTimer)
  if(pricePreview)this._shownUnit=null
  this.setData({quantity,pricePreview,displayUnitPrice:'',displayLineAmount:'',priceLoading:!!skuId,priceQuote:null,priceError:'',stockError:'',canBuy:false})
  if(!skuId||this._hidden){const level=skuId?stock(this.data.selectedSku):'UNKNOWN';this.setData({stockLevel:level,stockLabel:stockLabel(level),quantityAvailable:null,priceLoading:false});return}
  const epoch=getSessionEpoch(),productId=this.data.product.id,activity=this.data.livestreamActivityId
  const item={skuId:Number(skuId),quantity}
  if(activity)item.livestreamActivityId=Number(activity)
  try{
   let [q,s]=await Promise.allSettled([quotePrices([item]),getSku(skuId,quantity)])
   let quoteActivity=activity
   let activityFallbackNotice=''
   if(q.status==='rejected'&&activity&&q.reason&&q.reason.code==='LIVESTREAM_ACTIVITY_NOT_FOUND'){
    quoteActivity=''
    q=await Promise.resolve(quotePrices([{skuId:Number(skuId),quantity}]))
      .then(value=>({status:'fulfilled',value}),reason=>({status:'rejected',reason}))
    activityFallbackNotice='分享的直播活动链接已失效，已自动切换为当前商品及客户价格'
    if(seq===this._quoteSeq&&!this._hidden&&epoch===getSessionEpoch())this.setData({livestreamActivityId:'',activityNotice:activityFallbackNotice})
   }
   if(seq!==this._quoteSeq||this._hidden)return
   if(epoch!==getSessionEpoch()){this.setData({priceError:'登录状态已变化，请刷新报价',stockLevel:'UNKNOWN',stockLabel:stockLabel('UNKNOWN'),quantityAvailable:null,priceQuote:null,canBuy:false});return}
   let quantityAvailable=null
   try{
    if(s.status!=='fulfilled')throw s.reason
    const current=payload(s.value)
    if(String(current.id)!==String(skuId)||String(current.productId)!==String(productId))throw Error('规格响应不匹配')
    const level=stock(current)
    if(level==='UNKNOWN'||typeof current.quantityAvailable!=='boolean')throw Error('库存信息暂不可用，请重试')
    quantityAvailable=current.quantityAvailable
    const skus=this.data.skus.map(x=>String(x.id)===String(skuId)?{...x,stockLevel:level}:x)
    this.setData({...selection(skus,this.data.selectedColor,this.data.selectedSize,skuId),skus,stockLevel:level,stockLabel:stockLabel(level),quantityAvailable})
   }catch(e){this.setData({stockLevel:'UNKNOWN',stockLabel:stockLabel('UNKNOWN'),quantityAvailable:null,stockError:(e.message||'库存查询失败')+'，请重试'})}
   let line
   try{
    if(q.status!=='fulfilled')throw q.reason
    const data=payload(q.value);line=Array.isArray(data.items)?data.items[0]:null
    if(!quoteMatches(line,productId,skuId,quantity,quoteActivity))throw Error('报价与当前规格不匹配，请刷新')
    if(line.priceAvailable!==true||!money(line.unitPrice)||!money(line.lineAmount))throw Error('该规格暂未配置有效价格')
    this._quoteToken=getAccessToken();this._quoteEpoch=epoch
    const liveHit=line.livestreamPriceHit!=null?line.livestreamPriceHit:line.livestreamPrice!=null
    const activityNotice=activityFallbackNotice||(activity&&quoteActivity===activity&&!liveHit
      ?'直播活动尚未开始、已结束或当前规格未配置活动价，已按现行客户/商品价格报价'
      :activity&&liveHit?'直播活动价已命中；如同时命中客户专属价，系统按规则取较低价':'')
    this.setData({priceLoading:false,pricePreview:null,priceQuote:{...line,unitPriceText:Number(line.unitPrice).toFixed(2),lineAmountText:Number(line.lineAmount).toFixed(2),priceSourceLabel:labels[line.priceSource]||'实时价格'},activityNotice,canBuy:quantityAvailable===true});this.animatePrices(Number(line.unitPrice),Number(line.lineAmount))
   }catch(e){this.setData({priceQuote:null,priceError:e.message||'报价失败，请刷新',canBuy:false})}
  }finally{if(seq===this._quoteSeq)this.setData({priceLoading:false,pricePreview:null})}
 },
 refreshQuote(){if(!this.data.cartSubmitting&&this.data.selectedSku)return this.loadPriceQuote(this.data.selectedSku.id,this.data.quantity)},
 changeGallery(e){this.setData({galleryIndex:e.detail.current})},
 imageError(e){const index=String(e.currentTarget.dataset.index);const url=e.currentTarget.dataset.url;if(this.data.gallery[Number(index)]===url)this.setData({failedImages:{...this.data.failedImages,[index]:true}})},
 previewImage(e){const url=e.currentTarget.dataset.url;const urls=this.data.gallery.filter((_,i)=>!this.data.failedImages[String(i)]);if(url&&urls.includes(url))wx.previewImage({current:url,urls})},
 copyCode(e){const value=e.currentTarget.dataset.code;if(value)wx.setClipboardData({data:String(value)})},
 trackSharedOpen(product,sku){
  const context=this._shareContext
  if(!context||!context.shareId||this._openTracked)return
  this._openTracked=true
  void recordShareEvent({eventId:createTrackingId(),shareId:context.shareId,eventType:'PRODUCT_OPEN',
   shareSource:context.shareSource,shareChannel:context.shareChannel,productId:Number(product.id),
   skuId:sku?Number(sku.id):null,livestreamActivityId:context.activityId?Number(context.activityId):null}).catch(()=>{})
 },
 createShare(channel){
  const product=this.data.product
  if(!product)return null
  const activityId=this.data.livestreamActivityId||''
  const shareSource=activityId?'LIVESTREAM':'PRODUCT_DETAIL'
  const shareId=createTrackingId()
  const skuId=this.data.selectedSku?Number(this.data.selectedSku.id):null
  const query=buildShareQuery({productId:product.id,skuId,livestreamActivityId:activityId,shareId,shareSource,shareChannel:channel})
  void recordShareEvent({eventId:createTrackingId(),shareId,eventType:'SHARE_INITIATED',shareSource,shareChannel:channel,
   productId:Number(product.id),skuId,livestreamActivityId:activityId?Number(activityId):null}).catch(()=>{})
  const title=((shareSource==='LIVESTREAM'?'直播活动 · ':'')+product.productName+(product.styleCode?'（'+product.styleCode+'）':'')).slice(0,32)
  return {query,title,imageUrl:(this.data.selectedSku&&this.data.selectedSku.imageUrl)||product.coverImage||''}
 },
 onShareAppMessage(){
  const share=this.createShare('FRIEND')
  return share?{title:share.title,path:'pages/product/index?'+share.query,imageUrl:share.imageUrl}:{title:'商品分享',path:'pages/index/index'}
 },
 onShareTimeline(){
  const share=this.createShare('TIMELINE')
  return share?{title:share.title,query:share.query,imageUrl:share.imageUrl}:{title:'商品分享',query:''}
 },
 goCart(){if(!this.data.cartSubmitting)wx.navigateTo({url:'/pages/cart/index'})},
 retry(){if(this.data.productId)this.loadProduct(this.data.productId);else wx.navigateBack({fail:()=>wx.reLaunch({url:'/pages/index/index'})})},
 async submit(buyNow){
  if(this.data.cartSubmitting||this._flying)return
  const sku=this.data.selectedSku
  if(!sku){wx.showToast({title:'请选择具体规格',icon:'none'});return}
  if(!getAccessToken()){
   wx.showModal({title:'请先微信登录',content:'登录后使用购物车和客户专属价格。',confirmText:'去登录',success:r=>{if(r.confirm)wx.navigateTo({url:'/pages/account/index'})}});return
  }
  if(!this.data.canBuy||this.data.priceLoading||this._quoteEpoch==null||this._quoteEpoch!==getSessionEpoch()||!quoteMatches(this.data.priceQuote,this.data.product.id,sku.id,this.data.quantity,this.data.livestreamActivityId)){
   wx.showToast({title:'请刷新价格及库存',icon:'none'});this.refreshQuote();return
  }
  const quantity=this.data.quantity,activity=this.data.livestreamActivityId||null
  const epoch=getSessionEpoch(),scope=JSON.stringify([String(sku.id),quantity,activity])
  this._quoteToken=getAccessToken()
  // A pending key belongs to the session that created it. After an account
  // switch it must neither block nor be reused by the new account; within
  // the same session an unknown result still blocks a different scope.
  if(this._pendingAdd&&this._pendingAdd.epoch!==epoch)this._pendingAdd=null
  if(this._pendingAdd&&(buyNow||this._pendingAdd.scope!==scope)){
   wx.showModal({title:'请先核实上一笔加购',content:'上一次加购结果尚未确认，请进入购物车核实后再进行新操作。',confirmText:'去购物车',success:r=>{if(r.confirm){this._pendingAdd=null;this.goCart()}}});return
  }
  if(!buyNow&&!this._pendingAdd)this._pendingAdd={epoch,scope,key:requestKey()}
  const writeSeq=(this._writeSeq||0)+1;this._writeSeq=writeSeq;this._activeWriteSeq=writeSeq
  this.setData({cartSubmitting:true,buySubmitting:!!buyNow})
  try{
   const cart=payload(await (buyNow?prepareBuyNow(sku.id,quantity,activity):addCartItem(sku.id,quantity,activity,this._pendingAdd.key)))
   if(!buyNow)this._pendingAdd=null
   if(this._hidden||epoch!==getSessionEpoch())return
   if(buyNow){
    const selected=Array.isArray(cart.items)?cart.items.filter(x=>x.selected):[]
    if(selected.length!==1||String(selected[0].skuId)!==String(sku.id)||Number(selected[0].quantity)!==quantity||String(selected[0].livestreamActivityId??'')!==String(activity??''))throw Error('结算商品发生变化，请到购物车核实')
    wx.navigateTo({url:'/pages/checkout/index'})
   }else this.afterAddToCart(cart)
  }catch(e){
   if(!buyNow&&e.statusCode>=400&&e.statusCode<500)this._pendingAdd=null
   if(this._hidden)return
   if(epoch!==getSessionEpoch()){
    if(e&&e.authExpired&&!getAccessToken())wx.showModal({title:'登录已过期',content:'登录状态已失效，本次操作未自动重试。请重新登录后核对购物车，再决定是否再次操作。',confirmText:'去登录',success:r=>{if(r.confirm)wx.navigateTo({url:'/pages/account/index'})}})
    return
   }
   if(e.statusCode===401)wx.showModal({title:'登录已过期',content:'登录状态已过期，本次操作未执行。请重新登录后再加入购物车。',confirmText:'去登录',success:r=>{if(r.confirm)wx.navigateTo({url:'/pages/account/index'})}})
   else if(e.code==='BUY_NOW_CART_QUANTITY_CONFLICT')wx.showModal({title:'购物车已有该规格',content:'已有数量与本次不同，请在购物车确认数量后结算。',confirmText:'去购物车',success:r=>{if(r.confirm)this.goCart()}})
   else wx.showModal({title:'未能确认操作结果',content:(e.message||'操作失败')+'。可检查购物车；本页同规格同数量重试会复用请求编号。',showCancel:false})
  }finally{
   if(writeSeq===this._activeWriteSeq)this.setData({cartSubmitting:false,buySubmitting:false})
   if(!this._hidden&&!buyNow&&epoch===getSessionEpoch())this.refreshQuote()
  }
 },
 clearMotionTimers(){(this._motionTimers||[]).forEach(t=>clearTimeout(t));this._motionTimers=[];clearInterval(this._priceTimer);this._flying=false},
 later(fn,ms){const t=setTimeout(fn,ms);(this._motionTimers=this._motionTimers||[]).push(t);return t},
 animatePrices(unit,line){
  clearInterval(this._priceTimer)
  const prevUnit=this._shownUnit,prevLine=this._shownLine
  this._shownUnit=unit;this._shownLine=line
  // 首次报价直接显示，不从 0 滚（避免误导）；减少动态/低端机直接到位
  if(!shouldAnimate(this._motionLevel,'price')||prevUnit==null||(Math.abs(unit-prevUnit)<0.01&&Math.abs(line-prevLine)<0.01)){
   this.setData({displayUnitPrice:moneyText(unit),displayLineAmount:moneyText(line)});return
  }
  const unitFrames=priceFrames(prevUnit,unit,18),lineFrames=priceFrames(prevLine,line,18)
  let i=0
  this._priceTimer=setInterval(()=>{
   if(this._hidden){clearInterval(this._priceTimer);return}
   const u=unitFrames[Math.min(i,unitFrames.length-1)],l=lineFrames[Math.min(i,lineFrames.length-1)]
   this.setData({displayUnitPrice:moneyText(u),displayLineAmount:moneyText(l)})
   i++;if(i>=Math.max(unitFrames.length,lineFrames.length))clearInterval(this._priceTimer)
  },20)
 },
 afterAddToCart(cart){
  const count=Number(cart&&cart.totalQuantity)||0
  const done=()=>{
   this._flying=false
   if(this._hidden)return
   this.setData({fly:null,cartBadge:count,badgeBounce:shouldAnimate(this._motionLevel,'elastic')})
   wx.showToast({title:'已加入购物车',icon:'success'})
   if(this.data.badgeBounce)this.later(()=>this.setData({badgeBounce:false}),460)
  }
  if(!shouldAnimate(this._motionLevel,'fly')||!wx.createSelectorQuery){done();return}
  const img=this.data.gallery[this.data.galleryIndex]||(this.data.product&&this.data.product.coverImage)||''
  wx.createSelectorQuery().select('.gallery-wrap').boundingClientRect().select('.go-cart').boundingClientRect().exec(res=>{
   const g=flyGeometry(res&&res[0],res&&res[1])
   if(!g.valid||this._hidden){done();return}
   this._flying=true
   const base='left:'+g.startX+'px;top:'+g.startY+'px;width:'+g.size+'px;height:'+g.size+'px;'
   this.setData({fly:{img,styleX:base,styleY:''}},()=>{
    this.later(()=>{
     // 外层横移匀速、内层纵移先上抛后落下，合成抛物线轨迹并缩小
     const midY=Math.round(g.dy*0.45-56),midMs=Math.round(g.duration*0.45)
     this.setData({fly:{img,
       styleX:base+'transition:transform '+g.duration+'ms linear;transform:translateX('+Math.round(g.dx)+'px);',
       styleY:'transition:transform '+midMs+'ms ease-out;transform:translateY('+midY+'px) scale(.55);'}})
     this.later(()=>{
      const f=this.data.fly;if(!f)return
      this.setData({fly:{...f,styleY:'transition:transform '+(g.duration-midMs)+'ms ease-in;transform:translateY('+Math.round(g.dy)+'px) scale('+g.endScale+');'}})
     },midMs)
     this.later(done,g.duration+30)
    },30)
   })
  })
 },
 addToCart(){return this.submit(false)},
 buyNow(){return this.submit(true)}
})
