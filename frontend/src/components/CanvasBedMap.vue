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
let rafId = 0

// 命中测试缓存
interface HitRect {
  bed: BedInfo
  x: number
  y: number
  w: number
  h: number
}
let hitRects: HitRect[] = []
let roomHitRects: { roomNo: string; x: number; y: number; w: number; h: number }[] = []
let waitingPoolRect: { x: number; y: number; w: number; h: number } | null = null
const hoveredWaitingPool = ref(false)
const hoveredRoomNo = ref<string | null>(null)
const hoveredBed = ref<BedInfo | null>(null)
const tooltipPos = ref({ x: 0, y: 0 })

// 标准病床固定比例（禁止随房宽拉伸）
const BED_W = 68
const BED_H = 120
const DEFAULT_WALL_OUT = 10
const DEFAULT_WALL_IN = 6

const tooltipStyle = computed(() => {
  const cw = containerRef.value?.clientWidth || 900
  const ch = containerRef.value?.clientHeight || 560
  const left = tooltipPos.value.x + 16 + 220 > cw ? tooltipPos.value.x - 230 : tooltipPos.value.x + 16
  const top = tooltipPos.value.y + 16 + 110 > ch ? tooltipPos.value.y - 110 : tooltipPos.value.y + 16
  return { left: `${Math.max(8, left)}px`, top: `${Math.max(8, top)}px` }
})

// CAD 专业建筑色板
const CAD = {
  paper: '#f6f8f7',
  gridMinor: '#e7edea',
  gridMajor: '#d5dfdb',
  border: '#90a39c',
  wallOuter: '#253531',
  wallInner: '#435852',
  wallLine: '#1b2724',
  windowFrame: '#3b524b',
  windowGlass: '#bfe0ea',
  roomFloor: '#ffffff',
  roomIsoBg: '#fdf2f1',
  bathFloor: '#f0f5f7',
  corridorFloor: '#eef2f0',
  corridorTile: '#e1e8e5',
  fixtureLine: '#5c736b',
  fixtureFill: '#e9efec',
  ink: '#1f2e2a',
  muted: '#5e736c',
  accent: '#0f766e',
  accentSoft: 'rgba(15, 118, 110, 0.14)',
  danger: '#c23a2b',
  dangerSoft: 'rgba(194, 58, 43, 0.14)',
  warning: '#b4690e',
  curtain: '#8ea39c',
  headwall: '#9db1aa',
}

function statusColors(s: BedStatus) {
  switch (s) {
    case 'AVAILABLE':
      return { blanket: '#d6f2e4', pillow: '#ffffff', stroke: '#15803d', head: '#15803d', text: '#14532d' }
    case 'OCCUPIED':
      return { blanket: '#d3ece8', pillow: '#ffffff', stroke: '#0f766e', head: '#0f766e', text: '#134e4a' }
    case 'RESERVED':
      return { blanket: '#d7eaf8', pillow: '#ffffff', stroke: '#0369a1', head: '#0369a1', text: '#0c4a6e' }
    case 'CLEANING':
      return { blanket: '#e7eaec', pillow: '#f8fafc', stroke: '#64748b', head: '#64748b', text: '#334155' }
    case 'MAINTENANCE':
      return { blanket: '#fae1de', pillow: '#fff5f5', stroke: '#b91c1c', head: '#b91c1c', text: '#7f1d1d' }
  }
}

function statusShort(s: BedStatus) {
  return bedStatusLabel(s)
}

function hasCritical(bed: BedInfo) {
  return Boolean(bed.admissionNo && props.criticalBedNos.has(bed.admissionNo))
}
function hasAllergy(bed: BedInfo) {
  return Boolean(bed.admissionNo && props.allergyBedNos.has(bed.admissionNo))
}
function matchesFilter(bed: BedInfo) {
  const f = props.activeFilter
  if (f === 'ALL') return true
  if (f === 'TURNOVER') return bed.status === 'CLEANING' || bed.status === 'MAINTENANCE'
  if (f === 'CRITICAL') return hasCritical(bed)
  if (f === 'SPECIAL') return bed.bedType === 'EXTRA' || bed.isolationLevel !== '无'
  return bed.status === f
}

interface RoomGroup {
  roomNo: string
  roomType: string
  genderLimit: string
  isolation: string
  beds: BedInfo[]
  capacity: number
}

function roomCapacity(roomNo: string, roomType: string, actualCount: number) {
  const configured = props.roomCapacities?.[roomNo]
  if (configured && configured >= 1) return Math.max(configured, actualCount)
  if (roomType.includes('四人')) return Math.max(4, actualCount)
  if (roomType.includes('三人')) return Math.max(3, actualCount)
  if (roomType.includes('双人')) return Math.max(2, actualCount)
  if (roomType.includes('单人')) return Math.max(1, actualCount)
  return Math.max(2, actualCount)
}

function groupRooms(beds: BedInfo[]): RoomGroup[] {
  const map = new Map<string, RoomGroup>()
  for (const b of beds) {
    if (!map.has(b.roomNo)) {
      map.set(b.roomNo, {
        roomNo: b.roomNo,
        roomType: b.roomType,
        genderLimit: b.genderLimit,
        isolation: b.isolationLevel,
        beds: [],
        capacity: 1,
      })
    }
    const g = map.get(b.roomNo)!
    g.beds.push(b)
    g.capacity = roomCapacity(g.roomNo, g.roomType, g.beds.length)
  }
  for (const group of map.values()) {
    group.beds.sort((a, b) => naturalCompare(a.bedCode, b.bedCode))
  }
  return Array.from(map.values()).sort((a, b) => naturalCompare(a.roomNo, b.roomNo))
}

// ------------------------------------------------------------------
// CAD 基础图元绘制工具
// ------------------------------------------------------------------
function drawRoundRect(ctx: CanvasRenderingContext2D, x: number, y: number, w: number, h: number, r = 4) {
  ctx.beginPath()
  ctx.roundRect(x, y, w, h, r)
}

function drawWallSegment(ctx: CanvasRenderingContext2D, x: number, y: number, w: number, h: number, outer = false) {
  ctx.fillStyle = outer ? CAD.wallOuter : CAD.wallInner
  ctx.fillRect(x, y, w, h)
  ctx.strokeStyle = CAD.wallLine
  ctx.lineWidth = 0.8
  ctx.strokeRect(x, y, w, h)
}

/** 建筑外窗（双线玻璃） */
function drawExteriorWindow(
  ctx: CanvasRenderingContext2D,
  x: number,
  y: number,
  w: number,
  horizontal = true,
  wallOut = DEFAULT_WALL_OUT,
) {
  const thick = wallOut
  ctx.save()
  ctx.fillStyle = '#ffffff'
  if (horizontal) {
    ctx.fillRect(x, y, w, thick)
    ctx.fillStyle = CAD.windowGlass
    ctx.fillRect(x + 2, y + 3, w - 4, thick - 6)
    ctx.strokeStyle = CAD.windowFrame
    ctx.lineWidth = 1
    ctx.strokeRect(x, y, w, thick)
    ctx.beginPath()
    ctx.moveTo(x + 2, y + thick / 2)
    ctx.lineTo(x + w - 2, y + thick / 2)
    ctx.stroke()
    // 窗框竖梃
    ctx.beginPath()
    ctx.moveTo(x + w / 2, y)
    ctx.lineTo(x + w / 2, y + thick)
    ctx.stroke()
  }
  ctx.restore()
}

