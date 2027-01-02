const {stockLevelOf,stockLabel,bestLevel}=require('./stock-level')
const norm=v=>typeof v==='string'?v:''
// Tier only (V7-028): consumers never see the exact sellable quantity.
const stock=s=>stockLevelOf(s)
const hasStock=s=>stock(s)==='IN_STOCK'||stock(s)==='LOW_STOCK'
const unique=(items,key)=>[...new Set(items.map(s=>norm(s[key])))]
const same=(s,color,size)=>norm(s.colorName)===color&&norm(s.sizeName)===size
function options(skus,key,subset){
 return unique(skus,key).map(value=>{
  const rows=subset.filter(s=>norm(s[key])===value)
  const level=bestLevel(rows)
  return {value,label:value|| (key==='colorName'?'未标注颜色':'未标注尺码'),disabled:!rows.length,soldOut:level==='SOLD_OUT',stockLevel:level,stockLabel:stockLabel(level)}
 })
}
function selection(skus,color,size,preferred){
 // 只展示实际存在的颜色/尺码组合：不存在的尺码直接隐藏，不再灰色占位
 if(skus.length&&!skus.some(s=>norm(s.colorName)===color)){
  const first=skus.find(hasStock)||skus[0]
  color=norm(first.colorName)
 }
 const colorRows=skus.filter(s=>norm(s.colorName)===color)
 if(colorRows.length&&!colorRows.some(s=>norm(s.sizeName)===size)){
  // 切换颜色后当前尺码不存在：自动选中该颜色第一个可用尺码
  const first=colorRows.find(hasStock)||colorRows[0]
  size=norm(first.sizeName)
 }
 const candidates=skus.filter(s=>same(s,color,size)).map(s=>({...s,stockLevel:stock(s),stockLabel:stockLabel(stock(s))}))
 const selectedSku=candidates.find(s=>String(s.id)===String(preferred))||(candidates.length===1?candidates[0]:null)
 const colors=options(skus,'colorName',skus).filter(x=>!x.disabled)
 const sizes=options(colorRows,'sizeName',colorRows).filter(x=>!x.disabled)
 return {selectedColor:color,selectedSize:size,selectedSku,candidates,colorOptions:colors,sizeOptions:sizes,
  showColors:colors.length>1||colors.some(x=>x.value!==''),showSizes:sizes.length>1||sizes.some(x=>x.value!=='')}
}
function initial(skus,requested){
 const first=requested||skus.find(hasStock)||skus[0]
 if(!first)return selection(skus,'','',null)
 return selection(skus,norm(first.colorName),norm(first.sizeName),requested?requested.id:null)
}
function gallery(product,sku){
 return [...new Set([sku&&sku.imageUrl,product&&product.coverImage,...((product&&product.images)||[]).map(x=>x.imageUrl)].filter(x=>typeof x==='string'&&x.trim()))]
}
// Specification JSON is merchant-entered: never render internal-looking
// keys (cost / supplier / internal notes) to consumers (V7-037), and
// cap count/length so a bloated spec cannot break the layout.
const INTERNAL_SPEC_KEY=/内部|成本|供应商|进价|底价|备注|internal|cost|supplier|remark|note/i
function extra(raw){
 try{
  const v=typeof raw==='string'?JSON.parse(raw):raw
  const clean=rows=>rows.filter(x=>x.value&&!INTERNAL_SPEC_KEY.test(x.label))
   .slice(0,12).map(x=>({label:x.label.slice(0,32),value:x.value.slice(0,128)}))
  if(Array.isArray(v))return clean(v.filter(x=>x&&typeof x==='object').map((x,i)=>({label:String(x.label||x.name||('规格'+(i+1))),value:String(x.value??x.text??'')})))
  if(v&&typeof v==='object')return clean(Object.keys(v).filter(k=>!['color','colorName','size','sizeName','颜色','尺码'].includes(k)).map(k=>({label:k,value:String(v[k]??'')})))
 }catch(_){}
 return []
}
function quoteMatches(line,productId,skuId,quantity,activityId){
 const scope=x=>x==null||x===''?'':String(x)
 return !!line&&String(line.productId)===String(productId)&&String(line.skuId)===String(skuId)&&Number(line.quantity)===quantity&&scope(line.livestreamActivityId)===scope(activityId)
}
const money=v=>v!=null&&v!==''&&Number.isFinite(Number(v))&&Number(v)>=0
module.exports={norm,stock,hasStock,selection,initial,gallery,extra,quoteMatches,money}
