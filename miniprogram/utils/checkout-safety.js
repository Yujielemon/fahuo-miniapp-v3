const env=require('../config/env')
const {requestKey,MAX_ORDER_LINES}=require('./cart-safety')
const {extra}=require('./product-selection')
const {stockLevelOf,stockLabel}=require('./stock-level')
function storageKey(owner){
 if(typeof owner!=='string'||!/^\d+:\d+$/.test(owner))throw Error('结算身份无效')
 return 'fahuo_checkout_pending_v1:'+env.apiBaseUrl+':'+owner
}
function readPending(owner){
 const key=wx.getStorageSync(storageKey(owner))
 return typeof key==='string'&&/^[A-Za-z0-9._:-]{8,64}$/.test(key)?key:null
}
function getOrCreatePending(owner){
 const existing=readPending(owner)
 if(existing)return existing
 const key=requestKey()
 wx.setStorageSync(storageKey(owner),key)
 if(readPending(owner)!==key)throw Error('无法保存提交编号，请检查小程序存储')
 return key
}
function clearPending(owner,key){
 if(readPending(owner)===key)wx.removeStorageSync(storageKey(owner))
}
const money=v=>v==null||!Number.isFinite(Number(v))?'待确认':'¥'+Number(v).toFixed(2)
const labels={PRODUCT_BASE:'商品统一价',SKU_BASE:'规格价',CUSTOMER_SPECIAL:'客户专属价',LIVESTREAM_ACTIVITY:'直播活动价',CUSTOMER_AND_LIVESTREAM:'客户专属价 / 直播活动价'}
// Keep the full snapshot for order confirmation. Only summarize the visible line.
const optionName=/^(颜色|色号|尺码|尺寸|规格|型号|款式|容量|净含量|重量|长度|宽度|包装|套装|套餐|口味|版本|电压|功率|度数|规格[1-9]\d*|model|capacity|variant|pack)$/i
function checkoutItem(x){
 const snapshot=x.specificationSnapshot||{}
 const extraSpecs=extra(snapshot.specification)
 const primary=[x.colorName||snapshot.colorName,x.sizeName||snapshot.sizeName]
  .map(value=>typeof value==='string'?value.trim():'').filter(Boolean)
 const checkoutSpec=primary.length?primary.join(' / '):extraSpecs
  .filter(spec=>optionName.test(spec.label.trim())&&spec.value.trim())
  .map(spec=>spec.label.trim()+' '+spec.value.trim()).join(' / ')
 const stockLevel=stockLevelOf(x)
 return {...x,stockLevel,stockLabel:stockLabel(stockLevel),extraSpecs,checkoutSpec,
  priceLabel:money(x.unitPrice),lineLabel:money(x.lineAmount),
  sourceLabel:labels[x.priceSource]||'实时价格',imageFailed:false}
}
function decorate(c){
 if(!c||!Array.isArray(c.items)||!Array.isArray(c.addresses)||typeof c.checkoutOwner!=='string')throw Error('结算数据无效')
 return {...c,items:c.items.map(checkoutItem),
 itemLabel:money(c.itemAmount),shippingLabel:c.shippingFeeConfigured?Number(c.shippingFee)===0?'免运费':money(c.shippingFee):'待商家配置',payableLabel:money(c.payableAmount),
 overLimit:c.items.length>MAX_ORDER_LINES,
 ready:c.canCreateOrder===true&&c.items.length<=MAX_ORDER_LINES&&!!c.selectedAddress&&typeof c.confirmationFingerprint==='string'&&/^[0-9a-f]{64}$/.test(c.confirmationFingerprint)}
}
module.exports={readPending,getOrCreatePending,clearPending,decorate}
