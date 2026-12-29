// 动态特效的统一开关与纯计算。原则：只动 transform/opacity、时长短、
// 低端机降级、系统要求减少动态时关闭。纯函数可直接用 node 验证。
//
// 等级：
//  - 'off'     系统开启减少动态（能感知到的字段）→ 全部动画关闭，直接反馈
//  - 'reduced' 低端安卓（benchmarkLevel 很低）→ 关飞入/价格滚动/入场位移，
//              骨架屏静态，保留短淡入与选中态变化
//  - 'full'    正常机型
// 说明：微信小程序目前没有公开的「减弱动态效果」系统设置接口，
// getSystemInfoSync 也不返回该字段；这里读取可能存在的字段做前向兼容，
// CSS 层另有 @media (prefers-reduced-motion: reduce) 兜底（见 styles/motion.wxss）。

function motionLevel(info) {
  const i = info || {}
  if (i.reducedMotion === true || i.enableReduceMotion === true || i.reduceMotion === true) return 'off'
  const level = Number(i.benchmarkLevel)
  // benchmarkLevel 仅安卓有值：-1 未知，数值越高性能越好（目前最高不到 50）。
  // <=10 视为低端机降级；未知/非安卓不降级，避免误关主流机型。
  if (Number.isFinite(level) && level > 0 && level <= 10) return 'reduced'
  return 'full'
}

let cachedLevel = null
function currentMotionLevel() {
  if (cachedLevel) return cachedLevel
  let info = {}
  try {
    if (typeof wx !== 'undefined' && wx.getSystemInfoSync) info = wx.getSystemInfoSync() || {}
  } catch (_) { info = {} }
  cachedLevel = motionLevel(info)
  return cachedLevel
}

// kind: 'fly' | 'price' | 'entrance' | 'skeleton' | 'elastic' | 'page' | 'ripple' | 'check' | 'refresh'
function shouldAnimate(level, kind) {
  if (level === 'reduced') {
    // 低端机只保留几乎零成本的短淡入/选中反馈，其余直接到位。
    return kind === 'page' || kind === 'elastic' || kind === 'check'
  }
  // 只有明确判定的 'full' 才开全部动画。'off' 与未知等级（页面 onLoad
  // 尚未设置 _motionLevel，如静态测试直接调用页面方法）一律直接到位，
  // 避免成功对勾等动画把跳转/清提交编号延迟到定时器里。
  return level === 'full'
}

// 卡片入场判定：进入视口（intersectionRatio>0）且未入场过才触发，一次性。
function shouldReveal(level, intersectionRatio, alreadyRevealed) {
  if (alreadyRevealed) return false
  if (!shouldAnimate(level, 'entrance')) return true // 不动画时直接显示，避免卡片被藏住
  return Number(intersectionRatio) > 0
}

function skeletonItems(count) {
  const n = Math.max(0, Math.min(12, Math.floor(Number(count) || 0)))
  return Array.from({ length: n }, (_, i) => i)
}

function center(rect) {
  if (!rect) return null
  const left = Number(rect.left), top = Number(rect.top)
  const width = Number(rect.width), height = Number(rect.height)
  if (![left, top, width, height].every(Number.isFinite) || width <= 0 || height <= 0) return null
  return { x: left + width / 2, y: top + height / 2, width, height }
}

// 飞入购物车几何：起点=商品图中心，终点=购物车按钮中心。
// 返回位移、距离与时长（按距离在 420~620ms 间钳制，克制不拖沓）。
function flyGeometry(startRect, targetRect) {
  const s = center(startRect), t = center(targetRect)
  if (!s || !t) return { valid: false }
  const dx = t.x - s.x, dy = t.y - s.y
  const distance = Math.hypot(dx, dy)
  if (distance < 24) return { valid: false }
  const duration = Math.round(Math.max(420, Math.min(620, 380 + distance * 0.35)))
  const size = Math.max(36, Math.min(72, Math.min(s.width, s.height) * 0.32))
  return {
    valid: true, dx, dy, distance, duration, size,
    startX: s.x - size / 2, startY: s.y - size / 2,
    endScale: 0.18
  }
}

function easeOutCubic(t) {
  const x = Math.max(0, Math.min(1, Number(t) || 0))
  return 1 - Math.pow(1 - x, 3)
}

// 价格滚动帧：从 from 到 to 的中间值（保留两位、单调、最后一帧精确等于 to）。
// 金额无效/相等/变化小于 1 分时只返回 [to]，调用方直接显示。
function priceFrames(from, to, steps) {
  const a = from == null || from === '' ? NaN : Number(from)
  const b = to == null || to === '' ? NaN : Number(to)
  if (!Number.isFinite(b)) return []
  if (!Number.isFinite(a) || Math.abs(b - a) < 0.01) return [round2(b)]
  const n = Math.max(2, Math.min(30, Math.floor(Number(steps) || 18)))
  const frames = []
  for (let i = 1; i <= n; i++) {
    frames.push(round2(a + (b - a) * easeOutCubic(i / n)))
  }
  frames[n - 1] = round2(b)
  return frames
}

function round2(v) { return Math.round(v * 100) / 100 }
function moneyText(v) { return Number(v).toFixed(2) }

module.exports = {
  motionLevel, currentMotionLevel, shouldAnimate, shouldReveal,
  skeletonItems, flyGeometry, priceFrames, easeOutCubic, moneyText
}
