import { createRouter, createWebHistory } from 'vue-router'
import WorkbenchHomeView from '@/views/WorkbenchHomeView.vue'

const router = createRouter({
  history: createWebHistory(),
  routes: [
    {
      path: '/',
      name: 'workbench',
      component: WorkbenchHomeView,
      meta: { title: '住院工作台' },
    },
  ],
})

router.afterEach((to) => {
  const title = typeof to.meta.title === 'string' ? to.meta.title : '住院病历助手'
  document.title = `${title} · 住院病历助手`
})

export default router
