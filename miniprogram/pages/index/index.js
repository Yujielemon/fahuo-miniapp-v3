const { listProducts } = require('../../api/product')
const { quotePrices } = require('../../api/pricing')
const { getAccessToken } = require('../../utils/request')
const { normalize, payload, productUrl, decorate, applyQuotes } = require('../../utils/catalog')
const { currentMotionLevel, shouldAnimate, skeletonItems } = require('../../utils/motion')
Page({
  data: { keyword:'', products:[], loading:false, error:'', moreError:'', hasMore:false, loaded:false, refreshing:false, skeleton:[], skeletonStatic:false, cardFx:false },
  onLoad() { const level=currentMotionLevel(); this.setData({ skeleton:skeletonItems(6), skeletonStatic:!shouldAnimate(level,'skeleton'), cardFx:shouldAnimate(level,'entrance') }) },
  onShow() {
    // 从商品详情返回时页面未销毁：保留已加载列表和滚动位置，不清空重拉。
    // 首次进入（未加载）或加载失败无数据时才拉取；手动下拉可强制刷新。
    if (this.data.loaded && this.data.products.length) { if (this.data.loading) this.setData({ loading:false }); this.restoreScroll(); return }
    this.refreshCatalog()
  },
  onPageScroll(e) { this._scrollTop = e.scrollTop },
  restoreScroll() {
    const top = this._scrollTop || 0
    if (top > 0) wx.pageScrollTo({ scrollTop: top, duration: 0 })
  },
  onHide() { this._badgeSeq=(this._badgeSeq||0)+1;this._seq = (this._seq || 0) + 1 },
  onUnload() { this.onHide() },
  onPullDownRefresh() { this.setData({ refreshing:true }); this.refreshCatalog().finally(() => { this.setData({ refreshing:false }); wx.stopPullDownRefresh() }) },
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
