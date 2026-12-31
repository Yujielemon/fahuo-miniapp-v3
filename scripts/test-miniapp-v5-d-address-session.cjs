// V5 D (Issue #99, R14): address form account-switch assertions that the
// V4-A session suite only named in test titles. Every scenario drives the
// real miniprogram/pages/address/index.js, performs a genuine account
// switch (storeAuthSession bumps the session epoch) or logout, and then
// asserts BOTH the visible form/list content under the new account AND the
// exact write-call counts (writes are never replayed under the new account).
const test = require('node:test')
const assert = require('node:assert/strict')
const path = require('node:path')
const root = path.resolve(__dirname, '../miniprogram')
const storage = new Map()
let toasts = [], modals = [], chooseCallback = null
global.wx = {
  getStorageSync: k => storage.get(k),
  setStorageSync: (k, v) => storage.set(k, v),
  removeStorageSync: k => storage.delete(k),
  showToast: o => toasts.push(o.title),
  showModal: o => { modals.push(o); if (o.success) o.success({ confirm: true }) },
  navigateTo: () => {},
  navigateBack: () => {},
  stopPullDownRefresh() {},
  requirePrivacyAuthorize: o => o.success(),
  // Captured, not answered: the test switches account before invoking it.
  chooseAddress: o => { chooseCallback = o },
}
const req = require(root + '/utils/request')
const api = require(root + '/api/address')
const ok = data => ({ code: 'SUCCESS', data })
function deferred() { let resolve, reject; const promise = new Promise((r, j) => { resolve = r; reject = j }); return { promise, resolve, reject } }
function page() {
  let config
  global.Page = x => { config = x }
  delete require.cache[require.resolve(root + '/pages/address/index.js')]
  require(root + '/pages/address/index.js')
  return { ...config, data: structuredClone(config.data), setData(v) { Object.assign(this.data, v) }, getOpenerEventChannel: () => null }
}
const loginAs = t => req.storeAuthSession({ accessToken: t, refreshToken: t + '-r' })
const rotate = t => storage.set('fahuo_consumer_access_token', t) // same epoch
function reset(t) { storage.clear(); toasts = []; modals = []; chooseCallback = null; if (t) loginAs(t) }
const tick = () => new Promise(r => setImmediate(r))
const emptyForm = { recipientName: '', phone: '', province: '', city: '', district: '', detailAddress: '', postalCode: '', isDefault: false }
const addrA = { id: 11, recipientName: '甲用户', phone: '13800000001', province: '山东省', city: '济南市', district: '历下区', detailAddress: '甲路1号', postalCode: '250000', isDefault: true }
const addrB = { id: 22, recipientName: '乙用户', phone: '13800000002', province: '浙江省', city: '杭州市', district: '西湖区', detailAddress: '乙路2号', postalCode: '310000', isDefault: true }
const formA = { recipientName: '甲新址', phone: '13800000003', province: '山东省', city: '青岛市', district: '市南区', detailAddress: '甲新路3号', postalCode: '', isDefault: false }
const formB = { recipientName: '乙新址', phone: '13800000004', province: '浙江省', city: '宁波市', district: '海曙区', detailAddress: '乙新路4号', postalCode: '', isDefault: false }

// List reads follow the account that is current when the read is issued:
// A sees [addrA], B sees [addrB]. Reads are counted per account token.
function mockListByAccount(reads) {
  api.getAddresses = () => {
    const token = req.getAccessToken()
    reads.push(token)
    return Promise.resolve(ok(token && token.startsWith('b') ? [addrB] : [addrA]))
  }
}

