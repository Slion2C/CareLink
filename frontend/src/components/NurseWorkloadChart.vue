<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref, watch } from 'vue'
import * as echarts from 'echarts'
import { workloadChartOption, type NurseWorkload } from '@/composables/useNursing'

const props = defineProps<{ rows: NurseWorkload[] }>()
const host = ref<HTMLDivElement | null>(null)
let chart: echarts.ECharts | null = null

function render() {
  if (!chart) {
    return
  }
  chart.setOption(workloadChartOption(props.rows), true)
}

function onResize() {
  chart?.resize()
}

onMounted(() => {
  if (!host.value) {
    return
  }
  chart = echarts.init(host.value)
  render()
  window.addEventListener('resize', onResize)
})

watch(() => props.rows, render, { deep: true })

onBeforeUnmount(() => {
  window.removeEventListener('resize', onResize)
  chart?.dispose()
  chart = null
})
</script>

<template>
  <div ref="host" class="workload-chart" role="img" aria-label="护士工作量图" />
</template>

<style scoped>
.workload-chart {
  width: 100%;
  height: 320px;
}
</style>
