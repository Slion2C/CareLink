import { createApp } from 'vue'
import { createPinia } from 'pinia'
import { use as useECharts } from 'echarts/core'
import { BarChart, LineChart, PieChart } from 'echarts/charts'
import {
  AxisPointerComponent,
  GridComponent,
  LegendComponent,
  TitleComponent,
  TooltipComponent,
} from 'echarts/components'
import { CanvasRenderer } from 'echarts/renderers'
import 'element-plus/dist/index.css'
import '@/assets/styles/tokens.css'
import '@/assets/styles/element-overrides.scss'
import '@/assets/styles/workbench.scss'
import App from './App.vue'
import router from './router'
import { onUnauthorized, setTokenProvider } from './api/client'
import { loginPathFor, useAuthStore } from './stores/auth'
import { registerElementPlus } from './plugins/elementPlus'

useECharts([
  BarChart,
  LineChart,
  PieChart,
  AxisPointerComponent,
  GridComponent,
  LegendComponent,
  TitleComponent,
  TooltipComponent,
  CanvasRenderer,
])

const pinia = createPinia()
setTokenProvider(() => useAuthStore(pinia).token)
onUnauthorized(() => {
  const auth = useAuthStore(pinia)
  const loginPath = loginPathFor(auth.workspace)
  auth.clearSession()
  const current = router.currentRoute.value
  if (current.path !== loginPath) {
    void router.replace({ path: loginPath, query: { redirect: current.fullPath } })
  }
})

const app = createApp(App)
app.use(pinia)
app.use(router)
registerElementPlus(app)
app.mount('#app')
