# 住院病历助手 · 纯前端原型（T4-3）

基于 **Vue 3.5 + Vite 5.4 + TypeScript + Element Plus 2.14 + Pinia 2 + Vue Router 4** 构建，视觉风格沿用 `ai-cloud-brain-therapy` 的 OKLCH 令牌系统（智慧青 `h160` / 医生站清新绿 `h150`）、`AppShell` 多角色侧栏壳层与 `EvidenceGateBadge` 证据门控组件。

当前为**纯前端 Mock 模式**（默认 `useMock: true`，不依赖后端或 `.env` 文件）。

## 启动方式

```bash
cd D:\cloudbrain\inpatient-emr-prototype
npm install
npm run dev
```

默认访问地址：`http://localhost:5178`

类型检查与生产构建：

```bash
npm run type-check
npm run build
```

## 目录结构

- `src/assets/styles/`：`tokens.css`（OKLCH 基座令牌）、`doctor-theme.css`（医生站浅色侧栏 + 管理端深色侧栏切换）、`element-overrides.scss`（Element Plus 变量覆盖）、`layout.css`（壳层与通用卡片/表格/徽章）
- `src/components/`：`AppShell.vue`、`EvidenceGateBadge.vue`（收敛为 3px 左竖条）
- `src/stores/`：6 个独立 Pinia store（`auth`、`permission`、`inpatientContext`、`emrEditor`、`aiAssistant`、`nursingQueue`）
- `src/composables/useInpatient.ts`：语义化 API 封装（遵循 `View → composables → api/client → mockHandlers` 单向依赖）
- `src/mock/inpatientData.ts` & `src/api/mockHandlers.ts`：覆盖 `AC-01`～`AC-07` 的演示数据与内存状态机
- `src/views/`：10 个核心视图（登录、工作台、住院申请、床位看板、医嘱与意图、病历编辑器、版本与归档日志、护理任务、出院与结算、管理配置）
