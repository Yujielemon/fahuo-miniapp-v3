// Share-card scenes: 1007 single chat, 1008 group chat, 1044 shareTicket,
// 1096 chat record. Plain foreground returns use other scenes, and payment
// or address sheets do not re-enter the app, so only a card re-entry marks
// a pending share entry for a possibly reused share-order page.
const SHARE_SCENES = [1007, 1008, 1044, 1096]
App({
  onShow(options) {
    const query = (options && options.query) || {}
    if (options && options.path === 'pages/share-order/index' && query.code
      && SHARE_SCENES.includes(options.scene)) {
      this.globalData.pendingShareEntry = { code: query.code, scene: options.scene }
    }
  },
  globalData: {
    apiBaseUrl: '',
    pendingShareEntry: null
  }
})
