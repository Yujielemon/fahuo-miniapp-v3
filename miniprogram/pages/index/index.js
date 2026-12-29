const { listProducts } = require('../../api/product')
const { quotePrices } = require('../../api/pricing')
const { getAccessToken } = require('../../utils/request')
const { normalize, payload, productUrl, decorate, applyQuotes } = require('../../utils/catalog')
const { currentMotionLevel, shouldAnimate, shouldReveal, skeletonItems } = require('../../utils/motion')
Page({
  data: { keyword:'', products:[], loading:false, error:'', moreError:'', hasMore:false, loaded:false, refreshing:false, skeleton:[], skeletonStatic:false, cardFx:false, revealed:{} },
  onLoad() { const level=currentMotionLevel(); this._motionLevel=level; this.setData({ skeleton:skeletonItems(6), skeletonStatic:!shouldAnimate(level,'skeleton'), cardFx:shouldAnimate(level,'entrance') }) },
  onShow() {
    // 从商品详情返回时页面未销毁：保留已加载列表和滚动位置，不清空重拉。
    // 首次进入（未加载）或加载失败无数据时才拉取；手动下拉可强制刷新。
    if (this.data.loaded && this.data.products.length) { if (this.data.loading) this.setData({ loading:false }); this.revealAllCards(); this.restoreScroll(); return }
    this.refreshCatalog()
  },
  onPageScroll(e) { this._scrollTop = e.scrollTop },
  restoreScroll() {
    const top = this._scrollTop || 0
    if (top > 0) wx.pageScrollTo({ scrollTop: top, duration: 0 })
  },
  onHide() { this._badgeSeq=(this._badgeSeq||0)+1;this._seq = (this._seq || 0) + 1; this.stopCardObserver() },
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
    this._revealed=new Set(); this.setData({products:[], loading:true, error:'', moreError:'', hasMore:false, loaded:false, revealed:{}})
    return this.fetchPage(seq,null)
  },
  loadMore() {
    if(this.data.loading||!this.data.hasMore||!this._cursor)return Promise.resolve()
    this.setData({loading:true,moreError:''})
    return this.fetchPage(this._seq,this._cursor)
  },
  observeCards() {
    if (!this.data.cardFx || !wx.createIntersectionObserver) { this.revealAllCards(); return }
    this.stopCardObserver()
    const observer = wx.createIntersectionObserver(this, { thresholds:[0.05] })
    this._cardObserver = observer
    this._observerFired = false
    observer.relativeToViewport({ bottom:-30 }).observe('.product-card', res => {
      this._observerFired = true
      const id = res && res.dataset && res.dataset.id
      if (id == null) return
      const key = String(id)
      if (!this._revealed) this._revealed = new Set()
      if (shouldReveal(this._motionLevel, res.intersectionRatio, this._revealed.has(key))) {
        this._revealed.add(key)
        this.setData({ ['revealed.k' + key]: true })
      }
    })
    // 兜底：1.2 秒后无条件全部显示。观察器可能只触发首张卡片，
    // 其余卡片会一直 opacity:0（首页只剩保温杯），绝不让卡片藏着。
    clearTimeout(this._revealFallback)
    this._revealFallback = setTimeout(() => this.revealAllCards(), 1200)
  },
  revealAllCards() {
    const revealed = { ...this.data.revealed }
    let changed = false
    for (const p of this.data.products) { if (!revealed['k'+p.id]) { revealed['k'+p.id] = true; changed = true } }
    if (changed) this.setData({ revealed })
  },
  stopCardObserver() {
    if (this._cardObserver) { try { this._cardObserver.disconnect() } catch (_) {} this._cardObserver = null }
    clearTimeout(this._revealFallback)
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
      this.setData({products:[...this.data.products,...items],hasMore:!!page.hasMore,loaded:true}, () => this.observeCards())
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
