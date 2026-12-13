// 当前开发/测试环境 API 根地址（正式发布前应切换并重新验收）。
// 不要在此文件中放置支付密钥、微信密钥或其他服务端凭证。
module.exports = {
  apiBaseUrl: 'https://test-api.jiejie.website:30001/api/v1',
  // 商家客服微信号（占位，待商家填写真实微信号后发布）：PAYMENT_REVIEW 等
  // 需人工核实的订单会展示此微信号供消费者添加联系；为空时页面只提示
  // 联系商家客服，不展示号码。不要在此放任何密钥。
  merchantWechatId: ''
}
