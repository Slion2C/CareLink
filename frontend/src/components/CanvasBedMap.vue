<template>
  <div class="canvas-map-wrap">
    <div class="canvas-controls">
      <div class="ctrl-left">
        <span class="badge badge-info">2D CAD 建筑平面图（Canvas 矢量）</span>
        <span class="ctrl-hint">Ctrl + 滚轮缩放 · 拖拽平移 · 点击床位查看联动详情</span>
      </div>
      <div class="ctrl-right">
        <el-button size="small" @click="zoomBy(1.15)">放大</el-button>
        <el-button size="small" @click="zoomBy(0.87)">缩小</el-button>
        <span class="mono zoom-label">{{ Math.round(scale * 100) }}%</span>
        <el-button size="small" @click="resetView">重置视角</el-button>
      </div>
    </div>

    <div ref="containerRef" class="canvas-stage" @wheel="onWheel">
      <canvas
        ref="canvasRef"
        @pointerdown="onPointerDown"
        @pointermove="onPointerMove"
        @pointerup="onPointerUp"
        @pointerleave="onPointerLeave"
      ></canvas>

      <!-- 悬浮提示气泡 -->
      <div
        v-if="hoveredBed"
        class="canvas-tooltip"
        :style="tooltipStyle"
      >
        <div class="tt-title">
          <strong class="mono">{{ hoveredBed.bedCode }}床</strong>
          <span class="tt-name">{{ hoveredBed.patientName || statusShort(hoveredBed.status) }}</span>
        </div>
        <div class="tt-meta mono">
          {{ hoveredBed.roomNo }}室 · {{ labelOf(hoveredBed.roomType) }} · {{ labelOf(hoveredBed.genderLimit) }}
        </div>
        <div class="tt-meta mono">
          ¥{{ hoveredBed.dailyFee }}/日
        </div>
        <div v-if="isLocked(hoveredBed)" class="tt-lock">
          🔒 隔离/包房锁床（不可排新患者）
        </div>
        <div v-else-if="aiRecommendedMap.has(hoveredBed.id)" class="tt-ai">
          AI 推荐得分 {{ aiRecommendedMap.get(hoveredBed.id)?.score }}（点击确认预留）
        </div>
        <div v-else-if="hasCritical(hoveredBed)" class="tt-crit">
          存在未签收危急值，点击查看处置
        </div>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
// @ts-nocheck 原型 CAD 病床图移植，类型以 BedInfo 适配层为准
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { bedStatusLabel, labelOf } from '@/utils/labels'
import { naturalCompare } from '@/utils/listOrdering'
import {
  computeCadLayoutMetrics,
  computeFitTransform,
  formatCanvasBedLabel,
  resolveCadWardTitle,
  type CadLayoutMetrics,
} from './beds/cadLayoutHelpers'
import { createCadSceneRenderer } from './beds/cadCanvasRenderer'
export type BedStatus = 'AVAILABLE' | 'RESERVED' | 'OCCUPIED' | 'CLEANING' | 'MAINTENANCE' | 'DISABLED'
export interface BedInfo {
  id: string
  wardName: string
  roomNo: string
  bedCode: string
  bedType: 'FORMAL' | 'EXTRA'
  roomType: '双人间' | '三人间' | '单人间'
  genderLimit: '不限' | '男' | '女'
  isolationLevel: '无' | '接触隔离' | '飞沫隔离' | '空气隔离'
  dailyFee: number
  status: BedStatus
  lockVersion: number
  reserveExpireMinutes?: number
  patientName?: string
  admissionNo?: string
  note?: string
}
export interface BedCandidate {
  bedId: string
  bedCode: string
  score: number
}

const props = defineProps<{
  floor: '3F' | '4F'
  wardName?: string
  beds: BedInfo[]
  activeFilter: string
  selectedBedId?: string | null
  aiRecommendedMap: Map<string, BedCandidate>
  criticalBedNos: Set<string>
  allergyBedNos: Set<string>
  lockedBedIds?: Set<string>
  virtualWaitingCount?: number
  configMode?: boolean
  selectedRoomNo?: string | null
  roomCapacities?: Record<string, number>
  showNurseZones?: boolean
  nurseZoneMap?: Record<string, { zoneLabel: string; nurseName: string; tone: 'success' | 'accent' | 'danger' }>
}>()

const emit = defineEmits<{
  (e: 'select-bed', bed: BedInfo): void
  (e: 'open-waiting-pool'): void
  (e: 'select-room', roomNo: string): void
}>()

function isLocked(bed: BedInfo) {
  return Boolean(props.lockedBedIds?.has(bed.id))
}

const containerRef = ref<HTMLDivElement | null>(null)
const canvasRef = ref<HTMLCanvasElement | null>(null)

