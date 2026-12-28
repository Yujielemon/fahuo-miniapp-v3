const { getCart } = require('../../api/cart')
const { getAccessToken } = require('../../utils/request')
const { payload } = require('../../utils/catalog')

Component({
  properties: {
    current: {
      type: String,
      value: 'home'
    }
  },
  data: {
    cartCount: 0,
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
      const token = getAccessToken()
      if (!token) {
        this.setData({ cartCount: 0 })
        return
      }
      try {
        const cart = payload(await getCart())
        if (seq === this._badgeSeq && token === getAccessToken()) {
          this.setData({ cartCount: Number(cart.totalQuantity) || 0 })
        }
      } catch (_) {
        if (seq === this._badgeSeq) this.setData({ cartCount: 0 })
      }
    }
  }
})
