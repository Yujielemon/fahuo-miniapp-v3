const test=require('node:test')
const assert=require('node:assert/strict')
const path=require('node:path')
const root=path.resolve(__dirname,'../miniprogram')
const storage=new Map()
let nav=''
global.wx={getStorageSync:k=>storage.get(k),setStorageSync:(k,v)=>storage.set(k,v),removeStorageSync:k=>storage.delete(k),navigateTo:o=>{nav=o.url},showToast:()=>{}}
const util=require(root+'/utils/catalog')
function page(file){
 let config
 global.Page=x=>{config=x}
 delete require.cache[require.resolve(root+file)]
 require(root+file)
 const p={...config,data:structuredClone(config.data),setData(v){for(const [k,val] of Object.entries(v)){const m=k.match(/^([A-Za-z]+)\[(\d+)\](?:\.(\w+))?$/);if(m&&m[3])this.data[m[1]][Number(m[2])][m[3]]=val;else if(m)this.data[m[1]][Number(m[2])]=val;else this.data[k]=val}}}
 return p
}
function deferred(){let resolve;const promise=new Promise(r=>{resolve=r});return {promise,resolve}}
const ok=data=>({code:'SUCCESS',data})
test('local history deduplicates, bounds, clears; prices are not persisted',()=>{
 storage.clear()
 util.remember('  A-01  ');util.remember('a-01')
 assert.deepEqual(util.history(),['a-01'])
 for(let i=0;i<14;i++)util.remember('SKU-'+i)
 assert.equal(util.history().length,10)
 assert.equal(util.history()[0],'SKU-13')
 util.clearHistory();assert.deepEqual(util.history(),[])
})
test('quote must match product and SKU and have an available amount',()=>{
 const card=util.decorate({id:1,representativeSku:{id:5,skuCode:'A',colorName:'红',sizeName:'M'}})
 assert.equal(util.applyQuotes([card],[{productId:2,skuId:5,priceAvailable:true,unitPrice:99}])[0].priceReady,false)
 assert.equal(util.applyQuotes([card],[{productId:1,skuId:5,priceAvailable:true,unitPrice:null}])[0].priceReady,false)
 assert.equal(util.applyQuotes([card],[{productId:1,skuId:5,priceAvailable:true,unitPrice:0}])[0].priceLabel,'¥0.00')
 assert.equal(util.productUrl(1,5),'/pages/product/index?id=1&skuId=5')
})
test('late search response cannot replace newer results; SKU opens exact specification',async()=>{
 const api=require(root+'/api/product')
 const a=deferred(),b=deferred()
 api.searchProducts=q=>q==='A'?a.promise:b.promise
 const p=page('/pages/search/index.js')
 p.onInput({detail:{value:'A'}});const old=p.onSearch()
 p.onInput({detail:{value:'B'}});const newer=p.onSearch()
 b.resolve(ok([{id:2,matchedSku:{id:7}}]));await newer
 a.resolve(ok([{id:1}]));await old
 assert.equal(p.data.products[0].id,2)
 p.openProduct({currentTarget:{dataset:{id:2,sku:7}}})
 assert.equal(nav,'/pages/product/index?id=2&skuId=7')
})
test('catalog refresh invalidates stale responses, load more deduplicates and quote failure is safe',async()=>{
 const api=require(root+'/api/product'),price=require(root+'/api/pricing')
 const a=deferred(),b=deferred();let calls=0
 api.listProducts=()=>++calls===1?a.promise:calls===2?b.promise:Promise.resolve(ok({items:[{id:2},{id:3}],hasMore:false}))
 price.quotePrices=()=>Promise.reject(new Error('quote failed'))
 const p=page('/pages/index/index.js')
 const old=p.refreshCatalog(),fresh=p.refreshCatalog()
 b.resolve(ok({items:[{id:2,representativeSku:{id:9,skuCode:'B'}}],hasMore:true,nextSort:0,nextId:2}));await fresh
 a.resolve(ok({items:[{id:1}],hasMore:false}));await old
 assert.deepEqual(p.data.products.map(x=>x.id),[2])
 assert.equal(p.data.products[0].priceReady,false)
 assert.equal(p.data.products[0].priceLabel,'进入详情查询价格')
 await p.loadMore()
 assert.deepEqual(p.data.products.map(x=>x.id),[2,3])
 assert.equal(p.data.hasMore,false)
})
test('detail honors requested SKU and never falls back when it is unavailable',async()=>{
 const api=require(root+'/api/product'),price=require(root+'/api/pricing')
 api.getProduct=()=>Promise.resolve(ok({id:1,skus:[{id:5,colorName:'黑',sizeName:'S',stockLevel:'LOW_STOCK'},{id:6,colorName:'白',sizeName:'M',stockLevel:'LOW_STOCK'}]}))
 api.getSku=id=>Promise.resolve(ok({id,productId:1,stockLevel:'LOW_STOCK',quantityAvailable:true}))
 price.quotePrices=items=>Promise.resolve(ok({items:[{productId:1,skuId:items[0].skuId,quantity:items[0].quantity,priceAvailable:true,unitPrice:12,lineAmount:12}]}))
 const p=page('/pages/product/index.js')
 p._requestedSkuId='6';await p.loadProduct(1);assert.equal(p.data.selectedSku.id,6)
 p._requestedSkuId='99';await p.loadProduct(1);assert.equal(p.data.selectedSku,null);assert.match(p.data.error,/已停用/)
})

test('duplicate color/size requires exact SKU, missing combinations cannot match, blank is not wildcard',()=>{
 const s=require(root+'/utils/product-selection')
 const skus=[{id:1,colorName:'黑',sizeName:'M',stockLevel:'LOW_STOCK'},{id:2,colorName:'黑',sizeName:'M',stockLevel:'LOW_STOCK'},{id:3,colorName:'白',sizeName:'L',stockLevel:'SOLD_OUT'},{id:4,colorName:'',sizeName:'M',stockLevel:'LOW_STOCK'}]
 assert.equal(s.initial(skus).selectedSku,null)
 assert.equal(s.selection(skus,'黑','M',2).selectedSku.id,2)
 assert.equal(s.selection(skus,'黑','L',null).selectedSize,'M')
 assert.equal(s.selection(skus,'黑','M',null).sizeOptions.some(x=>x.value==='L'),false)
 assert.equal(s.selection(skus,'白','L',null).colorOptions.find(x=>x.value==='白').soldOut,true)
 assert.equal(s.selection(skus,'','M',null).selectedSku.id,4)
})
test('late quote cannot enable another SKU, tier does not cap quantity but server validation does, quote scope must match',async()=>{
 const api=require(root+'/api/product'),price=require(root+'/api/pricing')
 const a=deferred(),b=deferred()
 api.getSku=(id,qty)=>Promise.resolve(ok({id,productId:1,stockLevel:'LOW_STOCK',quantityAvailable:qty<=1}))
 price.quotePrices=items=>items[0].quantity>1?Promise.resolve(ok({items:[{productId:1,skuId:items[0].skuId,quantity:items[0].quantity,priceAvailable:true,unitPrice:30,lineAmount:30*items[0].quantity}]})):items[0].skuId===1?a.promise:b.promise
 const p=page('/pages/product/index.js')
 p.data.product={id:1,images:[]};p.data.skus=[{id:1,colorName:'红',sizeName:'M',stockLevel:'LOW_STOCK'},{id:2,colorName:'白',sizeName:'M',stockLevel:'LOW_STOCK'}]
 const first=p.selectSku({currentTarget:{dataset:{id:1}}})
 const second=p.selectSku({currentTarget:{dataset:{id:2}}})
 b.resolve(ok({items:[{productId:1,skuId:2,quantity:1,priceAvailable:true,unitPrice:30,lineAmount:30}]}));await second
 a.resolve(ok({items:[{productId:1,skuId:1,quantity:1,priceAvailable:true,unitPrice:10,lineAmount:10}]}));await first
 assert.equal(p.data.selectedSku.id,2);assert.equal(p.data.priceQuote.unitPriceText,'30.00');assert.equal(p.data.canBuy,true)
 await p.changeQuantity({currentTarget:{dataset:{delta:1}}});assert.equal(p.data.quantity,2);assert.equal(p.data.stockLevel,'LOW_STOCK');assert.equal(p.data.quantityAvailable,false);assert.equal(p.data.canBuy,false)
 api.getSku=id=>Promise.resolve(ok({id,productId:1,stockLevel:'SOLD_OUT',quantityAvailable:false}))
 price.quotePrices=items=>Promise.resolve(ok({items:[{productId:1,skuId:items[0].skuId,quantity:1,priceAvailable:true,unitPrice:30,lineAmount:30}]}))
 // Page captures API functions on load; use a new page instance for new responses.
 const empty=page('/pages/product/index.js');empty.data.product=p.data.product;empty.data.skus=p.data.skus
 await empty.selectSku({currentTarget:{dataset:{id:2}}});assert.equal(empty.data.stockLevel,'SOLD_OUT');assert.equal(empty.data.quantityAvailable,false);assert.equal(empty.data.canBuy,false)
 price.quotePrices=()=>Promise.resolve(ok({items:[{productId:1,skuId:99,quantity:1,priceAvailable:true,unitPrice:1,lineAmount:1}]}))
 const wrong=page('/pages/product/index.js');wrong.data.product=p.data.product;wrong.data.skus=p.data.skus
 await wrong.selectSku({currentTarget:{dataset:{id:2}}});assert.equal(wrong.data.priceQuote,null);assert.equal(wrong.data.canBuy,false)
})
test('buy now calls the atomic endpoint once and navigates only for exact selected line',async()=>{
 storage.set('fahuo_consumer_access_token','test-token')
 const api=require(root+'/api/product'),price=require(root+'/api/pricing'),cart=require(root+'/api/cart')
 api.getSku=id=>Promise.resolve(ok({id,productId:1,stockLevel:'LOW_STOCK',quantityAvailable:true}))
 price.quotePrices=items=>Promise.resolve(ok({items:[{productId:1,skuId:items[0].skuId,quantity:items[0].quantity,priceAvailable:true,unitPrice:8,lineAmount:8}]}))
 let calls=0;const wait=deferred()
 cart.prepareBuyNow=(id,qty)=>{calls++;assert.equal(id,3);assert.equal(qty,1);return wait.promise}
 const p=page('/pages/product/index.js');p.data.product={id:1};p.data.skus=[{id:3,colorName:'红',sizeName:'S',stockLevel:'LOW_STOCK'}]
 await p.selectSku({currentTarget:{dataset:{id:3}}})
 const first=p.buyNow();await p.buyNow();assert.equal(calls,1)
 wait.resolve(ok({items:[{skuId:3,quantity:1,selected:true,livestreamActivityId:null}]}));await first
 assert.equal(nav,'/pages/checkout/index')
 storage.delete('fahuo_consumer_access_token')
})