/** 建筑开启门（门洞 + 90° 门扇 + 虚弧线） */
function drawDoor(
  ctx: CanvasRenderingContext2D,
  hingeX: number,
  hingeY: number,
  size: number,
  side: 'south-left' | 'north-left' | 'right-in' | 'left-in',
  wallThickness = DEFAULT_WALL_IN,
) {
  ctx.save()
  // 擦除门洞墙体
  ctx.fillStyle = CAD.roomFloor
  if (side === 'south-left') {
    ctx.fillRect(hingeX, hingeY - 1, size, wallThickness + 2)
    ctx.strokeStyle = CAD.fixtureLine
    ctx.lineWidth = 1.6
    ctx.beginPath()
    ctx.moveTo(hingeX, hingeY)
    ctx.lineTo(hingeX, hingeY - size)
    ctx.stroke()
    ctx.setLineDash([3, 3])
    ctx.lineWidth = 0.9
    ctx.beginPath()
    ctx.arc(hingeX, hingeY, size, -Math.PI / 2, 0, false)
    ctx.stroke()
  } else if (side === 'north-left') {
    ctx.fillRect(hingeX, hingeY - 1, size, wallThickness + 2)
    ctx.strokeStyle = CAD.fixtureLine
    ctx.lineWidth = 1.6
    ctx.beginPath()
    ctx.moveTo(hingeX, hingeY + wallThickness)
    ctx.lineTo(hingeX, hingeY + wallThickness + size)
    ctx.stroke()
    ctx.setLineDash([3, 3])
    ctx.lineWidth = 0.9
    ctx.beginPath()
    ctx.arc(hingeX, hingeY + wallThickness, size, 0, Math.PI / 2, false)
    ctx.stroke()
  } else if (side === 'right-in') {
    ctx.fillRect(hingeX - 1, hingeY, wallThickness + 2, size)
    ctx.strokeStyle = CAD.fixtureLine
    ctx.lineWidth = 1.4
    ctx.beginPath()
    ctx.moveTo(hingeX, hingeY)
    ctx.lineTo(hingeX - size, hingeY)
    ctx.stroke()
    ctx.setLineDash([2.5, 2.5])
    ctx.lineWidth = 0.85
    ctx.beginPath()
    ctx.arc(hingeX, hingeY, size, Math.PI / 2, Math.PI, false)
    ctx.stroke()
  } else if (side === 'left-in') {
    ctx.fillRect(hingeX - 1, hingeY, wallThickness + 2, size)
    ctx.strokeStyle = CAD.fixtureLine
    ctx.lineWidth = 1.4
    ctx.beginPath()
    ctx.moveTo(hingeX + wallThickness, hingeY)
    ctx.lineTo(hingeX + wallThickness + size, hingeY)
    ctx.stroke()
    ctx.setLineDash([2.5, 2.5])
    ctx.lineWidth = 0.85
    ctx.beginPath()
    ctx.arc(hingeX + wallThickness, hingeY, size, 0, Math.PI / 2, false)
    ctx.stroke()
  }
  ctx.restore()
}

/** 独立卫生间（马桶 + 洗手台 + 淋浴区地漏 + 门弧） */
function drawBathroom(
  ctx: CanvasRenderingContext2D,
  x: number,
  y: number,
  w: number,
  h: number,
  attachSide: 'left' | 'right',
  isNorth: boolean,
) {
  ctx.save()
  ctx.fillStyle = CAD.bathFloor
  ctx.fillRect(x, y, w, h)

  // 内隔墙
  ctx.strokeStyle = CAD.wallInner
  ctx.lineWidth = 3.5
  ctx.strokeRect(x, y, w, h)

  // 淋浴间（靠外侧）
  const shH = Math.min(44, h * 0.42)
  const shY = isNorth ? y + 3 : y + h - shH - 3
  ctx.strokeStyle = '#94aeb6'
  ctx.lineWidth = 1
  ctx.strokeRect(x + 4, shY, w - 8, shH)
  ctx.beginPath()
  ctx.moveTo(x + 4, shY)
  ctx.lineTo(x + w - 4, shY + shH)
  ctx.moveTo(x + w - 4, shY)
  ctx.lineTo(x + 4, shY + shH)
  ctx.stroke()
  // 地漏
  ctx.fillStyle = '#647d86'
  ctx.beginPath()
  ctx.arc(x + w / 2, shY + shH / 2, 2.6, 0, Math.PI * 2)
  ctx.fill()

  // 马桶（水箱 + 座圈）
  const tx = attachSide === 'right' ? x + w - 22 : x + 6
  const ty = isNorth ? shY + shH + 10 : y + 10
  ctx.fillStyle = '#ffffff'
  ctx.strokeStyle = CAD.fixtureLine
  ctx.lineWidth = 1
  ctx.fillRect(tx, ty, 15, 7)
  ctx.strokeRect(tx, ty, 15, 7)
  ctx.beginPath()
  ctx.ellipse(tx + 7.5, ty + 15, 6.5, 8.5, 0, 0, Math.PI * 2)
  ctx.fill()
  ctx.stroke()

  // 洗手台
  const sx = attachSide === 'right' ? x + 6 : x + w - 20
  const sy = isNorth ? y + h - 22 : y + 8
  ctx.fillStyle = '#ffffff'
  ctx.fillRect(sx, sy, 14, 15)
  ctx.strokeRect(sx, sy, 14, 15)
  ctx.beginPath()
  ctx.ellipse(sx + 7, sy + 7.5, 4.5, 5.2, 0, 0, Math.PI * 2)
  ctx.stroke()

  // 标签
  ctx.fillStyle = '#6c858e'
  ctx.font = '600 9px ui-monospace, monospace'
  ctx.textAlign = 'center'
  ctx.fillText('WC', x + w / 2, isNorth ? y + h - 6 : y + 13)

  // 卫生间开启门
  const doorY = isNorth ? y + h - 32 : y + 8
  if (attachSide === 'right') {
    drawDoor(ctx, x - 2, doorY, 22, 'right-in', 4)
  } else {
    drawDoor(ctx, x + w - 2, doorY, 22, 'left-in', 4)
  }

  ctx.restore()
}