test('address switch during create: write once, new account sees own list and empty form, then can save own form', async () => {
  reset('a1'); const reads = []; mockListByAccount(reads)
  const d = deferred(); const creates = []
  api.createAddress = form => { creates.push({ ...form }); return creates.length === 1 ? d.promise : Promise.resolve(ok({ id: 33, ...form })) }
  api.updateAddress = () => { throw new Error('update must not be called') }
  const p = page(); p._hidden = false; await p.loadAddresses()
  assert.deepEqual(p.data.addresses, [addrA])
  p.showCreateForm(); p.setData({ form: { ...formA } })
  const run = p.saveAddress(); await tick()
  assert.equal(creates.length, 1); assert.deepEqual(creates[0], formA)
  assert.equal(p.data.saving, true)
  // Genuine switch while A's create is in flight; A then succeeds late.
  loginAs('b1'); d.resolve(ok({ id: 12, ...formA })); await run
  assert.equal(creates.length, 1, 'A write must not replay under B')
  assert.equal(p.data.saving, false)
  assert.deepEqual(p.data.addresses, [addrB], 'list must be re-read under B, not A result')
  assert.equal(p.data.formVisible, false)
  assert.deepEqual(p.data.form, emptyForm, 'A form content must not leak into B')
  assert.equal(p.data.editingId, null)
  assert.ok(!toasts.includes('地址已保存'), 'no saved toast under B for A write')
  assert.ok(reads.includes('b1'), 'a read under the new account must happen')
  // B can now create its own address exactly once, with B payload only.
  p.showCreateForm(); assert.equal(p.data.formVisible, true)
  p.setData({ form: { ...formB } })
  await p.saveAddress()
  assert.equal(creates.length, 2); assert.deepEqual(creates[1], formB)
  assert.deepEqual(p.data.form, emptyForm); assert.equal(p.data.formVisible, false)
  assert.deepEqual(p.data.addresses, [addrB])
})

test('address switch during update: update once with A id, B save creates instead of updating A row', async () => {
  reset('a1'); const reads = []; mockListByAccount(reads)
  const d = deferred(); const updates = [], creates = []
  api.updateAddress = (id, form) => { updates.push({ id, form: { ...form } }); return d.promise }
  api.createAddress = form => { creates.push({ ...form }); return Promise.resolve(ok({ id: 44, ...form })) }
  const p = page(); p._hidden = false; await p.loadAddresses()
  p.editAddress({ currentTarget: { dataset: { id: addrA.id } } })
  assert.equal(p.data.editingId, addrA.id); assert.equal(p.data.form.recipientName, '甲用户')
  p.setData({ form: { ...p.data.form, detailAddress: '甲改后路9号' } })
  const run = p.saveAddress(); await tick()
  assert.equal(updates.length, 1); assert.equal(updates[0].id, addrA.id)
  assert.equal(updates[0].form.detailAddress, '甲改后路9号')
  loginAs('b1'); d.resolve(ok({ ...addrA, detailAddress: '甲改后路9号' })); await run
  assert.equal(updates.length, 1, 'update must not replay under B')
  assert.equal(creates.length, 0)
  assert.deepEqual(p.data.addresses, [addrB])
  assert.equal(p.data.editingId, null, 'A editing id must be dropped')
  assert.deepEqual(p.data.form, emptyForm)
  assert.equal(p.data.formVisible, false); assert.equal(p.data.saving, false)
  // Saving under B after opening a fresh form is a create, never an
  // update against A's row id left over from before the switch.
  p.showCreateForm(); p.setData({ form: { ...formB } }); await p.saveAddress()
  assert.equal(creates.length, 1); assert.deepEqual(creates[0], formB)
  assert.equal(updates.length, 1)
})

test('address switch with unsaved edit form open: onShow under B clears form, zero writes', async () => {
  reset('a1'); const reads = []; mockListByAccount(reads)
  let writes = 0
  api.createAddress = () => { writes++; return Promise.resolve(ok({ id: 1 })) }
  api.updateAddress = () => { writes++; return Promise.resolve(ok({ id: 1 })) }
  const p = page(); p._hidden = false; await p.loadAddresses()
  p.editAddress({ currentTarget: { dataset: { id: addrA.id } } })
  p.inputField({ currentTarget: { dataset: { field: 'recipientName' } }, detail: { value: '甲未保存改名' } })
  assert.equal(p.data.form.recipientName, '甲未保存改名')
  loginAs('b1'); await p.onShow()
  assert.deepEqual(p.data.addresses, [addrB])
  assert.equal(p.data.formVisible, false)
  assert.deepEqual(p.data.form, emptyForm, 'unsaved A edits must not survive the switch')
  assert.equal(p.data.editingId, null)
  // A stray save tap with no form open under B writes nothing.
  await p.saveAddress()
  assert.equal(writes, 0)
})

