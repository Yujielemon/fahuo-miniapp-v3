// P0-10 管理后台登录恢复并发行为测试
// 运行：node scripts/test-admin-auth-restore.cjs（需 fahuo-admin 已 npm ci，提供 typescript）
// 用项目自带 typescript 转译实际的 stores/auth.ts 与 api/auth-token.ts，
// 仅桩掉 vue/pinia 与 authApi（可控 Promise 延迟），断言刷新次数、导航结果、
// 最终用户与加载状态。导航守卫按 router/index.ts 的顺序模拟：
// 先 await restoreSession()，再以 isAuthenticated 决定放行或跳登录页。
const test = require('node:test')
const assert = require('node:assert/strict')
const fs = require('node:fs')
const path = require('node:path')

const repo = path.resolve(__dirname, '..')
const ts = require(path.join(repo, 'fahuo-admin/node_modules/typescript'))

function transpile(rel) {
  const source = fs.readFileSync(path.join(repo, rel), 'utf8')
  return ts.transpileModule(source, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
  }).outputText
}

function loadModule(code, requireStub, windowStub) {
  const mod = { exports: {} }
  // window 以参数注入而非全局，各场景并行运行也不串扰
  new Function('module', 'exports', 'require', 'window', code)(mod, mod.exports, requireStub, windowStub)
  return mod.exports
}

const tick = async (n = 5) => { for (let i = 0; i < n; i++) await new Promise(setImmediate) }

function deferred() {
  let resolve, reject
  const promise = new Promise((res, rej) => { resolve = res; reject = rej })
  return { promise, resolve, reject }
}

// 每场景全新加载 store + token 模块（会话代际、令牌、initialized 互不串扰）
function setup() {
  const storage = new Map()
  const windowStub = {
    sessionStorage: {
      getItem: (k) => (storage.has(k) ? storage.get(k) : null),
      setItem: (k, v) => storage.set(k, String(v)),
      removeItem: (k) => storage.delete(k),
    },
    addEventListener() {},
  }

  const calls = { refresh: [], login: [], logout: [] }
  const pending = { refresh: [], login: [], logout: [] }
  const authApi = {}
  for (const name of ['refresh', 'login', 'logout']) {
    authApi[name] = (arg) => {
      calls[name].push(arg)
      const d = deferred()
      pending[name].push(d)
      return d.promise
    }
  }

  const tokenMod = loadModule(transpile('fahuo-admin/src/api/auth-token.ts'), require, windowStub)
  const vueStub = {
    ref: (v) => ({ value: v }),
    computed: (fn) => ({ get value() { return fn() } }),
  }
  const piniaStub = { defineStore: (_id, setupFn) => () => setupFn() }
  const authMod = loadModule(transpile('fahuo-admin/src/stores/auth.ts'), (id) => {
    if (id === 'vue') return vueStub
    if (id === 'pinia') return piniaStub
    if (id === '../api/auth') return { authApi }
    if (id === '../api/auth-token') return tokenMod
    throw new Error('unexpected require: ' + id)
  }, windowStub)
  const auth = authMod.useAuthStore()

  // 模拟 router.beforeEach 对受保护路由的决定
  async function guard() {
    await auth.restoreSession()
    return auth.isAuthenticated.value ? 'allow' : 'login' // pinia 会解包 computed，桩里取 .value
  }
  const track = (p) => {
    const t = { settled: false, value: undefined }
    p.then((v) => { t.settled = true; t.value = v }, () => { t.settled = true })
    return t
  }
  return { auth, tokenMod, calls, pending, guard, track, storage }
}

const resultFor = (name) => ({
  accessToken: `access-${name}`,
  refreshToken: `refresh-${name}`,
  user: { id: name, username: name, permissions: [] },
})

