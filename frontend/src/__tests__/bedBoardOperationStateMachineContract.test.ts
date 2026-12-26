import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import type { BedResource } from '../api/config'
import {
  canTransferToTargetBed,
  resolveBedBoardOperations,
} from '../components/beds/bedBoardOperations'

/**
 * AGY 床位看板操作状态机契约测试：
 * 1) 新增 resolveBedBoardOperations 纯函数：空床(AVAILABLE)只允许占用；非空(OCCUPIED/RESERVED)只允许释放/转床；
 *    清洁中/维修中/锁定/停用等不可操作；角色权限进一步收敛按钮。
 * 2) BedBoardView 右侧操作面板按 bedOperations 状态渲染：占床/释放/转床互斥显示，提示当前状态，操作后同步刷新选中床位状态；
 * 3) 保留既有 CAD 平面图、病区切换、临时加床、推荐、占床/释放/转床写操作与权限边界。
 * 严禁编码实现方删改断言。
 */

function bedOf(overrides: Partial<BedResource> = {}): BedResource {
  return {
    bedId: 'bed-1',
    wardId: 'W01',
    roomId: 'R501',
    roomNo: '501',
    bedCode: '501-01',
    bedType: 'STANDARD',
    status: 'AVAILABLE',
    isAddedBed: false,
    ...overrides,
  }
}

const manager = { canManageBed: true, canRecommendBed: true }
const doctor = { canManageBed: false, canRecommendBed: true }