test('address switch during setDefault/delete: each write once, list re-read under B, no replay', async () => {
  reset('a1'); const reads = []; mockListByAccount(reads)
  const d1 = deferred(), d2 = deferred(); const defaults = [], deletes = []
  api.setDefaultAddress = id => { defaults.push(id); return d1.promise }
  api.deleteAddress = id => { deletes.push(id); return d2.promise }
  const p = page(); p._hidden = false; await p.loadAddresses()
  const run1 = p.makeDefault({ currentTarget: { dataset: { id: addrA.id } } }); await tick()
  assert.deepEqual(defaults, [addrA.id]); assert.equal(p.data.saving, true)
  loginAs('b1'); d1.resolve(ok(null)); await run1; await tick(); await tick()
  assert.deepEqual(defaults, [addrA.id], 'setDefault must not replay under B')
  assert.deepEqual(p.data.addresses, [addrB]); assert.equal(p.data.saving, false)
  // Delete under B, then switch back to a third account mid-write.
  const run2 = p.removeAddress({ currentTarget: { dataset: { id: addrB.id } } }); await tick()
  assert.equal(modals.length, 1); assert.deepEqual(deletes, [addrB.id])
  loginAs('a9'); d2.resolve(ok(null)); await run2; await tick(); await tick()
  assert.deepEqual(deletes, [addrB.id], 'delete must not replay under the next account')
  assert.deepEqual(p.data.addresses, [addrA], 'list follows the newest account')
  assert.equal(p.data.saving, false)
})

test('address import: switch during WeChat chooser rejects prefill; rotation accepts it', async () => {
  reset('a1'); const reads = []; mockListByAccount(reads)
  const p = page(); p._hidden = false; await p.loadAddresses()
  p.importWechat(); assert.ok(chooseCallback, 'chooser must be invoked')
  loginAs('b1')
  chooseCallback.success({ userName: '甲导入', telNumber: '13800000005', provinceName: '山东省', cityName: '济南市', countyName: '历下区', detailInfo: '甲导入路5号', postalCode: '250000' })
  assert.equal(p.data.formVisible, false, 'A import must not open a form under B')
  assert.deepEqual(p.data.form, emptyForm)
  assert.ok(toasts.includes('登录状态已变化，请重新导入'))
  // Same-session rotation (epoch unchanged) still accepts the prefill,
  // proving the guard is epoch-based, not token-string-based.
  await p.onShow(); assert.deepEqual(p.data.addresses, [addrB])
  chooseCallback = null; p.importWechat(); assert.ok(chooseCallback)
  rotate('b2')
  chooseCallback.success({ userName: '乙导入', telNumber: '13800000006', provinceName: '浙江省', cityName: '杭州市', countyName: '西湖区', detailInfo: '乙导入路6号', postalCode: '310000' })
  assert.equal(p.data.formVisible, true)
  assert.equal(p.data.form.recipientName, '乙导入')
  assert.equal(p.data.form.detailAddress, '乙导入路6号')
  assert.equal(p.data.editingId, null)
})

test('address double save/mutate taps: exactly one write each', async () => {
  reset('a1'); const reads = []; mockListByAccount(reads)
  const d = deferred(); let creates = 0, defaults = 0
  api.createAddress = () => { creates++; return d.promise }
  api.setDefaultAddress = () => { defaults++; return Promise.resolve(ok(null)) }
  const p = page(); p._hidden = false; await p.loadAddresses()
  p.showCreateForm(); p.setData({ form: { ...formA } })
  const run = p.saveAddress()
  const again = p.saveAddress() // saving guard: ready() is false
  await tick(); assert.equal(creates, 1, 'second tap must not write again')
  d.resolve(ok({ id: 55, ...formA })); await run; await again
  assert.equal(creates, 1); assert.equal(p.data.saving, false)
  const m1 = p.makeDefault({ currentTarget: { dataset: { id: addrA.id } } })
  const m2 = p.makeDefault({ currentTarget: { dataset: { id: addrA.id } } })
  await Promise.all([m1, m2])
  assert.equal(defaults, 1, 'concurrent mutate taps write once')
})

test('address logout during create: write once, list and form cleared, login required', async () => {
  reset('a1'); const reads = []; mockListByAccount(reads)
  const d = deferred(); let creates = 0
  api.createAddress = () => { creates++; return d.promise }
  const p = page(); p._hidden = false; await p.loadAddresses()
  p.showCreateForm(); p.setData({ form: { ...formA } })
  const run = p.saveAddress(); await tick(); assert.equal(creates, 1)
  req.clearAuthSession(); d.resolve(ok({ id: 66, ...formA })); await run
  assert.equal(creates, 1)
  assert.deepEqual(p.data.addresses, [])
  assert.deepEqual(p.data.form, emptyForm)
  assert.equal(p.data.formVisible, false)
  assert.equal(p.data.editingId, null)
  assert.equal(p.data.loginRequired, true)
  assert.equal(p.data.saving, false)
  assert.ok(!toasts.includes('地址已保存'))
})
