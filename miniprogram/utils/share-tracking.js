const ID_PATTERN=/^[A-Za-z0-9_-]{16,64}$/
function createTrackingId(){
 return Date.now().toString(36)+Math.random().toString(36).slice(2,12)+Math.random().toString(36).slice(2,12)
}
function isTrackingId(value){return typeof value==='string'&&ID_PATTERN.test(value)}
function buildShareQuery({productId,skuId,livestreamActivityId,shareId,shareSource,shareChannel}){
 const parts=['id='+encodeURIComponent(String(productId))]
 if(skuId)parts.push('skuId='+encodeURIComponent(String(skuId)))
 if(livestreamActivityId)parts.push('livestreamActivityId='+encodeURIComponent(String(livestreamActivityId)))
 if(isTrackingId(shareId))parts.push('shareId='+encodeURIComponent(shareId))
 if(shareSource==='LIVESTREAM'||shareSource==='PRODUCT_DETAIL')parts.push('shareSource='+shareSource)
 if(['FRIEND','TIMELINE','LIVE_ROOM'].includes(shareChannel))parts.push('shareChannel='+shareChannel)
 return parts.join('&')
}
module.exports={createTrackingId,isTrackingId,buildShareQuery}
