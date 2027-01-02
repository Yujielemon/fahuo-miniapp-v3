const test=require('node:test')
const assert=require('node:assert/strict')
const root=__dirname+'/../miniprogram/'
const list=require(root+'utils/order-list')
const read=path=>require('node:fs').readFileSync(root+'pages/'+path,'utf8')
test('five visible tabs keep historical states in All',()=>{
 assert.deepEqual(list.tabs.map(t=>t.label),['全部','待付款','待发货','已发货','售后'])
 for(const category of ['REVIEW','CLOSED','COMPLETED']){
  assert.equal(list.filter(category),'ALL')
  assert.equal(list.buildDisplay([{category,orderNo:'x'}],[],'ALL')[0].category,category)
 }
 assert.match(read('orders/index.wxss'),/position: sticky/)
})
test('badge counts include unconverted shares once and flag incomplete history',()=>{
 const shares=[{id:1,status:'PENDING_PAYMENT'},{id:2,status:'PAID'},{id:3,salesOrderNo:'x',formalCategory:'WAIT_SHIP'}]
 assert.deepEqual(list.badges({UNPAID:1,WAIT_SHIP:2},shares,false),{UNPAID:'2',WAIT_SHIP:'3'})
 assert.equal(list.badges({UNPAID:1},shares,true).UNPAID,'2+')
 assert.equal(list.badges({UNPAID:120},[],false).UNPAID,'99+')
})
test('profile editor is optional and contains a single phone authorization',()=>{
 const xml=read('account/index.wxml')
 assert.equal(xml.match(/open-type="getPhoneNumber"/g).length,1)
 assert.match(xml,/wx:if="{{loggedIn&&profile&&editingProfile}}"/)
 assert.match(xml,/bindtap="toggleProfile"/)
 assert.match(xml,/bindtap="importAddress"/)
})
test('editor starts collapsed and requires an authenticated profile',()=>{
 let page
 global.wx={}
 global.Page=config=>{page=config}
 require(root+'pages/account/index')
 page.setData=patch=>Object.assign(page.data,patch)
 page.toggleProfile()
 assert.equal(page.data.editingProfile,false)
 page.setData({loggedIn:true,profile:{customerNo:'1'}})
 page.toggleProfile()
 assert.equal(page.data.editingProfile,true)
 page.toggleProfile()
 assert.equal(page.data.editingProfile,false)
})