/** 固定标准比例病床（含设备带、枕头、被褥、护栏、床头柜、陪护椅、输液架） */
function drawStandardBed(
  ctx: CanvasRenderingContext2D,
  bx: number,
  by: number,
  bed: BedInfo | null,
  isNorth: boolean,
  time: number,
  bayIndex: number,
) {
  ctx.save()

  // 床头设备带（氧气/负压吸引）
  const stripY = isNorth ? by - 8 : by + BED_H + 2
  ctx.fillStyle = CAD.headwall
  ctx.fillRect(bx + 4, stripY, BED_W - 8, 6)
  ctx.fillStyle = '#16a34a' // 氧气终端绿点
  ctx.beginPath()
  ctx.arc(bx + 18, stripY + 3, 1.8, 0, Math.PI * 2)
  ctx.fill()
  ctx.fillStyle = '#eab308' // 负压吸引黄点
  ctx.beginPath()
  ctx.arc(bx + 28, stripY + 3, 1.8, 0, Math.PI * 2)
  ctx.fill()
  ctx.fillStyle = '#0284c7' // 呼叫对讲蓝点
  ctx.beginPath()
  ctx.arc(bx + BED_W - 18, stripY + 3, 1.8, 0, Math.PI * 2)
  ctx.fill()

  // 床头柜（位于床头右侧）
  const cabX = bx + BED_W + 5
  const cabY = isNorth ? by + 4 : by + BED_H - 26
  ctx.fillStyle = CAD.fixtureFill
  ctx.strokeStyle = CAD.fixtureLine
  ctx.lineWidth = 1
  ctx.fillRect(cabX, cabY, 20, 22)
  ctx.strokeRect(cabX, cabY, 20, 22)
  ctx.beginPath()
  ctx.moveTo(cabX + 2, cabY + 11)
  ctx.lineTo(cabX + 18, cabY + 11)
  ctx.stroke()

  // 陪护椅（位于床尾外侧）
  const chX = bx + BED_W + 7
  const chY = isNorth ? by + BED_H - 24 : by + 6
  ctx.fillStyle = '#f1f5f4'
  ctx.strokeStyle = '#7e938c'
  ctx.lineWidth = 0.9
  drawRoundRect(ctx, chX, chY, 16, 16, 3)
  ctx.fill()
  ctx.stroke()
  // 椅背
  ctx.fillStyle = '#cbd6d2'
  ctx.fillRect(chX + 12, chY + 2, 3, 12)

  // 输液架（床头左上角圆圈十字）
  const ivX = bx - 5
  const ivY = isNorth ? by + 10 : by + BED_H - 10
  ctx.strokeStyle = '#64748b'
  ctx.lineWidth = 0.9
  ctx.beginPath()
  ctx.arc(ivX, ivY, 4.5, 0, Math.PI * 2)
  ctx.stroke()
  ctx.beginPath()
  ctx.moveTo(ivX - 3.5, ivY)
  ctx.lineTo(ivX + 3.5, ivY)
  ctx.moveTo(ivX, ivY - 3.5)
  ctx.lineTo(ivX, ivY + 3.5)
  ctx.stroke()

  // 如果只是房间容量预留虚位（mock 数据暂未填满床位）
  if (!bed) {
    ctx.setLineDash([4, 4])
    ctx.strokeStyle = '#a8bbb4'
    ctx.fillStyle = 'rgba(241, 245, 244, 0.55)'
    ctx.lineWidth = 1.2
    drawRoundRect(ctx, bx, by, BED_W, BED_H, 5)
    ctx.fill()
    ctx.stroke()
    ctx.setLineDash([])
    // 枕头虚影
    const py = isNorth ? by + 8 : by + BED_H - 26
    ctx.strokeStyle = '#c2d1cb'
    ctx.strokeRect(bx + 12, py, BED_W - 24, 18)
    ctx.fillStyle = '#8fa39b'
    ctx.font = '500 10px system-ui, sans-serif'
    ctx.textAlign = 'center'
    ctx.fillText(`预留位 ${bayIndex + 1}`, bx + BED_W / 2, by + BED_H / 2 + 4)
    ctx.restore()
    return
  }

  const sc = statusColors(bed.status)
  const locked = isLocked(bed)
  const isAi = !locked && props.aiRecommendedMap.has(bed.id)
  const isCrit = hasCritical(bed)
  const isSel = props.selectedBedId === bed.id
  const isHov = hoveredBed.value?.id === bed.id
  const dimmed = !matchesFilter(bed)

  ctx.globalAlpha = dimmed ? 0.24 : 1

  // 脉冲光环（AI 推荐 / 危急值 / 当前定位床位）
  if (isSel) {
    const p1 = (time % 1400) / 1400
    const p2 = ((time + 700) % 1400) / 1400
    ctx.save()
    // 双层扩散雷达波纹
    for (const p of [p1, p2]) {
      ctx.strokeStyle = `rgba(2, 132, 199, ${(1 - p) * 0.9})`
      ctx.lineWidth = 3 - p * 1.5
      const pad = 4 + p * 16
      drawRoundRect(ctx, bx - pad, by - pad, BED_W + pad * 2, BED_H + pad * 2, 8 + pad * 0.4)
      ctx.stroke()
    }
    // 高亮常驻外框
    ctx.strokeStyle = '#0284c7'
    ctx.lineWidth = 3
    drawRoundRect(ctx, bx - 4, by - 4, BED_W + 8, BED_H + 8, 8)
    ctx.stroke()
    ctx.restore()
  } else if (isAi || isCrit) {
    const pulse = 0.5 + 0.5 * Math.sin(time / 280)
    ctx.save()
    ctx.strokeStyle = isCrit ? `rgba(194, 58, 43, ${0.4 + pulse * 0.5})` : `rgba(15, 118, 110, ${0.4 + pulse * 0.5})`
    ctx.lineWidth = 2.5 + pulse * 2.5
    drawRoundRect(ctx, bx - 4, by - 4, BED_W + 8, BED_H + 8, 8)
    ctx.stroke()
    ctx.restore()
  }

  // 当前定位悬浮跳动指示标
  if (isSel) {
    const bob = Math.sin(time / 220) * 3.5
    const pinX = bx + BED_W / 2
    const pinY = by - 14 + bob
    ctx.save()
    // 蓝色三角形箭头
    ctx.fillStyle = '#0284c7'
    ctx.beginPath()
    ctx.moveTo(pinX, pinY + 7)
    ctx.lineTo(pinX - 6, pinY - 1)
    ctx.lineTo(pinX + 6, pinY - 1)
    ctx.closePath()
    ctx.fill()
    // 醒目标签
    const tag = `定位 ${bed.bedCode}`
    ctx.font = '700 10px ui-monospace, monospace'
    const tw = Math.max(58, ctx.measureText(tag).width + 12)
    ctx.fillStyle = '#0284c7'
    drawRoundRect(ctx, pinX - tw / 2, pinY - 19, tw, 18, 9)
    ctx.fill()
    ctx.fillStyle = '#ffffff'
    ctx.textAlign = 'center'
    ctx.fillText(tag, pinX, pinY - 6.5)
    ctx.restore()
  }

  // 床体底板阴影
  ctx.save()
  ctx.fillStyle = 'rgba(20, 35, 30, 0.08)'
  drawRoundRect(ctx, bx + 2, by + 2, BED_W, BED_H, 5)
  ctx.fill()
  ctx.restore()

  // 床架外框
  ctx.fillStyle = '#ffffff'
  ctx.strokeStyle = isSel ? CAD.accent : isHov ? '#0f766e' : sc.stroke
  ctx.lineWidth = isSel || isHov ? 2.4 : bed.bedType === 'EXTRA' ? 1.8 : 1.4
  if (bed.status === 'CLEANING' || bed.bedType === 'EXTRA') ctx.setLineDash([4, 3])
  drawRoundRect(ctx, bx, by, BED_W, BED_H, 5)
  ctx.fill()
  ctx.stroke()
  ctx.setLineDash([])

  // 两侧护栏
  ctx.strokeStyle = sc.stroke
  ctx.lineWidth = 2.2
  const railStart = by + 26
  const railEnd = by + BED_H - 26
  ctx.beginPath()
  ctx.moveTo(bx + 1.5, railStart)
  ctx.lineTo(bx + 1.5, railEnd)
  ctx.moveTo(bx + BED_W - 1.5, railStart)
  ctx.lineTo(bx + BED_W - 1.5, railEnd)
  ctx.stroke()

  // 床头板
  const hbY = isNorth ? by : by + BED_H - 6
  ctx.fillStyle = sc.head
  drawRoundRect(ctx, bx, hbY, BED_W, 6, 2)
  ctx.fill()

  // 枕头
  const pilY = isNorth ? by + 10 : by + BED_H - 28
  ctx.fillStyle = sc.pillow
  ctx.strokeStyle = '#b4c5be'
  ctx.lineWidth = 0.9
  drawRoundRect(ctx, bx + 11, pilY, BED_W - 22, 18, 4)
  ctx.fill()
  ctx.stroke()

  // 被褥区域
  const blY = isNorth ? by + 33 : by + 6
  const blH = BED_H - 39
  ctx.fillStyle = sc.blanket
  drawRoundRect(ctx, bx + 4, blY, BED_W - 8, blH, 3)
  ctx.fill()
  // 被角折线
  ctx.strokeStyle = sc.stroke
  ctx.globalAlpha = dimmed ? 0.2 : 0.45
  ctx.lineWidth = 1
  const foldY = isNorth ? blY + 12 : blY + blH - 12
  ctx.beginPath()
  ctx.moveTo(bx + 4, foldY)
  ctx.lineTo(bx + BED_W - 4, foldY)
  ctx.stroke()
  ctx.globalAlpha = dimmed ? 0.24 : 1

  // 文字信息（居中叠在床位被褥上）
  ctx.textAlign = 'center'
  const cx = bx + BED_W / 2
  const codeY = isNorth ? blY + 26 : blY + 20
  ctx.fillStyle = sc.text
  ctx.font = '700 10.5px ui-monospace, monospace'
  ctx.fillText(bed.bedCode, cx, codeY)

  const bedLabel = formatCanvasBedLabel(bed.patientName, statusShort(bed.status))
  ctx.fillStyle = CAD.ink
  ctx.font = `600 ${bedLabel.fontSize}px system-ui, -apple-system, sans-serif`
  ctx.fillText(bedLabel.text, cx, codeY + 17)

  const subLabel =
    bed.status === 'RESERVED' && bed.reserveExpireMinutes
      ? `${bed.reserveExpireMinutes}m`
      : `¥${bed.dailyFee}`
  ctx.fillStyle = CAD.muted
  ctx.font = '500 9.5px ui-monospace, monospace'
  ctx.fillText(subLabel, cx, codeY + 32)

  // 隔离 / 包房锁床遮罩与矢量锁标
  if (locked) {
    ctx.save()
    ctx.fillStyle = 'rgba(180, 105, 14, 0.12)'
    drawRoundRect(ctx, bx, by, BED_W, BED_H, 5)
    ctx.fill()
    ctx.strokeStyle = CAD.warning
    ctx.lineWidth = 1.6
    ctx.setLineDash([4, 3])
    ctx.stroke()
    ctx.setLineDash([])
    ctx.strokeStyle = 'rgba(180, 105, 14, 0.24)'
    ctx.lineWidth = 1
    ctx.beginPath()
    ctx.moveTo(bx + 8, by + 8)
    ctx.lineTo(bx + BED_W - 8, by + BED_H - 8)
    ctx.moveTo(bx + BED_W - 8, by + 8)
    ctx.lineTo(bx + 8, by + BED_H - 8)
    ctx.stroke()
    const lx = bx + BED_W / 2
    const ly = by + (isNorth ? 20 : BED_H - 22)
    ctx.strokeStyle = CAD.warning
    ctx.lineWidth = 1.6
    ctx.beginPath()
    ctx.arc(lx, ly - 3, 4.5, Math.PI, 0, false)
    ctx.stroke()
    ctx.fillStyle = CAD.warning
    drawRoundRect(ctx, lx - 6.5, ly - 2, 13, 10, 2)
    ctx.fill()
    ctx.fillStyle = '#ffffff'
    ctx.beginPath()
    ctx.arc(lx, ly + 3, 1.5, 0, Math.PI * 2)
    ctx.fill()
    ctx.restore()
  }

  // 右上角 / 顶部状态小徽章
  if (locked) {
    drawBadgePill(ctx, bx + BED_W / 2, isNorth ? by + BED_H - 9 : by + 9, '锁床', CAD.warning)
  } else if (isAi) {
    drawBadgePill(ctx, bx + BED_W / 2, isNorth ? by + BED_H - 9 : by + 9, `AI ${props.aiRecommendedMap.get(bed.id)?.score}`, CAD.accent)
  } else if (isCrit) {
    drawBadgePill(ctx, bx + BED_W / 2, isNorth ? by + BED_H - 9 : by + 9, '危急', CAD.danger)
  } else if (bed.bedType === 'EXTRA') {
    drawBadgePill(ctx, bx + BED_W / 2, isNorth ? by + BED_H - 9 : by + 9, '加床', CAD.warning)
  } else if (hasAllergy(bed)) {
    drawBadgePill(ctx, bx + BED_W / 2, isNorth ? by + BED_H - 9 : by + 9, '敏', CAD.danger)
  }

  // 在院/危急床头监护仪小符号（位于床头柜上方）
  if (bed.status === 'OCCUPIED') {
    const mx = bx + BED_W + 6
    const my = isNorth ? by - 2 : by + BED_H - 36
    ctx.fillStyle = isCrit ? '#fee2e2' : '#1e293b'
    ctx.strokeStyle = isCrit ? CAD.danger : '#475569'
    ctx.lineWidth = 0.8
    ctx.fillRect(mx, my, 18, 9)
    ctx.strokeRect(mx, my, 18, 9)
    // 心电小折线
    ctx.strokeStyle = isCrit ? '#ef4444' : '#34d399'
    ctx.lineWidth = 1
    ctx.beginPath()
    ctx.moveTo(mx + 2, my + 5)
    ctx.lineTo(mx + 5, my + 5)
    ctx.lineTo(mx + 7, my + 2)
    ctx.lineTo(mx + 9, my + 8)
    ctx.lineTo(mx + 11, my + 5)
    ctx.lineTo(mx + 16, my + 5)
    ctx.stroke()
  }

  hitRects.push({ bed, x: bx - 4, y: by - 6, w: BED_W + 8, h: BED_H + 12 })
  ctx.restore()
}

