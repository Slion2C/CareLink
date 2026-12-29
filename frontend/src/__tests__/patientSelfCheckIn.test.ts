import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, expect, it } from 'vitest'
import { patientSelfCheckIn } from '../api/outpatientCall'
import { http } from '../api/client'

/** 患者自助签到：API 带本人 patientId；按钮仅 RESERVED 显示。 */
describe('patientSelfCheckIn', () => {
  it('posts patientId to check-in endpoint', async () => {
    const original = http.defaults.adapter
    let seenUrl = ''
    let seenBody = ''
    http.defaults.adapter = async (config) => {
      seenUrl = config.url ?? ''
      seenBody = typeof config.data === 'string' ? config.data : JSON.stringify(config.data)
      return {
        data: {
          code: 200,
          message: '成功',
          data: {
            registrationId: '9001',
            patientId: '2001',
            doctorId: '3001',
            departmentId: '201',
            visitDate: '2026-12-29',
            queueNo: 3,
            status: 'CHECKED_IN',
            checkedInAt: null,
          },
          traceId: 't',
          timestamp: '2026-12-28T00:00:00Z',
        },
        status: 200,
        statusText: 'OK',
        headers: {},
        config,
      }
    }
    try {
      const view = await patientSelfCheckIn('9001', '2001', 'patient-check-in-9001')
      expect(view.status).toBe('CHECKED_IN')
      expect(seenUrl).toContain('/outpatient-visits/9001/check-in')
      expect(seenBody).toContain('2001')
    } finally {
      http.defaults.adapter = original
    }
  })

  it('button only visible for RESERVED registrations', () => {
    const source = readFileSync(
      resolve(__dirname, '../components/outpatient/PatientCheckInButton.vue'),
      'utf8',
    )
    expect(source).toContain("props.status === 'RESERVED'")
    expect(source).toContain('patientSelfCheckIn')
  })
})
