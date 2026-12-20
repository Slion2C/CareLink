import { createApp } from 'vue'
import { createPinia } from 'pinia'
import ElementPlus from 'element-plus'
import zhCn from 'element-plus/es/locale/lang/zh-cn'
import 'element-plus/dist/index.css'
import '@/assets/styles/tokens.css'
import '@/assets/styles/workbench.scss'
import App from './App.vue'
import router from './router'
import { onUnauthorized, setTokenProvider } from './api/client'
import { useAuthStore } from './stores/auth'

const pinia = createPinia()
setTokenProvider(() => useAuthStore(pinia).token)
onUnauthorized(() => {
  const auth = useAuthStore(pinia)
  auth.clearSession()
  const current = router.currentRoute.value
  if (current.path !== '/login') {
    void router.replace({ path: '/login', query: { redirect: current.fullPath } })
  }
})

const app = createApp(App)
app.use(pinia)
app.use(router)
app.use(ElementPlus, { locale: zhCn })
app.mount('#app')