// 视口变换状态
const scale = ref(1)
const offsetX = ref(0)
const offsetY = ref(0)
let dragging = false
let dragMoved = false
let lastX = 0
let lastY = 0

// 命中测试缓存与交互悬停态（绘图引擎下沉至 cadCanvasRenderer.ts）
const hoveredWaitingPool = ref(false)
const hoveredRoomNo = ref<string | null>(null)
const hoveredBed = ref<BedInfo | null>(null)
const tooltipPos = ref({ x: 0, y: 0 })

const tooltipStyle = computed(() => {
  const cw = containerRef.value?.clientWidth || 900
  const ch = containerRef.value?.clientHeight || 560
  const left = tooltipPos.value.x + 16 + 220 > cw ? tooltipPos.value.x - 230 : tooltipPos.value.x + 16
  const top = tooltipPos.value.y + 16 + 110 > ch ? tooltipPos.value.y - 110 : tooltipPos.value.y + 16
  return { left: `${Math.max(8, left)}px`, top: `${Math.max(8, top)}px` }
})


function statusShort(s: BedStatus) {
  return bedStatusLabel(s)
}

function hasCritical(bed: BedInfo) {
  return Boolean(bed.admissionNo && props.criticalBedNos.has(bed.admissionNo))
}

const renderer = createCadSceneRenderer(props, {
  canvasRef,
  containerRef,
  scale,
  offsetX,
  offsetY,
  hoveredBed,
  hoveredRoomNo,
  hoveredWaitingPool,
  isLocked,
})
const { scheduleRender, cancelRender, hitTest, findRoom, isOverWaitingPool, groupRooms } = renderer
// 房间与床位自然序在绘图引擎中执行：naturalCompare(a.roomNo, b.roomNo) / naturalCompare(a.bedCode, b.bedCode)
function fitView() {
  const container = containerRef.value
  if (!container) return
  const cw = container.clientWidth
  const ch = container.clientHeight
  const metrics = computeCadLayoutMetrics(groupRooms(props.beds).length)
  const fit = computeFitTransform(cw, ch, metrics.worldW, metrics.worldH)
  scale.value = fit.scale
  offsetX.value = fit.offsetX
  offsetY.value = fit.offsetY
  scheduleRender()
}

function resetView() {
  fitView()
}

function zoomBy(factor: number) {
  const container = containerRef.value
  if (!container) return
  const cx = container.clientWidth / 2
  const cy = container.clientHeight / 2
  const next = Math.max(0.25, Math.min(2.6, scale.value * factor))
  const ratio = next / scale.value
  offsetX.value = cx - (cx - offsetX.value) * ratio
  offsetY.value = cy - (cy - offsetY.value) * ratio
  scale.value = next
  scheduleRender()
}

function screenToWorld(clientX: number, clientY: number) {
  const rect = canvasRef.value!.getBoundingClientRect()
  const lx = clientX - rect.left
  const ly = clientY - rect.top
  return {
    lx,
    ly,
    x: (lx - offsetX.value) / scale.value,
    y: (ly - offsetY.value) / scale.value,
  }
}

function onWheel(e: WheelEvent) {
  if (!(e.ctrlKey || e.metaKey)) {
    return
  }
  e.preventDefault()
  const factor = e.deltaY < 0 ? 1.1 : 0.91
  const pt = screenToWorld(e.clientX, e.clientY)
  const next = Math.max(0.25, Math.min(2.6, scale.value * factor))
  const ratio = next / scale.value
  offsetX.value = pt.lx - (pt.lx - offsetX.value) * ratio
  offsetY.value = pt.ly - (pt.ly - offsetY.value) * ratio
  scale.value = next
  scheduleRender()
}

function onPointerDown(e: PointerEvent) {
  dragging = true
  dragMoved = false
  lastX = e.clientX
  lastY = e.clientY
}

function onPointerMove(e: PointerEvent) {
  const pt = screenToWorld(e.clientX, e.clientY)
  tooltipPos.value = { x: pt.lx, y: pt.ly }

  if (dragging) {
    const dx = e.clientX - lastX
    const dy = e.clientY - lastY
    if (Math.abs(dx) > 3 || Math.abs(dy) > 3) dragMoved = true
    offsetX.value += dx
    offsetY.value += dy
    lastX = e.clientX
    lastY = e.clientY
    scheduleRender()
    return
  }

  if (props.configMode) {
    const rm = findRoom(pt.x, pt.y)
    const nextRoom = rm?.roomNo || null
    if (nextRoom !== hoveredRoomNo.value || hoveredBed.value) {
      hoveredRoomNo.value = nextRoom
      hoveredBed.value = null
      hoveredWaitingPool.value = false
      if (canvasRef.value) canvasRef.value.style.cursor = nextRoom ? 'pointer' : 'grab'
      scheduleRender()
    }
    return
  }

  const overWaiting = isOverWaitingPool(pt.x, pt.y)
  const found = hitTest(pt.x, pt.y)
  if (found?.id !== hoveredBed.value?.id || overWaiting !== hoveredWaitingPool.value) {
    hoveredBed.value = found
    hoveredWaitingPool.value = overWaiting
    if (canvasRef.value) canvasRef.value.style.cursor = found || overWaiting ? 'pointer' : 'grab'
    scheduleRender()
  }
}