test('cart decorates actual prices and refuses invalid or cross-warehouse checkout',()=>{
 const {decorateCart}=require(root+'/utils/cart-safety')
 const row={itemId:1,skuId:3,quantity:2,selected:true,sellable:true,priceAvailable:true,stockLevel:'LOW_STOCK',stockAvailable:true,unitPrice:10,lineAmount:20,priceSource:'SKU_BASE'}
 const cart={items:[row],itemCount:1,selectedItemCount:1,selectedStockAvailable:true,selectedPriceAvailable:true,selectedAmount:20,pricingStatus:'READY'}
 const first=decorateCart(cart,null);assert.equal(first.canCheckout,true)
 const changed=decorateCart({...cart,items:[{...row,unitPrice:15,lineAmount:30,priceSource:'PRODUCT_BASE',activityUnavailable:true}]},first)
 assert.equal(changed.items[0].priceChanged,true);assert.equal(changed.items[0].oldPrice,'10.00')
 assert.equal(decorateCart({...cart,selectedStockAvailable:false},first).canCheckout,false)
 assert.equal(decorateCart({...cart,items:[{...row,stockLevel:'SOLD_OUT',stockAvailable:false}]},first).canCheckout,false)
 assert.equal(decorateCart({...cart,items:[{...row,sellable:false}]},first).canCheckout,false)
})
test('failed keyed add retries the identical request identifier',async()=>{
 storage.set('fahuo_consumer_access_token','cart-test-token')
 const api=require(root+'/api/product'),price=require(root+'/api/pricing'),cart=require(root+'/api/cart')
 api.getSku=id=>Promise.resolve(ok({id,productId:1,stockLevel:'LOW_STOCK',quantityAvailable:true}))
 price.quotePrices=items=>Promise.resolve(ok({items:[{productId:1,skuId:items[0].skuId,quantity:items[0].quantity,priceAvailable:true,unitPrice:8,lineAmount:8}]}))
 const keys=[]
 cart.addCartItem=(id,qty,activity,key)=>{keys.push(key);return keys.length===1?Promise.reject(Error('network timeout')):Promise.resolve(ok({items:[]}))}
 const prev=wx.showModal;wx.showModal=()=>{}
 try{
  const p=page('/pages/product/index.js');p.data.product={id:1};p.data.skus=[{id:3,colorName:'红',sizeName:'S',stockLevel:'LOW_STOCK'}]
  await p.selectSku({currentTarget:{dataset:{id:3}}})
  await p.addToCart();await new Promise(r=>setImmediate(r))
  await p.addToCart();await new Promise(r=>setImmediate(r))
  assert.equal(keys.length,2);assert.equal(keys[0],keys[1]);assert.match(keys[0],/^[A-Za-z0-9_-]{16,64}$/)
  assert.equal(p._pendingAdd,null)
 }finally{wx.showModal=prev;storage.delete('fahuo_consumer_access_token')}
})
test('cart stale response and mutation failure cannot leave checkout enabled',async()=>{
 storage.set('fahuo_consumer_access_token','cart-test-token')
 const api=require(root+'/api/cart')
 const a=deferred(),b=deferred();let n=0
 api.getCart=()=>++n===1?a.promise:b.promise
 api.updateCartItemSelection=()=>Promise.reject(Error('network timeout'))
 const p=page('/pages/cart/index.js')
 const old=p.loadCart(),fresh=p.loadCart()
 const row={itemId:2,skuId:3,quantity:1,selected:true,sellable:true,priceAvailable:true,stockLevel:'LOW_STOCK',stockAvailable:true,unitPrice:8,lineAmount:8,priceSource:'SKU_BASE'}
 const cart={items:[row],itemCount:1,selectedItemCount:1,selectedStockAvailable:true,selectedPriceAvailable:true,selectedAmount:8,pricingStatus:'READY'}
 b.resolve(ok(cart));await fresh;a.resolve(ok({...cart,items:[],itemCount:0}));await old
 assert.equal(p.data.cart.items[0].itemId,2)
 await p.toggleItem({currentTarget:{dataset:{id:2}}})
 assert.equal(p.data.cart,null);assert.match(p.data.error,/核实/)
 storage.delete('fahuo_consumer_access_token')
})

test('checkout pending key survives page recreation and is scoped to customer and environment',()=>{
 const u=require(root+'/utils/checkout-safety')
 const key=u.getOrCreatePending('1:2')
 assert.equal(u.getOrCreatePending('1:2'),key)
 assert.notEqual(u.getOrCreatePending('1:3'),key)
 u.clearPending('1:2','different-key')
 assert.equal(u.readPending('1:2'),key)
 u.clearPending('1:2',key)
 assert.equal(u.readPending('1:2'),null)
 u.clearPending('1:3',u.readPending('1:3'))
})
test('checkout requires a server fingerprint, preserves zero shipping, displays extra SKU attributes',()=>{
 const u=require(root+'/utils/checkout-safety')
 const c={checkoutOwner:'1:2',items:[{unitPrice:12,lineAmount:24,specificationSnapshot:{specification:{material:'棉'}}}],addresses:[{id:1}],selectedAddress:{id:1},canCreateOrder:true,shippingFeeConfigured:true,shippingFee:0,itemAmount:24,payableAmount:24}
 assert.equal(u.decorate(c).ready,false)
 const decorated=u.decorate({...c,confirmationFingerprint:'a'.repeat(64)})
 assert.equal(decorated.ready,true);assert.equal(decorated.shippingLabel,'免运费')
 assert.equal(decorated.payableLabel,'¥24.00');assert.equal(decorated.items[0].extraSpecs[0].value,'棉')
})
test('checkout timeout keeps durable submission key; recovery never creates another order',async()=>{
 storage.set('fahuo_consumer_access_token','checkout-test-token')
 const api=require(root+'/api/order'),u=require(root+'/utils/checkout-safety')
 const owner='101:202',finger='b'.repeat(64)
 u.clearPending(owner,u.readPending(owner))
 const c={checkoutOwner:owner,items:[],addresses:[{id:1}],selectedAddress:{id:1},canCreateOrder:true,confirmationFingerprint:finger,shippingFeeConfigured:true,shippingFee:0,payableAmount:20}
 api.getOrderConfirmation=()=>Promise.resolve(ok(c))
 let submits=0,firstKey
 api.createOrder=data=>{submits++;firstKey=data.idempotencyKey;assert.equal(data.confirmationFingerprint,finger);return Promise.reject(Error('timeout'))}
 const p=page('/pages/checkout/index.js');await p.loadConfirmation();await p.submitOrder()
 assert.equal(submits,1);assert.equal(u.readPending(owner),firstKey);assert.equal(p.data.confirmation,null)
 api.findOrderByRequest=key=>{assert.equal(key,firstKey);return Promise.resolve(ok({orderNo:'ORDER-RECOVERED'}))}
 const prev=wx.redirectTo;wx.redirectTo=o=>{nav=o.url;o.success()}
 try{const reopened=page('/pages/checkout/index.js');await reopened.loadConfirmation();assert.equal(submits,1);assert.equal(nav,'/pages/order-detail/index?orderNo=ORDER-RECOVERED');assert.equal(u.readPending(owner),null)}
 finally{wx.redirectTo=prev;storage.delete('fahuo_consumer_access_token')}
})
test('not-found recovery permits explicit same-key retry, never auto-submits',async()=>{
 storage.set('fahuo_consumer_access_token','checkout-test-token')
 const api=require(root+'/api/order'),u=require(root+'/utils/checkout-safety'),owner='101:303',key=u.getOrCreatePending(owner)
 const c={checkoutOwner:owner,items:[],addresses:[{id:2}],selectedAddress:{id:2},canCreateOrder:true,confirmationFingerprint:'c'.repeat(64),shippingFeeConfigured:true,shippingFee:0,payableAmount:20}
 api.getOrderConfirmation=()=>Promise.resolve(ok(c))
 api.findOrderByRequest=()=>Promise.reject(Object.assign(Error('not found'),{statusCode:404,code:'ORDER_REQUEST_NOT_FOUND'}))
 let count=0;api.createOrder=data=>{count++;assert.equal(data.idempotencyKey,key);return Promise.resolve(ok({orderNo:'ORDER-RETRY'}))}
 const prev=wx.redirectTo;wx.redirectTo=o=>{nav=o.url;o.success()}
 try{const p=page('/pages/checkout/index.js');await p.loadConfirmation();assert.equal(count,0);assert.equal(p.data.retryReady,true);await p.submitOrder();assert.equal(count,1);assert.equal(u.readPending(owner),null)}
 finally{wx.redirectTo=prev;storage.delete('fahuo_consumer_access_token')}
})

