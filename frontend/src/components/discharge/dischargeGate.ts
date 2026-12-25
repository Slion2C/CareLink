import type { AccountSummary, ChargeItem, DischargeProcess } from '@/api/discharge'

/**
 * 出院门禁缺项判定（与后端 DischargeService.complete 的提示口径一致）：
 * 未结算（费用尚未提交结算批次）、未缴费（已提交结算但缴费单未付款）、
 * 出院小结未签字/尚未创建必须分别提示，不能互相冒充。
 * 已出院/流程已完成时无门禁缺项，结算页转为只读查看。
 */
export type DischargeGateIssueCode =
  | 'NO_DISCHARGE_PROCESS'
  | 'SUMMARY_UNSIGNED'
  | 'SUMMARY_MISSING'
  | 'UNSETTLED'
  | 'UNPAID'
  | 'SETTLEMENT_BUILDING'
  | 'REFUND_PENDING'
  | 'OPEN_ORDERS'
  | 'SUBMITTED_NOT_SETTLED'

export interface DischargeGateIssue {
  code: DischargeGateIssueCode
  message: string
}

export interface DischargeGateInput {
  encounterStatus?: string | null
  discharge?: DischargeProcess | null
  account?: AccountSummary | null
  charges: readonly ChargeItem[]
  summarySigned: boolean
  /** 最新出院小结状态：SIGNED/ARCHIVED 已签字，DRAFT/PENDING_SIGN 未签字，null 尚未创建。 */
  summaryStatus?: string | null
  openOrderCount: number
}

export function isDischargeReadOnly(
  encounterStatus?: string | null,
  discharge?: DischargeProcess | null,
): boolean {
  return encounterStatus === 'DISCHARGED' || discharge?.status === 'COMPLETED'
}

function payStatusLabel(status: string): string {
  switch (status) {
    case 'PENDING_PAYMENT': return '待付款'
    case 'PAID': return '已付款'
    case 'REFUNDED': return '已退款'
    case 'CLOSED': return '已关闭'
    default: return '未确认'
  }
}

export function dischargeGateIssues(input: DischargeGateInput): DischargeGateIssue[] {
  const { discharge, account, charges } = input
  if (isDischargeReadOnly(input.encounterStatus, discharge)) {
    return []
  }
  const issues: DischargeGateIssue[] = []

  if (!discharge) {
    issues.push({ code: 'NO_DISCHARGE_PROCESS', message: '尚未发起出院流程，请先发起出院流程' })
  }

  if (!input.summarySigned) {
    if (input.summaryStatus) {
      issues.push({
        code: 'SUMMARY_UNSIGNED',
        message: `出院小结未签字（当前${input.summaryStatus === 'PENDING_SIGN' ? '待签名' : '草稿'}），请先完成签字或归档`,
      })
    } else {
      issues.push({
        code: 'SUMMARY_MISSING',
        message: '尚未创建出院小结，请先创建出院小结并签字',
      })
    }
  }

  if (input.openOrderCount > 0) {
    issues.push({
      code: 'OPEN_ORDERS',
      message: `仍有 ${input.openOrderCount} 条未停止的住院医嘱，请先停止医嘱`,
    })
  }

  const unbilledCount = charges.filter((item) => item.status === 'UNBILLED').length
  const refundPendingCount = charges.filter((item) => item.status === 'REFUND_PENDING').length
  const submittedCount = charges.filter((item) => item.status === 'SUBMITTED').length
  if (refundPendingCount > 0) {
    issues.push({
      code: 'REFUND_PENDING',
      message: `仍有 ${refundPendingCount} 项费用退款处理中，请等待退款确认`,
    })
  }

  const settlementAmount = discharge?.settlementAmount ?? null
  if (unbilledCount > 0) {
    issues.push({
      code: 'UNSETTLED',
      message: `仍有 ${unbilledCount} 项费用未结算（尚未提交结算批次），请先提交结算`,
    })
  } else if (discharge && !discharge.settlementNo) {
    issues.push({
      code: 'UNSETTLED',
      message: '费用尚未提交结算批次（零费用也需提交确认结清），请先提交结算',
    })
  } else if (discharge?.settlementNo && settlementAmount != null && settlementAmount > 0 && !discharge.payOrderNo) {
    issues.push({
      code: 'SETTLEMENT_BUILDING',
      message: '费用已提交结算但缴费单尚未生成，请先核实结算建单后再完成出院',
    })
  } else if (discharge?.settlementNo && (settlementAmount ?? 0) === 0 && !discharge.payOrderNo) {
    if (discharge.settlementStatus !== 'SETTLED') {
      issues.push({
        code: 'UNSETTLED',
        message: '零费用结算尚未确认结清，请先提交结算确认',
      })
    } else if (submittedCount > 0) {
      issues.push({
        code: 'SUBMITTED_NOT_SETTLED',
        message: `零费用出院仍有 ${submittedCount} 项已提交未结清的费用，请先核实费用状态`,
      })
    }
  } else if (discharge?.payOrderNo) {
    const payStatus = account?.payStatus ?? null
    if (payStatus === 'PENDING_PAYMENT') {
      issues.push({
        code: 'UNPAID',
        message: '费用已结算但未缴费（缴费单待付款），请患者或授权代办完成缴费后再完成出院',
      })
    } else if (!payStatus) {
      issues.push({
        code: 'UNPAID',
        message: '费用已结算但缴费状态未确认，请刷新付款状态核实是否已缴费',
      })
    } else if (payStatus !== 'PAID') {
      issues.push({
        code: 'UNPAID',
        message: `费用已结算但未缴费（缴费单${payStatusLabel(payStatus)}），请核实缴费后再完成出院`,
      })
    }
  }

  return issues
}

/** 结算行文案：区分未结算 / 已提交结算 / 已结清，不与缴费状态混用。 */
export function settlementGateLabel(input: DischargeGateInput): string {
  const { discharge, charges } = input
  if (isDischargeReadOnly(input.encounterStatus, discharge)) {
    return '已结清（只读）'
  }
  const unbilledCount = charges.filter((item) => item.status === 'UNBILLED').length
  if (unbilledCount > 0) {
    return `未结算 ${unbilledCount} 项`
  }
  if (!discharge?.settlementNo) {
    return '未结算（尚未提交结算批次）'
  }
  if (discharge.settlementStatus === 'SETTLED') {
    return '已结清'
  }
  return '已提交结算'
}

/** 缴费行文案：未结算时不误报未缴费，零费用结清时明确无需缴费。 */
export function paymentGateLabel(input: DischargeGateInput): string {
  const { discharge, account } = input
  if (discharge?.payOrderNo) {
    const payStatus = account?.payStatus ?? null
    if (payStatus === 'PAID') return '已缴费'
    if (payStatus === 'PENDING_PAYMENT') return '未缴费（待付款）'
    if (!payStatus) return '缴费状态未确认'
    return `未缴费（${payStatusLabel(payStatus)}）`
  }
  if (discharge?.settlementNo && (discharge.settlementAmount ?? 0) === 0
    && discharge.settlementStatus === 'SETTLED') {
    return '零费用已结清，无需缴费'
  }
  if (discharge?.settlementNo) {
    return '缴费单尚未生成'
  }
  return '尚未结算，无缴费单'
}
