<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import * as echarts from 'echarts/core'
import { PieChart } from 'echarts/charts'
import { TooltipComponent } from 'echarts/components'
import { CanvasRenderer } from 'echarts/renderers'
import type { Encounter } from '@/api/encounters'
import type { BedResource } from '@/api/config'
import {
  computeBedSummary,
  summarizeDiagnoses,
  type BedOccupancySummary,
  type DiagnosisSummaryItem,
} from '@/components/workbench/workbenchHelpers'

echarts.use([PieChart, TooltipComponent, CanvasRenderer])

const props = defineProps<{
  inHospital: number
  preAdmission: number
  pendingAccept: number
  emptyBeds: number
  encounters: Encounter[]
  wardBeds?: BedResource[]
  canOpenBeds?: boolean
}>()

const emit = defineEmits<{
  (e: 'open-beds'): void
}>()

const CALM_ACCENT = '#0d7a5f'
const CALM_WARNING = '#d97706'
const CALM_DANGER = '#dc2626'
const CALM_TRACK = '#e8efec'

const bedHost = ref<HTMLDivElement | null>(null)
let bedChart: echarts.ECharts | null = null

const bedSummary = computed<BedOccupancySummary>(() =>
  computeBedSummary(props.inHospital, props.emptyBeds, props.wardBeds ?? []))

const diagnoses = computed<DiagnosisSummaryItem[]>(() =>
  summarizeDiagnoses(props.encounters, 6))

const ringColor = computed(() => {
  const rate = bedSummary.value.occupancyRate
  if (rate >= 95) return CALM_DANGER
  if (rate >= 80) return CALM_WARNING
  return CALM_ACCENT
})

const ratioTotal = computed(() => props.inHospital + props.preAdmission)
const inHospitalPercent = computed(() =>
  ratioTotal.value > 0 ? Math.round((props.inHospital / ratioTotal.value) * 100) : 0)
const preAdmissionPercent = computed(() =>
  ratioTotal.value > 0 ? Math.max(0, 100 - inHospitalPercent.value) : 0)

function renderBedRing() {
  if (!bedChart) {
    return
  }
  const summary = bedSummary.value
  const remaining = Math.max(0, summary.total - summary.occupied)
  const ringData = summary.total > 0
    ? [
        { value: summary.occupied, name: '已占', itemStyle: { color: ringColor.value } },
        { value: remaining, name: '余量', itemStyle: { color: CALM_TRACK } },
      ]
    : [
        { value: 0, name: '已占', itemStyle: { color: CALM_ACCENT } },
        { value: 1, name: '暂无数据', itemStyle: { color: CALM_TRACK } },
      ]
  bedChart.setOption({
    animation: false,
    tooltip: { trigger: 'item' },
    series: [
      {
        type: 'pie',
        radius: ['72%', '88%'],
        startAngle: 90,
        label: { show: false },
        labelLine: { show: false },
        emphasis: { scale: false },
        data: ringData,
      },
    ],
  }, true)
}

function resize() {
  bedChart?.resize()
}

onMounted(() => {
  if (bedHost.value) {
    bedChart = echarts.init(bedHost.value)
    renderBedRing()
  }
  window.addEventListener('resize', resize)
})

watch(
  () => [props.inHospital, props.emptyBeds, props.wardBeds],
  renderBedRing,
  { deep: true },
)

onBeforeUnmount(() => {
  window.removeEventListener('resize', resize)
  bedChart?.dispose()
  bedChart = null
})
</script>

<template>
  <div class="dashboard">
    <section class="dash-card bed-card">
      <header class="card-head">
        <div>
          <span class="eyebrow">床位态势</span>
          <h3>病区床位态势</h3>
        </div>
        <el-button
          v-if="props.canOpenBeds !== false"
          link
          type="primary"
          size="small"
          @click="emit('open-beds')"
        >
          查看床位图 →
        </el-button>
      </header>

      <div class="bed-card-body">
        <div class="bed-ring-wrap">
          <div ref="bedHost" class="bed-ring" role="img" aria-label="病区床位占用率环形图" />
          <div class="bed-ring-center">
            <strong class="calm-mono">{{ bedSummary.occupancyRate }}%</strong>
            <span>占用率</span>
          </div>
        </div>
        <dl class="bed-stats">
          <div>
            <dt>已占</dt>
            <dd class="calm-mono">{{ bedSummary.occupied }}</dd>
          </div>
          <div>
            <dt>空床</dt>
            <dd class="calm-mono">{{ bedSummary.available }}</dd>
          </div>
          <div>
            <dt>预留</dt>
            <dd class="calm-mono">{{ bedSummary.reserved }}</dd>
          </div>
          <div>
            <dt>清洁/维修</dt>
            <dd class="calm-mono">{{ bedSummary.unavailable }}</dd>
          </div>
          <div class="stat-total">
            <dt>总床位</dt>
            <dd class="calm-mono">{{ bedSummary.total }}</dd>
          </div>
        </dl>
      </div>
    </section>

    <section class="dash-card diagnosis-card">
      <header class="card-head">
        <div>
          <span class="eyebrow">诊断分布</span>
          <h3>在院患者与诊断概览</h3>
        </div>
        <span class="pending-meta calm-mono">待接收 {{ props.pendingAccept }}</span>
      </header>

      <div class="ratio-labels">
        <span>
          <b class="dot in" aria-hidden="true"></b>
          在院 <strong class="calm-mono">{{ props.inHospital }}</strong>
        </span>
        <span>
          <b class="dot pre" aria-hidden="true"></b>
          预住院 <strong class="calm-mono">{{ props.preAdmission }}</strong>
        </span>
      </div>
      <div class="ratio-bar" role="img" aria-label="在院与预住院占比">
        <span
          class="ratio-in"
          :style="{ width: `${inHospitalPercent}%` }"
          :title="`在院 ${inHospitalPercent}%`"
        ></span>
        <span
          class="ratio-pre"
          :style="{ width: `${preAdmissionPercent}%` }"
          :title="`预住院 ${preAdmissionPercent}%`"
        ></span>
      </div>

      <div v-if="diagnoses.length" class="diagnosis-list">
        <div
          v-for="item in diagnoses"
          :key="item.name"
          class="diagnosis-row"
        >
          <div class="diagnosis-top">
            <span class="diagnosis-name" :title="item.name">{{ item.name }}</span>
            <span class="diagnosis-numbers calm-mono">
              {{ item.count }} 人 · {{ item.percent }}%
            </span>
          </div>
          <div class="diagnosis-track">
            <span class="diagnosis-fill" :style="{ width: `${Math.min(100, item.percent)}%` }"></span>
          </div>
        </div>
      </div>
      <div v-else class="diagnosis-empty">当前暂无在院诊断数据</div>
    </section>
  </div>
