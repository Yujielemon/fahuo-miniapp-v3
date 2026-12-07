const { request } = require('../utils/request')

// Share analytics is anonymous by design. It must never refresh or clear a consumer session.
function recordShareEvent(event) {
  return request({
    url: '/share-events',
    method: 'POST',
    data: event,
    skipAuthHeader: true,
    skipAuthRefresh: true
  })
}
module.exports = { recordShareEvent }
