import { describe, expect, it } from 'vitest'
import { buildPathwayPayload } from '../utils/pathwayPayload'

describe('buildPathwayPayload', () => {
  it('keeps condition, action and dueOffsetHours when editing a pathway', () => {
    const payload = buildPathwayPayload({
      code: ' CP ',
      name: ' 肺炎路径 ',
      departmentId: '1002',
      diagnosisCode: 'J18.9',
      diagnosisName: '肺炎',
      pathwayVersion: '1.0',
      status: 'ACTIVE',
      description: '说明',
      effectiveFrom: '2026-12-20',
      items: [
        {
          category: 'LAB',
          title: ' 血常规 ',
          description: ' 复查 ',
          offsetHours: 2,
          dueOffsetHours: 6,
          required: true,
          condition: { diagnosisCode: 'J18.9' },
          action: { orderName: 'CRP' },
        },
      ],
    })
    expect(payload.items).toEqual([
      {
        category: 'LAB',
        title: '血常规',
        description: '复查',
        offsetHours: 2,
        dueOffsetHours: 6,
        required: true,
        condition: { diagnosisCode: 'J18.9' },
        action: { orderName: 'CRP' },
        sortNo: 1,
      },
    ])
  })
})