test('并发恢复成功：只发一次刷新，两次导航都等同一结果后放行', async () => {
  const { auth, tokenMod, calls, pending, guard, track } = setup()
  tokenMod.setRefreshToken('refresh-old')
  const g1 = track(guard())
  const g2 = track(guard())
  await tick()
  assert.equal(calls.refresh.length, 1, '相同会话只发出一次恢复请求')
  assert.equal(g1.settled, false, '第一次导航等待恢复完成')
  assert.equal(g2.settled, false, '第二次导航不得提前按未登录处理')
  assert.equal(auth.initialized.value, false, '刷新完成前不得标记 initialized')
  assert.equal(auth.loading.value, true)
  pending.refresh[0].resolve(resultFor('A'))
  await tick()
  assert.equal(g1.value, 'allow')
  assert.equal(g2.value, 'allow', '第二次导航在恢复成功后放行，不跳登录页')
  assert.equal(auth.user.value.username, 'A')
  assert.equal(tokenMod.getAccessToken(), 'access-A')
  assert.equal(tokenMod.getRefreshToken(), 'refresh-A')
  assert.equal(auth.loading.value, false)
  assert.equal(auth.initialized.value, true)
  assert.equal(await guard(), 'allow')
  assert.equal(calls.refresh.length, 1, '恢复完成后不再重复刷新')
})

test('并发恢复失败：只发一次刷新，两次导航都等失败后跳登录且不重复刷新', async () => {
  const { auth, tokenMod, calls, pending, guard, track } = setup()
  tokenMod.setRefreshToken('refresh-old')
  const g1 = track(guard())
  const g2 = track(guard())
  await tick()
  assert.equal(calls.refresh.length, 1)
  assert.equal(g2.settled, false, '失败结果出来前第二次导航也不得提前决定')
  pending.refresh[0].reject(new Error('refresh expired'))
  await tick()
  assert.equal(g1.value, 'login')
  assert.equal(g2.value, 'login')
  assert.equal(auth.user.value, null)
  assert.equal(tokenMod.getAccessToken(), null)
  assert.equal(tokenMod.getRefreshToken(), null, '失败后清理刷新凭证')
  assert.equal(auth.loading.value, false)
  assert.equal(auth.initialized.value, true, '失败后标记完成，避免永久等待/重复刷新')
  assert.equal(await guard(), 'login')
  assert.equal(calls.refresh.length, 1, '后续导航不再重复刷新、无无限跳转')
})

test('无刷新凭证：正常结束，不发请求，跳登录', async () => {
  const { auth, calls, guard } = setup()
  assert.equal(await guard(), 'login')
  assert.equal(calls.refresh.length, 0)
  assert.equal(auth.user.value, null)
  assert.equal(auth.loading.value, false)
  assert.equal(auth.initialized.value, true)
  assert.equal(await guard(), 'login')
  assert.equal(calls.refresh.length, 0)
})

test('恢复期间登出：晚到的刷新成功不得把会话写回', async () => {
  const { auth, tokenMod, calls, pending, guard, track } = setup()
  tokenMod.setRefreshToken('refresh-old')
  const g1 = track(guard())
  await tick()
  assert.equal(calls.refresh.length, 1)
  const out = auth.logout()
  pending.logout[0].resolve()
  await out
  assert.equal(auth.user.value, null)
  assert.equal(auth.loading.value, false, '登出后加载状态不被在途恢复挂住')
  pending.refresh[0].resolve(resultFor('A'))
  await tick()
  assert.equal(g1.value, 'login', '登出后导航按未登录处理')
  assert.equal(auth.user.value, null, '晚到刷新不得恢复已退出会话')
  assert.equal(tokenMod.getAccessToken(), null)
  assert.equal(tokenMod.getRefreshToken(), null)
  assert.equal(auth.loading.value, false)
  assert.equal(auth.initialized.value, true)
})

test('恢复期间登出后刷新失败晚到：不抛错、不改状态', async () => {
  const { auth, tokenMod, pending, guard, track } = setup()
  tokenMod.setRefreshToken('refresh-old')
  const g1 = track(guard())
  await tick()
  const out = auth.logout()
  pending.logout[0].resolve()
  await out
  pending.refresh[0].reject(new Error('revoked'))
  await tick()
  assert.equal(g1.value, 'login')
  assert.equal(auth.user.value, null)
  assert.equal(auth.loading.value, false)
  assert.equal(auth.initialized.value, true)
})

