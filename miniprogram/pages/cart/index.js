const api=require('../../api/cart')
const {getProduct}=require('../../api/product')
const {getAccessToken,getSessionEpoch}=require('../../utils/request')
const {payload,productUrl}=require('../../utils/catalog')
const {decorateCart}=require('../../utils/cart-safety')
const {selection,norm}=require('../../utils/product-selection')
const {currentMotionLevel,shouldAnimate,priceFrames,moneyText}=require('../../utils/motion')
Page({
 data:{loading:true,mutating:false,error:'',loginRequired:false,cart:null,allSelected:false,editing:false,editLoading:false,editError:'',editItem:null,editSkus:[],editSelection:null,removeActivity:false,displayAmount:'',refreshing:false,cartStale:false},
 onLoad(){this._motionLevel=currentMotionLevel()},
 onShow(){this._hidden=false;this.loadCart()},
 onHide(){this._hidden=true;this._seq=(this._seq||0)+1;this._editSeq=(this._editSeq||0)+1;this._writeSeq=(this._writeSeq||0)+1;clearInterval(this._priceTimer);this.setData({editLoading:false})},
 onUnload(){this.onHide()},
 onPullDownRefresh(){this.setData({refreshing:true});this.loadCart().finally(()=>{this.setData({refreshing:false});wx.stopPullDownRefresh()})},
 find(id){return this.data.cart?.items.find(x=>String(x.itemId)===String(id))},
 async loadCart(){
  if(this.data.mutating)return
  const seq=(this._seq||0)+1;this._seq=seq;const token=getAccessToken(),epoch=getSessionEpoch()
  if(!token){this._cartToken=null;this._cartEpoch=null;this.setData({loading:false,loginRequired:true,cart:null,cartStale:false,error:'',editing:false});return}
  if(this._cartEpoch!==epoch)this.setData({cart:null,cartStale:false,editing:false,editItem:null,editSelection:null})
  this.setData({loading:!this.data.cart,error:'',loginRequired:false})
  try{const r=await api.getCart();if(seq!==this._seq||this._hidden)return
   if(epoch!==getSessionEpoch())return this._sessionChanged(seq)
   this.apply(r,epoch)
  }catch(e){
   if(seq!==this._seq||this._hidden)return
   if(epoch!==getSessionEpoch()){
    if(e&&e.authExpired&&!getAccessToken()){this._cartToken=null;this._cartEpoch=null;this.setData({loading:false,cart:null,cartStale:false,loginRequired:true,error:'登录状态已失效，请重新登录'});return}
    return this._sessionChanged(seq)
   }
   // Same account, read failed: keep the last cart readable (marked stale,
   // checkout/writes blocked) with the explicit reason instead of blanking
   // it. Auth failure still clears; a switch never reaches this branch.
   if(this.data.cart&&this._cartEpoch===epoch&&e.statusCode!==401&&!(e&&e.authExpired)){
    this.setData({loading:false,cart:{...this.data.cart,canCheckout:false},cartStale:true,loginRequired:false,error:(e.message||'购物车读取失败')+'，以下为上次读取的购物车，请重新加载核实'});return
   }
   this.setData({loading:false,cart:null,cartStale:false,loginRequired:e.statusCode===401,error:e.message||'购物车读取失败'})
  }
 },
 // Switch/logout during a read: drop old-account cart, end loading, and
 // re-read under the new session (read only, never replay a write).
 _sessionChanged(seq){
  if(seq!==this._seq||this._hidden)return
  this._cartToken=null;this._cartEpoch=null
  this.setData({cart:null,cartStale:false,editing:false,editItem:null,editSelection:null,loading:false,loginRequired:!getAccessToken(),error:getAccessToken()?'':'请先微信登录'})
  if(getAccessToken())return this.loadCart()
 },
 apply(r,epoch){
  const cart=decorateCart(payload(r),this._cartEpoch===epoch?this.data.cart:null);cart.items=cart.items.map(x=>({...x,specText:[x.colorName,x.sizeName].filter(v=>v&&v!=='null').join(' ')}))
  this._cartToken=getAccessToken();this._cartEpoch=epoch
  this.setData({cart,cartStale:false,allSelected:cart.itemCount>0&&cart.selectedItemCount===cart.itemCount,loading:false,loginRequired:false,error:''});this.animateAmount(cart)
 },
 animateAmount(cart){
  clearInterval(this._priceTimer)
  if(!cart.selectedPriceAvailable){this._shownAmount=null;this.setData({displayAmount:''});return}
  const to=Number(cart.selectedAmount),prev=this._shownAmount
  this._shownAmount=to
  if(!shouldAnimate(this._motionLevel,'price')||prev==null||Math.abs(to-prev)<0.01){this.setData({displayAmount:moneyText(to)});return}
  const frames=priceFrames(prev,to,18);let i=0
  this._priceTimer=setInterval(()=>{if(this._hidden){clearInterval(this._priceTimer);return}this.setData({displayAmount:moneyText(frames[Math.min(i,frames.length-1)])});i++;if(i>=frames.length)clearInterval(this._priceTimer)},20)
 },
 async run(action){
  if(this.data.mutating||this.data.loading||!this.data.cart||this.data.cartStale)return false
  if(!getAccessToken()||this._cartEpoch==null||this._cartEpoch!==getSessionEpoch()){this.loadCart();return false}
  const epoch=getSessionEpoch(),writeSeq=(this._writeSeq||0)+1;this._writeSeq=writeSeq;this._activeWriteSeq=writeSeq
  this._cartToken=getAccessToken()
  const seq=(this._seq||0)+1;this._seq=seq
  this.setData({mutating:true,error:''})
  try{const r=await action()
   if(seq!==this._seq||this._hidden||epoch!==getSessionEpoch())return false
   this.apply(r,epoch);return true
  }catch(e){
   if(seq!==this._seq||this._hidden)return false
   if(epoch!==getSessionEpoch()){
    if(e&&e.authExpired&&!getAccessToken())this.setData({cart:null,cartStale:false,loginRequired:true,error:'登录状态已失效，请重新登录后核对购物车'})
    return false
   }
   // Definitive business rejection (4xx other than auth/timeout/rate-limit):
   // the server did not apply the write, so keep the cart readable with the
   // explicit reason. It is marked stale: no further write or checkout
   // until a successful reload. Unknown results (network/5xx) still clear
   // the cart because the write may have been applied.
   if(this.data.cart&&e.statusCode>=400&&e.statusCode<500&&![401,408,429].includes(e.statusCode)){
    this.setData({cart:{...this.data.cart,canCheckout:false},cartStale:true,loginRequired:false,error:(e.message||'操作被拒绝')+'，购物车内容未更新，请重新加载核实'});return false
   }
   this.setData({cart:null,cartStale:false,error:(e.message||'操作未确认')+'，请重新读取购物车核实',loginRequired:e.statusCode===401});return false
  }
  finally{
   if(writeSeq===this._activeWriteSeq)this.setData({mutating:false})
   if(!this._hidden&&epoch!==getSessionEpoch())this.loadCart()
  }
 },
 changeQuantity(e){
  const x=this.find(e.currentTarget.dataset.id),delta=Number(e.currentTarget.dataset.delta)
  if(!x||![1,-1].includes(delta))return
  const n=x.quantity+delta;if(n<1||n>999||(delta>0&&(x.sellable!==true||x.stockLevel==='SOLD_OUT'||x.stockAvailable===false)))return
  return this.run(()=>api.updateCartItemQuantity(x.itemId,n))
 },
 toggleItem(e){const x=this.find(e.currentTarget.dataset.id);if(x)return this.run(()=>api.updateCartItemSelection(x.itemId,!x.selected))},
 toggleAll(){if(this.data.cart?.itemCount)return this.run(()=>api.updateCartSelection(!this.data.allSelected))},
 confirmRemove(e){const x=this.find(e.currentTarget.dataset.id);if(x)this.confirmDelete([x.itemId],'删除此商品？')},
 removeSelected(){const ids=(this.data.cart?.items||[]).filter(x=>x.selected).map(x=>x.itemId);if(ids.length)this.confirmDelete(ids,'删除已选 '+ids.length+' 种商品？')},
 confirmDelete(ids,msg){if(this.data.mutating||this.data.loading||this.data.cartStale)return;wx.showModal({title:'删除购物车商品',content:msg,confirmText:'删除',confirmColor:'#DC2626',success:r=>{if(r.confirm)this.run(()=>api.removeCartItems(ids))}})},
 clear(){if(this.data.cart?.itemCount&&!this.data.cartStale)wx.showModal({title:'清空购物车',content:'确定删除当前购物车中的全部商品？',confirmText:'清空',confirmColor:'#DC2626',success:r=>{if(r.confirm)this.run(()=>api.clearCart())}})},
 imageError(e){const id=e.currentTarget.dataset.id;const cart=this.data.cart;if(!cart)return;const i=cart.items.findIndex(x=>String(x.itemId)===String(id));if(i>=0)this.setData({['cart.items['+i+'].imageFailed']:true})},
 openProduct(e){const x=this.find(e.currentTarget.dataset.id);if(x&&!this.data.mutating)wx.navigateTo({url:productUrl(x.productId,x.skuId)+(x.livestreamActivityId?'&livestreamActivityId='+encodeURIComponent(x.livestreamActivityId):'')})},
 async beginEdit(e){
  const x=this.find(e.currentTarget.dataset.id);if(!x||this.data.mutating||this.data.loading||this.data.cartStale)return
  const seq=(this._editSeq||0)+1;this._editSeq=seq;const epoch=getSessionEpoch()
  this.setData({editing:true,editLoading:true,editError:'',editItem:x,editSkus:[],editSelection:null,removeActivity:false})
  try{const p=payload(await getProduct(x.productId));if(seq!==this._editSeq||this._hidden)return
   if(epoch!==getSessionEpoch()){this.setData({editing:false,editItem:null,editSelection:null,editSkus:[]});return}
   if(String(p.id)!==String(x.productId))throw Error('商品响应不匹配')
   const skus=Array.isArray(p.skus)?p.skus:[]
   const s=skus.find(s=>String(s.id)===String(x.skuId))||skus[0]
   this.setData({editSkus:skus,editSelection:s?selection(skus,norm(s.colorName),norm(s.sizeName),String(s.id)===String(x.skuId)?s.id:null):null,editError:skus.length?'':'暂无可替换规格'})
  }catch(e){if(seq===this._editSeq&&!this._hidden&&epoch===getSessionEpoch())this.setData({editError:e.message||'规格读取失败'})}
  finally{if(seq===this._editSeq)this.setData({editLoading:false})}
 },
 closeEdit(){if(this.data.mutating)return;this._editSeq=(this._editSeq||0)+1;this.setData({editing:false,editItem:null,editSelection:null})},
 editColor(e){const color=e.currentTarget.dataset.value,rows=this.data.editSkus.filter(s=>norm(s.colorName)===color);if(!rows.length||this.data.mutating)return
  const size=rows.some(s=>norm(s.sizeName)===this.data.editSelection.selectedSize)?this.data.editSelection.selectedSize:norm(rows[0].sizeName)
  this.setData({editSelection:selection(this.data.editSkus,color,size,null)})
 },
 editSize(e){const size=e.currentTarget.dataset.value,s=this.data.editSelection;if(!s||this.data.mutating||!this.data.editSkus.some(x=>norm(x.colorName)===s.selectedColor&&norm(x.sizeName)===size))return;this.setData({editSelection:selection(this.data.editSkus,s.selectedColor,size,null)})},
 editSku(e){const s=this.data.editSkus.find(x=>String(x.id)===String(e.currentTarget.dataset.id));if(s&&!this.data.mutating)this.setData({editSelection:selection(this.data.editSkus,norm(s.colorName),norm(s.sizeName),s.id)})},
 toggleActivity(e){this.setData({removeActivity:!!e.detail.value})},
 async saveEdit(){
  const row=this.data.editItem,sku=this.data.editSelection?.selectedSku
  if(!row||!sku||this.data.mutating||sku.stockLevel==='SOLD_OUT')return
  const ok=await this.run(()=>api.replaceCartSku(row,sku.id,this.data.removeActivity))
  if(ok){this.closeEdit();wx.showToast({title:'规格已更新，请核对新价格',icon:'none'})}
  else if(this.data.cart)this.setData({editError:this.data.error}) // retained cart: keep panel + reason visible
  else this.closeEdit()
 },
 goLogin(){wx.navigateTo({url:'/pages/account/index'})},
 goHome(){const pages=getCurrentPages();if(pages.length>1&&pages[pages.length-2].route==='pages/index/index')wx.navigateBack();else wx.reLaunch({url:'/pages/index/index'})},
 async checkout(){
  if(this.data.mutating||this.data.loading||!this.data.cart||(!this.data.cart.canCheckout&&!this.data.cartStale))return
  const before=this.data.cart.items.filter(x=>x.selected).map(x=>[String(x.itemId),String(x.skuId),x.quantity,String(x.livestreamActivityId??''),String(x.unitPrice),x.priceSource])
  await this.loadCart()
  const cart=this.data.cart;if(!cart?.canCheckout||this.data.loading||this._hidden)return
  const after=cart.items.filter(x=>x.selected).map(x=>[String(x.itemId),String(x.skuId),x.quantity,String(x.livestreamActivityId??''),String(x.unitPrice),x.priceSource])
  if(JSON.stringify(before)!==JSON.stringify(after)){wx.showToast({title:'商品或价格已变化，请重新确认',icon:'none'});return}
  wx.navigateTo({url:'/pages/checkout/index'})
 }
})