</template>

<style scoped>
.dashboard {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(280px, 1fr));
  gap: 12px;
  margin-bottom: 16px;
}

.dash-card {
  min-width: 0;
  padding: 14px 16px;
  border: 1px solid var(--border);
  border-radius: var(--radius-lg);
  background: var(--surface);
  box-shadow: var(--shadow-sm);
}

.card-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 8px;
  margin-bottom: 12px;
}

.card-head h3 {
  margin: 3px 0 0;
  font: 600 14px/1.3 var(--font-display);
}

.pending-meta {
  padding: 2px 8px;
  border-radius: 999px;
  background: var(--fg-soft);
  color: var(--muted);
  font-size: 10px;
  white-space: nowrap;
}

.bed-card-body {
  display: flex;
  align-items: center;
  gap: 14px;
}

.bed-ring-wrap {
  position: relative;
  width: 156px;
  height: 156px;
  flex: 0 0 auto;
}

.bed-ring {
  width: 156px;
  height: 156px;
}

.bed-ring-center {
  position: absolute;
  inset: 0;
  display: grid;
  place-content: center;
  justify-items: center;
  gap: 2px;
  pointer-events: none;
}

.bed-ring-center strong {
  color: var(--fg);
  font-size: 24px;
  font-weight: 700;
  line-height: 1;
}

.bed-ring-center span {
  color: var(--muted);
  font-size: 10px;
}

.bed-stats {
  flex: 1 1 auto;
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 7px;
  margin: 0;
  min-width: 0;
}

.bed-stats > div {
  padding: 6px 8px;
  border: 1px solid var(--border);
  border-radius: 8px;
  background: color-mix(in oklch, var(--bg) 55%, var(--surface));
}

.bed-stats > .stat-total {
  grid-column: 1 / -1;
  display: flex;
  align-items: center;
  justify-content: space-between;
  border-color: color-mix(in oklch, var(--accent) 28%, var(--border));
  background: var(--accent-light);
}

.bed-stats dt {
  color: var(--muted);
  font-size: 10px;
}

.bed-stats dd {
  margin: 2px 0 0;
  color: var(--fg);
  font-size: 17px;
  font-weight: 700;
  line-height: 1.1;
}

.bed-stats .stat-total dd {
  margin: 0;
}

.ratio-labels {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  color: var(--muted);
  font-size: 11px;
}

.ratio-labels > span {
  display: inline-flex;
  align-items: center;
  gap: 4px;
}

.ratio-labels strong {
  color: var(--fg);
  font-size: 12px;
}

.dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
}

.dot.in {
  background: var(--accent);
}

.dot.pre {
  background: var(--warning);
}

.ratio-bar {
  display: flex;
  width: 100%;
  height: 8px;
  margin: 7px 0 14px;
  border-radius: 999px;
  overflow: hidden;
  background: #e8efec;
}

.ratio-in {
  background: #0d7a5f;
  transition: width 0.2s ease;
}

.ratio-pre {
  background: #d97706;
  transition: width 0.2s ease;
}

.diagnosis-list {
  display: grid;
  gap: 8px;
}

.diagnosis-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  font-size: 11px;
}

.diagnosis-name {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  color: var(--fg);
}

.diagnosis-numbers {
  flex: 0 0 auto;
  color: var(--muted);
  font-size: 10px;
}

.diagnosis-track {
  height: 5px;
  margin-top: 4px;
  border-radius: 999px;
  background: #e8efec;
  overflow: hidden;
}

.diagnosis-fill {
  display: block;
  height: 100%;
  border-radius: 999px;
  background: #0d7a5f;
}

.diagnosis-empty {
  padding: 16px 8px;
  color: var(--muted);
  font-size: 12px;
  text-align: center;
}

@media (max-width: 520px) {
  .bed-card-body {
    flex-direction: column;
    align-items: stretch;
  }

  .bed-ring-wrap {
    align-self: center;
  }
}
</style>