test('切换账户：新登录完成后旧恢复晚到不得覆盖新会话', async () => {
  const { auth, tokenMod, calls, pending, guard, track } = setup()
  tokenMod.setRefreshToken('refresh-old')
  const g1 = track(guard())
  await tick()
  const loginB = auth.login({ username: 'B', password: 'x' })
  await tick()
  pending.login[0].resolve(resultFor('B'))
  await loginB
  assert.equal(auth.user.value.username, 'B')
  pending.refresh[0].resolve(resultFor('A'))
  await tick()
  assert.equal(auth.user.value.username, 'B', '旧恢复结果不得覆盖新账户')
  assert.equal(tokenMod.getAccessToken(), 'access-B')
  assert.equal(tokenMod.getRefreshToken(), 'refresh-B')
  assert.equal(auth.loading.value, false)
  assert.equal(auth.initialized.value, true)
  assert.equal(g1.value, 'allow')
  assert.equal(calls.refresh.length, 1)
  assert.equal(calls.login.length, 1)
})

test('旧任务 finally 与新任务交错：旧恢复先结束不得重置新登录的 loading/初始化', async () => {
  const { auth, tokenMod, pending, guard, track } = setup()
  tokenMod.setRefreshToken('refresh-old')
  const g1 = track(guard())
  await tick()
  const loginB = auth.login({ username: 'B', password: 'x' })
  await tick()
  assert.equal(auth.loading.value, true)
  pending.refresh[0].resolve(resultFor('A'))
  await tick()
  assert.equal(auth.loading.value, true, '旧恢复 finally 不得清掉新登录的 loading')
  assert.equal(auth.initialized.value, false, '旧恢复 finally 不得提前标记初始化完成')
  assert.equal(auth.user.value, null, '旧恢复结果丢弃，新登录未完成前无用户')
  assert.equal(g1.settled, false, '原导航等待新会话决定，不提前跳登录')
  pending.login[0].resolve(resultFor('B'))
  await loginB
  await tick()
  assert.equal(g1.value, 'allow')
  assert.equal(auth.user.value.username, 'B')
  assert.equal(auth.loading.value, false)
  assert.equal(auth.initialized.value, true)
})

test('旧登录 finally 与新登录交错：先发的登录晚到不得重置 loading 或覆盖用户', async () => {
  const { auth, tokenMod, pending } = setup()
  const loginA = auth.login({ username: 'A', password: 'x' })
  await tick()
  const loginB = auth.login({ username: 'B', password: 'x' })
  await tick()
  pending.login[0].resolve(resultFor('A'))
  await loginA
  await tick()
  assert.equal(auth.loading.value, true, '旧登录 finally 不得清掉新登录 loading')
  assert.equal(auth.user.value, null)
  pending.login[1].resolve(resultFor('B'))
  await loginB
  assert.equal(auth.user.value.username, 'B')
  assert.equal(tokenMod.getRefreshToken(), 'refresh-B')
  assert.equal(auth.loading.value, false)
  assert.equal(auth.initialized.value, true)
})

test('登录进行中导航：守卫等待登录结果，不发恢复请求、不提前跳登录', async () => {
  const { auth, calls, pending, guard, track } = setup()
  const loginB = auth.login({ username: 'B', password: 'x' })
  await tick()
  const g1 = track(guard())
  await tick()
  assert.equal(calls.refresh.length, 0, '登录中不另发恢复刷新')
  assert.equal(g1.settled, false, '导航等待登录完成再决定')
  pending.login[0].resolve(resultFor('B'))
  await loginB
  await tick()
  assert.equal(g1.value, 'allow')
  assert.equal(auth.user.value.username, 'B')
  assert.equal(auth.loading.value, false)
})

