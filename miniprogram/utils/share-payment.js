// 分享单先付款后审核：预付/补差的调起与结果核实。
// 付款成功只认服务器状态（回调/查单结算），wx.requestPayment 返回不作数。
const { startSharePayment, getSharePaymentStatus, mockSharePaySuccess } = require('../api/share-order')
const { payload } = require('./catalog')

function validShareLaunch(p, id) {
  return !!p && Number(p.shareOrderId) === Number(id) && p.paymentReady === true
    && typeof p.timeStamp === 'string' && /^\d+$/.test(p.timeStamp)
    && typeof p.nonceStr === 'string' && !!p.nonceStr
    && typeof p.package === 'string' && /^prepay_id=.+/.test(p.package)
    && p.signType === 'RSA' && typeof p.paySign === 'string' && !!p.paySign
}

function requestWechatPayment(params) {
  return new Promise((resolve, reject) => {
    wx.requestPayment({
      timeStamp: params.timeStamp,
      nonceStr: params.nonceStr,
      package: params.package,
      signType: params.signType,
      paySign: params.paySign,
      success: resolve,
      fail: reject,
    })
  })
}

const sleep = ms => new Promise(r => setTimeout(r, ms))

// 拉起支付并核实结果。返回服务器最新支付状态；未付/取消时状态保持
// PENDING_PAYMENT（或 PRICE_CONFIRMING），可继续付款。
async function payShareOrder(id) {
  const launch = payload(await startSharePayment(id))
  if (launch && launch.mock) {
    // 测试环境模拟支付（服务器未开启时接口不存在，不会走到这里）
    return payload(await mockSharePaySuccess(id))
  }
  if (validShareLaunch(launch, id)) {
    try {
      await requestWechatPayment(launch)
    } catch (_) {
      // 取消/失败都以服务器查单为准，下面统一核实
    }
  }
  let status = null
  for (let i = 0; i < 5; i++) {
    status = payload(await getSharePaymentStatus(id))
    if (!status || !status.canPay) break
    if (i < 4) await sleep(1200)
  }
  return status
}

module.exports = { validShareLaunch, payShareOrder }