function drawBadgePill(ctx: CanvasRenderingContext2D, cx: number, cy: number, text: string, color: string) {
  ctx.save()
  ctx.font = '700 9px ui-monospace, monospace'
  const w = Math.max(26, ctx.measureText(text).width + 10)
  ctx.fillStyle = color
  drawRoundRect(ctx, cx - w / 2, cy - 7, w, 14, 7)
  ctx.fill()
  ctx.fillStyle = '#ffffff'
  ctx.textAlign = 'center'
  ctx.fillText(text, cx, cy + 3)
  ctx.restore()
}

/** 单个病房（含墙体、外窗、独立卫生间、隔帘、标准床位排布） */
function drawRoom(
  ctx: CanvasRenderingContext2D,
  room: RoomGroup,
  x: number,
  y: number,
  w: number,
  h: number,
  isNorth: boolean,
  time: number,
  metrics: CadLayoutMetrics,
) {
  ctx.save()
  const isIso = room.isolation !== '无'

  // 病房底色
  ctx.fillStyle = isIso ? CAD.roomIsoBg : CAD.roomFloor
  ctx.fillRect(x, y, w, h)

  // 隔离病房轻微斜线底纹
  if (isIso) {
    ctx.save()
    ctx.beginPath()
    ctx.rect(x, y, w, h)
    ctx.clip()
    ctx.strokeStyle = 'rgba(194, 58, 43, 0.08)'
    ctx.lineWidth = 1
    for (let d = -h; d < w + h; d += 14) {
      ctx.beginPath()
      ctx.moveTo(x + d, y)
      ctx.lineTo(x + d + h, y + h)
      ctx.stroke()
    }
    ctx.restore()
  }

  // 房间外窗（沿大楼外墙）
  const winW = Math.min(110, w * 0.42)
  const winX = x + (w - winW) / 2 - 22
  const outerWallY = isNorth
    ? metrics.shellY
    : metrics.shellY + metrics.shellH - metrics.wallOut
  drawExteriorWindow(ctx, winX, outerWallY, winW, true, metrics.wallOut)

  // 独立卫生间（固定尺寸放在右侧角落）
  const bathW = 68
  const bathH = 112
  const bathX = x + w - bathW - 2
  const bathY = isNorth ? y + h - bathH - 2 : y + 2
  drawBathroom(ctx, bathX, bathY, bathW, bathH, 'right', isNorth)

  // 房号与属性标题
  const headerY = isNorth ? y + h - 18 : y + 18
  ctx.textAlign = 'left'
  ctx.fillStyle = CAD.ink
  ctx.font = '700 12.5px ui-monospace, monospace'
  ctx.fillText(`${room.roomNo}室`, x + 12, headerY)

  ctx.fillStyle = CAD.muted
  ctx.font = '500 10.5px system-ui, sans-serif'
  ctx.fillText(`${room.roomType} · ${room.genderLimit}`, x + 56, headerY)

  if (isIso) {
    ctx.fillStyle = CAD.danger
    ctx.font = '700 10px system-ui, sans-serif'
    ctx.fillText(`隔离：${room.isolation}`, x + 12, isNorth ? headerY - 14 : headerY + 14)
  }

  // 计算可用床位排布区（扣除卫生间和门洞走廊缓冲）
  const areaX = x + 16
  const areaW = w - bathW - 30
  const bays = room.capacity
  const bedPitch =
    bays >= 4
      ? Math.max(76, Math.min(88, (areaW - 6) / bays))
      : bays === 3
        ? Math.min(106, areaW / bays)
        : bays === 2
          ? Math.min(126, areaW / 2)
          : areaW
  const startX =
    bays === 1
      ? areaX + (areaW - BED_W) / 2 - 8
      : bays >= 4
        ? areaX + Math.max(2, (areaW - (bays - 1) * bedPitch - BED_W) / 2)
        : areaX + Math.max(0, (areaW - (bays - 1) * bedPitch - (BED_W + 24)) / 2)
  const bedY = isNorth ? y + 22 : y + h - BED_H - 22

  // 依次画固定比例病床 + 隔帘虚线
  for (let i = 0; i < bays; i++) {
    const bx = startX + i * bedPitch
    const bed = room.beds[i] || null
    drawStandardBed(ctx, bx, bedY, bed, isNorth, time, i)

    // 相邻床位间隐私隔帘虚线
    if (i < bays - 1) {
      const cx = bx + BED_W + (bedPitch - BED_W) / 2 + (bays >= 4 ? 0 : 8)
      ctx.save()
      ctx.setLineDash([4, 3])
      ctx.strokeStyle = CAD.curtain
      ctx.lineWidth = 1.2
      ctx.beginPath()
      ctx.moveTo(cx, bedY - 6)
      ctx.lineTo(cx, bedY + BED_H + 10)
      ctx.stroke()
      ctx.restore()
    }
  }

  // 门洞开启弧线（通向中央主走廊）
  const doorSize = 32
  const doorX = x + Math.min(w - bathW - doorSize - 18, w * 0.44)
  if (isNorth) {
    drawDoor(ctx, doorX, y + h - 1, doorSize, 'south-left', metrics.wallIn + 1)
  } else {
    drawDoor(ctx, doorX, y - metrics.wallIn + 1, doorSize, 'north-left', metrics.wallIn + 1)
  }

  // 责任护士管床分区图层（叠加在非配置模式）
  if (props.showNurseZones && !props.configMode) {
    const zone = props.nurseZoneMap?.[room.roomNo]
    if (zone) {
      const zColor = zone.tone === 'danger' ? '#c23a2b' : zone.tone === 'accent' ? '#0f766e' : '#15803d'
      const zFill =
        zone.tone === 'danger'
          ? 'rgba(194, 58, 43, 0.06)'
          : zone.tone === 'accent'
            ? 'rgba(15, 118, 110, 0.05)'
            : 'rgba(21, 128, 61, 0.05)'
      ctx.save()
      ctx.fillStyle = zFill
      ctx.fillRect(x + 2, y + 2, w - 4, h - 4)
      ctx.strokeStyle = zColor
      ctx.lineWidth = zone.tone === 'danger' ? 2.4 : 1.5
      ctx.setLineDash(zone.tone === 'danger' ? [6, 3] : [4, 4])
      ctx.strokeRect(x + 3, y + 3, w - 6, h - 6)
      ctx.setLineDash([])
      const loadTag = zone.tone === 'danger' ? '·偏高' : zone.tone === 'accent' ? '·均衡' : '·可接'
      drawBadgePill(ctx, x + w - 118, isNorth ? y + 14 : y + h - 14, `${zone.zoneLabel} ${zone.nurseName}${loadTag}`, zColor)
      ctx.restore()
    }
  }

  // 记录房间点击命中区域（配置模式用）
  roomHitRects.push({ roomNo: room.roomNo, x, y, w, h })
  if (props.configMode) {
    const isSelected = props.selectedRoomNo === room.roomNo
    const isHovered = hoveredRoomNo.value === room.roomNo
    ctx.save()
    if (isSelected || isHovered) {
      ctx.fillStyle = isSelected ? 'rgba(15, 118, 110, 0.12)' : 'rgba(15, 118, 110, 0.06)'
      ctx.fillRect(x + 2, y + 2, w - 4, h - 4)
      ctx.strokeStyle = CAD.accent
      ctx.lineWidth = isSelected ? 3 : 2
      if (!isSelected) ctx.setLineDash([6, 4])
      ctx.strokeRect(x + 3, y + 3, w - 6, h - 6)
      ctx.setLineDash([])
    } else {
      ctx.strokeStyle = 'rgba(15, 118, 110, 0.35)'
      ctx.lineWidth = 1.2
      ctx.setLineDash([5, 4])
      ctx.strokeRect(x + 4, y + 4, w - 8, h - 8)
      ctx.setLineDash([])
    }
    const label = isSelected
      ? `已选中 · ${room.capacity}人`
      : `配置人数 (${room.beds.length}/${room.capacity})`
    drawBadgePill(ctx, x + w - 118, isNorth ? y + 14 : y + h - 14, label, isSelected ? CAD.accent : '#334155')
    ctx.restore()
  }

  ctx.restore()
}