test('恢复被新登录取代且登录失败、旧恢复晚到成功：最终未登录且不再刷新', async () => {
  const { auth, tokenMod, calls, pending, guard, track } = setup()
  tokenMod.setRefreshToken('refresh-old')
  const g1 = track(guard())
  await tick()
  const loginB = auth.login({ username: 'B', password: 'x' })
  await tick()
  pending.login[0].reject(new Error('bad password'))
  await assert.rejects(loginB)
  pending.refresh[0].resolve(resultFor('A'))
  await tick()
  assert.equal(auth.user.value, null, '旧恢复不得在登录失败后把旧会话写回')
  assert.equal(tokenMod.getAccessToken(), null)
  assert.equal(tokenMod.getRefreshToken(), null)
  assert.equal(auth.loading.value, false)
  assert.equal(g1.value, 'login')
  assert.equal(await guard(), 'login')
  assert.equal(calls.refresh.length, 1, '不重复刷新')
  assert.equal(auth.initialized.value, true)
})


test('登录期间登出：晚到登录成功不得写回，等待中的导航跳登录', async () => {
  const { auth, tokenMod, pending, guard, track } = setup()
  const loginB = auth.login({ username: 'B', password: 'x' })
  await tick()
  const g1 = track(guard())
  await tick()
  const out = auth.logout()
  // 登录开始时已作废旧刷新凭证，登出无凭证可注销、直接返回
  await out
  assert.equal(auth.loading.value, false)
  pending.login[0].resolve(resultFor('B'))
  await loginB
  await tick()
  assert.equal(g1.value, 'login')
  assert.equal(auth.user.value, null, '登出后晚到的登录结果丢弃')
  assert.equal(tokenMod.getAccessToken(), null)
  assert.equal(tokenMod.getRefreshToken(), null)
  assert.equal(auth.loading.value, false)
  assert.equal(auth.initialized.value, true)
})

test('恢复失败后重新登录成功：不被失败标记挡住', async () => {
  const { auth, tokenMod, calls, pending, guard } = setup()
  tokenMod.setRefreshToken('refresh-old')
  const g1 = guard()
  await tick()
  pending.refresh[0].reject(new Error('expired'))
  assert.equal(await g1, 'login')
  const loginB = auth.login({ username: 'B', password: 'x' })
  await tick()
  pending.login[0].resolve(resultFor('B'))
  await loginB
  assert.equal(auth.user.value.username, 'B')
  assert.equal(await guard(), 'allow')
  assert.equal(calls.refresh.length, 1)
  assert.equal(auth.loading.value, false)
})

test('路由守卫先等恢复再判登录态（接线契约）', () => {
  const router = fs.readFileSync(path.join(repo, 'fahuo-admin/src/router/index.ts'), 'utf8')
  const guardAt = router.indexOf('router.beforeEach')
  assert.ok(guardAt >= 0)
  const body = router.slice(guardAt)
  assert.ok(body.indexOf('await auth.restoreSession()') >= 0)
  assert.ok(
    body.indexOf('await auth.restoreSession()') < body.indexOf('auth.isAuthenticated'),
    '守卫必须等 restoreSession 完成后再看 isAuthenticated')
})

test('退出后的新导航无需等待旧登录', async () => {
  const { auth, guard, track, pending } = setup()
  const old = auth.login({ username: 'B', password: 'x' })
  await tick()
  await auth.logout()
  const g = track(guard())
  await tick()
  const observed = g.value
  pending.login[0].resolve(resultFor('B'))
  await old
  assert.equal(observed, 'login')
})

// P0-10 复审补充覆盖：退出/切换账户后，等待中的导航由会话失效信号
// 唤醒并按当前会话重新判断；一律先在释放旧请求前断言导航已结束，
// 释放后再断言旧任务未改写用户/令牌/loading/initialized。
function assertAuthState(auth, tokenMod, expected) {
  assert.equal(auth.user.value?.username ?? null, expected.user)
  assert.equal(tokenMod.getAccessToken(), expected.access)
  assert.equal(tokenMod.getRefreshToken(), expected.refresh)
  assert.equal(auth.loading.value, expected.loading)
  assert.equal(auth.initialized.value, expected.initialized)
}
const loggedOutState = { user: null, access: null, refresh: null, loading: false, initialized: true }
const stateFor = (name) => ({
  user: name, access: `access-${name}`, refresh: `refresh-${name}`,
  loading: false, initialized: true,
})

