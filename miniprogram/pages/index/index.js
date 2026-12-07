const { getCart } = require('../../api/cart')
const { listProducts } = require('../../api/product')
const { quotePrices } = require('../../api/pricing')
const { getAccessToken } = require('../../utils/request')
const { normalize, payload, productUrl, decorate, applyQuotes } = require('../../utils/catalog')
Page({
  data: { cartCount:0, keyword:'', products:[], loading:false, error:'', moreError:'', hasMore:false, loaded:false },
  onShow() { this.refreshCatalog();this.refreshCartCount() },
  async refreshCartCount(){
    const seq=(this._badgeSeq||0)+1;this._badgeSeq=seq;const token=getAccessToken()
    this.setData({cartCount:0})
    if(!token)return
    try{const cart=payload(await getCart());if(seq===this._badgeSeq&&token===getAccessToken())this.setData({cartCount:Number(cart.totalQuantity)||0})}catch(_){}
  },
  onHide() { this._badgeSeq=(this._badgeSeq||0)+1;this._seq = (this._seq || 0) + 1; this._cursor = null },
  onUnload() { this.onHide() },
  onPullDownRefresh() { this.refreshCatalog().finally(() => wx.stopPullDownRefresh()) },
  onReachBottom() { this.loadMore() },
  onInput(e) { this.setData({ keyword:e.detail.value }) },
  goSearch() {
    const q = normalize(this.data.keyword)
    wx.navigateTo({url:'/pages/search/index' + (q ? '?q=' + encodeURIComponent(q) : '')})
  },
  goCart() { wx.navigateTo({url:'/pages/cart/index'}) },
  goOrders() { wx.navigateTo({url:'/pages/orders/index'}) },
  goAccount() { wx.navigateTo({url:'/pages/account/index'}) },
  openProduct(e) { const id=e.currentTarget.dataset.id; if(id) wx.navigateTo({url:productUrl(id)}) },
  imageError(e) {
    const id=String(e.currentTarget.dataset.id)
    this.setData({products:this.data.products.map(x=>String(x.id)===id?{...x,imageFailed:true}:x)})
  },
  refreshCatalog() {
    const seq=(this._seq||0)+1; this._seq=seq; this._cursor=null
    this.setData({products:[], loading:true, error:'', moreError:'', hasMore:false, loaded:false})
    return this.fetchPage(seq,null)
  },
  loadMore() {
    if(this.data.loading||!this.data.hasMore||!this._cursor)return Promise.resolve()
    this.setData({loading:true,moreError:''})
    return this.fetchPage(this._seq,this._cursor)
  },
  async fetchPage(seq,cursor) {
    try {
      const page=payload(await listProducts(cursor))
      if(seq!==this._seq)return
      if(!Array.isArray(page.items))throw new Error('商品列表响应无效')
      if(page.hasMore && (page.nextSort==null || !page.nextId || (cursor && String(page.nextId)===String(cursor.id) && page.nextSort===cursor.sort)))throw new Error('商品分页响应无效')
      const seen=new Set(this.data.products.map(x=>String(x.id)))
      const items=page.items.filter(x=>{const id=String(x.id);if(seen.has(id))return false;seen.add(id);return true}).map(decorate)
      this._cursor=page.hasMore?{sort:page.nextSort,id:page.nextId}:null
      this.setData({products:[...this.data.products,...items],hasMore:!!page.hasMore,loaded:true})
      const requestItems=items.filter(x=>x.representativeSku).map(x=>({skuId:Number(x.representativeSku.id),quantity:1}))
      let lines=[]
      const token=getAccessToken()
      if(requestItems.length)try { const result=payload(await quotePrices(requestItems)); if(token===getAccessToken())lines=result.items||[] } catch (_) {}
      if(seq!==this._seq)return
      const updated=new Map(applyQuotes(items,lines).map(x=>[String(x.id),x]))
      this.setData({products:this.data.products.map(x=>{const q=updated.get(String(x.id));return q?{...x,priceLabel:q.priceLabel,priceReady:q.priceReady}:x})})
    } catch(e) {
      if(seq===this._seq)this.setData(cursor?{moreError:e.message||'加载失败，请重试'}:{error:e.message||'商品读取失败，请重试'})
    } finally { if(seq===this._seq)this.setData({loading:false}) }
  }
})
