export const appConfig = {
  // 默认纯前端 Mock 模式，无需后端或 .env 文件即可完整演示
  useMock: import.meta.env.VITE_USE_MOCK !== 'false',
  apiBaseUrl: import.meta.env.VITE_API_BASE_URL || 'http://localhost:8080/api/inpatient/v1',
}