test('退出前发起的导航等旧登录：退出后立即跳登录，旧登录成功晚到不改状态', async () => {
  const { auth, tokenMod, guard, track, pending } = setup()
  const old = auth.login({ username: 'B', password: 'x' })
  await tick()
  const g = track(guard())
  await tick()
  assert.equal(g.settled, false, '退出前导航等待当前登录')
  await auth.logout()
  await tick()
  assert.equal(g.value, 'login', '释放旧登录前导航已按已退出结束')
  assertAuthState(auth, tokenMod, loggedOutState)
  pending.login[0].resolve(resultFor('B'))
  await old
  await tick()
  assert.equal(g.value, 'login')
  assertAuthState(auth, tokenMod, loggedOutState)
})

test('退出前发起的导航等旧登录：退出后立即跳登录，旧登录失败晚到不改状态', async () => {
  const { auth, tokenMod, guard, track, pending } = setup()
  const old = auth.login({ username: 'B', password: 'x' })
  await tick()
  const g = track(guard())
  await tick()
  await auth.logout()
  await tick()
  assert.equal(g.value, 'login', '释放旧登录前导航已按已退出结束')
  pending.login[0].reject(new Error('bad password'))
  await assert.rejects(old)
  await tick()
  assert.equal(g.value, 'login')
  assertAuthState(auth, tokenMod, loggedOutState)
})

test('退出后的新导航无需等待旧登录失败', async () => {
  const { auth, tokenMod, guard, track, pending } = setup()
  const old = auth.login({ username: 'B', password: 'x' })
  await tick()
  await auth.logout()
  const g = track(guard())
  await tick()
  assert.equal(g.value, 'login', '释放旧登录前新导航已结束')
  pending.login[0].reject(new Error('network'))
  await assert.rejects(old)
  await tick()
  assertAuthState(auth, tokenMod, loggedOutState)
})

test('退出前发起的导航等恢复：服务端注销未返回即跳登录，旧刷新成功晚到不改状态', async () => {
  const { auth, tokenMod, calls, guard, track, pending } = setup()
  tokenMod.setRefreshToken('refresh-old')
  const g = track(guard())
  await tick()
  assert.equal(calls.refresh.length, 1)
  const out = auth.logout()
  await tick()
  assert.equal(g.value, 'login', '旧刷新与服务端注销都未释放前导航已结束')
  assertAuthState(auth, tokenMod, loggedOutState)
  pending.logout[0].resolve()
  await out
  pending.refresh[0].resolve(resultFor('A'))
  await tick()
  assert.equal(g.value, 'login')
  assertAuthState(auth, tokenMod, loggedOutState)
  assert.equal(calls.refresh.length, 1, '同代并发恢复仍只刷新一次')
})

test('退出前发起的导航等恢复：立即跳登录，旧刷新失败晚到不改状态', async () => {
  const { auth, tokenMod, guard, track, pending } = setup()
  tokenMod.setRefreshToken('refresh-old')
  const g = track(guard())
  await tick()
  const out = auth.logout()
  await tick()
  assert.equal(g.value, 'login', '释放旧刷新前导航已结束')
  pending.logout[0].resolve()
  await out
  pending.refresh[0].reject(new Error('revoked'))
  await tick()
  assertAuthState(auth, tokenMod, loggedOutState)
})

test('退出后的新导航无需等待旧恢复成功', async () => {
  const { auth, tokenMod, calls, guard, track, pending } = setup()
  tokenMod.setRefreshToken('refresh-old')
  const g1 = track(guard())
  await tick()
  const out = auth.logout()
  const g2 = track(guard())
  await tick()
  assert.equal(g1.value, 'login', '退出前导航被失效信号唤醒')
  assert.equal(g2.value, 'login', '退出后导航不等待旧恢复')
  pending.logout[0].resolve()
  await out
  pending.refresh[0].resolve(resultFor('A'))
  await tick()
  assertAuthState(auth, tokenMod, loggedOutState)
  assert.equal(calls.refresh.length, 1)
})