test('payment display relies on server, expired or unknown never enables payment',()=>{
 const u=require(root+'/utils/payment-state')
 const p={orderStatus:'PENDING_PAYMENT',paymentStatus:'UNPAID',paymentEnabled:true,canStartPayment:true,payableAmount:10}
 assert.equal(u.view(p,899).canPay,true)
 assert.equal(u.view(p,0).canPay,false)
 assert.equal(u.view(p,0).label,'付款期限已到')
 assert.equal(u.view({...p,canStartPayment:false},50).poll,true)
 assert.equal(u.view({...p,paymentEnabled:false},50).canPay,false)
 assert.equal(u.view({...p,orderStatus:'PAYMENT_REVIEW',paymentStatus:'PAID'},50).label,'付款待商家核实')
 assert.equal(u.view({...p,orderStatus:'REFUNDED',paymentStatus:'PAID'},50).label,'已全额退款')
 assert.equal(u.remaining(900,10000),890)
 assert.equal(u.remaining(1,2000),0)
 assert.equal(u.countdown(900),'15:00')
 const params={orderNo:'ORDER-1',paymentReady:true,orderStatus:'PENDING_PAYMENT',paymentStatus:'UNPAID',timeStamp:'12345',nonceStr:'nonce',package:'prepay_id=test',signType:'RSA',paySign:'signature'}
 assert.equal(u.validLaunch(params,'ORDER-1'),true)
 assert.equal(u.validLaunch(params,'ORDER-2'),false)
 assert.equal(u.validLaunch({...params,paymentStatus:'PAID'},'ORDER-1'),false)
 assert.equal(u.validLaunch({...params,package:'invalid'},'ORDER-1'),false)
})
test('cashier success does not mark order paid; page refreshes server and stops timers on hide',async()=>{
 storage.set('fahuo_consumer_access_token','payment-test-token')
 const api=require(root+'/api/order')
 const no='ORDER-1'
 const pending={orderNo:no,orderStatus:'PENDING_PAYMENT',paymentStatus:'UNPAID',payableAmount:10,paidAmount:0,remainingSeconds:600,paymentEnabled:true,canStartPayment:true}
 api.getOrder=()=>Promise.resolve(ok({...pending,items:[]}))
 let checks=0
 api.getPaymentStatus=()=>Promise.resolve(ok({...pending,canStartPayment:++checks<=2}))
 let launches=0
 api.startWechatPayment=()=>{launches++;return Promise.resolve(ok({...pending,paymentReady:true,timeStamp:'1234',nonceStr:'n',package:'prepay_id=test',signType:'RSA',paySign:'s'}))}
 const prev=wx.requestPayment;wx.requestPayment=o=>o.success()
 const p=page('/pages/order-detail/index.js');p.onLoad({orderNo:no});p._hidden=false
 try{
  await p.loadOrder();assert.equal(p.data.paymentView.canPay,true)
  await p.payNow()
  assert.equal(launches,1);assert.equal(p.data.order.paymentStatus,'UNPAID')
  assert.equal(p.data.paymentView.canPay,false);assert.equal(p.data.paymentView.poll,true)
  p.onHide();assert.equal(p._ticker,null);assert.equal(p._pollTimer,null)
 }finally{p.onUnload();wx.requestPayment=prev;storage.delete('fahuo_consumer_access_token')}
})

test('order list labels elapsed unpaid orders without inventing a closed state',()=>{
 const u=require(root+'/utils/order-list')
 const row={cursor:'11',orderNo:'ORDER-1',category:'UNPAID',orderStatus:'PENDING_PAYMENT',deadlineElapsed:true,payableAmount:20,paidAmount:0}
 assert.equal(u.decorate(row).statusLabel,'付款时限已到，待核实')
 assert.equal(u.merge([u.decorate(row)],[row]).length,1)
 assert.equal(u.filter('bad'),'ALL')
 assert.equal(u.summary({UNPAID:0}).find(x=>x.key==='UNPAID').count,0)
 assert.equal(u.summary(null).find(x=>x.key==='UNPAID').count,null)
})
test('order page invalidates older filters and paginates with exact cursor',async()=>{
 storage.set('fahuo_consumer_access_token','orders-test-token')
 const api=require(root+'/api/order'),a=deferred(),b=deferred()
 const row=(n,category)=>({cursor:String(n),orderNo:'ORDER-'+n,category,orderStatus:'PAID',payableAmount:20,paidAmount:20})
 let lastCursor
 api.listOrders=(filter,cursor)=>{lastCursor=cursor;if(filter==='ALL')return a.promise;if(!cursor)return b.promise;return Promise.resolve(ok({items:[row(3,'SHIPPED'),row(2,'SHIPPED')],hasMore:false}))}
 const p=page('/pages/orders/index.js');p.onLoad({});p._hidden=false
 const first=p.refresh();const second=p.selectFilter({currentTarget:{dataset:{filter:'SHIPPED'}}})
 b.resolve(ok({items:[row(3,'SHIPPED')],hasMore:true,nextCursor:'3'}));await second
 a.resolve(ok({items:[row(8,'WAIT_SHIP')],hasMore:false}));await first
 assert.deepEqual(p.data.items.map(x=>x.orderNo),['ORDER-3'])
 await p.loadMore();assert.equal(lastCursor,'3');assert.deepEqual(p.data.items.map(x=>x.orderNo),['ORDER-3','ORDER-2'])
 p.openOrder({currentTarget:{dataset:{no:'ORDER-2'}}});assert.equal(nav,'/pages/order-detail/index?orderNo=ORDER-2')
 p.onHide();assert.deepEqual(p.data.items.map(x=>x.orderNo),['ORDER-3','ORDER-2'],'same-session hide keeps list for silent return refresh (V7-031)')
 storage.delete('fahuo_consumer_access_token')
})
test('account ignores a profile response after the page is hidden',async()=>{
 const api=require(root+'/api/auth'),d=deferred()
 storage.set('fahuo_consumer_access_token','old-account-token')
 api.getConsumerProfile=()=>d.promise
 const p=page('/pages/account/index.js');const pending=p.onShow();p.onHide()
 d.resolve(ok({customerId:1,displayName:'旧客户',phone:'13800138000'}));await pending
 assert.equal(p.data.profile,null);assert.equal(p.data.loggedIn,false)
 storage.delete('fahuo_consumer_access_token')
})

test('shipment timeline keeps provider states honest and formats server epoch seconds',()=>{
 const u=require(root+'/utils/shipment')
 const rows=u.decorateTracks([{time:1700000000,type:100001,description:'已揽收'},{time:1700000100,type:200001,description:'运输中'}])
 assert.equal(rows[0].description,'运输中')
 assert.equal(rows[1].displayTime,'2023-11-15 06:13:20')
 assert.equal(u.providerLabel('EXTERNAL'),'外部物流平台')
 assert.equal(u.syncLabel('FAILED'),'上次查询失败')
 assert.equal(u.decorateTracks(null).length,0)
})
test('aftersale UI reflects server decisions and only permits eligible retries',()=>{
 const u=require(root+'/utils/aftersale')
 const order={paymentStatus:'PAID',orderStatus:'SHIPPED'}
 const c=u.decorateCase({id:1,type:'RETURN_REFUND',status:'APPROVED',amount:'50.00',refundStatus:'UNKNOWN',createdAt:'2026-12-07T12:00:00'})
 assert.equal(c.typeLabel,'退货退款')
 assert.equal(c.refundLabel,'退款结果待核实')
 assert.equal(u.canApply(order,c),false)
 assert.equal(u.canApply(order,{status:'REJECTED'}),true)
 assert.equal(u.applyLabel(order),'提交退货退款申请')
 const events=u.decorateEvents([{actorType:'STAFF',action:'ACCEPT',createdAt:'2026-12-07T12:00:00'}])
 assert.equal(events[0].actionLabel,'商家同意申请')
 assert.equal(events[0].actorLabel,'商家处理')
})

