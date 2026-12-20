<script setup lang="ts">
import { computed, onMounted } from 'vue'
import { useRouter } from 'vue-router'
import AppShell from '@/components/AppShell.vue'
import { useAuthStore } from '@/stores/auth'
import { useHealth } from '@/composables/useHealth'
import { useConfig } from '@/composables/useConfig'

const auth = useAuthStore()
const router = useRouter()
const health = useHealth()
const config = useConfig()

const permissionLines = computed(() => [
  auth.canSignEmr ? '可以审核并签署病历' : '没有病历签字权',
  auth.canApproveOverflowTemporaryBed ? '可以审批超上限临时加床' : '不能审批超上限临时加床',
  auth.canManageConfig ? '可以维护基础配置' : '只能查看与本角色相关的业务',
])

onMounted(() => {
  void health.load()
  if (auth.isAuthenticated) {
    void config.loadAll().catch(() => undefined)
  }
})
</script>

<template>
  <AppShell title="住院工作台">
    <div class="home">
      <el-card shadow="never">
        <template #header>当前身份</template>
        <dl class="home__meta">
          <div><dt>用户</dt><dd>{{ auth.username || '—' }}</dd></div>
          <div><dt>编号</dt><dd>{{ auth.userId || '—' }}</dd></div>
          <div><dt>角色</dt><dd>{{ auth.roles.join('、') || '—' }}</dd></div>
          <div><dt>科室</dt><dd>{{ auth.departmentId || '—' }}</dd></div>
          <div><dt>病区</dt><dd>{{ auth.wardIds.join('、') || '全部可见范围按角色' }}</dd></div>
        </dl>
      </el-card>
      <el-card shadow="never">
        <template #header>权限摘要</template>
        <ul>
          <li v-for="line in permissionLines" :key="line">{{ line }}</li>
        </ul>
      </el-card>
      <el-card shadow="never">
        <template #header>系统配置概览</template>
        <p v-if="config.loading.value">正在读取配置…</p>
        <p v-else-if="config.errorMessage.value">{{ config.errorMessage.value }}</p>
        <dl v-else class="home__meta">
          <div><dt>房型</dt><dd>{{ config.roomTypes.value.length }}</dd></div>
          <div><dt>护理级别</dt><dd>{{ config.careLevels.value.length }}</dd></div>
          <div><dt>病区</dt><dd>{{ config.wards.value.length }}</dd></div>
          <div><dt>病历模板</dt><dd>{{ config.emrTemplates.value.length }}</dd></div>
          <div><dt>临床路径</dt><dd>{{ config.clinicalPathways.value.length }}</dd></div>
        </dl>
        <el-button
          v-if="auth.canManageConfig"
          type="primary"
          style="margin-top: 12px"
          @click="router.push('/config')"
        >
          进入基础配置
        </el-button>
        <p v-else class="home__hint">配置维护仅对管理员开放。</p>
      </el-card>
      <el-card shadow="never">
        <template #header>服务</template>
        <p>{{ health.health.value?.service || '住院病历服务' }} · {{ health.health.value?.contractVersion || '契约待读取' }}</p>
      </el-card>
    </div>
  </AppShell>
</template>

<style scoped>
.home {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(260px, 1fr));
  gap: 16px;
}

.home__meta {
  display: grid;
  gap: 8px;
  margin: 0;
}

.home__meta div {
  display: flex;
  justify-content: space-between;
  gap: 12px;
}

.home__meta dt {
  color: var(--muted);
}

.home__meta dd {
  margin: 0;
}

.home__hint {
  color: var(--muted);
}
</style>
