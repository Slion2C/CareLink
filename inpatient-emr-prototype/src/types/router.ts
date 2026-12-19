import 'vue-router'
import type { UserRole } from './index'

declare module 'vue-router' {
  interface RouteMeta {
    layout?: 'blank' | 'shell'
    shellTheme?: 'doctor' | 'admin'
    navId?: string
    title?: string
    roles?: UserRole[]
    breadcrumb?: Array<{ label: string; to?: string }>
  }
}
