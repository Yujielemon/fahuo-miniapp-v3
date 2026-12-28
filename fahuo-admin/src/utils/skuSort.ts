// 规格排序：颜色（维度一）为第一排序键分组（按首次出现顺序稳定分组），
// 组内尺码自然序：纯数字按数值，衣服尺码 XS<S<M<L<XL<2XL<3XL（大小写不敏感），
// 其他文本自然排序；规格编号兜底。
const SIZE_ORDER: Record<string, number> = {
  XXS: 0, XS: 1, S: 2, M: 3, L: 4, XL: 5, XXL: 6, '2XL': 6,
  XXXL: 7, '3XL': 7, XXXXL: 8, '4XL': 8, '5XL': 9,
}

function sizeKey(value: unknown): [number, number, string] {
  const s = String(value ?? '').trim().toUpperCase()
  if (s in SIZE_ORDER) return [1, SIZE_ORDER[s], '']
  if (/^\d+(\.\d+)?$/.test(s)) return [0, parseFloat(s), '']
  return [2, 0, s]
}

export function compareSize(a: unknown, b: unknown): number {
  const x = sizeKey(a)
  const y = sizeKey(b)
  return x[0] - y[0] || x[1] - y[1] || x[2].localeCompare(y[2], 'zh-CN', { numeric: true })
}

export function sortSkusByColor<T extends { colorName?: string | null; sizeName?: string | null; skuCode?: string | null }>(rows: T[]): T[] {
  if (!Array.isArray(rows)) return rows
  const colorOrder = new Map<string, number>()
  for (const row of rows) {
    const color = String(row?.colorName ?? '').trim()
    if (!colorOrder.has(color)) colorOrder.set(color, colorOrder.size)
  }
  return [...rows].sort((a, b) =>
    (colorOrder.get(String(a?.colorName ?? '').trim()) ?? 0) - (colorOrder.get(String(b?.colorName ?? '').trim()) ?? 0)
    || compareSize(a?.sizeName, b?.sizeName)
    || String(a?.skuCode ?? '').localeCompare(String(b?.skuCode ?? ''), 'zh-CN', { numeric: true }),
  )
}
