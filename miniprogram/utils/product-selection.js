const norm=v=>typeof v==='string'?v:''
const stock=s=>s&&Number.isInteger(s.availableQuantity)&&s.availableQuantity>=0?Math.min(999,s.availableQuantity):null
const unique=(items,key)=>[...new Set(items.map(s=>norm(s[key])))]
const same=(s,color,size)=>norm(s.colorName)===color&&norm(s.sizeName)===size
function options(skus,key,subset){
 return unique(skus,key).map(value=>{
  const rows=subset.filter(s=>norm(s[key])===value)
  return {value,label:value|| (key==='colorName'?'未标注颜色':'未标注尺码'),disabled:!rows.length,soldOut:rows.length>0&&rows.every(s=>stock(s)===0)}
 })
}
function selection(skus,color,size,preferred){
 const candidates=skus.filter(s=>same(s,color,size))
 const selectedSku=candidates.find(s=>String(s.id)===String(preferred))||(candidates.length===1?candidates[0]:null)
 const colors=options(skus,'colorName',skus)
 const sizes=options(skus,'sizeName',skus.filter(s=>norm(s.colorName)===color))
 return {selectedColor:color,selectedSize:size,selectedSku,candidates,colorOptions:colors,sizeOptions:sizes,
  showColors:colors.length>1||colors.some(x=>x.value!==''),showSizes:sizes.length>1||sizes.some(x=>x.value!=='')}
}
function initial(skus,requested){
 const first=requested||skus.find(s=>stock(s)>0)||skus[0]
 if(!first)return selection(skus,'','',null)
 return selection(skus,norm(first.colorName),norm(first.sizeName),requested?requested.id:null)
}
function gallery(product,sku){
 return [...new Set([sku&&sku.imageUrl,product&&product.coverImage,...((product&&product.images)||[]).map(x=>x.imageUrl)].filter(x=>typeof x==='string'&&x.trim()))]
}
function extra(raw){
 try{
  const v=typeof raw==='string'?JSON.parse(raw):raw
  if(Array.isArray(v))return v.filter(x=>x&&typeof x==='object').map((x,i)=>({label:String(x.label||x.name||('规格'+(i+1))),value:String(x.value??x.text??'')})).filter(x=>x.value)
  if(v&&typeof v==='object')return Object.keys(v).filter(k=>!['color','colorName','size','sizeName','颜色','尺码'].includes(k)).map(k=>({label:k,value:String(v[k]??'')}))
 }catch(_){}
 return []
}
function quoteMatches(line,productId,skuId,quantity,activityId){
 const scope=x=>x==null||x===''?'':String(x)
 return !!line&&String(line.productId)===String(productId)&&String(line.skuId)===String(skuId)&&Number(line.quantity)===quantity&&scope(line.livestreamActivityId)===scope(activityId)
}
const money=v=>v!=null&&v!==''&&Number.isFinite(Number(v))&&Number(v)>=0
module.exports={norm,stock,selection,initial,gallery,extra,quoteMatches,money}
