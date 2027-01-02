const test = require('node:test')
const assert = require('node:assert/strict')
const root = __dirname + '/../miniprogram/'
const ok = data => ({ code: 'SUCCESS', data })
let config, epoch = 1, modal, creates, create, read, addresses
global.Page = value => { config = value }
global.wx = {
  showToast() {}, navigateTo() {}, showModal(o) { modal = o },
  chooseAddress(o) { o.success({ userName: 'imported', detailInfo: 'room' }) }
}
Object.assign(require(root+'utils/request'), {
  getAccessToken: () => 'token', getSessionEpoch: () => epoch
})
Object.assign(require(root+'api/share-order'), {
  createShareOrder: body => { creates++; return create(body) },
  getShareOrder: id => read(id),
  getShareLink: async () => ok({ valid: true, variants: [{ skuId: 4, available: true }] })
})
require(root+'api/address').getAddresses = () => addresses()
require(root+'pages/share-order/index')
const saved = { id: 7, isDefault: true, recipientName: 'demo' }
async function form() {
  creates = 0
  create = async () => ok({ order: { id: 8, status: 'PENDING_REVIEW' } })
  addresses = async () => ok([saved])
  const p = { ...config, data: { ...config.data }, setData(patch) { Object.assign(this.data, patch) } }
  await p.onLoad({ code: 'X' })
  p.setData({ amount: '99', selectedSkuId: 4 })
  return p
}
test('switch during confirmation clears the manual draft before any write', async () => {
  const p = await form()
  p.setData({ manualVisible:true, manual:{ recipientName:'demo', phone:'123456789', province:'p', city:'c', district:'d', detailAddress:'room' } })
  const task = p.submit()
  epoch++
  modal.success({ confirm:true })
  await task
  assert.equal(creates, 0)
  assert.equal(p.data.manual.recipientName, '')
})
test('session replacement during login stops the old submission', async () => {
  const p = await form()
  p.ensureLogin = async () => { epoch++ }
  const task = p.submit()
  modal.success({ confirm:true })
  await task
  assert.equal(creates, 0)
})
test('late create response cannot display an order under another account', async () => {
  const p = await form()
  create = async () => { epoch++; return ok({ order:{ id:8, status:'PENDING_REVIEW' } }) }
  const task = p.submit()
  modal.success({ confirm:true })
  await task
  assert.equal(creates, 1)
  assert.equal(p.data.displayOrder, null)
})
for (const action of ['showManual','importWechatAddress','selectAddress']) {
  test('late default does not replace '+action, async () => {
    const p = await form()
    let finish
    addresses = () => new Promise(resolve => { finish = resolve })
    const pending = p.loadAddresses()
    p[action]({ currentTarget:{ dataset:{ id:7 } } })
    finish(ok([{ id:9, isDefault:true }, { ...saved, isDefault:false }]))
    await pending
    assert.equal(p.data.manualVisible, action!=='selectAddress')
    if (action==='selectAddress') assert.equal(p.data.selectedAddressId,7)
    if (action==='importWechatAddress') assert.equal(p.data.manual.recipientName,'imported')
    assert.equal(p.data.addresses.length,2)
  })
}
for (const mode of ['success','timeout','wrong order']) {
  test('return from orders rechecks original id: '+mode, async () => {
    const p = await form()
    p.setData({ displayOrder:{ id:8, status:'PENDING_PAYMENT', canPay:true } })
    const queries = []
    read = async id => {
      queries.push(id)
      if (mode==='timeout') throw Error('timeout')
      return ok({ id:mode==='success'?8:9, status:'PENDING_REVIEW' })
    }
    p.goMyShareOrders()
    p.onHide()
    await p.onShow()
    assert.deepEqual(queries,[8])
    assert.equal(p.data.displayOrder.id,8)
    if (mode==='success') assert.equal(p.data.displayOrder.status,'PENDING_REVIEW')
    else assert.equal(p.data.verifyOrderId,8)
    await p.submit()
    assert.equal(creates,0)
  })
}
test('a failed return check blocks payment until the same order is retrieved', async () => {
  const p = await form()
  p.setData({ displayOrder:{ id:8, status:'PENDING_PAYMENT', canPay:true } })
  p.goMyShareOrders()
  read = async () => { throw Error('timeout') }
  await p.onShow()
  await p.continuePay()
  assert.equal(p.data.verifyOrderId,8)
  read = async id => ok({ id, status:'PENDING_REVIEW' })
  await p.retryVerify()
  assert.equal(p.data.verifyOrderId,null)
  assert.equal(p.data.displayOrder.id,8)
  assert.equal(p.data.displayOrder.status,'PENDING_REVIEW')
  assert.equal(creates,0)
})
test('unloading behind a confirmation prevents the abandoned form from submitting', async () => {
  const p = await form()
  const task = p.submit()
  p.onUnload()
  modal.success({ confirm:true })
  await task
  assert.equal(creates,0)
})
test('one purchasable variant, whole-order amount, quantity and confirmed address',async()=>{
  const p=await form()
  p.setData({link:{...p.data.link,maxQuantity:999}})
  p.changeQuantity({currentTarget:{dataset:{delta:1}}})
  let sent
  create=async b=>{sent=b;return ok({order:{id:8,status:'PENDING_REVIEW',quantity:2}})}
  const task=p.submit()
  assert.match(modal.content,/× 2/)
  modal.success({confirm:true})
  await task
  assert.equal(sent.amount,'99.00')
  assert.equal(sent.quantity,2)
  assert.equal(sent.recipientName,'demo')
  assert.equal(p.data.displayOrder.quantity,2)
})
test('new entry selects the sole available variant and older servers stay single-unit',async()=>{
  const p=await form()
  await p.load('X')
  assert.equal(p.data.selectedSkuId,4)
  p.changeQuantity({currentTarget:{dataset:{delta:1}}})
  assert.equal(p.data.quantity,1)
})
test('changed address requires a fresh selection, with no automatic resubmit',async()=>{
  const p=await form()
  addresses=async()=>ok([{...saved,recipientName:'changed'}])
  create=async()=>{throw {statusCode:409,code:'SHARE_ADDRESS_CHANGED'}}
  const task=p.submit()
  modal.success({confirm:true})
  await task
  assert.equal(p.data.selectedAddressId,null)
  assert.equal(p.data.addresses[0].recipientName,'changed')
  assert.equal(p.data.addressExpanded,true)
  assert.equal(p.data.amount,'99')
  assert.equal(creates,1)
})
test('manual address storage disclosed before confirmation',async()=>{
  const p=await form()
  p.setData({manualVisible:true,manual:{recipientName:'demo',phone:'123456789',province:'p',city:'c',district:'d',detailAddress:'room'}})
  const task=p.submit()
  assert.match(modal.content,/保存到地址簿/)
  modal.success({confirm:false})
  await task
  assert.equal(creates,0)
})
test('a different server quantity never launches automatic payment',async()=>{
  const p=await form()
  p.setData({link:{...p.data.link,maxQuantity:999},quantity:3})
  let payments=0
  p.pay=async()=>{payments++}
  create=async()=>ok({order:{id:8,status:'PENDING_PAYMENT',quantity:1,amountInput:99}})
  const task=p.submit()
  modal.success({confirm:true})
  await task
  assert.equal(payments,0)
  assert.equal(p.data.verifyOrderId,8)
})
test('new order is explicit and resets the completed form after confirmation',async()=>{
  const p=await form()
  p.setData({displayOrder:{id:8,status:'PAID'},quantity:3})
  p.newOrder()
  modal.success({confirm:false})
  assert.equal(p.data.displayOrder.id,8)
  p.newOrder()
  modal.success({confirm:true})
  assert.equal(p.data.displayOrder,null)
  assert.equal(p.data.quantity,1)
  assert.equal(p.data.amount,'')
})
test('typing quantity updates the confirmation before blur and enforces limits',async()=>{
  const p=await form()
  p.setData({link:{...p.data.link,maxQuantity:999}})
  p.inputQuantity({detail:{value:'12'}})
  assert.equal(p.data.quantity,12)
  p.inputQuantity({detail:{value:''}})
  assert.equal(p.data.quantity,null)
  p.changeQuantity({currentTarget:{dataset:{}},detail:{value:'1000'}})
  assert.equal(p.data.quantity,999)
})
