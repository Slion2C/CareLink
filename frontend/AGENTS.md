# frontend/AGENTS.md

> 继承根目录 `../AGENTS.md`，补充 `frontend/`（Vue 3.5 + TypeScript 5.7 + Pinia 2 + Element Plus 2.14 + Vitest）细粒度规则。

## 1. 常用验证命令（PowerShell）

```powershell
cd D:\CareLink\frontend
npm run type-check
npm run test
npm run build
```

## 2. 前端编码硬约束

- **严格单向依赖**：`views/*.vue` → `composables/use*.ts` → `api/client.ts`，页面严禁直接 import Axios 或硬编码 HTTP 请求。
- **统一响应与写请求头**：
  - 所有接口经 `api/client.ts` 解包，仅接受整数 `code === 200`，非 2xx 与非 200 均统一转为 `ApiError`；
  - 写接口必须通过 `buildWriteHeaders` 携带 `Idempotency-Key`（显式传入非法键直接抛 `50001`，禁止静默换键）并保留显式 `X-Request-Id`；
  - `Authorization: Bearer <token>` 由 `setTokenProvider` 在拦截器自动注入，禁止在日志/URL 中打印 Token；`401`/`50002` 由 `onUnauthorized` 钩子统一清理会话。
- **7 角色 RBAC**：所有角色判断使用 `src/types/api.ts` 中的 `ROLE_CODES` 与 `useAuthStore()` 计算属性，`ADMIN` 严禁拥有临床签字权，超上限加床仅 `CHIEF` 可批。
- **参考原型隔离**：`../inpatient-emr-prototype/` 仅作交互视觉参考，正式代码全部落在 `frontend/` 内。
