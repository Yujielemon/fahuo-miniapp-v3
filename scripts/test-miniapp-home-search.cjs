const test = require('node:test')
const assert = require('node:assert/strict')
let url, queries, config
global.Page = value => { config = value }
global.wx = {
  navigateTo(options) { url = options.url },
  getStorageSync() { return '' },
  setStorageSync() {},
  request(options) {
    queries.push(options.data.q)
    options.success({statusCode:200, data:{code:'SUCCESS', data:[]}})
  }
}
function page(name) {
  const path = require.resolve('../miniprogram/pages/' + name + '/index.js')
  delete require.cache[path]
  require(path)
  return {...config, data:structuredClone(config.data), setData(v) { Object.assign(this.data,v) }}
}
function fromHome(term, event) {
  queries = []
  const home = page('index')
  home.onInput({detail:{value:term}})
  home.goSearch(event)
  const search = page('search')
  search.onLoad({q:url.split('?q=')[1]})
  return search
}
for (const term of ['保温杯','长袖纯棉白色圆领上衣','SKU-123','红&蓝 + 50%','#%25']) {
  test('home and direct search agree: ' + term, async () => {
    const search = fromHome(term)
    assert.equal(search.data.keyword, term)
    await new Promise(setImmediate)
    search.onInput({detail:{value:term}})
    await search.onSearch()
    assert.deepEqual(queries,[term,term])
  })
}
test('keyboard confirm uses final input', () => {
  fromHome('保温', {detail:{value:'保温杯'}})
  assert.deepEqual(queries,['保温杯'])
})
test('empty navigation does not search and invalid escapes stay literal', () => {
  fromHome('  ')
  assert.deepEqual(queries,[])
  page('search').onLoad({q:'50%折扣'})
  assert.deepEqual(queries,['50%折扣'])
})
