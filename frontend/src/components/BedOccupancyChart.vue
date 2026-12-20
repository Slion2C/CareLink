<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref } from 'vue'
import * as echarts from 'echarts'

const host = ref<HTMLDivElement | null>(null)
let chart: echarts.ECharts | null = null

onMounted(() => {
  if (!host.value) {
    return
  }
  chart = echarts.init(host.value)
  chart.setOption({
    title: {
      text: '床位占用',
      subtext: '接入住院数据后展示',
      left: 'center',
    },
    tooltip: { trigger: 'axis' },
    xAxis: { type: 'category', data: [] },
    yAxis: { type: 'value' },
    series: [{ type: 'bar', data: [] }],
  })
})

onBeforeUnmount(() => {
  chart?.dispose()
  chart = null
})
</script>

<template>
  <div ref="host" class="bed-chart" role="img" aria-label="床位占用图，当前无数据" />
</template>

<style scoped>
.bed-chart {
  width: 100%;
  height: 280px;
}
</style>