test('share links carry only product context and source attribution, never prices or customer IDs',()=>{
 const u=require(root+'/utils/share-tracking')
 const id=u.createTrackingId()
 assert.match(id,/^[A-Za-z0-9_-]{16,64}$/)
 assert.equal(u.isTrackingId(id),true)
 const query=u.buildShareQuery({productId:12,skuId:34,livestreamActivityId:56,shareId:id,shareSource:'LIVESTREAM',shareChannel:'LIVE_ROOM'})
 assert.match(query,/id=12/)
 assert.match(query,/skuId=34/)
 assert.match(query,/livestreamActivityId=56/)
 assert.match(query,/shareSource=LIVESTREAM/)
 assert.match(query,/shareChannel=LIVE_ROOM/)
 assert.doesNotMatch(query,/price|customerId|unitPrice/i)
 assert.equal(u.isTrackingId('bad'),false)
})
test('product detail builds friend and timeline share entries and logs share intents',()=>{
 const api=require(root+'/api/share')
 const events=[]
 api.recordShareEvent=event=>{events.push(event);return Promise.resolve(ok({inserted:true}))}
 const p=page('/pages/product/index.js')
 p.data.product={id:12,productName:'分享商品',styleCode:'S-12',coverImage:'https://example.test/cover.jpg'}
 p.data.selectedSku={id:34,imageUrl:'https://example.test/sku.jpg'}
 p.data.livestreamActivityId='56'
 p.data.priceQuote={livestreamPrice:19.9}
 const friend=p.onShareAppMessage()
 assert.match(friend.path,/pages\/product\/index\?/)
 assert.match(friend.path,/livestreamActivityId=56/)
 assert.match(friend.path,/shareChannel=FRIEND/)
 const timeline=p.onShareTimeline()
 assert.match(timeline.query,/shareChannel=TIMELINE/)
 assert.equal(events.length,2)
 assert.equal(events[0].eventType,'SHARE_INITIATED')
 assert.equal(events[0].shareSource,'LIVESTREAM')
 assert.equal(events[0].shareChannel,'FRIEND')
 assert.equal(events[1].shareChannel,'TIMELINE')
})
test('expired livestream activity falls back to a fresh non-activity quote',async()=>{
 const productApi=require(root+'/api/product'),pricing=require(root+'/api/pricing')
 productApi.getSku=id=>Promise.resolve(ok({id,productId:1,stockLevel:'LOW_STOCK',quantityAvailable:true}))
 let calls=0
 pricing.quotePrices=items=>{
  calls++
  if(calls===1){const e=Error('活动不存在');e.code='LIVESTREAM_ACTIVITY_NOT_FOUND';return Promise.reject(e)}
  return Promise.resolve(ok({items:[{productId:1,skuId:5,quantity:1,livestreamActivityId:null,priceAvailable:true,unitPrice:10,lineAmount:10,priceSource:'PRODUCT_BASE',livestreamPrice:null}]}))
 }
 const p=page('/pages/product/index.js')
 p.data.product={id:1,images:[]};p.data.skus=[{id:5,colorName:'黑',sizeName:'M',stockLevel:'LOW_STOCK'}]
 p.data.selectedSku=p.data.skus[0];p.data.selectedColor='黑';p.data.selectedSize='M';p.data.livestreamActivityId='99'
 await p.loadPriceQuote(5,1)
 assert.equal(calls,2)
 assert.equal(p.data.livestreamActivityId,'')
 assert.equal(p.data.priceQuote.unitPriceText,'10.00')
 assert.match(p.data.activityNotice,/链接已失效/)
})

test('share links opened from live room are attributed once without storing visitor identity',()=>{
 const api=require(root+'/api/share')
 const events=[]
 api.recordShareEvent=event=>{events.push(event);return Promise.resolve(ok({inserted:true}))}
 const p=page('/pages/product/index.js')
 p._shareContext={shareId:'share_1234567890123456',shareSource:'LIVESTREAM',shareChannel:'LIVE_ROOM',activityId:'56'}
 p.trackSharedOpen({id:12},{id:34})
 p.trackSharedOpen({id:12},{id:34})
 assert.equal(events.length,1)
 assert.equal(events[0].eventType,'PRODUCT_OPEN')
 assert.equal(events[0].shareSource,'LIVESTREAM')
 assert.equal(events[0].shareChannel,'LIVE_ROOM')
 assert.equal(events[0].livestreamActivityId,56)
 assert.equal(Object.hasOwn(events[0],'customerId'),false)
})
test('product detail page enables WeChat Moments sharing',()=>{
 const config=JSON.parse(require('fs').readFileSync(root+'/pages/product/index.json','utf8'))
 assert.equal(config.enableShareTimeline,true)
})

test('pre-start livestream share retains the activity context for recipients opening later',()=>{
 const api=require(root+'/api/share')
 api.recordShareEvent=()=>Promise.resolve(ok({inserted:true}))
 const p=page('/pages/product/index.js')
 p.data.product={id:12,productName:'直播商品',styleCode:'LIVE-12',coverImage:''}
 p.data.selectedSku={id:34}
 p.data.livestreamActivityId='56'
 p.data.priceQuote={livestreamPrice:null,unitPrice:20}
 const share=p.onShareAppMessage()
 assert.match(share.path,/livestreamActivityId=56/)
 assert.match(share.path,/shareSource=LIVESTREAM/)
})

test('P1-5 address save failure keeps the form and the loaded list',async()=>{
 const api=require(root+'/api/address')
 storage.set('fahuo_consumer_access_token','tok-p1')
 const form={recipientName:'张三',phone:'13800138000',province:'山东省',city:'济南市',district:'历下区',detailAddress:'泉城路1号',postalCode:'',isDefault:true}
 for(const statusCode of [500,401,409]){
  api.createAddress=()=>{const e=new Error(statusCode===409?'该收货地址已存在，请勿重复添加':'boom');e.statusCode=statusCode;return Promise.reject(e)}
  const p=page('/pages/address/index.js')
  p._token='tok-p1';p._epoch=require(root+'/utils/request').getSessionEpoch();p._hidden=false
  p.data.loading=false;p.data.formVisible=true;p.data.form={...form};p.data.addresses=[{id:7}]
  await p.saveAddress()
  assert.equal(p.data.formVisible,true,'form stays open on '+statusCode)
  assert.equal(p.data.form.detailAddress,'泉城路1号')
  assert.deepEqual(p.data.addresses,[{id:7}],'list not cleared on '+statusCode)
  assert.match(p.data.error,statusCode===401?/登录已过期/:statusCode===409?/已存在/:/保存结果未确认/)
 }
 storage.delete('fahuo_consumer_access_token')
})

test('P1-6 logistics auto-refreshes once on first entry and respects cooldown',()=>{
 const p=page('/pages/logistics/index.js')
 let refreshes=0,packageRefreshes=0
 p.refresh=()=>{refreshes++};p.refreshPackage=()=>{packageRefreshes++}
 p._hidden=false
 p.data.shipment={refreshSupported:true};p.data.cooldown=0
 p.data.packageShipments=[{packageId:1,refreshSupported:true,cooldown:0},{packageId:2,refreshSupported:true,cooldown:30}]
 p.autoRefreshOnce();p.autoRefreshOnce()
 assert.equal(refreshes,1)
 assert.equal(packageRefreshes,1,'cooling-down package is skipped')
})

