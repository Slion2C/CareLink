import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import {
  computeCadLayoutMetrics,
  computeFitTransform,
  formatCanvasBedLabel,
  resolveCadWardTitle,
} from '../components/beds/cadLayoutHelpers'

describe('bed board CAD layout & clipping contract', () => {
  it('uses compact single-wing layout for <=1 room and standard dual-wing layout for >=2 rooms with bottom annotations strictly inside worldH', () => {
    const single = computeCadLayoutMetrics(1)
    expect(single.hasSouthWing).toBe(false)
    expect(single.southH).toBe(0)
    expect(single.worldH).toBeLessThan(600)
    expect(single.contentBottom + 16).toBeLessThanOrEqual(single.worldH)
    expect(single.titleBlockY + single.titleBlockH).toBeLessThanOrEqual(single.contentBottom)

    const dual = computeCadLayoutMetrics(4)
    expect(dual.hasSouthWing).toBe(true)
    expect(dual.southH).toBeGreaterThan(0)
    expect(dual.worldH).toBeGreaterThan(single.worldH)
    expect(dual.contentBottom + 16).toBeLessThanOrEqual(dual.worldH)
    expect(dual.titleBlockY + dual.titleBlockH).toBeLessThanOrEqual(dual.contentBottom)
  })

  it('fits entire CAD drawing inside viewport without top or bottom clipping across common screen sizes', () => {
    const viewports = [
      { cw: 1280, ch: 560 },
      { cw: 1600, ch: 720 },
      { cw: 900, ch: 500 },
      { cw: 1024, ch: 640 },
    ]
    for (const metrics of [computeCadLayoutMetrics(1), computeCadLayoutMetrics(4)]) {
      for (const vp of viewports) {
        const tf = computeFitTransform(vp.cw, vp.ch, metrics.worldW, metrics.worldH)
        expect(tf.scale).toBeGreaterThan(0)
        expect(tf.offsetX).toBeGreaterThanOrEqual(0)
        expect(tf.offsetY).toBeGreaterThanOrEqual(0)
        expect(tf.offsetX + metrics.worldW * tf.scale).toBeLessThanOrEqual(vp.cw + 0.01)
        expect(tf.offsetY + metrics.worldH * tf.scale).toBeLessThanOrEqual(vp.ch + 0.01)
      }
    }
  })

  it('keeps full patient ID labels such as 患者 10001 instead of truncating to 患者 10', () => {
    const numericPatient = formatCanvasBedLabel('患者 10001', '占用中')
    expect(numericPatient.text).toBe('患者 10001')
    expect(numericPatient.fontSize).toBeLessThanOrEqual(11)

    const emptyBed = formatCanvasBedLabel(undefined, '空床')
    expect(emptyBed.text).toBe('空床')

    const longName = formatCanvasBedLabel('欧阳娜娜住院观察演示超长姓名', '占用中')
    expect(longName.text.endsWith('…')).toBe(true)
    expect(longName.text.length).toBeLessThanOrEqual(9)
  })

  it('prefers real wardName over hardcoded floor fallback titles', () => {
    const real = resolveCadWardTitle('内科一病区', '3F')
    expect(real.shortName).toBe('内科一病区')
    expect(real.fullTitle).toContain('内科一病区')
    expect(real.fullTitle).not.toContain('呼吸三病区')

    const fallback = resolveCadWardTitle('', '3F')
    expect(fallback.shortName.length).toBeGreaterThan(0)
    expect(fallback.fullTitle.length).toBeGreaterThan(0)
  })

  it('enforces CanvasBedMap and BedBoardView source invariants against fixed-580px clipping and slice(0, 5)', () => {
    const canvasSource = readFileSync(
      resolve(__dirname, '../components/CanvasBedMap.vue'),
      'utf8',
    )
    const bedBoardSource = readFileSync(
      resolve(__dirname, '../views/BedBoardView.vue'),
      'utf8',
    )

    expect(canvasSource).not.toMatch(/height:\s*580px;/)
    expect(canvasSource).not.toContain('mainLabel.slice(0, 5)')
    expect(canvasSource).toContain('computeCadLayoutMetrics')
    expect(canvasSource).toContain('computeFitTransform')
    expect(canvasSource).toContain('formatCanvasBedLabel')
    expect(canvasSource).toContain('resolveCadWardTitle')
    expect(canvasSource).toContain('wardName')

    expect(bedBoardSource).toContain(':ward-name=')
  })
})
