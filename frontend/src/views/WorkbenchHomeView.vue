<script setup lang="ts">
import { computed, onMounted } from 'vue'
import { useNow } from '@vueuse/core'
import dayjs from 'dayjs'
import utc from 'dayjs/plugin/utc'
import BedOccupancyChart from '@/components/BedOccupancyChart.vue'
import { useHealth } from '@/composables/useHealth'

dayjs.extend(utc)

const now = useNow({ interval: 1000 })
const localClock = computed(() => dayjs(now.value).format('YYYY-MM-DD HH:mm:ss'))
const { loading, errorMessage, health, load } = useHealth()
const serverClock = computed(() => {
  if (!health.value?.serverTimeUtc) {
    return '—'
  }
  const parsed = dayjs.utc(health.value.serverTimeUtc)
  return parsed.isValid() ? parsed.format('YYYY-MM-DD HH:mm:ss [UTC]') : health.value.serverTimeUtc
})

onMounted(() => {
  void load()
})
</script>

<template>
  <div class="workbench">
    <header class="workbench__header">
      <div class="workbench__brand">
        <h1 class="workbench__title">住院病历助手</h1>
        <span class="workbench__subtitle">住院工作台</span>
      </div>
      <time class="workbench__clock">本机 {{ localClock }}</time>
    </header>
    <main class="workbench__main">
      <el-card shadow="never">
        <template #header>
          <span>服务状态</span>
        </template>
        <el-alert
          v-if="errorMessage"
          :title="errorMessage"
          type="error"
          show-icon
          :closable="false"
        />
        <dl v-else class="workbench__meta">
          <div>
            <dt>服务</dt>
            <dd>{{ health?.service ?? '—' }}</dd>
          </div>
          <div>
            <dt>契约</dt>
            <dd>{{ health?.contractVersion ?? '—' }}</dd>
          </div>
          <div>
            <dt>服务时间</dt>
            <dd>{{ serverClock }}</dd>
          </div>
        </dl>
        <el-button
          style="margin-top: 16px"
          type="primary"
          :loading="loading"
          @click="load"
        >
          重新检查
        </el-button>
      </el-card>
      <el-card shadow="never">
        <BedOccupancyChart />
      </el-card>
    </main>
  </div>
</template>