/** 绘制电梯井（双井 + CAD 交叉线） */
function drawElevators(ctx: CanvasRenderingContext2D, x: number, y: number, w: number, h: number) {
  ctx.save()
  const half = (w - 8) / 2
  for (let i = 0; i < 2; i++) {
    const ex = x + i * (half + 8)
    ctx.fillStyle = '#e5ece9'
    ctx.fillRect(ex, y, half, h)
    ctx.strokeStyle = CAD.wallInner
    ctx.lineWidth = 2.5
    ctx.strokeRect(ex, y, half, h)
    // CAD 对角线
    ctx.strokeStyle = '#8fa39b'
    ctx.lineWidth = 1
    ctx.beginPath()
    ctx.moveTo(ex, y)
    ctx.lineTo(ex + half, y + h)
    ctx.moveTo(ex + half, y)
    ctx.lineTo(ex, y + h)
    ctx.stroke()
    // 门缝
    ctx.fillStyle = CAD.accent
    ctx.fillRect(ex + half * 0.2, y + h - 3, half * 0.6, 3)
    ctx.fillStyle = CAD.ink
    ctx.font = '600 9px ui-monospace, monospace'
    ctx.textAlign = 'center'
    ctx.fillText(`EL-${i + 1}`, ex + half / 2, y + h / 2 + 3)
  }
  ctx.fillStyle = CAD.muted
  ctx.font = '600 10px system-ui, sans-serif'
  ctx.textAlign = 'center'
  ctx.fillText('急救电梯厅', x + w / 2, y + h + 14)
  ctx.restore()
}

/** 绘制消防楼梯间（踏步线 + 上下箭头） */
function drawStairwell(ctx: CanvasRenderingContext2D, x: number, y: number, w: number, h: number) {
  ctx.save()
  ctx.fillStyle = '#eef3f1'
  ctx.fillRect(x, y, w, h)
  ctx.strokeStyle = CAD.wallInner
  ctx.lineWidth = 2.5
  ctx.strokeRect(x, y, w, h)
  ctx.strokeStyle = '#8fa39b'
  ctx.lineWidth = 0.9
  const steps = 9
  const sw = w / steps
  for (let i = 1; i < steps; i++) {
    ctx.beginPath()
    ctx.moveTo(x + i * sw, y + 3)
    ctx.lineTo(x + i * sw, y + h / 2 - 3)
    ctx.moveTo(x + i * sw, y + h / 2 + 3)
    ctx.lineTo(x + i * sw, y + h - 3)
    ctx.stroke()
  }
  // 中间扶手线
  ctx.strokeStyle = CAD.fixtureLine
  ctx.lineWidth = 1.6
  ctx.beginPath()
  ctx.moveTo(x + 4, y + h / 2)
  ctx.lineTo(x + w - 12, y + h / 2)
  ctx.stroke()
  // 箭头
  ctx.fillStyle = CAD.muted
  ctx.font = '600 9.5px system-ui, sans-serif'
  ctx.textAlign = 'center'
  ctx.fillText('消防楼梯', x + w / 2, y + h + 14)
  ctx.restore()
}

