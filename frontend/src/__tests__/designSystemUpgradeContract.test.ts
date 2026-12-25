import { describe, expect, it } from 'vitest'
import { existsSync, readFileSync } from 'node:fs'
import { resolve } from 'node:path'

const frontendRoot = resolve(__dirname, '../..')
const srcRoot = resolve(__dirname, '..')

describe('CareLink design system upgrade contract (Google frontend skills)', () => {
  it('ships frontend/DESIGN.md with semantic color, typography, component, layout, a11y and anti-pattern sections', () => {
    const designDocPath = resolve(frontendRoot, 'DESIGN.md')
    expect(existsSync(designDocPath)).toBe(true)
    const doc = readFileSync(designDocPath, 'utf8')

    expect(doc).toContain('沉静诊室')
    expect(doc).toContain('oklch(52% 0.135 150)')
    expect(doc).toMatch(/tabular-nums|等宽数字/)
    expect(doc).toMatch(/focus-visible|键盘/)
    expect(doc).toMatch(/Anti-Pattern|禁用|反模式/)
    expect(doc).toContain('#000000')
  })

  it('defines spacing scale, focus-visible ring, and clinical surface tokens in tokens.css', () => {
    const tokens = readFileSync(resolve(srcRoot, 'assets/styles/tokens.css'), 'utf8')

    expect(tokens).toContain('--space-4:')
    expect(tokens).toContain('--focus-ring:')
    expect(tokens).toContain(':focus-visible')
    expect(tokens).toContain('prefers-reduced-motion')
    // 保留原有核心令牌不破坏既有契约
    expect(tokens).toContain('--accent: oklch(52% 0.135 150)')
    expect(tokens).toContain('--bg: oklch(97.6% 0.008 150)')
  })

  it('unifies Element Plus table, drawer, dialog, tabs, tags and tactile button feedback in element-overrides.scss', () => {
    const overrides = readFileSync(resolve(srcRoot, 'assets/styles/element-overrides.scss'), 'utf8')

    expect(overrides).toContain('.el-table')
    expect(overrides).toContain('tabular-nums')
    expect(overrides).toContain('.el-drawer')
    expect(overrides).toContain('.el-dialog')
    expect(overrides).toContain('.el-tabs')
    expect(overrides).toContain('.el-tag')
    expect(overrides).toContain(':focus-visible')
    expect(overrides).toContain(':active')
  })

  it('upgrades AppShell viewport sizing (100dvh) and keyboard focus states without breaking sidebar collapse structure', () => {
    const shell = readFileSync(resolve(srcRoot, 'components/AppShell.vue'), 'utf8')

    expect(shell).toContain('100dvh')
    expect(shell).toContain(':focus-visible')
    expect(shell).toContain('shell--sidebar-collapsed')
    expect(shell).toContain('shell__menu-icon')
    expect(shell).toContain('shell__menu-text')
  })

  it('redesigns LoginView into a twin split-brand Quiet Clinic page aligned with OutpatientLoginView', () => {
    const login = readFileSync(resolve(srcRoot, 'views/LoginView.vue'), 'utf8')

    // 废弃旧版硬编码亮绿渐变
    expect(login).not.toContain('#14532d')
    expect(login).not.toContain('#2e9e5b')
    expect(login).not.toContain('#1b7a43')

    // 对齐双栏品牌结构、无障碍焦点环与 100dvh
    expect(login).toContain('login-split')
    expect(login).toContain('brand-side')
    expect(login).toContain('100dvh')
    expect(login).toContain(':focus-visible')
    expect(login).toContain('prefers-reduced-motion')

    // 保留全部住院登录隔离与测试断言
    expect(login).toContain("demo.loginAs(role, 'INPATIENT')")
    expect(login).toContain("workspace: 'INPATIENT'")
    expect(login).toContain('前往门诊医生站登录')
    expect(login).toContain('住院工作站 · 住院病历助手')
    expect(login).toContain('INPATIENT_LOGIN_ROLES')
    expect(login).toContain('inpatientManualTokenError')
  })
})
