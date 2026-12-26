import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, expect, it } from 'vitest'

const ROOT = resolve(__dirname, '..')
const FRONTEND = resolve(ROOT, '..')

function readFile(absPath: string): string {
  return readFileSync(absPath, 'utf8')
}

describe('前端架构 Wave 1 契约：按需打包、Sass 现代 API、路由去重、零死导入与零 any', () => {
  it('vite.config.ts 启用 Sass modern-compiler 消除 legacy-js-api 弃用警告', () => {
    const vite = readFile(resolve(FRONTEND, 'vite.config.ts'))
    expect(vite).toContain('preprocessorOptions')
    expect(vite).toContain("api: 'modern-compiler'")
  })

  it('WorkbenchDashboard 改用 echarts/core 按需引入，禁止全量 import echarts', () => {
    const dash = readFile(resolve(ROOT, 'components/WorkbenchDashboard.vue'))
    expect(dash).toContain("from 'echarts/core'")
    expect(dash).toContain('PieChart')
    expect(dash).toContain('TooltipComponent')
    expect(dash).toContain('CanvasRenderer')
    expect(dash).toContain('echarts.use(')
    expect(dash).not.toMatch(/from\s+['"]echarts['"]/)
  })

  it('Element Plus 改用显式按需插件注册（plugins/elementPlus.ts + App.vue ElConfigProvider），禁止全量 app.use(ElementPlus)', () => {
    const main = readFile(resolve(ROOT, 'main.ts'))
    const app = readFile(resolve(ROOT, 'App.vue'))
    const plugin = readFile(resolve(ROOT, 'plugins/elementPlus.ts'))

    expect(main).not.toMatch(/import\s+ElementPlus\s+from\s+['"]element-plus['"]/)
    expect(main).not.toContain('app.use(ElementPlus')
    expect(main).toContain('registerElementPlus')
    expect(app).toContain('ElConfigProvider')
    expect(app).toContain('zhCn')
    expect(plugin).toContain('ElLoading')
    expect(plugin).toContain('ElTable')
    expect(plugin).toContain('ElDialog')
    expect(plugin).toContain('ElDrawer')
    expect(plugin).toContain('ElDatePicker')
  })

  it('OrderManagementView 与 WorkbenchHomeView 不再直接 import 非类型 @/api/* 业务接口', () => {
    const orderView = readFile(resolve(ROOT, 'views/OrderManagementView.vue'))
    const workbenchView = readFile(resolve(ROOT, 'views/WorkbenchHomeView.vue'))

    expect(orderView).not.toMatch(/^import\s+\{[^}]*\b(fetchEncounter|parseIntent|confirmIntent)\b[^}]*\}\s+from\s+['"]@\/api\//m)
    expect(workbenchView).not.toMatch(/^import\s+\{[^}]*\b(listCriticalValues|fetchCareLevels)\b[^}]*\}\s+from\s+['"]@\/api\//m)
  })

  it('cadCanvasRenderer.ts 消除 any，router/index.ts beforeEach 复用 deniedTargetFor', () => {
    const cad = readFile(resolve(ROOT, 'components/beds/cadCanvasRenderer.ts'))
    expect(cad).not.toMatch(/:\s*any\b/)

    const router = readFile(resolve(ROOT, 'router/index.ts'))
    const beforeEachIdx = router.indexOf('router.beforeEach(')
    const afterBeforeEach = router.slice(beforeEachIdx, beforeEachIdx + 1200)
    expect(afterBeforeEach).toContain('deniedTargetFor(')
  })
})