/** 绘制治疗室 / 配药间 */
function drawTreatmentRoom(ctx: CanvasRenderingContext2D, x: number, y: number, w: number, h: number) {
  ctx.save()
  ctx.fillStyle = '#f2f7f6'
  ctx.fillRect(x, y, w, h)
  ctx.strokeStyle = CAD.wallInner
  ctx.lineWidth = 2.5
  ctx.strokeRect(x, y, w, h)
  // L 型不锈钢配药台
  ctx.fillStyle = '#dfeae7'
  ctx.strokeStyle = CAD.fixtureLine
  ctx.lineWidth = 1
  ctx.fillRect(x + 4, y + 4, w - 8, 18)
  ctx.strokeRect(x + 4, y + 4, w - 8, 18)
  ctx.fillRect(x + 4, y + 22, 18, h - 38)
  ctx.strokeRect(x + 4, y + 22, 18, h - 38)
  // 水槽
  ctx.fillStyle = '#ffffff'
  ctx.strokeRect(x + w - 34, y + 7, 22, 12)
  ctx.fillStyle = '#0284c7'
  ctx.beginPath()
  ctx.arc(x + w - 23, y + 13, 1.8, 0, Math.PI * 2)
  ctx.fill()
  // 医用冰箱
  ctx.fillStyle = '#e0f2fe'
  ctx.fillRect(x + 6, y + h - 22, 22, 16)
  ctx.strokeRect(x + 6, y + h - 22, 22, 16)

  ctx.fillStyle = CAD.ink
  ctx.font = '700 11px system-ui, sans-serif'
  ctx.textAlign = 'center'
  ctx.fillText('治疗室 / 配药间', x + w / 2 + 6, y + h / 2 + 8)
  ctx.fillStyle = CAD.muted
  ctx.font = '500 9px system-ui, sans-serif'
  ctx.fillText('含医用冷藏柜', x + w / 2 + 6, y + h / 2 + 22)
  ctx.restore()
}

/** 绘制中央 U 型弧形护士站 */
function drawNurseStation(ctx: CanvasRenderingContext2D, x: number, y: number, w: number, h: number) {
  ctx.save()
  // 岛台阴影
  ctx.fillStyle = 'rgba(15, 118, 110, 0.08)'
  drawRoundRect(ctx, x + 3, y + 3, w, h, 26)
  ctx.fill()

  // U 型外台面
  ctx.fillStyle = '#ffffff'
  ctx.strokeStyle = CAD.accent
  ctx.lineWidth = 2.6
  drawRoundRect(ctx, x, y, w, h, 26)
  ctx.fill()
  ctx.stroke()

  // 内台面（木纹/浅灰接待台沿）
  ctx.fillStyle = '#dff0ec'
  ctx.strokeStyle = '#7bb2aa'
  ctx.lineWidth = 1.2
  drawRoundRect(ctx, x + 12, y + 12, w - 24, h - 24, 18)
  ctx.fill()
  ctx.stroke()

  // 内部工作区
  ctx.fillStyle = '#ffffff'
  drawRoundRect(ctx, x + 28, y + 26, w - 56, h - 52, 10)
  ctx.fill()

  // 3 组电脑显示器 + 办公椅
  const stations = [x + w * 0.25, x + w * 0.5, x + w * 0.75]
  for (const sx of stations) {
    // 顶部显示器
    ctx.fillStyle = '#1e293b'
    ctx.fillRect(sx - 10, y + 15, 20, 5)
    // 座椅
    ctx.fillStyle = '#cbd5e1'
    ctx.strokeStyle = '#475569'
    ctx.lineWidth = 0.8
    ctx.beginPath()
    ctx.arc(sx, y + h - 20, 6.5, 0, Math.PI * 2)
    ctx.fill()
    ctx.stroke()
  }

  // 文字信息
  const occ = props.beds.filter((b) => b.status === 'OCCUPIED').length
  const avail = props.beds.filter((b) => b.status === 'AVAILABLE').length
  const crit = props.beds.filter((b) => hasCritical(b)).length

  const wardTitle = resolveCadWardTitle(props.wardName, props.floor)
  ctx.textAlign = 'center'
  ctx.fillStyle = CAD.accent
  ctx.font = '700 14px system-ui, sans-serif'
  ctx.fillText(`中央护士站 · ${wardTitle.shortName}`, x + w / 2, y + h / 2 - 2)

  ctx.fillStyle = CAD.muted
  ctx.font = '600 10.5px ui-monospace, monospace'
  ctx.fillText(`在院 ${occ}  ·  空床 ${avail}  ·  危急 ${crit}`, x + w / 2, y + h / 2 + 16)

  // 抢救车位（紧贴右侧上方）
  const rcX = x + w + 12
  const rcY = y + 4
  ctx.fillStyle = '#fef2f2'
  ctx.strokeStyle = CAD.danger
  ctx.lineWidth = 1.4
  ctx.fillRect(rcX, rcY, 64, 38)
  ctx.strokeRect(rcX, rcY, 64, 38)
  ctx.fillStyle = CAD.danger
  ctx.font = '700 9.5px system-ui, sans-serif'
  ctx.fillText('抢救车', rcX + 32, rcY + 16)
  ctx.font = '600 8px ui-monospace, monospace'
  ctx.fillText('AED', rcX + 32, rcY + 29)

  // 虚拟待床池（护士站旁可点击交互区域）
  const wpX = x + w + 12
  const wpY = y + 48
  const wpW = 112
  const wpH = h - 52
  const waitCount = props.virtualWaitingCount || 0
  waitingPoolRect = { x: wpX, y: wpY, w: wpW, h: wpH }
  ctx.save()
  ctx.fillStyle = hoveredWaitingPool.value ? '#e0f2fe' : '#f0f9ff'
  ctx.strokeStyle = hoveredWaitingPool.value ? '#0284c7' : '#38bdf8'
  ctx.lineWidth = hoveredWaitingPool.value ? 2 : 1.5
  ctx.setLineDash([4, 3])
  drawRoundRect(ctx, wpX, wpY, wpW, wpH, 8)
  ctx.fill()
  ctx.stroke()
  ctx.setLineDash([])
  ctx.fillStyle = '#0369a1'
  ctx.font = '700 10.5px system-ui, sans-serif'
  ctx.textAlign = 'center'
  ctx.fillText('虚拟待床池', wpX + wpW / 2, wpY + 19)
  ctx.fillStyle = waitCount > 0 ? '#0c4a6e' : CAD.muted
  ctx.font = '700 16px ui-monospace, monospace'
  ctx.fillText(`${waitCount}`, wpX + wpW / 2, wpY + 40)
  ctx.font = '500 8.5px system-ui, sans-serif'
  ctx.fillStyle = '#0284c7'
  ctx.fillText('点击分配空床', wpX + wpW / 2, wpY + 53)
  ctx.restore()

  ctx.restore()
}

