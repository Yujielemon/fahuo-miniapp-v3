const { listProducts } = require('../../api/product')
const { quotePrices } = require('../../api/pricing')
const { getSessionEpoch } = require('../../utils/request')
const { normalize, payload, productUrl, decorate, applyQuotes } = require('../../utils/catalog')
const { currentMotionLevel, shouldAnimate, skeletonItems } = require('../../utils/motion')
// V7-022 retained-list cap, mirroring the orders page: beyond this the
// rendered card count itself degrades low-end devices. Reaching it is
// explicit (moreError wording, search/refresh stay available), never a
// silent truncation of a page already fetched.
const MAX_RETAINED_PRODUCTS = 600
Page({
  data: { keyword:'', products:[], loading:false, error:'', moreError:'', hasMore:false, loaded:false, refreshing:false, skeleton:[], skeletonStatic:false, cardFx:false },
  onLoad() { const level=currentMotionLevel(); this.setData({ skeleton:skeletonItems(6), skeletonStatic:!shouldAnimate(level,'skeleton'), cardFx:shouldAnimate(level,'entrance') }) },
  onShow() {
    this._hidden = false
    // 从商品详情返回时页面未销毁：保留已加载列表和滚动位置，不清空重拉。
    // 首次进入（未加载）或加载失败无数据时才拉取；手动下拉可强制刷新。
    if (this.data.loaded && this.data.products.length) {
      if (this.data.loading) this.setData({ loading:false })
      const epoch = getSessionEpoch()
      if (this._pricedEpoch !== epoch) {
        // Logout / account switch / fresh login since these prices were
        // quoted: the old account's customer prices must not stay on
        // screen. Keep the list and scroll position, blank the prices
        // and re-quote under the current session. Same-account token
        // rotation keeps the epoch and does not re-quote.
        // Field-level patches (V7-022): blanking prices must not
        // resend the whole retained list through setData.
        const blank = {}
        this.data.products.forEach((x, i) => {
          if (x.representativeSku) {
            blank['products[' + i + '].priceLabel'] = '报价读取中'
            blank['products[' + i + '].priceReady'] = false
            x.priceLabel = '报价读取中'; x.priceReady = false
          }
        })
        if (Object.keys(blank).length) this.setData(blank)
        this.requote(this.data.products)
      } else if (this.data.products.some(x => x.representativeSku && x.priceLabel === '报价读取中')) {
        // Hidden while a quote was in flight: its response was discarded
        // by the sequence guard, leaving cards stuck on 报价读取中.
        // Finish those quotes now.
        this.requote(this.data.products.filter(x => x.representativeSku && x.priceLabel === '报价读取中'))
      }
      this.restoreScroll()
      return
    }
    this.refreshCatalog()
  },
  async requote(items) {
    const targets = (items || []).filter(x => x.representativeSku)
    if (!targets.length) return
    const seq = (this._quoteSeq || 0) + 1
    this._quoteSeq = seq
    const epoch = getSessionEpoch()
    for (let i = 0; i < targets.length; i += 50) {
      const chunk = targets.slice(i, i + 50)
      const requestItems = chunk.map(x => ({ skuId:Number(x.representativeSku.id), quantity:1 }))
      let lines = []
      try { const result = payload(await quotePrices(requestItems)); if (epoch === getSessionEpoch()) lines = result.items || [] } catch (_) {}
      if (seq !== this._quoteSeq) return
      if (epoch !== getSessionEpoch()) {
        // Session changed again mid-quote: discard and re-quote once
        // under the now-current session instead of showing stale prices.
        if (!this._hidden) this.onShow()
        return
      }
      const updated = new Map(applyQuotes(chunk, lines).map(x => [String(x.id), x]))
      // Field-level patches per quoted card (V7-022), same shape the
      // fetchPage quote backfill already used; the retained rows are
      // updated in place so logic state matches the view.
      const patch = {}
      this.data.products.forEach((x, i) => {
        const q = updated.get(String(x.id))
        if (q) {
          patch['products[' + i + '].priceLabel'] = q.priceLabel
          patch['products[' + i + '].priceReady'] = q.priceReady
          x.priceLabel = q.priceLabel; x.priceReady = q.priceReady
        }
      })
      if (Object.keys(patch).length) this.setData(patch)
    }
    if (seq === this._quoteSeq && epoch === getSessionEpoch()) this._pricedEpoch = epoch
  },
  onPageScroll(e) { this._scrollTop = e.scrollTop },
  restoreScroll() {
    const top = this._scrollTop || 0
    if (top > 0) wx.pageScrollTo({ scrollTop: top, duration: 0 })
  },
  onHide() { this._hidden=true; this._badgeSeq=(this._badgeSeq||0)+1;this._seq = (this._seq || 0) + 1;this._quoteSeq=(this._quoteSeq||0)+1 },
  onUnload() { this.onHide() },
  onPullDownRefresh() { this.setData({ refreshing:true }); this.refreshCatalog().finally(() => { this.setData({ refreshing:false }); wx.stopPullDownRefresh() }) },
  onReachBottom() { this.loadMore() },
  onInput(e) { this.setData({ keyword:e.detail.value }) },
  goSearch(e) {
    const value = e && e.detail && e.detail.value
    const q = normalize(typeof value === 'string' ? value : this.data.keyword)
    wx.navigateTo({url:'/pages/search/index' + (q ? '?q=' + encodeURIComponent(q) : '')})
  },
  openProduct(e) { const id=e.currentTarget.dataset.id; if(id) wx.navigateTo({url:productUrl(id)}) },
  imageError(e) {
    const id=String(e.currentTarget.dataset.id)
    const i=this.data.products.findIndex(x=>String(x.id)===id)
    if(i<0)return
    const row=this.data.products[i]
    // Cover failed: try the representative SKU image before giving up
    // (V7-007); field-level setData avoids resending the whole list.
    if(row.fallbackImage&&row.displayImage!==row.fallbackImage)this.setData({['products['+i+'].displayImage']:row.fallbackImage})
    else this.setData({['products['+i+'].imageFailed']:true})
  },
  refreshCatalog() {
    const seq=(this._seq||0)+1; this._seq=seq; this._cursor=null
    this.setData({products:[], loading:true, error:'', moreError:'', hasMore:false, loaded:false})
    return this.fetchPage(seq,null)
  },
  loadMore() {
    if(this.data.loading||!this.data.hasMore||!this._cursor)return Promise.resolve()
    if(this.data.products.length>=MAX_RETAINED_PRODUCTS){
      this.setData({moreError:'已加载较多商品，可下拉刷新或搜索查找'})
      return Promise.resolve()
    }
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
      // Append by index patch (V7-022): only the new page crosses the
      // bridge, not the whole retained list. Logic state is extended
      // in place to match; dedupe above already ran against it.
      const base=this.data.products.length
      const append={hasMore:!!page.hasMore,loaded:true}
      items.forEach((item,i)=>{append['products['+(base+i)+']']=item})
      this.data.products.push(...items)
      this.setData(append)
      const requestItems=items.filter(x=>x.representativeSku).map(x=>({skuId:Number(x.representativeSku.id),quantity:1}))
      let lines=[]
      const epoch=getSessionEpoch()
      if(requestItems.length)try { const result=payload(await quotePrices(requestItems)); if(epoch===getSessionEpoch())lines=result.items||[] } catch (_) {}
      if(seq!==this._seq)return
      if(epoch===getSessionEpoch())this._pricedEpoch=epoch
      const updated=new Map(applyQuotes(items,lines).map(x=>[String(x.id),x]))
      const patch={}
      this.data.products.forEach((x,i)=>{const q=updated.get(String(x.id));if(q){patch['products['+i+'].priceLabel']=q.priceLabel;patch['products['+i+'].priceReady']=q.priceReady;x.priceLabel=q.priceLabel;x.priceReady=q.priceReady}})
      if(Object.keys(patch).length)this.setData(patch)
    } catch(e) {
      if(seq===this._seq)this.setData(cursor?{moreError:e.message||'加载失败，请重试'}:{error:e.message||'商品读取失败，请重试'})
    } finally { if(seq===this._seq)this.setData({loading:false}) }
  }
})
