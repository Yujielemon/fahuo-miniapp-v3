const TYPE_LABELS={100001:'已揽收',100002:'揽收失败',100003:'已分配快递员',200001:'运输中',300001:'派送动态',300002:'开始派送',300003:'物流平台报告签收',300004:'签收失败',400001:'运单取消',400002:'运单滞留'}
function localTime(value){
 if(!value)return ''
 return String(value).replace('T',' ').slice(0,19)
}
function trackTime(seconds){
 const n=Number(seconds)
 if(!Number.isFinite(n)||n<=0)return '时间待同步'
 const d=new Date(n*1000+8*60*60*1000)
 return Number.isNaN(d.getTime())?'时间待同步':d.toISOString().slice(0,19).replace('T',' ')
}
function decorateTracks(rows){
 if(!Array.isArray(rows))return []
 return rows.slice(0,200).map((row,i)=>({key:String(i)+'-'+String(row.time),time:Number(row.time),displayTime:trackTime(row.time),
  typeLabel:TYPE_LABELS[row.type]||'物流动态',description:typeof row.description==='string'&&row.description.trim()?row.description.trim().slice(0,120):'物流状态更新'}))
  .filter(x=>Number.isFinite(x.time)&&x.time>0).sort((a,b)=>b.time-a.time)
}
function providerLabel(provider){
 return provider==='WECHAT'?'微信物流助手':provider==='KUAIDI100'?'快递100':provider==='EXTERNAL'?'外部物流平台':'物流运单'
}
function syncLabel(status){
 return status==='SUCCESS'?'轨迹已同步':status==='QUERYING'?'正在查询':status==='FAILED'?'上次查询失败':status==='SUPERSEDED'?'查询结果已更新':status==='THROTTLED'?'查询频率受限':'尚未查询'
}
module.exports={localTime,trackTime,decorateTracks,providerLabel,syncLabel}
