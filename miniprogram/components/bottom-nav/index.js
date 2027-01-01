const { getCart } = require('../../api/cart')
const { getAccessToken, getSessionEpoch } = require('../../utils/request')
const { payload } = require('../../utils/catalog')
const { currentMotionLevel, shouldAnimate } = require('../../utils/motion')

// Shared badge cache (V7-023/041): every tab page mounts its own
// bottom-nav, and each show used to fetch the whole cart just for the
// count. Within one session generation, reuse a fresh count for a few
// seconds and share one in-flight request across instances. Identity
// is the session epoch, so same-account token rotation still counts
// as the same session; logout/switch invalidates the cache.
const BADGE_TTL_MS = 8000
let badgeCache = null // { epoch, count, at }
let badgeInFlight = null // { epoch, promise }

function fetchCartCount(epoch) {
  if (badgeCache && badgeCache.epoch === epoch
      && Date.now() - badgeCache.at < BADGE_TTL_MS) {
    return Promise.resolve(badgeCache.count)
  }
  if (badgeInFlight && badgeInFlight.epoch === epoch) return badgeInFlight.promise
  const promise = (async () => {
    const cart = payload(await getCart())
    const count = Number(cart.totalQuantity) || 0
    if (epoch === getSessionEpoch()) badgeCache = { epoch, count, at: Date.now() }
    return count
  })()
  badgeInFlight = { epoch, promise }
  const clear = () => { if (badgeInFlight && badgeInFlight.promise === promise) badgeInFlight = null }
  promise.then(clear, clear)
  return promise
}

Component({
  properties: {
    current: {
      type: String,
      value: 'home'
    }
  },
  data: {
    cartCount: 0,
    badgeBounce: false,
    items: [
      { key: 'home', label: '首页', icon: '⌂', path: '/pages/index/index' },
      { key: 'cart', label: '购物车', icon: '▱', path: '/pages/cart/index' },
      { key: 'orders', label: '订单', icon: '▤', path: '/pages/orders/index' },
      { key: 'account', label: '我的', icon: '◎', path: '/pages/account/index' }
    ]
  },
  pageLifetimes: {
    show() {
      this.refreshCartCount()
    },
    hide() {
      this._badgeSeq = (this._badgeSeq || 0) + 1
    }
  },
  methods: {
    switchTab(e) {
      const key = e.currentTarget.dataset.key
      const target = this.data.items.find(item => item.key === key)
      if (!target) return
      if (key === this.data.current) {
        // 已在当前页：双击「首页」回到顶部，单击不重置滚动位置
        const now = Date.now()
        if (key === 'home' && now - (this._lastHomeTap || 0) < 300) {
          this._lastHomeTap = 0
          wx.pageScrollTo({ scrollTop: 0, duration: 300 })
        } else {
          this._lastHomeTap = now
        }
        return
      }
      wx.reLaunch({ url: target.path })
    },
    async refreshCartCount() {
      const seq = (this._badgeSeq || 0) + 1
      this._badgeSeq = seq
      if (!getAccessToken()) {
        badgeCache = null
        this.setData({ cartCount: 0 })
        return
      }
      const epoch = getSessionEpoch()
      // Show the cached count immediately while a stale one refreshes.
      if (badgeCache && badgeCache.epoch === epoch && badgeCache.count !== this.data.cartCount) {
        this.setData({ cartCount: badgeCache.count })
      }
      try {
        const count = await fetchCartCount(epoch)
        if (seq !== this._badgeSeq) return
        if (epoch !== getSessionEpoch()) {
          // Account switched while reading: never show the old count;
          // re-read under the current session (or clear when logged out).
          if (getAccessToken()) return this.refreshCartCount()
          badgeCache = null
          this.setData({ cartCount: 0 })
          return
        }
        // Same-account rotation keeps the epoch: accept the result.
        const bounce = count > this.data.cartCount && shouldAnimate(currentMotionLevel(), 'elastic')
        this.setData({ cartCount: count, badgeBounce: bounce })
        if (bounce) setTimeout(() => this.setData({ badgeBounce: false }), 460)
      } catch (e) {
        if (seq !== this._badgeSeq) return
        if (epoch !== getSessionEpoch()) {
          if (getAccessToken()) return this.refreshCartCount()
          badgeCache = null
          this.setData({ cartCount: 0 })
          return
        }
        // Definitive session loss clears the badge; a transient network
        // failure keeps the last known count instead of faking zero.
        if ((e && e.authExpired) || !getAccessToken()) { badgeCache = null; this.setData({ cartCount: 0 }) }
      }
    }
  }
})