test('P1-9 PAYMENT_REVIEW cannot enter aftersale apply, existing case still viewable',()=>{
 const p=page('/pages/order-detail/index.js')
 p.orderNo='NO-P1'
 nav=''
 p.data.order={paymentStatus:'PAID',orderStatus:'PAYMENT_REVIEW'};p.data.aftersaleCase=null
 p.goAftersale();assert.equal(nav,'')
 p.data.aftersaleCase={id:3}
 p.goAftersale();assert.match(nav,/pages\/aftersale\/index/)
 const {canApply}=require(root+'/utils/aftersale')
 assert.equal(canApply({paymentStatus:'PAID',orderStatus:'PAYMENT_REVIEW'},null),false)
 const wxml=require('fs').readFileSync(root+'/pages/order-detail/index.wxml','utf8')
 assert.match(wxml,/PAYMENT_REVIEW' && !aftersaleCase/)
 assert.match(wxml,/merchantWechatId/)
 const env=require(root+'/config/env')
 assert.equal(Object.hasOwn(env,'merchantWechatId'),true)
})

test('P1-10 expired login guides to re-login on add-cart and checkout submit',()=>{
 const fs=require('fs')
 const product=fs.readFileSync(root+'/pages/product/index.js','utf8')
 assert.match(product,/e\.statusCode===401/)
 assert.match(product,/登录已过期/)
 const checkout=fs.readFileSync(root+'/pages/checkout/index.js','utf8')
 assert.match(checkout,/e\.statusCode===401/)
 assert.match(checkout,/提交编号已保留/)
})

test('P1-4/P1-7/P1-8 already-fixed surfaces stay present',()=>{
 const fs=require('fs')
 const detail=fs.readFileSync(root+'/pages/order-detail/index.wxml','utf8')
 assert.match(detail,/packageShipments/,'multi-package shipments rendered')
 assert.match(detail,/取消订单/,'consumer cancel entry rendered')
 const orderApi=fs.readFileSync(root+'/api/order.js','utf8')
 assert.match(orderApi,/\/cancel/)
})

test('catalog cards remain visible without observer callbacks',async t=>{
 const api=require(root+'/api/product')
 t.mock.method(api,'listProducts',async()=>ok({items:[{id:110},{id:109},{id:108}],hasMore:false}))
 const p=page('/pages/index/index.js')
 p.data.cardFx=true
 await p.refreshCatalog()
 assert.deepEqual(p.data.products.map(x=>x.id),[110,109,108])
 const css=require('fs').readFileSync(root+'/styles/motion.wxss','utf8')
 assert.doesNotMatch(css,/\.fx-card\s*\{[^}]*opacity:\s*0/)
})

test('share details work before approval and link to the matching formal order',async t=>{
 storage.set('fahuo_consumer_access_token','share-test')
 t.after(()=>storage.delete('fahuo_consumer_access_token'))
 const rows=[{id:1,salesOrderNo:'OTHER'},{id:2,status:'PENDING_REVIEW',amountInput:25}]
 t.mock.method(require(root+'/api/share-order'),'listMyShareOrders',async()=>ok(rows))
 t.mock.method(require(root+'/api/share-order'),'getShareOrder',async id=>ok(rows.find(r=>String(r.id)===String(id))))
 const list=page('/pages/orders/index.js')
 list._token='share-test'
 await list.loadShareOrders(list._seq)
 list.openShare({currentTarget:{dataset:{id:2}}})
 assert.equal(nav,'/pages/share-detail/index?id=2')
 const detail=page('/pages/share-detail/index.js')
 detail.onLoad({id:'2'})
 await detail.onShow()
 assert.equal(detail.data.order.amountInputText,'25.00')
 assert.equal(detail.data.order.salesOrderNo,'')
 detail.onHide()
 rows[1].salesOrderNo='ORDER-2'
 await detail.onShow()
 detail.openOrder()
 assert.equal(nav,'/pages/order-detail/index?orderNo=ORDER-2')
})

test('reopening a share link starts a new order while retries keep the same key',async t=>{
 const api=require(root+'/api/share-order')
 t.mock.method(api,'getShareLink',async()=>ok({existingOrder:{id:99,status:'PENDING_PAYMENT'},
  variants:[{skuId:1,available:true}]}))
 t.mock.method(require(root+'/api/address'),'getAddresses',async()=>ok([{id:3}]))
 const keys=[]
 t.mock.method(api,'createShareOrder',async data=>{
  keys.push(data.idempotencyKey)
  if(keys.length===1) throw Error('timeout')
  return ok({order:{id:keys.length,status:'PENDING_REVIEW'}})
 })
 wx.showModal=o=>o.success({confirm:true})
 t.after(()=>{delete wx.showModal})
 for(let i=0;i<2;i++){
  const p=page('/pages/share-order/index.js')
  p.ensureLogin=async()=>{}
  await p.onLoad({code:'abcdefghijkl'})
  assert.equal(p.data.displayOrder,null)
  assert.equal(p.data.selectedAddressId,3)
  // Hot-start reuse: reloading the same page instance must blank the
  // previous form and drop its submission key.
  p.setData({amount:'99',remark:'old'})
  p._idempotencyKey='stale-key'
  await p.load()
  assert.equal(p.data.amount,'')
  assert.equal(p.data.remark,'')
  assert.equal(p._idempotencyKey,null)
  p.setData({amount:'12',selectedSkuId:1})
  if(i===0) await p.submit()
  await p.submit()
  assert.equal(p.data.displayOrder.id,i+2)
 }
 assert.ok(keys[0])
 assert.equal(keys[0],keys[1])
 assert.notEqual(keys[1],keys[2])
})

test('share submission only allows available variants and never auto-pays a duplicate',async t=>{
 const api=require(root+'/api/share-order')
 const {linkView,validateAmount}=require(root+'/utils/share-order')
 assert.equal(validateAmount('21474836.48').ok,false)
 assert.equal(validateAmount('21474836.47').ok,true)
 const p=page('/pages/share-order/index.js')
 const link=linkView({productName:'商品',variants:[{skuId:1,available:false},{skuId:2,available:true,sizeName:'M'}]})
 p.setData({link,code:'abcdefghijkl',amount:'88',selectedAddressId:3,
  addresses:[{id:3,recipientName:'张三',phone:'13800138000',province:'浙江',city:'杭州',district:'西湖',detailAddress:'测试路'}]})
 p.selectVariant({currentTarget:{dataset:{id:1}}})
 assert.equal(p.data.selectedSkuId,null)
 p.selectVariant({currentTarget:{dataset:{id:2}}})
 let submitted,paid=false,confirmation=''
 t.mock.method(api,'createShareOrder',async data=>{
  submitted=data
  return ok({duplicate:true,order:{id:7,amountInput:12,status:'PENDING_PAYMENT'}})
 })
 const orderPage=page('/pages/share-order/index.js')
 orderPage.setData(p.data)
 orderPage.ensureLogin=async()=>{}
 orderPage.pay=async()=>{paid=true}
 wx.showModal=o=>{confirmation=o.content;o.success({confirm:true})}
 t.after(()=>{delete wx.showModal})
 await orderPage.submit()
 assert.match(confirmation,/88.00/)
 assert.match(confirmation,/测试路/)
 assert.equal(submitted.skuId,2)
 assert.equal(submitted.amount,'88.00')
 assert.equal(orderPage.data.displayOrder.amountDueText,'12.00')
 assert.equal(paid,false)
})

test('share payment verifies server amount, order and phase before launching',async t=>{
 const api=require(root+'/api/share-order')
 const launch={shareOrderId:9,status:'PENDING_PAYMENT',purpose:'INITIAL',amountDue:25,mock:true}
 t.mock.method(api,'startSharePayment',async()=>ok(launch))
 let calls=0
 t.mock.method(api,'mockSharePaySuccess',async()=>{calls++;return ok({shareOrderId:9,status:'PENDING_REVIEW'})})
 const modulePath=require.resolve(root+'/utils/share-payment')
 delete require.cache[modulePath]
 t.after(()=>{delete require.cache[modulePath]})
 const {payShareOrder,paymentMessage}=require(modulePath)
 await assert.rejects(payShareOrder(8,'25.00','PENDING_PAYMENT'))
 await assert.rejects(payShareOrder(9,'24.00','PENDING_PAYMENT'))
 launch.purpose='PRICE_DIFF'
 await assert.rejects(payShareOrder(9,'25.00','PENDING_PAYMENT'))
 assert.equal(calls,0)
 launch.purpose='INITIAL'
 assert.equal((await payShareOrder(9,'25.00','PENDING_PAYMENT')).status,'PENDING_REVIEW')
 assert.equal(calls,1)
 assert.match(paymentMessage({status:'PENDING_PAYMENT'}),/请勿重复支付/)
})

test('price difference displays the net amount and waits for confirmation',async t=>{
 const {shareOrderView}=require(root+'/utils/share-order')
 const raw={id:47,status:'PRICE_CONFIRMING',paidAmount:80,amountApproved:90,freight:5,reviewRemark:'运费调整'}
 const settled=shareOrderView({...raw,paidAmount:95,priceConfirmedAt:'2026-01-01'})
 assert.ok(settled.converting)
 assert.equal(settled.canPay,false)
 assert.equal(settled.canCancel,false)
 const api=require(root+'/api/share-order')
 const confirm=t.mock.method(api,'confirmSharePrice',async()=>ok(raw))
 const orders=page('/pages/orders/index.js')
 orders.setData({shareOrders:[shareOrderView(raw)]})
 let message
 wx.showModal=o=>{message=o.content;o.success({confirm:false})}
 t.after(()=>{delete wx.showModal})
 await orders.confirmPrice({currentTarget:{dataset:{id:47,accept:'true'}}})
 assert.match(message,/补差 ¥15.00/)
 assert.match(message,/运费调整/)
 assert.equal(confirm.mock.callCount(),0)
})

test('share detail offers cancel and price confirmation like the order list',async t=>{
 storage.set('fahuo_consumer_access_token','share-test')
 t.after(()=>storage.delete('fahuo_consumer_access_token'))
 const api=require(root+'/api/share-order')
 let raw={id:47,status:'PRICE_CONFIRMING',paidAmount:80,amountApproved:90,freight:5,amountInput:80,reviewRemark:'运费调整'}
 t.mock.method(api,'getShareOrder',async()=>ok(raw))
 t.mock.method(api,'confirmSharePrice',async()=>{raw={...raw,priceConfirmedAt:'2026-01-01T00:00:00'};return ok(raw)})
 t.mock.method(api,'startSharePayment',async()=>ok({shareOrderId:47,status:'PRICE_CONFIRMING',purpose:'PRICE_DIFF',amountDue:15,mock:true}))
 t.mock.method(api,'mockSharePaySuccess',async()=>{raw={...raw,status:'PAID',paidAmount:95};return ok({shareOrderId:47,status:'PAID'})})
 t.mock.method(api,'cancelShareOrder',async()=>{raw={...raw,status:'CANCELLED'};return ok(raw)})
 wx.showModal=o=>o.success({confirm:true})
 t.after(()=>{delete wx.showModal})
 delete require.cache[require.resolve(root+'/utils/share-payment')]
 const detail=page('/pages/share-detail/index.js')
 detail.onLoad({id:'47'})
 await detail.onShow()
 assert.equal(detail.data.order.canConfirmPrice,true)
 await detail.confirmPrice({currentTarget:{dataset:{accept:'true'}}})
 assert.equal(detail.data.order.status,'PAID')
 raw={id:48,status:'PENDING_PAYMENT',amountInput:25}
 detail.onLoad({id:'48'})
 await detail.refresh()
 assert.equal(detail.data.order.canPay,true)
 assert.equal(detail.data.order.canCancel,true)
 await detail.cancelShare()
 assert.equal(detail.data.order.status,'CANCELLED')
})

test('share-order payment refreshes the submitted order by id',async t=>{
 const api=require(root+'/api/share-order')
 const {shareOrderView}=require(root+'/utils/share-order')
 t.mock.method(api,'getShareOrder',async id=>ok({id,status:'PENDING_REVIEW',amountInput:25}))
 t.mock.method(api,'startSharePayment',async()=>ok({shareOrderId:9,status:'PENDING_PAYMENT',purpose:'INITIAL',amountDue:25,mock:true}))
 t.mock.method(api,'mockSharePaySuccess',async()=>ok({shareOrderId:9,status:'PENDING_REVIEW'}))
 delete require.cache[require.resolve(root+'/utils/share-payment')]
 const p=page('/pages/share-order/index.js')
 p.setData({displayOrder:shareOrderView({id:9,status:'PENDING_PAYMENT',amountInput:25})})
 await p.pay()
 assert.equal(p.data.displayOrder.id,9)
 assert.equal(p.data.displayOrder.status,'PENDING_REVIEW')
 assert.equal(p.data.error,'')
 assert.equal(p.data.paying,false)
})

test('product price area: activity notice independent, price states mutually exclusive',()=>{
 const fs=require('node:fs')
 const wxml=fs.readFileSync(root+'/pages/product/index.wxml','utf8')
 const lines=wxml.split('\n').map(s=>s.trim()).filter(s=>
  s.includes('activityNotice')||s.includes('priceLoading')||s.includes('priceQuote')||s.includes('priceError')||s.includes('请选择具体规格查看价格'))
 // 活动提示独立 wx:if，价格区是完整的 if/elif/elif/else 互斥链
 assert.match(lines[0],/wx:if="\{\{activityNotice\}\}"/)
 assert.match(lines[1],/wx:if="\{\{priceLoading\}\}"/)
 assert.match(lines[2],/wx:elif="\{\{priceQuote\}\}"/)
 assert.match(lines[2],/priceSourceLabel/)
 assert.match(lines[3],/wx:elif="\{\{priceError\}\}"/)
 assert.match(lines[4],/wx:else/)
 // 按模板指令语义模拟渲染
 const render=s=>{
  const out=[]
  if(s.activityNotice)out.push('activity')
  if(s.priceLoading)out.push('loading')
  else if(s.priceQuote)out.push('price:'+s.priceQuote.priceSourceLabel)
  else if(s.priceError)out.push('error')
  else out.push('choose')
  return out
 }
 assert.deepEqual(render({activityNotice:'直播活动价已命中',priceQuote:{priceSourceLabel:'直播活动价'}}),['activity','price:直播活动价'])
 assert.deepEqual(render({activityNotice:'活动已失效',priceQuote:{priceSourceLabel:'规格价'}}),['activity','price:规格价'])
 assert.deepEqual(render({activityNotice:'活动提示',priceLoading:true}),['activity','loading'])
 assert.deepEqual(render({activityNotice:'活动提示',priceError:'报价失败'}),['activity','error'])
 assert.deepEqual(render({activityNotice:'活动提示'}),['activity','choose'])
 assert.deepEqual(render({priceLoading:true}),['loading'])
 assert.deepEqual(render({priceQuote:{priceSourceLabel:'商品统一价'}}),['price:商品统一价'])
 assert.deepEqual(render({priceError:'报价失败'}),['error'])
 assert.deepEqual(render({}),['choose'])
})

test('livestream quote hit, expired fallback, ordinary quote and failure keep price source',async()=>{
 const api=require(root+'/api/product'),price=require(root+'/api/pricing')
 api.getSku=id=>Promise.resolve(ok({id,productId:1,stockLevel:'LOW_STOCK',quantityAvailable:true}))
 const setup=activityId=>{
  const p=page('/pages/product/index.js')
  p.data.product={id:1,images:[]}
  p.data.skus=[{id:5,colorName:'红',sizeName:'M',stockLevel:'LOW_STOCK'}]
  p.data.selectedSku=p.data.skus[0]
  p.data.selectedColor='红';p.data.selectedSize='M'
  p.data.livestreamActivityId=activityId
  return p
 }
 // 直播命中：活动提示与直播价同时存在
 price.quotePrices=()=>Promise.resolve(ok({items:[{productId:1,skuId:5,quantity:1,livestreamActivityId:9,livestreamPrice:80,priceAvailable:true,unitPrice:80,lineAmount:80,priceSource:'LIVESTREAM_ACTIVITY'}]}))
 let p=setup('9');await p.loadPriceQuote(5,1)
 assert.match(p.data.activityNotice,/直播活动价已命中/)
 assert.equal(p.data.priceQuote.unitPriceText,'80.00')
 assert.equal(p.data.priceQuote.priceSourceLabel,'直播活动价')
 assert.equal(p.data.priceLoading,false)
 // 活动过期回落：提示失效且按普通价报价
 let calls=0
 price.quotePrices=()=>++calls===1
  ?Promise.reject(Object.assign(new Error('活动不存在'),{code:'LIVESTREAM_ACTIVITY_NOT_FOUND'}))
  :Promise.resolve(ok({items:[{productId:1,skuId:5,quantity:1,priceAvailable:true,unitPrice:100,lineAmount:100,priceSource:'SKU_BASE'}]}))
 p=setup('9');await p.loadPriceQuote(5,1)
 assert.match(p.data.activityNotice,/已失效/)
 assert.equal(p.data.priceQuote.unitPriceText,'100.00')
 assert.equal(p.data.priceQuote.priceSourceLabel,'规格价')
 assert.equal(p.data.livestreamActivityId,'')
 // 普通报价无活动提示
 price.quotePrices=()=>Promise.resolve(ok({items:[{productId:1,skuId:5,quantity:1,priceAvailable:true,unitPrice:100,lineAmount:100,priceSource:'PRODUCT_BASE'}]}))
 p=setup('');await p.loadPriceQuote(5,1)
 assert.equal(p.data.activityNotice,'')
 assert.equal(p.data.priceQuote.priceSourceLabel,'商品统一价')
 // 报价失败：错误态且无价格
 price.quotePrices=()=>Promise.reject(new Error('报价服务不可用'))
 p=setup('');await p.loadPriceQuote(5,1)
 assert.equal(p.data.priceQuote,null)
 assert.match(p.data.priceError,/报价服务不可用/)
 assert.equal(p.data.priceLoading,false)
})

test('share-order privacy rejection never calls chooseAddress and preserves address',()=>{
 const p=page('/pages/share-order/index.js')
 const manual={recipientName:'原收货人',phone:'13800138000',province:'浙江',city:'杭州',district:'西湖',detailAddress:'原地址',postalCode:''}
 p.setData({manual:{...manual},manualVisible:true,addressSource:'MANUAL',selectedAddressId:3})
 let chooseCalls=0,toasts=[]
 wx.chooseAddress=()=>{chooseCalls++}
 wx.showToast=o=>{toasts.push(o.title)}
 // 拒绝隐私授权：chooseAddress 零次，原地址不变，提示手填
 wx.requirePrivacyAuthorize=o=>o.fail({errMsg:'requirePrivacyAuthorize:fail'})
 p.importWechatAddress()
 assert.equal(chooseCalls,0)
 assert.deepEqual(p.data.manual,manual)
 assert.equal(p.data.selectedAddressId,3)
 assert.match(toasts.join(' '),/未同意隐私协议，可手动填写/)
 // 同意后只调用一次 chooseAddress，取消选择不覆盖原地址
 wx.requirePrivacyAuthorize=o=>o.success()
 wx.chooseAddress=o=>{chooseCalls++;o.fail({errMsg:'chooseAddress:fail cancel'})}
 p.importWechatAddress()
 assert.equal(chooseCalls,1)
 assert.deepEqual(p.data.manual,manual)
 assert.equal(p.data.selectedAddressId,3)
 // 同意且选中地址：导入成功
 wx.chooseAddress=o=>{chooseCalls++;o.success({userName:'新收货人',telNumber:'13900139000',provinceName:'江苏',cityName:'南京',countyName:'鼓楼',detailInfo:'新地址',postalCode:'210000'})}
 p.importWechatAddress()
 assert.equal(chooseCalls,2)
 assert.equal(p.data.manual.recipientName,'新收货人')
 assert.equal(p.data.addressSource,'WECHAT_IMPORT')
 delete wx.chooseAddress;delete wx.requirePrivacyAuthorize
 wx.showToast=()=>{}
})

// 管理后台竞态守卫契约（C 批 #8/#9/#13），借本作业在 CI 中运行
require('./test-admin-race-guards.cjs')
// P1 第二批管理端退款按钮判定，借本作业在 CI 中运行
require('./test-admin-refund-gate.cjs')
test('unknown payment result only re-queries the same order, never a new form or payment',async t=>{
 const api=require(root+'/api/share-order')
 const {shareOrderView}=require(root+'/utils/share-order')
 let queries=0,payments=0,creates=0,links=0
 const queriedIds=[]
 t.mock.method(api,'getShareOrder',async id=>{
  queries++;queriedIds.push(id)
  if(queries<3) throw Error('timeout')
  return ok({id,status:'PENDING_REVIEW',amountInput:25,paidAmount:25})
 })
 t.mock.method(api,'createShareOrder',async()=>{creates++;return ok({order:{id:10,status:'PENDING_PAYMENT'}})})
 t.mock.method(api,'getShareLink',async()=>{links++;return ok({variants:[{skuId:1,available:true}]})})
 t.mock.method(api,'startSharePayment',async()=>{payments++;return ok({shareOrderId:9,status:'PENDING_PAYMENT',purpose:'INITIAL',amountDue:25,mock:true})})
 t.mock.method(api,'mockSharePaySuccess',async()=>ok({shareOrderId:9,status:'PENDING_REVIEW'}))
 delete require.cache[require.resolve(root+'/utils/share-payment')]
 const p=page('/pages/share-order/index.js')
 p.ensureLogin=async()=>{}
 p.setData({code:'abcdefghijkl',link:{productName:'商品',variants:[{skuId:1,available:true}]},
  displayOrder:shareOrderView({id:9,status:'PENDING_PAYMENT',amountInput:25})})
 await p.pay()
 assert.equal(payments,1)
 assert.equal(p.data.verifyOrderId,9)
 assert.match(p.data.verifyError,/请勿重新下单或再次支付/)
 assert.equal(p.data.error,'')
 assert.equal(p.data.displayOrder.id,9)
 // Stale link reload, resubmit and repay are all blocked while unverified.
 await p.load()
 assert.equal(links,0)
 assert.equal(p.data.verifyOrderId,9)
 p.setData({amount:'25',selectedSkuId:1,selectedAddressId:3,
  addresses:[{id:3,recipientName:'张三',phone:'13800138000',province:'浙江',city:'杭州',district:'西湖',detailAddress:'测试路'}]})
 await p.submit()
 await p.continuePay()
 assert.equal(creates,0)
 assert.equal(payments,1)
 assert.equal(p.data.verifyOrderId,9)
 await p.retryVerify()
 assert.equal(p.data.verifyOrderId,null)
 assert.equal(p.data.displayOrder.id,9)
 assert.equal(p.data.displayOrder.status,'PENDING_REVIEW')
 assert.deepEqual(queriedIds,[9,9,9])
 const wxml=require('node:fs').readFileSync(root+'/pages/share-order/index.wxml','utf8')
 assert.match(wxml,/verifyError[\s\S]*bindtap="retryVerify"[\s\S]*bindtap="goMyShareOrders"/)
 assert.doesNotMatch(wxml,/verifyError[^<]*bindtap="load"/)
})

test('share entry events distinguish card re-entry from payment and background returns',async t=>{
 const api=require(root+'/api/share-order')
 const {shareOrderView}=require(root+'/utils/share-order')
 const linkCodes=[]
 t.mock.method(api,'getShareLink',async code=>{linkCodes.push(code);return ok({productName:code,variants:[{skuId:1,available:true}]})})
 t.mock.method(require(root+'/api/address'),'getAddresses',async()=>ok([{id:3}]))
 let appConfig
 global.App=x=>{appConfig=x}
 delete require.cache[require.resolve(root+'/app.js')]
 require(root+'/app.js')
 const app={...appConfig,globalData:structuredClone(appConfig.globalData)}
 global.getApp=()=>app
 t.after(()=>{delete global.getApp;delete global.App})
 const p=page('/pages/share-order/index.js')
 p.ensureLogin=async()=>{}
 // Cold start from a card: App.onShow marks entry, onLoad consumes it,
 // page onShow must not load a second time.
 app.onShow({path:'pages/share-order/index',query:{code:'code-a'},scene:1007})
 await p.onLoad({code:'code-a'})
 await p.onShow()
 assert.deepEqual(linkCodes,['code-a'])
 // Draft + retry key survive plain hide/show (background, address, payment sheets).
 p.setData({amount:'66',remark:'draft'})
 p._idempotencyKey='retry-key'
 p.onHide();await p.onShow()
 assert.equal(p.data.amount,'66')
 assert.equal(p.data.remark,'draft')
 assert.equal(p._idempotencyKey,'retry-key')
 assert.deepEqual(linkCodes,['code-a'])
 // Current order survives plain hide/show too.
 p.setData({displayOrder:shareOrderView({id:9,status:'PENDING_REVIEW',amountInput:25})})
 p.onHide();await p.onShow()
 assert.equal(p.data.displayOrder.id,9)
 // Non-share foreground scene records no entry.
 app.onShow({path:'pages/share-order/index',query:{code:'code-a'},scene:1001})
 await p.onShow()
 assert.equal(p.data.displayOrder.id,9)
 // Same card re-entry on a reused page: blank new form, same code.
 app.onShow({path:'pages/share-order/index',query:{code:'code-a'},scene:1008})
 await p.onShow()
 assert.equal(p.data.code,'code-a')
 assert.equal(p.data.displayOrder,null)
 assert.equal(p.data.amount,'')
 assert.equal(p._idempotencyKey,null)
 // Different card on a reused page: blank form for the new code.
 p.setData({amount:'88',displayOrder:shareOrderView({id:10,status:'PENDING_PAYMENT',amountInput:88})})
 app.onShow({path:'pages/share-order/index',query:{code:'code-b'},scene:1044})
 await p.onShow()
 assert.equal(p.data.code,'code-b')
 assert.equal(p.data.displayOrder,null)
 assert.equal(p.data.amount,'')
 assert.deepEqual(linkCodes,['code-a','code-a','code-b'])
})

function shareApp(t){
 let appConfig
 global.App=x=>{appConfig=x}
 delete require.cache[require.resolve(root+'/app.js')]
 require(root+'/app.js')
 const app={...appConfig,globalData:structuredClone(appConfig.globalData)}
 global.getApp=()=>app
 t.after(()=>{delete global.getApp;delete global.App})
 return app
}
const shareAddress={id:3,recipientName:'张三',phone:'13800138000',province:'浙江',city:'杭州',district:'西湖',detailAddress:'测试路'}

test('stale share link responses cannot overwrite a newer entry',async t=>{
 const api=require(root+'/api/share-order')
 const app=shareApp(t)
 const pending=new Map()
 t.mock.method(api,'getShareLink',code=>{const d=deferred();pending.set(code,d);return d.promise})
 t.mock.method(require(root+'/api/address'),'getAddresses',async()=>ok([shareAddress]))
 const submitted=[]
 t.mock.method(api,'createShareOrder',async data=>{submitted.push(data);return ok({order:{id:20,status:'PENDING_REVIEW',amountInput:88}})})
 wx.showModal=o=>o.success({confirm:true})
 t.after(()=>{delete wx.showModal})
 const tick=()=>new Promise(r=>setImmediate(r))
 const p=page('/pages/share-order/index.js')
 p.ensureLogin=async()=>{}
 // A hangs, B opens on the same reused page and loads first.
 const loadA=p.onLoad({code:'code-a'})
 await tick()
 app.onShow({path:'pages/share-order/index',query:{code:'code-b'},scene:1007})
 const loadB=p.onShow()
 await tick()
 pending.get('code-b').resolve(ok({productName:'商品B',variants:[{skuId:2,available:true,sizeName:'M'}]}))
 await loadB
 assert.equal(p.data.code,'code-b')
 assert.equal(p.data.link.productName,'商品B')
 assert.equal(p.data.invalid,false)
 p.setData({amount:'88',selectedSkuId:2})
 // A succeeds late: product, form and busy state stay with B.
 pending.get('code-a').resolve(ok({productName:'商品A',variants:[{skuId:1,available:true,sizeName:'S'}]}))
 await loadA
 assert.equal(p.data.code,'code-b')
 assert.equal(p.data.link.productName,'商品B')
 assert.equal(p.data.amount,'88')
 assert.equal(p.data.selectedSkuId,2)
 assert.equal(p.data.loading,false)
 await p.submit()
 assert.equal(submitted.length,1)
 assert.equal(submitted[0].shareCode,'code-b')
 assert.equal(submitted[0].skuId,2)
 assert.equal(submitted[0].amount,'88.00')
 assert.equal(p.data.displayOrder.id,20)
 // A errors late (404): B stays valid and error-free.
 const p2=page('/pages/share-order/index.js')
 p2.ensureLogin=async()=>{}
 const loadA2=p2.onLoad({code:'code-a'})
 await tick()
 app.onShow({path:'pages/share-order/index',query:{code:'code-b'},scene:1008})
 const loadB2=p2.onShow()
 await tick()
 pending.get('code-b').resolve(ok({productName:'商品B',variants:[{skuId:2,available:true}]}))
 await loadB2
 const notFound=Error('not found');notFound.statusCode=404
 pending.get('code-a').resolve(Promise.reject(notFound))
 await loadA2
 assert.equal(p2.data.link.productName,'商品B')
 assert.equal(p2.data.invalid,false)
 assert.equal(p2.data.error,'')
 // Same code re-entry is a new entry: the first response is stale.
 const p3=page('/pages/share-order/index.js')
 p3.ensureLogin=async()=>{}
 const first=p3.onLoad({code:'code-a'})
 await tick()
 const firstPending=pending.get('code-a')
 app.onShow({path:'pages/share-order/index',query:{code:'code-a'},scene:1044})
 const second=p3.onShow()
 await tick()
 pending.get('code-a').resolve(ok({productName:'新入口',variants:[{skuId:5,available:true}]}))
 await second
 firstPending.resolve(ok({productName:'旧入口',variants:[{skuId:1,available:true}]}))
 await first
 assert.equal(p3.data.code,'code-a')
 assert.equal(p3.data.link.productName,'新入口')
 assert.equal(p3.data.link.variants[0].skuId,5)
})

test('invalid or missing share link does not hide the next valid entry',async t=>{
 const api=require(root+'/api/share-order')
 const app=shareApp(t)
 t.mock.method(api,'getShareLink',async code=>{
  if(code==='code-dead') return ok({valid:false})
  if(code==='code-404'){const e=Error('gone');e.statusCode=404;throw e}
  return ok({productName:'有效商品',variants:[{skuId:2,available:true}]})
 })
 t.mock.method(require(root+'/api/address'),'getAddresses',async()=>ok([shareAddress]))
 const p=page('/pages/share-order/index.js')
 p.ensureLogin=async()=>{}
 await p.onLoad({code:'code-dead'})
 assert.equal(p.data.invalid,true)
 app.onShow({path:'pages/share-order/index',query:{code:'code-b'},scene:1007})
 await p.onShow()
 assert.equal(p.data.invalid,false)
 assert.equal(p.data.link.productName,'有效商品')
 assert.equal(p.data.loading,false)
 const p2=page('/pages/share-order/index.js')
 p2.ensureLogin=async()=>{}
 await p2.onLoad({code:'code-404'})
 assert.equal(p2.data.invalid,true)
 app.onShow({path:'pages/share-order/index',query:{code:'code-b'},scene:1096})
 await p2.onShow()
 assert.equal(p2.data.invalid,false)
 assert.equal(p2.data.link.productName,'有效商品')
})

test('stale verify, payment, modal, submit and address callbacks cannot touch a newer entry',async t=>{
 const api=require(root+'/api/share-order')
 const {shareOrderView}=require(root+'/utils/share-order')
 const app=shareApp(t)
 t.mock.method(api,'getShareLink',async code=>ok({productName:code,variants:[{skuId:2,available:true}]}))
 const addressCalls=[]
 t.mock.method(require(root+'/api/address'),'getAddresses',()=>{
  const d=deferred();addressCalls.push(d);return d.promise
 })
 const tick=()=>new Promise(r=>setImmediate(r))
 const openB=async p=>{
  app.onShow({path:'pages/share-order/index',query:{code:'code-b'},scene:1007})
  const loading=p.onShow()
  await tick()
  addressCalls[addressCalls.length-1].resolve(ok([{...shareAddress,id:5}]))
  await loading
  assert.equal(p.data.code,'code-b')
  assert.equal(p.data.selectedAddressId,5)
 }
 // Old order verification resolving late must not replace B's form.
 const verify=deferred()
 let orderQueries=0
 t.mock.method(api,'getShareOrder',()=>{orderQueries++;return verify.promise})
 const p=page('/pages/share-order/index.js')
 p.ensureLogin=async()=>{}
 p.setData({code:'code-a',verifyOrderId:9,verifyError:'待核实',
  displayOrder:shareOrderView({id:9,status:'PENDING_PAYMENT',amountInput:25})})
 const verifying=p.retryVerify()
 await tick()
 await openB(p)
 verify.resolve(ok({id:9,status:'PENDING_REVIEW',amountInput:25}))
 await verifying
 assert.equal(p.data.link.productName,'code-b')
 assert.equal(p.data.displayOrder,null)
 assert.equal(p.data.verifyOrderId,null)
 assert.equal(p.data.verifyError,'')
 assert.equal(p.data.verifying,false)
 // Old payment finishing late must not re-query or display its order on B.
 let payments=0
 const launch=deferred()
 t.mock.method(api,'startSharePayment',()=>{payments++;return launch.promise})
 t.mock.method(api,'mockSharePaySuccess',async()=>ok({shareOrderId:9,status:'PENDING_REVIEW'}))
 delete require.cache[require.resolve(root+'/utils/share-payment')]
 const p2=page('/pages/share-order/index.js')
 p2.ensureLogin=async()=>{}
 p2.setData({code:'code-a',displayOrder:shareOrderView({id:9,status:'PENDING_PAYMENT',amountInput:25})})
 const paying=p2.pay()
 await openB(p2)
 launch.resolve(ok({shareOrderId:9,status:'PENDING_PAYMENT',purpose:'INITIAL',amountDue:25,mock:true}))
 await paying
 assert.equal(payments,1)
 assert.equal(orderQueries,1)
 assert.equal(p2.data.displayOrder,null)
 assert.equal(p2.data.paying,false)
 // Old confirmation modal must not submit anything to B.
 let creates=0,modal,createImpl=async()=>ok({order:{id:30,status:'PENDING_REVIEW'}})
 t.mock.method(api,'createShareOrder',data=>{creates++;return createImpl(data)})
 wx.showModal=o=>{modal=o}
 t.after(()=>{delete wx.showModal})
 const p3=page('/pages/share-order/index.js')
 p3.ensureLogin=async()=>{}
 const loadA3=p3.onLoad({code:'code-a'})
 await tick();addressCalls[addressCalls.length-1].resolve(ok([shareAddress]))
 await loadA3
 p3.setData({amount:'25',selectedSkuId:2})
 const submitting=p3.submit()
 await openB(p3)
 modal.success({confirm:true})
 await submitting
 assert.equal(creates,0)
 assert.equal(p3.data.displayOrder,null)
 assert.equal(p3.data.submitting,false)
 // Old create resolving late must not display or auto-pay on B.
 const create=deferred()
 createImpl=()=>create.promise
 wx.showModal=o=>o.success({confirm:true})
 const p4=page('/pages/share-order/index.js')
 p4.ensureLogin=async()=>{}
 const loadA4=p4.onLoad({code:'code-a'})
 await tick();addressCalls[addressCalls.length-1].resolve(ok([shareAddress]))
 await loadA4
 p4.setData({amount:'25',selectedSkuId:2})
 const submitting4=p4.submit()
 await tick()
 await openB(p4)
 create.resolve(ok({order:{id:31,status:'PENDING_PAYMENT',amountInput:25}}))
 await submitting4
 assert.equal(creates,1)
 assert.equal(payments,1)
 assert.equal(p4.data.displayOrder,null)
 assert.equal(p4.data.submitting,false)
 // Old address list resolving late must not replace B's addresses.
 const p5=page('/pages/share-order/index.js')
 p5.ensureLogin=async()=>{}
 const loadA5=p5.onLoad({code:'code-a'})
 await tick()
 const staleAddresses=addressCalls[addressCalls.length-1]
 await openB(p5)
 staleAddresses.resolve(ok([shareAddress]))
 await loadA5
 assert.equal(p5.data.selectedAddressId,5)
 assert.equal(p5.data.addresses[0].id,5)
})

test('share link reload button retries with the original code, not the tap event',async t=>{
 const api=require(root+'/api/share-order')
 const codes=[]
 t.mock.method(api,'getShareLink',async code=>{
  codes.push(code)
  if(codes.length===1) throw Error('网络异常，请重试')
  return ok({productName:'保温杯',variants:[{skuId:1,available:true,sizeName:'M'}]})
 })
 t.mock.method(require(root+'/api/address'),'getAddresses',async()=>ok([shareAddress]))
 const p=page('/pages/share-order/index.js')
 p.ensureLogin=async()=>{}
 await p.onLoad({code:'A4Mv3fiBCbxr'})
 assert.equal(p.data.error,'网络异常，请重试')
 assert.equal(p.data.link,null)
 // WeChat passes the tap event as the first argument to the bound handler.
 await p.reloadLink({type:'tap',currentTarget:{dataset:{}},detail:{}})
 assert.deepEqual(codes,['A4Mv3fiBCbxr','A4Mv3fiBCbxr'])
 assert.equal(p.data.code,'A4Mv3fiBCbxr')
 assert.equal(p.data.error,'')
 assert.equal(p.data.link.productName,'保温杯')
 assert.equal(p.data.loading,false)
 const wxml=require('node:fs').readFileSync(root+'/pages/share-order/index.wxml','utf8')
 assert.match(wxml,/bindtap="reloadLink">重新加载/)
 assert.doesNotMatch(wxml,/bindtap="load"/)
})
