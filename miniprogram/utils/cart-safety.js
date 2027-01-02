const {stockLevelOf,stockLabel}=require('./stock-level')
const sourceLabels={PRODUCT_BASE:'商品统一价',SKU_BASE:'规格价',CUSTOMER_SPECIAL:'客户专属价',LIVESTREAM_ACTIVITY:'直播活动价',CUSTOMER_AND_LIVESTREAM:'客户专属价 / 直播活动价'}
const MAX_ORDER_LINES=50
function requestKey(){
 // Idempotency identifier, not an authentication credential.
 return 'cart-'+Date.now().toString(36)+'-'+Array.from({length:4},()=>Math.random().toString(36).slice(2,12)).join('')
}
function decorateCart(cart,previous){
 if(!cart||!Array.isArray(cart.items))throw Error('购物车数据格式异常')
 const old=new Map((previous?.items||[]).map(x=>[String(x.itemId),x]))
 const items=cart.items.map(x=>{
  const p=old.get(String(x.itemId)),same=p&&String(p.skuId)===String(x.skuId)&&String(p.livestreamActivityId??'')===String(x.livestreamActivityId??'')
  const changed=!!(same&&p.priceAvailable&&x.priceAvailable&&(Number(p.unitPrice)!==Number(x.unitPrice)||p.priceSource!==x.priceSource))
  const level=stockLevelOf(x)
  const invalid=x.sellable!==true?'商品已下架或规格停用':!x.priceAvailable?'当前价格不可用':level==='UNKNOWN'?'库存信息暂不可用，请重新加载':level==='SOLD_OUT'?'当前规格已售罄':x.stockAvailable!==true?'购买数量超过可售范围，请减少数量或分开下单':''
  return {...x,stockLevel:level,stockLabel:stockLabel(level),sourceLabel:sourceLabels[x.priceSource]||'实时价格',invalid,
   priceChanged:changed||!!(same&&p.priceChanged),oldPrice:changed?Number(p.unitPrice).toFixed(2):same?p.oldPrice:'',
   unitText:x.priceAvailable?Number(x.unitPrice).toFixed(2):'',lineText:x.priceAvailable?Number(x.lineAmount).toFixed(2):'',imageFailed:false}
 })
 return {...cart,items,amountText:cart.selectedPriceAvailable?Number(cart.selectedAmount).toFixed(2):'',
  selectedOverLimit:cart.selectedItemCount>MAX_ORDER_LINES,
  canCheckout:cart.selectedItemCount>0&&cart.selectedItemCount<=MAX_ORDER_LINES&&cart.selectedPriceAvailable===true&&cart.selectedStockAvailable===true&&cart.pricingStatus==='READY'&&!items.some(x=>x.selected&&x.invalid)}
}
module.exports={requestKey,decorateCart,MAX_ORDER_LINES}
