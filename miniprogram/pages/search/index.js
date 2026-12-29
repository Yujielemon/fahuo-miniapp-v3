const {searchProducts}=require('../../api/product')
const {normalize,history,remember,clearHistory,payload,productUrl}=require('../../utils/catalog')
const {currentMotionLevel,shouldAnimate,shouldReveal,skeletonItems}=require('../../utils/motion')
Page({
 data:{keyword:'',loading:false,searched:false,error:'',products:[],history:[],skeleton:[],skeletonStatic:false,cardFx:false,revealed:{}},
 onLoad(options){const level=currentMotionLevel();this._motionLevel=level;this.setData({history:history(),keyword:normalize(options.q),skeleton:skeletonItems(4),skeletonStatic:!shouldAnimate(level,'skeleton'),cardFx:shouldAnimate(level,'entrance')});if(this.data.keyword)this.onSearch()},
 onShow(){this.setData({history:history()})},
 onHide(){this.stopCardObserver()},
 onUnload(){this._seq=(this._seq||0)+1;this.stopCardObserver()},
 onInput(e){this._seq=(this._seq||0)+1;this.setData({keyword:e.detail.value,loading:false,searched:false,error:'',products:[]})},
 clearInput(){this.onInput({detail:{value:''}})},
 useHistory(e){this.onInput({detail:{value:normalize(e.currentTarget.dataset.term)}});this.onSearch()},
 clearRecent(){clearHistory();this.setData({history:[]})},
 async onSearch(){
   const q=normalize(this.data.keyword)
   if(!q){wx.showToast({title:'请输入商品编号',icon:'none'});return}
   if(this.data.loading)return
   const seq=(this._seq||0)+1;this._seq=seq
   this._revealed=new Set();this.setData({keyword:q,loading:true,error:'',products:[],searched:false,revealed:{}})
   try{
     const rows=payload(await searchProducts(q))
     if(seq!==this._seq)return
     if(!Array.isArray(rows))throw new Error('商品搜索响应无效')
     this.setData({products:rows.map(x=>({...x,imageFailed:false})),searched:true,history:remember(q)},()=>this.observeCards())
   }catch(e){if(seq===this._seq)this.setData({error:e.message||'搜索失败，请重试',searched:true})}
   finally{if(seq===this._seq)this.setData({loading:false})}
 },
 observeCards(){
   if(!this.data.cardFx||!wx.createIntersectionObserver){this.revealAllCards();return}
   this.stopCardObserver()
   const observer=wx.createIntersectionObserver(this,{thresholds:[0.05]})
   this._cardObserver=observer
   this._observerFired=false
   observer.relativeToViewport({bottom:-30}).observe('.product-card',res=>{this._observerFired=true
     const id=res&&res.dataset&&res.dataset.id;if(id==null)return
     const key=String(id);if(!this._revealed)this._revealed=new Set()
     if(shouldReveal(this._motionLevel,res.intersectionRatio,this._revealed.has(key))){this._revealed.add(key);this.setData({['revealed.k'+key]:true})}
   })
   clearTimeout(this._revealFallback);this._revealFallback=setTimeout(()=>{if(!this._observerFired)this.revealAllCards()},1200)
 },
 revealAllCards(){const revealed={...this.data.revealed};let changed=false;for(const p of this.data.products){if(!revealed['k'+p.id]){revealed['k'+p.id]=true;changed=true}}if(changed)this.setData({revealed})},
 stopCardObserver(){if(this._cardObserver){try{this._cardObserver.disconnect()}catch(_){}this._cardObserver=null}clearTimeout(this._revealFallback)},
 openProduct(e){const {id,sku}=e.currentTarget.dataset;if(id)wx.navigateTo({url:productUrl(id,sku)})},
 imageError(e){const id=String(e.currentTarget.dataset.id);this.setData({products:this.data.products.map(x=>String(x.id)===id?{...x,imageFailed:true}:x)})}
})