function onPointerUp(e: PointerEvent) {
  const wasDrag = dragMoved
  dragging = false
  if (!wasDrag) {
    const pt = screenToWorld(e.clientX, e.clientY)
    if (props.configMode) {
      const rm = findRoom(pt.x, pt.y)
      if (rm) emit('select-room', rm.roomNo)
      return
    }
    const overWaiting = isOverWaitingPool(pt.x, pt.y)
    if (overWaiting) {
      emit('open-waiting-pool')
      return
    }
    const found = hitTest(pt.x, pt.y)
    if (found) emit('select-bed', found)
  }
}

function onPointerLeave() {
  dragging = false
  hoveredBed.value = null
  hoveredRoomNo.value = null
  hoveredWaitingPool.value = false
  scheduleRender()
}

watch(
  () => [
    props.beds,
    props.floor,
    props.wardName,
    props.activeFilter,
    props.selectedBedId,
    props.aiRecommendedMap.size,
    props.criticalBedNos.size,
    props.lockedBedIds?.size,
    props.virtualWaitingCount,
    props.configMode,
    props.selectedRoomNo,
    props.roomCapacities,
    props.showNurseZones,
    props.nurseZoneMap,
  ],
  () => scheduleRender(),
  { deep: true },
)

watch(
  () => {
    const metrics = computeCadLayoutMetrics(groupRooms(props.beds).length)
    const wing = metrics.hasSouthWing ? 'dual' : 'single'
    const hasBeds = props.beds.length > 0 ? '1' : '0'
    return `${wing}|${hasBeds}|${props.wardName ?? ''}|${props.floor}`
  },
  (next, prev) => {
    if (prev !== undefined && next !== prev) {
      fitView()
    }
  },
)

let resizeObserver: ResizeObserver | null = null

onMounted(() => {
  fitView()
  window.addEventListener('resize', fitView)
  if (containerRef.value && typeof ResizeObserver !== 'undefined') {
    resizeObserver = new ResizeObserver(() => {
      fitView()
    })
    resizeObserver.observe(containerRef.value)
  }
})

onBeforeUnmount(() => {
  cancelRender()
  window.removeEventListener('resize', fitView)
  resizeObserver?.disconnect()
})
</script>

<style scoped>
.canvas-map-wrap {
  display: flex;
  flex-direction: column;
  width: 100%;
  min-width: 0;
}
.canvas-controls {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px 12px;
  padding: 10px 16px;
  border-bottom: 1px solid var(--border);
  background: var(--surface);
  box-sizing: border-box;
  width: 100%;
}
.ctrl-left {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  min-width: 0;
}
.ctrl-right {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
  flex-shrink: 0;
}
.ctrl-hint {
  font-size: 12px;
  color: var(--muted);
}
.zoom-label {
  font-size: 12px;
  color: var(--fg);
  min-width: 40px;
  text-align: center;
}

.canvas-stage {
  position: relative;
  width: 100%;
  height: clamp(600px, calc(100vh - 190px), 920px);
  overflow: hidden;
  user-select: none;
  cursor: grab;
  background: var(--bg);
}
.canvas-stage canvas {
  display: block;
  width: 100%;
  height: 100%;
}

.canvas-tooltip {
  position: absolute;
  pointer-events: none;
  z-index: 20;
  padding: 8px 12px;
  border-radius: 8px;
  background: var(--surface);
  border: 1px solid var(--border);
  box-shadow: var(--shadow-md);
  font-size: 12px;
  width: 216px;
}
.tt-title { display: flex; align-items: center; justify-content: space-between; color: var(--fg); gap: 8px; }
.tt-name { font-weight: 600; }
.tt-meta { font-size: 11px; color: var(--muted); margin-top: 2px; }
.tt-ai { font-size: 11px; color: var(--accent); font-weight: 600; margin-top: 4px; }
.tt-crit { font-size: 11px; color: var(--danger); font-weight: 600; margin-top: 4px; }
.tt-lock { font-size: 11px; color: var(--warning); font-weight: 600; margin-top: 4px; }
</style>