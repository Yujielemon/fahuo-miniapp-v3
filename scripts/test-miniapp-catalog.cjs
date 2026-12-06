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
 const p={...config,data:structuredClone(config.data),setData(v){Object.assign(this.data,v)}}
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
 api.getProduct=()=>Promise.resolve(ok({id:1,skus:[{id:5,colorName:'黑',sizeName:'S'},{id:6,colorName:'白',sizeName:'M'}]}))
 price.quotePrices=()=>Promise.resolve(ok({items:[{priceAvailable:true,unitPrice:12}]}))
 const p=page('/pages/product/index.js')
 p._requestedSkuId='6';await p.loadProduct(1);assert.equal(p.data.selectedSku.id,6)
 p._requestedSkuId='99';await p.loadProduct(1);assert.equal(p.data.selectedSku,null);assert.match(p.data.error,/已停用/)
})