test('退出后的新导航无需等待旧恢复失败', async () => {
  const { auth, tokenMod, guard, track, pending } = setup()
  tokenMod.setRefreshToken('refresh-old')
  const g1 = track(guard())
  await tick()
  const out = auth.logout()
  const g2 = track(guard())
  await tick()
  assert.equal(g1.value, 'login')
  assert.equal(g2.value, 'login', '释放旧恢复前新导航已结束')
  pending.logout[0].resolve()
  await out
  pending.refresh[0].reject(new Error('expired'))
  await tick()
  assertAuthState(auth, tokenMod, loggedOutState)
})

test('切换账户新登录先完成：导航不等旧登录，旧登录成功晚到不覆盖', async () => {
  const { auth, tokenMod, guard, track, pending } = setup()
  const old = auth.login({ username: 'A', password: 'x' })
  await tick()
  const g = track(guard())
  await tick()
  const loginB = auth.login({ username: 'B', password: 'x' })
  await tick()
  assert.equal(g.settled, false, '导航改为等待新登录')
  pending.login[1].resolve(resultFor('B'))
  await loginB
  await tick()
  assert.equal(g.value, 'allow', '释放旧登录前导航已按新账户放行')
  assertAuthState(auth, tokenMod, stateFor('B'))
  pending.login[0].resolve(resultFor('A'))
  await old
  await tick()
  assertAuthState(auth, tokenMod, stateFor('B'))
})

test('切换账户新登录先完成：导航不等旧登录，旧登录失败晚到不覆盖', async () => {
  const { auth, tokenMod, guard, track, pending } = setup()
  const old = auth.login({ username: 'A', password: 'x' })
  await tick()
  const g = track(guard())
  await tick()
  const loginB = auth.login({ username: 'B', password: 'x' })
  await tick()
  pending.login[1].resolve(resultFor('B'))
  await loginB
  await tick()
  assert.equal(g.value, 'allow', '释放旧登录前导航已按新账户放行')
  pending.login[0].reject(new Error('network'))
  await assert.rejects(old)
  await tick()
  assertAuthState(auth, tokenMod, stateFor('B'))
})

test('切换账户新登录先完成：导航不等旧恢复，旧恢复成功晚到不覆盖', async () => {
  const { auth, tokenMod, calls, guard, track, pending } = setup()
  tokenMod.setRefreshToken('refresh-old')
  const g = track(guard())
  await tick()
  const loginB = auth.login({ username: 'B', password: 'x' })
  await tick()
  assert.equal(g.settled, false, '导航改为等待新登录，不提前跳登录')
  pending.login[0].resolve(resultFor('B'))
  await loginB
  await tick()
  assert.equal(g.value, 'allow', '释放旧恢复前导航已按新账户放行')
  assertAuthState(auth, tokenMod, stateFor('B'))
  pending.refresh[0].resolve(resultFor('A'))
  await tick()
  assertAuthState(auth, tokenMod, stateFor('B'))
  assert.equal(calls.refresh.length, 1)
})

test('切换账户新登录先完成：旧恢复失败晚到不覆盖新会话', async () => {
  const { auth, tokenMod, guard, track, pending } = setup()
  tokenMod.setRefreshToken('refresh-old')
  const g = track(guard())
  await tick()
  const loginB = auth.login({ username: 'B', password: 'x' })
  await tick()
  pending.login[0].resolve(resultFor('B'))
  await loginB
  await tick()
  assert.equal(g.value, 'allow', '释放旧恢复前导航已放行')
  pending.refresh[0].reject(new Error('revoked'))
  await tick()
  assertAuthState(auth, tokenMod, stateFor('B'))
})

test('恢复被新登录取代且新登录失败：导航不等旧恢复，旧恢复成功晚到不写回', async () => {
  const { auth, tokenMod, calls, guard, track, pending } = setup()
  tokenMod.setRefreshToken('refresh-old')
  const g = track(guard())
  await tick()
  const loginB = auth.login({ username: 'B', password: 'x' })
  await tick()
  pending.login[0].reject(new Error('bad password'))
  await assert.rejects(loginB)
  await tick()
  assert.equal(g.value, 'login', '释放旧恢复前导航已按登录失败结束')
  assertAuthState(auth, tokenMod, loggedOutState)
  pending.refresh[0].resolve(resultFor('A'))
  await tick()
  assertAuthState(auth, tokenMod, loggedOutState)
  assert.equal(await guard(), 'login')
  assert.equal(calls.refresh.length, 1, '不重复刷新')
})

