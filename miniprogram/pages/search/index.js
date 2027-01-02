const {searchProducts}=require('../../api/product')
const {normalize,history,remember,clearHistory,payload,productUrl}=require('../../utils/catalog')
const {currentMotionLevel,shouldAnimate,skeletonItems}=require('../../utils/motion')
// 首页跳转参数先解码再限制长度，输入框和历史记录保留原文。
function routeKeyword(q) {
  if (typeof q !== 'string') return ''
  try { return normalize(decodeURIComponent(q)) }
  catch (_) { return normalize(q) }
}
Page({
 data:{keyword:'',loading:false,searched:false,error:'',products:[],history:[],skeleton:[],skeletonStatic:false,cardFx:false},
 onLoad(options){const level=currentMotionLevel();this.setData({history:history(),keyword:routeKeyword(options && options.q),skeleton:skeletonItems(4),skeletonStatic:!shouldAnimate(level,'skeleton'),cardFx:shouldAnimate(level,'entrance')});if(this.data.keyword)this.onSearch()},
 onShow(){this.setData({history:history()})},
 onPullDownRefresh(){const done=()=>wx.stopPullDownRefresh();if(normalize(this.data.keyword)&&!this.data.loading)this.onSearch().finally(done);else done()},
 onUnload(){this._seq=(this._seq||0)+1},
 onInput(e){this._seq=(this._seq||0)+1;this.setData({keyword:e.detail.value,loading:false,searched:false,error:'',products:[]})},
 clearInput(){this.onInput({detail:{value:''}})},
 useHistory(e){this.onInput({detail:{value:normalize(e.currentTarget.dataset.term)}});this.onSearch()},
 clearRecent(){clearHistory();this.setData({history:[]})},
 async onSearch(){
   const q=normalize(this.data.keyword)
   if(!q){wx.showToast({title:'请输入商品名、款式或规格编号',icon:'none'});return}
   if(this.data.loading)return
   const seq=(this._seq||0)+1;this._seq=seq
   this.setData({keyword:q,loading:true,error:'',products:[],searched:false})
   try{
     const rows=payload(await searchProducts(q))
     if(seq!==this._seq)return
     if(!Array.isArray(rows))throw new Error('商品搜索响应无效')
     this.setData({products:rows.map(x=>({...x,imageFailed:false,displayImage:x.coverImage||(x.matchedSku&&x.matchedSku.imageUrl)||'',fallbackImage:x.coverImage&&x.matchedSku&&x.matchedSku.imageUrl&&x.matchedSku.imageUrl!==x.coverImage?x.matchedSku.imageUrl:''})),searched:true,history:remember(q)})
   }catch(e){if(seq===this._seq)this.setData({error:e.message||'搜索失败，请重试',searched:true})}
   finally{if(seq===this._seq)this.setData({loading:false})}
 },
 openProduct(e){const {id,sku}=e.currentTarget.dataset;if(id)wx.navigateTo({url:productUrl(id,sku)})},
 imageError(e){const id=String(e.currentTarget.dataset.id);const i=this.data.products.findIndex(x=>String(x.id)===id);if(i<0)return;const row=this.data.products[i];if(row.fallbackImage&&row.displayImage!==row.fallbackImage)this.setData({['products['+i+'].displayImage']:row.fallbackImage});else this.setData({['products['+i+'].imageFailed']:true})}
})
