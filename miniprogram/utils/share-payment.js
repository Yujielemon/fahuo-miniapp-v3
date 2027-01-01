// 分享单先付款后审核：预付/补差的调起与结果核实。
// 付款成功只认服务器状态（回调/查单结算），wx.requestPayment 返回不作数。
const { startSharePayment, getSharePaymentStatus, mockSharePaySuccess } = require('../api/share-order')
const { payload } = require('./catalog')
const { getSessionEpoch } = require('./request')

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

function sessionChangedPaymentError() {
  const error = new Error('登录状态已变化，请核对订单状态后再操作')
  error.sessionChanged = true
  return error
}

// One in-flight payment per session generation + order, across every
// entry (share entry page, detail page, order list). A repeat tap while
// the first prepay request is still hanging joins the same attempt
// instead of starting a second prepay / cashier launch. The entry is
// released only when the attempt settles, so a deliberate retry after a
// failure still works. Same-account token rotation keeps the epoch and
// therefore keeps the same in-flight slot.
const inFlightPayments = new Map()

// 拉起支付并核实结果。返回服务器最新支付状态；未付/取消时状态保持
// PENDING_PAYMENT（或 PRICE_CONFIRMING），可继续付款。
// The attempt is bound to the session epoch and order captured at start,
// plus the caller's entry guard (share code / page instance / list write
// lock) when supplied. The binding is re-checked after the prepay
// response returns, immediately before launching the cashier (or the
// test-environment mock), and before every status poll: a logout or
// account switch in between must launch the cashier zero times and must
// not poll the old order under the new session. Payment results are
// never auto-repaid; an unknown result is recovered by re-querying.
function payShareOrder(id, expectedAmount, expectedStatus, guard) {
  const epoch = getSessionEpoch()
  const key = epoch + '|' + String(id)
  const existing = inFlightPayments.get(key)
  if (existing) return existing
  const attempt = runSharePayment(id, expectedAmount, expectedStatus, guard, epoch)
  inFlightPayments.set(key, attempt)
  const release = () => { if (inFlightPayments.get(key) === attempt) inFlightPayments.delete(key) }
  attempt.then(release, release)
  return attempt
}

async function runSharePayment(id, expectedAmount, expectedStatus, guard, epoch) {
  // Logout, account switch and definitive session clearing all bump the
  // epoch, so epoch equality is the session binding.
  const stillBound = () => epoch === getSessionEpoch()
    && (typeof guard !== 'function' || guard())
  if (!stillBound()) throw sessionChangedPaymentError()
  const launch = payload(await startSharePayment(id))
  if (!launch || String(launch.shareOrderId) !== String(id)) throw new Error('请刷新订单后核对')
  if (!stillBound()) throw sessionChangedPaymentError()
  if (launch.status !== expectedStatus || !launch.purpose) {
    if (!stillBound()) throw sessionChangedPaymentError()
    return payload(await getSharePaymentStatus(id))
  }
  const purpose = expectedStatus === 'PENDING_PAYMENT' ? 'INITIAL' : 'PRICE_DIFF'
  if (launch.purpose !== purpose || !(Number(expectedAmount) > 0)
      || Number(launch.amountDue) !== Number(expectedAmount)) throw new Error('付款金额已变化，请重新核对')
  if (launch.mock) {
    // 测试环境模拟支付（服务器未开启时接口不存在，不会走到这里）
    if (!stillBound()) throw sessionChangedPaymentError()
    return payload(await mockSharePaySuccess(id))
  }
  if (validShareLaunch(launch, id)) {
    if (!stillBound()) throw sessionChangedPaymentError()
    try {
      await requestWechatPayment(launch)
    } catch (_) {
      // 取消/失败都以服务器查单为准，下面统一核实
    }
  }
  let status = null
  for (let i = 0; i < 5; i++) {
    if (!stillBound()) throw sessionChangedPaymentError()
    try {
      status = payload(await getSharePaymentStatus(id))
    } catch (e) {
      if (e && e.sessionChanged) throw e
      throw new Error('付款结果待核实，请勿重复支付')
    }
    if (String(status.shareOrderId) !== String(id)) throw new Error('请刷新订单后核对')
    if (!status || !status.canPay) break
    if (i < 4) await sleep(1200)
  }
  return status
}

function paymentMessage(result) {
  switch (result && result.status) {
    case 'PENDING_REVIEW': return '已付款，等待商家审核'
    case 'PAID': return '付款成功，等待发货'
    case 'CANCELLED': return '订单已取消，请查看退款状态'
    case 'EXPIRED': return '订单已过期，请核对付款记录'
    default: return '付款结果待核实，请勿重复支付'
  }
}

module.exports = { validShareLaunch, payShareOrder, paymentMessage }
