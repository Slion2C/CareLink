import { describe, expect, it } from 'vitest'
import {
  addBedOptionFeeHint,
  standardFeeForRoom,
  tempBedFeeHint,
} from '../composables/useBedBoard'

describe('临时加床日费提示（问题5）', () => {
  it('填写日费时提示与标准床差价（高/低/同价）', () => {
    expect(tempBedFeeHint(260, 200)).toContain('临时床日费 ¥260.00/日')
    expect(tempBedFeeHint(260, 200)).toContain('比标准床 ¥200.00/日高 ¥60.00/日')
    expect(tempBedFeeHint(60, 200)).toContain('比标准床 ¥200.00/日低 ¥140.00/日')
    expect(tempBedFeeHint(200, 200)).toContain('与标准床同价')
  })

  it('未填日费时明确提示回退标准床价计费', () => {
    expect(tempBedFeeHint(null, 200)).toContain('未填写日费')
    expect(tempBedFeeHint(null, 200)).toContain('标准床 ¥200.00/日计费')
    expect(tempBedFeeHint(undefined, null)).toContain('按该病房标准床日费计费')
  })

  it('标准床价取同病房正式床日费', () => {
    const beds = [
      { roomId: '1', isAddedBed: true, dailyFee: 60 },
      { roomId: '1', isAddedBed: false, dailyFee: 200 },
      { roomId: '2', isAddedBed: false, dailyFee: 120 },
    ]
    expect(standardFeeForRoom(beds, '1')).toBe(200)
    expect(standardFeeForRoom(beds, '2')).toBe(120)
    expect(standardFeeForRoom(beds, '9')).toBeNull()
    expect(standardFeeForRoom(beds, '')).toBeNull()
  })

  it('调配加床方案优先后端拟收/标准/差价', () => {
    const option = { estimatedDailyFee: 260, standardDailyFee: 200, dailyFeeDelta: 60 }
    expect(addBedOptionFeeHint(option, null, 120)).toContain('加床日费 ¥260.00/日')
    expect(addBedOptionFeeHint(option, null, 120)).toContain('比标准床 ¥200.00/日高 ¥60.00/日')
  })

  it('调配加床无后端日费时用填写价与当前日费比较，未填提示回退', () => {
    expect(addBedOptionFeeHint({}, 60, 200)).toContain('比当前日费 ¥200.00/日低 ¥140.00/日')
    expect(addBedOptionFeeHint({}, null, 200)).toContain('未填写日费')
    expect(addBedOptionFeeHint({}, null, 200)).toContain('可能高于当前')
    expect(addBedOptionFeeHint({}, null, null)).toContain('按目标病房标准床日费计费')
  })
})