/** 洁物间 / 污物间（双通道） */
function drawUtilityRooms(ctx: CanvasRenderingContext2D, x: number, y: number, w: number, h: number) {
  ctx.save()
  const half = (w - 8) / 2

  // 洁物间
  ctx.fillStyle = '#f0fdf4'
  ctx.fillRect(x, y, half, h)
  ctx.strokeStyle = CAD.wallInner
  ctx.lineWidth = 2.5
  ctx.strokeRect(x, y, half, h)
  ctx.fillStyle = '#dcfce7'
  ctx.strokeStyle = '#65a37e'
  ctx.lineWidth = 0.9
  ctx.fillRect(x + 8, y + 8, half - 16, 12)
  ctx.strokeRect(x + 8, y + 8, half - 16, 12)
  ctx.fillStyle = '#166534'
  ctx.font = '700 11px system-ui, sans-serif'
  ctx.textAlign = 'center'
  ctx.fillText('洁物间', x + half / 2, y + h / 2 + 4)
  ctx.font = '500 9px system-ui, sans-serif'
  ctx.fillStyle = CAD.muted
  ctx.fillText('无菌布草', x + half / 2, y + h / 2 + 19)

  // 污物间
  const dx = x + half + 8
  ctx.fillStyle = '#fff7ed'
  ctx.fillRect(dx, y, half, h)
  ctx.strokeStyle = '#b45309'
  ctx.lineWidth = 2.2
  ctx.setLineDash([5, 3])
  ctx.strokeRect(dx, y, half, h)
  ctx.setLineDash([])
  // 双槽污物池
  ctx.fillStyle = '#ffffff'
  ctx.strokeStyle = '#b45309'
  ctx.lineWidth = 0.9
  ctx.strokeRect(dx + 12, y + 8, 22, 14)
  ctx.strokeRect(dx + 38, y + 8, 22, 14)
  ctx.fillStyle = '#9a3412'
  ctx.font = '700 11px system-ui, sans-serif'
  ctx.fillText('污物间', dx + half / 2, y + h / 2 + 4)
  ctx.font = '500 9px system-ui, sans-serif'
  ctx.fillStyle = '#b45309'
  ctx.fillText('终末消毒', dx + half / 2, y + h / 2 + 19)

  ctx.restore()
}

/** 指北针 & 比例尺 & 图签 */
function drawTitleAnnotations(ctx: CanvasRenderingContext2D, metrics: CadLayoutMetrics) {
  ctx.save()

  // 指北针（右上角）
  const nx = metrics.worldW - 76
  const ny = 24
  ctx.strokeStyle = CAD.ink
  ctx.lineWidth = 1.2
  ctx.beginPath()
  ctx.arc(nx, ny, 14, 0, Math.PI * 2)
  ctx.stroke()
  ctx.fillStyle = CAD.ink
  ctx.beginPath()
  ctx.moveTo(nx, ny - 13)
  ctx.lineTo(nx - 5, ny + 4)
  ctx.lineTo(nx, ny)
  ctx.closePath()
  ctx.fill()
  ctx.strokeStyle = CAD.ink
  ctx.beginPath()
  ctx.moveTo(nx, ny - 13)
  ctx.lineTo(nx + 5, ny + 4)
  ctx.lineTo(nx, ny)
  ctx.closePath()
  ctx.stroke()
  ctx.fillStyle = CAD.ink
  ctx.font = '700 10px ui-monospace, monospace'
  ctx.textAlign = 'center'
  ctx.fillText('N', nx, ny + 26)

  // 顶部图名（优先真实病区名）
  const wardTitle = resolveCadWardTitle(props.wardName, props.floor)
  ctx.textAlign = 'left'
  ctx.fillStyle = CAD.ink
  ctx.font = '700 14px system-ui, sans-serif'
  const fullTitle = wardTitle.fullTitle
  const fullTitleWidth = ctx.measureText(fullTitle).width
  ctx.fillText(fullTitle, metrics.shellX, 30)
  ctx.fillStyle = CAD.muted
  ctx.font = '500 10.5px ui-monospace, monospace'
  ctx.fillText(
    'FLOOR PLAN  ·  SCALE 1:100  ·  UNIT: mm',
    metrics.shellX + fullTitleWidth + 18,
    30,
  )

  // 左下角比例尺
  const sx = metrics.shellX
  const sy = metrics.scaleBarY
  const seg = 36
  for (let i = 0; i < 4; i++) {
    ctx.fillStyle = i % 2 === 0 ? CAD.ink : '#ffffff'
    ctx.fillRect(sx + i * seg, sy, seg, 6)
    ctx.strokeStyle = CAD.ink
    ctx.lineWidth = 0.8
    ctx.strokeRect(sx + i * seg, sy, seg, 6)
  }
  ctx.fillStyle = CAD.muted
  ctx.font = '500 9.5px ui-monospace, monospace'
  ctx.textAlign = 'center'
  ctx.fillText('0', sx, sy + 18)
  ctx.fillText('2m', sx + seg, sy + 18)
  ctx.fillText('4m', sx + seg * 2, sy + 18)
  ctx.fillText('6m', sx + seg * 3, sy + 18)
  ctx.fillText('8m', sx + seg * 4, sy + 18)

  // 右下角 CAD 图签栏
  const tbX = metrics.shellX + metrics.shellW - 350
  const tbY = metrics.titleBlockY
  const tbH = metrics.titleBlockH
  ctx.fillStyle = '#ffffff'
  ctx.fillRect(tbX, tbY, 350, tbH)
  ctx.strokeStyle = CAD.border
  ctx.lineWidth = 1.2
  ctx.strokeRect(tbX, tbY, 350, tbH)
  ctx.fillStyle = CAD.ink
  ctx.font = '600 10px ui-monospace, monospace'
  ctx.textAlign = 'left'
  ctx.fillText(
    `图号 A-0${props.floor === '3F' ? '3' : '4'}  |  固定床位比例  |  含独立卫浴/设备带/双通道`,
    tbX + 12,
    tbY + 20,
  )

  ctx.restore()
}

