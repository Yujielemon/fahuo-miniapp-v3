import { createApp } from 'vue'
import { createPinia } from 'pinia'
import ElementPlus from 'element-plus'
import zhCn from 'element-plus/es/locale/lang/zh-cn'

import 'element-plus/dist/index.css'
import 'spinkit/spinkit.min.css'
import './styles/index.scss'

import App from './App.vue'
import router from './router'

const app = createApp(App)

app.use(createPinia())

app.use(ElementPlus, {
  locale: zhCn,
})

app.use(router)

router.isReady().then(() => {
  app.mount('#app')
})

// 部署后旧会话 chunk 失效：自动刷新一次拉最新版（30 秒内只刷一次防循环）
function reloadOnceForStaleChunk() {
  const key = 'fahuo-chunk-reload-at'
  const last = Number(sessionStorage.getItem(key) || 0)
  if (Date.now() - last < 30000) return
  sessionStorage.setItem(key, String(Date.now()))
  window.location.reload()
}
window.addEventListener('vite:preloadError', reloadOnceForStaleChunk)
router.onError((error) => {
  if (/dynamically imported module|Failed to fetch|Importing a module script failed/i.test(String(error))) {
    reloadOnceForStaleChunk()
  }
})

// v-loading 遮罩注入与 SpinLoading 完全相同的 sk-chase（6 点追逐）
const chaseObserver = new MutationObserver(() => {
  document.querySelectorAll('.el-loading-spinner:not([data-sk-chase])').forEach((spinner) => {
    spinner.setAttribute('data-sk-chase', '1')
    const chase = document.createElement('div')
    chase.className = 'sk-chase'
    for (let i = 0; i < 6; i++) {
      const dot = document.createElement('div')
      dot.className = 'sk-chase-dot'
      chase.appendChild(dot)
    }
    spinner.prepend(chase)
    spinner.querySelector('.circular')?.remove()
  })
})
chaseObserver.observe(document.body, { childList: true, subtree: true })
