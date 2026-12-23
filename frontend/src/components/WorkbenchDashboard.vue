<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import * as echarts from 'echarts'
import type { Encounter } from '@/api/encounters'

const props = defineProps<{
  inHospital: number
  preAdmission: number
  pendingAccept: number
  emptyBeds: number
  encounters: Encounter[]
}>()

const statusHost = ref<HTMLDivElement | null>(null)
const bedHost = ref<HTMLDivElement | null>(null)
const diagnosisHost = ref<HTMLDivElement | null>(null)
let charts: echarts.ECharts[] = []

const STATUS_LABELS: Record<string, string> = {
  IN_HOSPITAL: '在院',
  PRE_ADMISSION: '预住院',
  PENDING_ACCEPT: '待接收',
  DISCHARGED: '已出院',
}

const diagnosisData = computed(() => {
  const counts = new Map<string, number>()
  for (const row of props.encounters) {
    const name = row.admissionDiagnosisName?.trim() || '未填写诊断'
    counts.set(name, (counts.get(name) ?? 0) + 1)
  }
  return [...counts.entries()].sort((a, b) => b[1] - a[1]).slice(0, 8)
})

function render() {
  const [status, bed, diagnosis] = charts
  status?.setOption({
    tooltip: { trigger: 'item' },
    legend: { bottom: 0 },
    series: [{
      type: 'pie',
      radius: ['45%', '70%'],
      label: { formatter: '{b} {c}' },
      data: [
        { name: '在院', value: props.inHospital },
        { name: '预住院', value: props.preAdmission },
        { name: '待接收', value: props.pendingAccept },
      ].filter((item) => item.value > 0),
    }],
  })
  const occupied = props.inHospital
  const total = occupied + props.emptyBeds
  bed?.setOption({
    tooltip: { trigger: 'item', formatter: '{b}: {c} 张' },
    series: [{
      type: 'gauge',
      min: 0,
      max: Math.max(total, 1),
      progress: { show: true, width: 14 },
      axisLine: { lineStyle: { width: 14 } },
      detail: {
        formatter: total > 0 ? `占用率 ${Math.round((occupied / total) * 100)}%` : '暂无床位数据',
        fontSize: 16,
      },
      data: [{ value: occupied, name: `占用 ${occupied} / 空床 ${props.emptyBeds}` }],
    }],
  })
  diagnosis?.setOption({
    tooltip: { trigger: 'axis' },
    grid: { left: 8, right: 16, top: 24, bottom: 8, containLabel: true },
    xAxis: { type: 'value', minInterval: 1 },
    yAxis: {
      type: 'category',
      inverse: true,
      data: diagnosisData.value.map(([name]) => name),
    },
    series: [{ type: 'bar', data: diagnosisData.value.map(([, count]) => count), barMaxWidth: 22 }],
  })
}

onMounted(() => {
  charts = [statusHost, bedHost, diagnosisHost]
    .filter((host) => host.value)
    .map((host) => echarts.init(host.value as HTMLDivElement))
  render()
  window.addEventListener('resize', resize)
})

function resize() {
  charts.forEach((chart) => chart.resize())
}

watch(() => [props.inHospital, props.preAdmission, props.pendingAccept, props.emptyBeds, props.encounters], render, { deep: true })

onBeforeUnmount(() => {
  window.removeEventListener('resize', resize)
  charts.forEach((chart) => chart.dispose())
  charts = []
})
</script>

<template>
  <div class="dashboard">
    <el-card shadow="never" header="患者状态分布">
      <div ref="statusHost" class="chart" role="img" aria-label="患者状态分布图" />
    </el-card>
    <el-card shadow="never" header="床位占用">
      <div ref="bedHost" class="chart" role="img" aria-label="床位占用率图" />
    </el-card>
    <el-card shadow="never" header="在院诊断分布">
      <div ref="diagnosisHost" class="chart" role="img" aria-label="在院诊断分布图" />
    </el-card>
  </div>
</template>

<style scoped>
.dashboard {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 12px;
  margin-bottom: 16px;
}
.chart {
  width: 100%;
  height: 260px;
}
@media (max-width: 1100px) {
  .dashboard {
    grid-template-columns: 1fr;
  }
}
</style>