// ------------------------------------------------------------------
// 主绘制循环
// ------------------------------------------------------------------
function draw(time: number) {
  const canvas = canvasRef.value
  const container = containerRef.value
  if (!canvas || !container) return

  const cw = container.clientWidth
  const ch = container.clientHeight
  const dpr = window.devicePixelRatio || 1

  if (canvas.width !== Math.round(cw * dpr) || canvas.height !== Math.round(ch * dpr)) {
    canvas.width = Math.round(cw * dpr)
    canvas.height = Math.round(ch * dpr)
  }

  const ctx = canvas.getContext('2d')
  if (!ctx) return

  const rooms = groupRooms(props.beds)
  const metrics = computeCadLayoutMetrics(rooms.length)

  ctx.save()
  ctx.scale(dpr, dpr)

  // 图纸底色
  ctx.fillStyle = CAD.paper
  ctx.fillRect(0, 0, cw, ch)

  // 视口变换
  ctx.translate(offsetX.value, offsetY.value)
  ctx.scale(scale.value, scale.value)

  // 工程坐标网格
  ctx.lineWidth = 0.6
  for (let gx = 0; gx <= metrics.worldW; gx += 20) {
    ctx.strokeStyle = gx % 100 === 0 ? CAD.gridMajor : CAD.gridMinor
    ctx.beginPath()
    ctx.moveTo(gx, 0)
    ctx.lineTo(gx, metrics.worldH)
    ctx.stroke()
  }
  for (let gy = 0; gy <= metrics.worldH; gy += 20) {
    ctx.strokeStyle = gy % 100 === 0 ? CAD.gridMajor : CAD.gridMinor
    ctx.beginPath()
    ctx.moveTo(0, gy)
    ctx.lineTo(metrics.worldW, gy)
    ctx.stroke()
  }

  // 重建床位、房间与待床池命中区域
  hitRects = []
  roomHitRects = []
  waitingPoolRect = null

  // 主体走廊底面（坐标全部来自当前布局 metrics）
  const northH = metrics.northH
  const southH = metrics.southH
  const corY = metrics.corY
  const corH = metrics.corH
  const southY = metrics.southY

  ctx.fillStyle = CAD.corridorFloor
  ctx.fillRect(metrics.shellX + metrics.wallOut, corY, metrics.shellW - metrics.wallOut * 2, corH)

  // 走廊地砖分格线 & 中轴虚线
  ctx.strokeStyle = CAD.corridorTile
  ctx.lineWidth = 0.8
  for (let tx = metrics.shellX + metrics.wallOut; tx < metrics.shellX + metrics.shellW - metrics.wallOut; tx += 46) {
    ctx.beginPath()
    ctx.moveTo(tx, corY)
    ctx.lineTo(tx, corY + corH)
    ctx.stroke()
  }
  ctx.save()
  ctx.setLineDash([8, 6])
  ctx.strokeStyle = 'rgba(15, 118, 110, 0.25)'
  ctx.lineWidth = 1.1
  ctx.beginPath()
  ctx.moveTo(metrics.shellX + 20, corY + corH / 2)
  ctx.lineTo(metrics.shellX + metrics.shellW - 20, corY + corH / 2)
  ctx.stroke()
  ctx.restore()

  // 分组病房
  const splitIdx = Math.ceil(rooms.length / 2)
  const northRooms = rooms.slice(0, splitIdx)
  const southRooms = rooms.slice(splitIdx)

  const innerX = metrics.shellX + metrics.wallOut
  const innerW = metrics.shellW - metrics.wallOut * 2

  // 渲染北排病房
  if (northRooms.length) {
    const rw = innerW / northRooms.length
    northRooms.forEach((rm, i) => {
      const rx = innerX + i * rw
      drawRoom(ctx, rm, rx, metrics.shellY + metrics.wallOut, rw, northH, true, time, metrics)
      if (i > 0) {
        drawWallSegment(ctx, rx - metrics.wallIn / 2, metrics.shellY + metrics.wallOut, metrics.wallIn, northH)
      }
    })
  }
  // 北走廊内墙
  drawWallSegment(ctx, innerX, corY - metrics.wallIn / 2, innerW, metrics.wallIn)
  // 因为刚才 drawRoom 已经擦除了门洞，这里把门洞补画在最上方一次以保证清晰
  if (northRooms.length) {
    const rw = innerW / northRooms.length
    northRooms.forEach((rm, i) => {
      const rx = innerX + i * rw
      const doorX = rx + Math.min(rw - 68 - 50, rw * 0.44)
      drawDoor(ctx, doorX, corY - metrics.wallIn / 2 - 1, 32, 'south-left', metrics.wallIn + 2)
    })
  }

  // 渲染南排病房（仅双翼模式绘制）
  if (metrics.hasSouthWing && southRooms.length) {
    const rw = innerW / southRooms.length
    southRooms.forEach((rm, i) => {
      const rx = innerX + i * rw
      drawRoom(ctx, rm, rx, southY, rw, southH, false, time, metrics)
      if (i > 0) {
        drawWallSegment(ctx, rx - metrics.wallIn / 2, southY, metrics.wallIn, southH)
      }
    })
  }
  // 单排模式下不绘制南走廊内墙，由建筑南承重外墙直接承接，避免双墙重叠
  if (metrics.hasSouthWing) {
    drawWallSegment(ctx, innerX, southY - metrics.wallIn / 2, innerW, metrics.wallIn)
    if (southRooms.length) {
      const rw = innerW / southRooms.length
      southRooms.forEach((rm, i) => {
        const rx = innerX + i * rw
        const doorX = rx + Math.min(rw - 68 - 50, rw * 0.44)
        drawDoor(ctx, doorX, southY - metrics.wallIn / 2 - 1, 32, 'north-left', metrics.wallIn + 2)
      })
    }
  }

  // 中央走廊功能核心：双电梯 + 消防楼梯 + 治疗室 + U 型护士站 + 洁/污双通道
  const fY = corY + 18
  const fH = corH - 42
  drawElevators(ctx, innerX + 16, fY, 108, fH)
  drawStairwell(ctx, innerX + 136, fY, 102, fH)
  drawTreatmentRoom(ctx, innerX + 258, fY, 162, fH)
  drawNurseStation(ctx, innerX + 446, fY - 4, 344, fH + 14)
  drawUtilityRooms(ctx, innerX + innerW - 220, fY, 204, fH)

  // 四周主体承重外墙（双线实心墙）
  drawWallSegment(ctx, metrics.shellX, metrics.shellY, metrics.shellW, metrics.wallOut, true)
  drawWallSegment(
    ctx,
    metrics.shellX,
    metrics.shellY + metrics.shellH - metrics.wallOut,
    metrics.shellW,
    metrics.wallOut,
    true,
  )
  drawWallSegment(ctx, metrics.shellX, metrics.shellY, metrics.wallOut, metrics.shellH, true)
  drawWallSegment(
    ctx,
    metrics.shellX + metrics.shellW - metrics.wallOut,
    metrics.shellY,
    metrics.wallOut,
    metrics.shellH,
    true,
  )

  // 重新在承重墙上开出各病房外窗
  if (northRooms.length) {
    const rw = innerW / northRooms.length
    northRooms.forEach((_, i) => {
      const rx = innerX + i * rw
      const winW = Math.min(110, rw * 0.42)
      drawExteriorWindow(ctx, rx + (rw - winW) / 2 - 22, metrics.shellY, winW, true, metrics.wallOut)
    })
  }
  if (metrics.hasSouthWing && southRooms.length) {
    const rw = innerW / southRooms.length
    southRooms.forEach((_, i) => {
      const rx = innerX + i * rw
      const winW = Math.min(110, rw * 0.42)
      drawExteriorWindow(
        ctx,
        rx + (rw - winW) / 2 - 22,
        metrics.shellY + metrics.shellH - metrics.wallOut,
        winW,
        true,
        metrics.wallOut,
      )
    })
  }

  // 比例尺、图签与指北针
  drawTitleAnnotations(ctx, metrics)

  ctx.restore()

  // 只要存在 AI 推荐、危急值或当前定位床位，就持续刷新脉冲动画帧
  if (props.aiRecommendedMap.size > 0 || props.criticalBedNos.size > 0 || props.selectedBedId) {
    rafId = requestAnimationFrame(draw)
  }
}

function scheduleRender() {
  cancelAnimationFrame(rafId)
  rafId = requestAnimationFrame(draw)
}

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

function hitTest(wx: number, wy: number): BedInfo | null {
  for (let i = hitRects.length - 1; i >= 0; i--) {
    const r = hitRects[i]
    if (wx >= r.x && wx <= r.x + r.w && wy >= r.y && wy <= r.y + r.h) {
      return r.bed
    }
  }
  return null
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
    const rm = roomHitRects.find(
      (r) => pt.x >= r.x && pt.x <= r.x + r.w && pt.y >= r.y && pt.y <= r.y + r.h,
    )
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

  const overWaiting = Boolean(
    waitingPoolRect &&
      pt.x >= waitingPoolRect.x &&
      pt.x <= waitingPoolRect.x + waitingPoolRect.w &&
      pt.y >= waitingPoolRect.y &&
      pt.y <= waitingPoolRect.y + waitingPoolRect.h,
  )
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
      const rm = roomHitRects.find(
        (r) => pt.x >= r.x && pt.x <= r.x + r.w && pt.y >= r.y && pt.y <= r.y + r.h,
      )
      if (rm) emit('select-room', rm.roomNo)
      return
    }
    const overWaiting = Boolean(
      waitingPoolRect &&
        pt.x >= waitingPoolRect.x &&
        pt.x <= waitingPoolRect.x + waitingPoolRect.w &&
        pt.y >= waitingPoolRect.y &&
        pt.y <= waitingPoolRect.y + waitingPoolRect.h,
    )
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
  cancelAnimationFrame(rafId)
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
  background: #f6f8f7;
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
.tt-lock { font-size: 11px; color: #b4690e; font-weight: 600; margin-top: 4px; }
</style>
