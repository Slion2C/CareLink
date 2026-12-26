export interface AdmissionFlowRow {
  status: string
  createdAt?: string | null
  submittedAt?: string | null
  acceptedAt?: string | null
  rejectedAt?: string | null
  cancelledAt?: string | null
}

export interface AdmissionFlowStep {
  title: string
  time?: string | null
  status?: 'finish' | 'process' | 'error' | 'wait'
}

const FLOW = ['DRAFT', 'SUBMITTED', 'ACCEPTED', 'WAIT_BED', 'ADMITTED']
const TITLES = ['草稿', '已提交', '护士长接收', '待床位', '已入院']

/**
 * 入院申请步骤条：正常流程按状态推进；已拒收/已取消只走到实际到达步，
 * 终态步标红（拒收）/灰（取消），后续步保持等待，不再五步全绿。
 */
export function admissionFlow(row: AdmissionFlowRow): { active: number; steps: AdmissionFlowStep[] } {
  const times = [row.createdAt, row.submittedAt, row.acceptedAt, null, null]
  if (row.status === 'REJECTED' || row.status === 'CANCELLED') {
    // 实际到达步：已接收则停在待床位步，否则停在接收步
    const reached = row.acceptedAt ? 3 : row.submittedAt ? 2 : 1
    const steps: AdmissionFlowStep[] = TITLES.map((title, i) => ({
      title: i === reached ? (row.status === 'REJECTED' ? '已拒收' : '已取消') : title,
      time: i === reached
        ? (row.status === 'REJECTED' ? row.rejectedAt : row.cancelledAt)
        : times[i],
      status: i < reached ? 'finish' : i === reached ? 'error' : 'wait',
    }))
    return { active: reached, steps }
  }
  const idx = FLOW.indexOf(row.status)
  const active = idx >= 0 ? idx : FLOW.length
  return {
    active,
    steps: TITLES.map((title, i) => ({ title, time: times[i] })),
  }
}

/** 后端重复住院拦截提示（已在院/待出院/预住院 + 住院号 + 病区/床位），前端需醒目展示而非一闪而过的 toast。 */
export function isDuplicateAdmissionMessage(message?: string | null): boolean {
  return Boolean(message && message.includes('不能重复收住院'))
}
