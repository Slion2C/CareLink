export interface CadLayoutMetrics {
  hasSouthWing: boolean
  worldW: number
  worldH: number
  shellX: number
  shellY: number
  shellW: number
  shellH: number
  wallOut: number
  wallIn: number
  northH: number
  southH: number
  corY: number
  corH: number
  southY: number
  scaleBarY: number
  titleBlockY: number
  titleBlockH: number
  contentBottom: number
}

export interface CadFitTransform {
  scale: number
  offsetX: number
  offsetY: number
}

export function computeCadLayoutMetrics(roomCount: number): CadLayoutMetrics {
  const worldW = 1280
  const shellX = 48
  const shellY = 48
  const shellW = 1184
  const wallOut = 10
  const wallIn = 6
  const northH = 222
  const corH = 138
  const hasSouthWing = roomCount >= 2
  const southH = hasSouthWing ? 222 : 0
  const shellH = wallOut * 2 + northH + corH + southH
  const corY = shellY + wallOut + northH
  const southY = corY + corH
  const scaleBarY = shellY + shellH + 22
  const titleBlockY = shellY + shellH + 14
  const titleBlockH = 32
  const contentBottom = Math.max(scaleBarY + 18, titleBlockY + titleBlockH)
  const worldH = contentBottom + 24
  return {
    hasSouthWing,
    worldW,
    worldH,
    shellX,
    shellY,
    shellW,
    shellH,
    wallOut,
    wallIn,
    northH,
    southH,
    corY,
    corH,
    southY,
    scaleBarY,
    titleBlockY,
    titleBlockH,
    contentBottom,
  }
}

export function computeFitTransform(
  cw: number,
  ch: number,
  worldW: number,
  worldH: number,
  padding = 32,
): CadFitTransform {
  if (cw <= 0 || ch <= 0) {
    return { scale: 1, offsetX: 0, offsetY: 0 }
  }
  const availW = Math.max(1, cw - padding * 2)
  const availH = Math.max(1, ch - padding * 2)
  const scale = Math.max(0.25, Math.min(availW / worldW, availH / worldH, 1.15))
  const offsetX = (cw - worldW * scale) / 2
  const offsetY = (ch - worldH * scale) / 2
  return { scale, offsetX, offsetY }
}

export function formatCanvasBedLabel(
  patientName: string | undefined,
  statusLabel: string,
): { text: string; fontSize: number } {
  const raw = (patientName?.trim() || statusLabel || '').trim()
  if (raw.length <= 4) {
    return { text: raw, fontSize: 11 }
  }
  if (raw.length <= 8) {
    return { text: raw, fontSize: 9.5 }
  }
  return { text: `${raw.slice(0, 8)}…`, fontSize: 9.5 }
}

export function resolveCadWardTitle(
  wardName: string | undefined,
  floor: '3F' | '4F',
): { shortName: string; fullTitle: string } {
  const trimmed = wardName?.trim() || ''
  if (trimmed) {
    return {
      shortName: trimmed,
      fullTitle: `${trimmed} · 建筑平面布置图`,
    }
  }
  const fallbackName = floor === '3F' ? '呼吸与危重症三病区' : '呼吸二病区（负压隔离区）'
  return {
    shortName: fallbackName,
    fullTitle: `${floor} ${fallbackName} · 建筑平面布置图`,
  }
}