describe('Bed Board Operation State Machine Contract', () => {
  it('allows occupy only for empty beds and release/transfer only for non-empty beds', () => {
    const none = resolveBedBoardOperations(null, manager)
    expect(none.phase).toBe('UNSELECTED')
    expect([none.canOccupy, none.canRelease, none.canTransfer]).toEqual([false, false, false])
    expect(none.canRecommend).toBe(true)
    expect(none.hint).toContain('请先选择床位')

    const empty = resolveBedBoardOperations(bedOf({ status: 'AVAILABLE' }), manager)
    expect(empty.phase).toBe('EMPTY')
    expect(empty.canOccupy).toBe(true)
    expect(empty.canRelease).toBe(false)
    expect(empty.canTransfer).toBe(false)
    expect(empty.canRecommend).toBe(true)
    expect(empty.hint).toContain('空闲')
    expect(empty.hint).toContain('占用')

    const emptyDoctor = resolveBedBoardOperations(bedOf({ status: 'AVAILABLE' }), doctor)
    expect(emptyDoctor.phase).toBe('EMPTY')
    expect(emptyDoctor.canOccupy).toBe(false)
    expect(emptyDoctor.canRelease).toBe(false)
    expect(emptyDoctor.canTransfer).toBe(false)
    expect(emptyDoctor.canRecommend).toBe(true)

    const occupied = resolveBedBoardOperations(
      bedOf({ status: 'OCCUPIED', currentEncounterId: 'E1' }),
      manager,
    )
    expect(occupied.phase).toBe('OCCUPIED')
    expect(occupied.canOccupy).toBe(false)
    expect(occupied.canRelease).toBe(true)
    expect(occupied.canTransfer).toBe(true)
    expect(occupied.hint).toContain('占用')
    expect(occupied.hint).toContain('释放')

    const occupiedWithoutEncounter = resolveBedBoardOperations(
      bedOf({ status: 'OCCUPIED', currentEncounterId: null }),
      manager,
    )
    expect(occupiedWithoutEncounter.canOccupy).toBe(false)
    expect(occupiedWithoutEncounter.canRelease).toBe(true)
    expect(occupiedWithoutEncounter.canTransfer).toBe(false)

    const occupiedDoctor = resolveBedBoardOperations(
      bedOf({ status: 'OCCUPIED', currentEncounterId: 'E1' }),
      doctor,
    )
    expect(occupiedDoctor.canOccupy).toBe(false)
    expect(occupiedDoctor.canRelease).toBe(false)
    expect(occupiedDoctor.canTransfer).toBe(false)

    const reserved = resolveBedBoardOperations(
      bedOf({ status: 'RESERVED', currentEncounterId: 'E2' }),
      manager,
    )
    expect(reserved.phase).toBe('RESERVED')
    expect(reserved.canOccupy).toBe(false)
    expect(reserved.canRelease).toBe(true)
    expect(reserved.canTransfer).toBe(true)
    expect(reserved.hint).toContain('已预约')
    expect(reserved.hint).toContain('释放')
  })

  it('blocks operations on cleaning, maintenance, locked, disabled and unknown beds', () => {
    const cleaning = resolveBedBoardOperations(bedOf({ status: 'CLEANING' }), manager)
    expect(cleaning.phase).toBe('CLEANING')
    expect([cleaning.canOccupy, cleaning.canRelease, cleaning.canTransfer]).toEqual([false, false, false])
    expect(cleaning.hint).toContain('清洁')

    const maintenance = resolveBedBoardOperations(bedOf({ status: 'MAINTENANCE' }), manager)
    expect(maintenance.phase).toBe('MAINTENANCE')
    expect([maintenance.canOccupy, maintenance.canRelease, maintenance.canTransfer]).toEqual([false, false, false])
    expect(maintenance.hint).toContain('维护')

    const locked = resolveBedBoardOperations(
      bedOf({ status: 'AVAILABLE', isLocked: true, lockReason: '终末消毒' }),
      manager,
    )
    expect(locked.phase).toBe('LOCKED')
    expect([locked.canOccupy, locked.canRelease, locked.canTransfer]).toEqual([false, false, false])
    expect(locked.hint).toContain('锁定')

    const disabled = resolveBedBoardOperations(bedOf({ status: 'DISABLED' }), manager)
    expect(disabled.phase).toBe('UNAVAILABLE')
    expect([disabled.canOccupy, disabled.canRelease, disabled.canTransfer]).toEqual([false, false, false])
    expect(disabled.hint).toContain('停用')

    const unknown = resolveBedBoardOperations(bedOf({ status: 'UNKNOWN_STATE' }), manager)
    expect(unknown.phase).toBe('UNAVAILABLE')
    expect([unknown.canOccupy, unknown.canRelease, unknown.canTransfer]).toEqual([false, false, false])
    expect(unknown.hint).toContain('暂不可操作')

    // 推荐权限独立受角色控制
    expect(resolveBedBoardOperations(bedOf(), {
      canManageBed: true,
      canRecommendBed: false,
    }).canRecommend).toBe(false)

    // 不修改入参对象
    const raw = bedOf({ status: 'OCCUPIED', currentEncounterId: 'E1' })
    const snapshot = JSON.stringify(raw)
    resolveBedBoardOperations(raw, manager)
    expect(JSON.stringify(raw)).toBe(snapshot)
  })

  it('validates transfer target beds with the same state machine: only another empty unlocked bed is allowed', () => {
    const currentBedId = 'bed-current'
    expect(canTransferToTargetBed(bedOf({ bedId: 'bed-target', status: 'AVAILABLE' }), currentBedId)).toBe(true)
    // 不能转回当前床
    expect(canTransferToTargetBed(bedOf({ bedId: currentBedId, status: 'AVAILABLE' }), currentBedId)).toBe(false)
    // 非空/清洁/维修/锁定/停用床位都不能作为转入目标
    expect(canTransferToTargetBed(
      bedOf({ bedId: 'bed-occupied', status: 'OCCUPIED', currentEncounterId: 'E9' }),
      currentBedId,
    )).toBe(false)
    expect(canTransferToTargetBed(
      bedOf({ bedId: 'bed-reserved', status: 'RESERVED', currentEncounterId: 'E8' }),
      currentBedId,
    )).toBe(false)
    expect(canTransferToTargetBed(bedOf({ bedId: 'bed-cleaning', status: 'CLEANING' }), currentBedId)).toBe(false)
    expect(canTransferToTargetBed(bedOf({ bedId: 'bed-maintenance', status: 'MAINTENANCE' }), currentBedId)).toBe(false)
    expect(canTransferToTargetBed(
      bedOf({ bedId: 'bed-locked', status: 'AVAILABLE', isLocked: true }),
      currentBedId,
    )).toBe(false)
    expect(canTransferToTargetBed(bedOf({ bedId: 'bed-disabled', status: 'DISABLED' }), currentBedId)).toBe(false)
    expect(canTransferToTargetBed(null, currentBedId)).toBe(false)
    expect(canTransferToTargetBed(undefined, currentBedId)).toBe(false)
  })

  it('renders mutually exclusive bed operations in BedBoardView and guards handlers/syncs selected bed', () => {
    const view = readFileSync(resolve(__dirname, '../views/BedBoardView.vue'), 'utf8')
    const helper = readFileSync(resolve(__dirname, '../components/beds/bedBoardOperations.ts'), 'utf8')

    // 状态机接入与面板展示
    expect(view).toContain('resolveBedBoardOperations')
    expect(view).toContain('bedOperations')
    expect(view).toContain('bedOperations.canOccupy')
    expect(view).toContain('bedOperations.canRelease')
    expect(view).toContain('bedOperations.canTransfer')
    expect(view).toContain('bedOperations.hint')
    expect(view).toContain('{{ bedOperations.hint }}')

    // 三个操作互斥按状态渲染
    expect(view).toMatch(/v-if="bedOperations\.canOccupy"[\s\S]{0,900}@click="assign"/)
    expect(view).toMatch(/v-if="bedOperations\.canRelease"[\s\S]{0,900}@click="release"/)
    expect(view).toMatch(/v-if="bedOperations\.canTransfer"[\s\S]{0,900}@click="transfer"/)

    // 处理函数具备状态守卫（不能仅靠隐藏按钮）
    expect(view).toContain('if (!bedOperations.value.canOccupy)')
    expect(view).toContain('if (!bedOperations.value.canRelease)')
    expect(view).toContain('if (!bedOperations.value.canTransfer)')

    // 转床目标床同样走状态机：仅可选其他空床且未锁定，目标选项与提交前双重校验
    expect(view).toContain('canTransferToTargetBed')
    expect(view).toContain('transferTargetOptions')
    expect(view).toContain('v-model="targetBedId"')
    expect(view).toContain('v-for="bed in transferTargetOptions"')
    expect(view).toContain('仅空床可转入')
    expect(view).toContain('请选择空床作为转床目标')
    expect(view).toMatch(/canTransferToTargetBed\([\s\S]{0,160}selectedBed\.value\?\.bedId/)
    expect(view).toMatch(/if \(!canTransferToTargetBed\([\s\S]{0,240}return/)
    // 当前床默认 targetBedId 不在合法空床选项中时，用禁用的占位选项显示「请选择目标空床」，不能裸露原始床 ID
    expect(view).toContain('请选择目标空床')
    expect(view).toMatch(/请选择目标空床[\s\S]{0,160}disabled|disabled[\s\S]{0,160}请选择目标空床/)

    // 非空床无占用患者信息时不得沿用上一位患者 ID 释放：清理选中患者并在释放前校验与当前床 currentEncounterId 一致
    expect(view).toContain('当前床位缺少有效的占用患者信息')
    expect(view).toMatch(/selectedEncounterId\.value\s*!==\s*bedEncounterId|selectedEncounterId\.value\s*!==\s*selectedBed\.value\?\.currentEncounterId/)
    expect(view).toMatch(/selectedEncounterId\.value = ''/)

    // 选中床位随 board.beds 刷新保持最新状态（占床 -> 占用中 -> 释放等状态流转）
    expect(view).toContain('watch(')
    expect(view).toContain('board.beds.value')
    expect(view).toMatch(/find\([\s\S]{0,120}bedId[\s\S]{0,120}current\.bedId|board\.beds\.value\.find\([\s\S]{0,160}bedId/)
    expect(view).toContain('selectedBed.value =')

    // 点选非空床位时同步其占用患者，确保释放/转床作用于该床位当前患者
    const pickStart = view.indexOf('function pickBed(')
    const pickEnd = view.indexOf('function requireText', pickStart)
    const pickBlock = view.slice(pickStart, pickEnd)
    expect(pickBlock).toContain('selectedBed.value = bed')
    expect(pickBlock).toContain('targetBedId.value = bed.bedId')
    expect(pickBlock).toContain('if (bed.currentEncounterId)')
    expect(pickBlock).toContain('selectedEncounterId.value = bed.currentEncounterId')

    // 既有 CAD 看板与写操作能力保留
    for (const token of [
      'CanvasBedMap',
      'pickCadBed',
      '@select-bed="pickCadBed"',
      ':ward-name=',
      ':active-filter=',
      ':selected-bed-id=',
      'canManageBed',
      'canRecommendBed',
      'canApproveOverflowBed',
      '临时加床',
      '规则推荐空床',
      '确认占床',
      '释放床位',
      '转床',
      'recommend(',
      'assignBedToEncounter(',
      'releaseEncounterBed(',
      'transferBed(',
    ]) {
      expect(view, `BedBoardView 缺少 ${token}`).toContain(token)
    }

    expect(helper).toContain('export function resolveBedBoardOperations')
    expect(helper).not.toMatch(/from ['"]axios['"]/)
    expect(helper).not.toContain('apiGet')
  })
})