test('导航等登录期间切换账户且新登录失败：不等旧登录，旧成功晚到不写回', async () => {
  const { auth, tokenMod, guard, track, pending } = setup()
  const old = auth.login({ username: 'A', password: 'x' })
  await tick()
  const g = track(guard())
  await tick()
  const loginB = auth.login({ username: 'B', password: 'x' })
  await tick()
  pending.login[1].reject(new Error('bad password'))
  await assert.rejects(loginB)
  await tick()
  assert.equal(g.value, 'login', '释放旧登录前导航已按新登录失败结束')
  assertAuthState(auth, tokenMod, loggedOutState)
  pending.login[0].resolve(resultFor('A'))
  await old
  await tick()
  assertAuthState(auth, tokenMod, loggedOutState)
})

test('退出后切换账户新登录先完成：导航等新登录，旧登录成功晚到不覆盖', async () => {
  const { auth, tokenMod, guard, track, pending } = setup()
  const old = auth.login({ username: 'A', password: 'x' })
  await tick()
  await auth.logout()
  const loginB = auth.login({ username: 'B', password: 'x' })
  await tick()
  const g = track(guard())
  await tick()
  assert.equal(g.settled, false, '导航等待退出后的新登录，不被旧登录决定')
  pending.login[1].resolve(resultFor('B'))
  await loginB
  await tick()
  assert.equal(g.value, 'allow', '释放旧登录前导航已按新账户放行')
  pending.login[0].resolve(resultFor('A'))
  await old
  await tick()
  assertAuthState(auth, tokenMod, stateFor('B'))
})

test('退出后切换账户新登录先完成：旧登录失败晚到不覆盖新会话', async () => {
  const { auth, tokenMod, guard, track, pending } = setup()
  const old = auth.login({ username: 'A', password: 'x' })
  await tick()
  await auth.logout()
  const loginB = auth.login({ username: 'B', password: 'x' })
  await tick()
  const g = track(guard())
  await tick()
  pending.login[1].resolve(resultFor('B'))
  await loginB
  await tick()
  assert.equal(g.value, 'allow', '释放旧登录前导航已放行')
  pending.login[0].reject(new Error('network'))
  await assert.rejects(old)
  await tick()
  assertAuthState(auth, tokenMod, stateFor('B'))
})

test('导航被唤醒前已退出并重新登录：按新会话重新判断而非旧退出', async () => {
  const { auth, tokenMod, guard, track, pending } = setup()
  const old = auth.login({ username: 'A', password: 'x' })
  await tick()
  const g = track(guard())
  await tick()
  // 退出与新登录在同一同步段内完成，导航醒来时当前会话已是新登录
  const out = auth.logout()
  const loginB = auth.login({ username: 'B', password: 'x' })
  await out
  await tick()
  assert.equal(g.settled, false, '导航改为等待新登录')
  pending.login[1].resolve(resultFor('B'))
  await loginB
  await tick()
  assert.equal(g.value, 'allow', '释放旧登录前导航已按新账户放行')
  pending.login[0].resolve(resultFor('A'))
  await old
  await tick()
  assertAuthState(auth, tokenMod, stateFor('B'))
})

test('等恢复的导航被唤醒前已退出并重新登录：按新会话重新判断', async () => {
  const { auth, tokenMod, guard, track, pending } = setup()
  tokenMod.setRefreshToken('refresh-old')
  const g = track(guard())
  await tick()
  const out = auth.logout()
  const loginB = auth.login({ username: 'B', password: 'x' })
  await tick()
  assert.equal(g.settled, false, '导航改为等待新登录')
  pending.login[0].resolve(resultFor('B'))
  await loginB
  await tick()
  assert.equal(g.value, 'allow', '释放旧恢复与服务端注销前导航已放行')
  pending.logout[0].resolve()
  await out
  pending.refresh[0].resolve(resultFor('A'))
  await tick()
  assertAuthState(auth, tokenMod, stateFor('B'))
})
