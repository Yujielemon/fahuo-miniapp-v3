// 管理后台按钮对齐契约测试：筛选栏按钮必须包在 el-form-item 里，
// 否则 Element Plus 行内表单不对齐，按钮比旁边筛选控件矮一截；
// 商品页标题栏按钮必须靠右（justify-content: space-between）。
const test = require('node:test')
const assert = require('node:assert/strict')
const fs = require('node:fs')
const path = require('node:path')
const repo = path.resolve(__dirname, '..')
const read = (p) => fs.readFileSync(path.join(repo, p), 'utf8')

test('商品页标题栏按钮靠右对齐', () => {
  const page = read('fahuo-admin/src/views/products/index.vue')
  assert.match(page, /\.page-heading \{\n  justify-content: space-between;\n  align-items: center;/)
})

const filterPages = [
  'share-orders', 'aftersale', 'aftersale-cases', 'cost-center',
  'dashboard', 'finance-center', 'logistics'
]
for (const view of filterPages) {
  test(`${view} 筛选栏按钮包在 el-form-item 里`, () => {
    const page = read(`fahuo-admin/src/views/${view}/index.vue`)
    assert.doesNotMatch(page, /<\/el-form-item><el-button/, `${view} 仍有裸按钮紧跟 el-form-item`)
    assert.doesNotMatch(page, /^\s*<el-button @click="search">查询<\/el-button>\s*$/m, `${view} 查询按钮仍裸放`)
    assert.match(page, /<el-form-item><el-button/)
  })
}
