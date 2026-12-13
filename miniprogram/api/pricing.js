const { request } = require('../utils/request')

/**
 * Fetch server-calculated consumer prices.
 * Do not send customerId or quote time from the mini program.
 */
function quotePrices(items) {
  return request({
    url: '/pricing/quote',
    method: 'POST',
    data: { items }
  })
}

module.exports = { quotePrices }
