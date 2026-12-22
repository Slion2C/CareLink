export interface PhysicalExamForm {
  temperature: string
  pulse: string
  respiration: string
  systolic: string
  diastolic: string
  spo2: string
  pain: string
  general: string
  focused: string
}

export function emptyPhysicalExam(): PhysicalExamForm {
  return {
    temperature: '',
    pulse: '',
    respiration: '',
    systolic: '',
    diastolic: '',
    spo2: '',
    pain: '',
    general: '',
    focused: '',
  }
}

const GENERAL_PATTERN = /(?:一般情况)\s*[:：]\s*([\s\S]*?)(?=(?:[；;]\s*)?(?:重点查体|专科查体|神经系统查体)\s*[:：]|$)/i
const FOCUSED_PATTERN = /(?:重点查体|专科查体|神经系统查体)\s*[:：]\s*([\s\S]*)$/i

function cleanValue(raw: string | undefined): string {
  return (raw ?? '').trim().replace(/^[:：]\s*/, '').trim()
}

function take(text: string, pattern: RegExp): string {
  const matched = text.match(pattern)
  return matched?.[1] ? matched[1].trim() : ''
}

function stripLeadingPunctuation(value: string): string {
  return value.replace(/^[\s；;，,。.、]+/, '').replace(/[\s；;，,。.、]+$/, '').trim()
}

/**
 * 解析后端 physicalExam 文本。未测量/未检查的项目保持空字符串；
 * 非结构化自由文本完整保留到 focused，不截断、不丢弃。
 */
export function parsePhysicalExam(raw: string): PhysicalExamForm {
  const form = emptyPhysicalExam()
  const text = raw ?? ''
  if (!text.trim()) {
    return form
  }

  form.temperature = take(text, /(?:体温|T)\s*[:：]?\s*(-?\d+(?:\.\d+)?)\s*(?:℃|°C|C)?/i)
  form.pulse = take(text, /(?:脉搏|心率|HR)\s*[:：]?\s*(\d+)\s*(?:次\/分|bpm)?/i)
  form.respiration = take(text, /(?:呼吸|RR)\s*[:：]?\s*(\d+)\s*(?:次\/分|bpm)?/i)

  const bp = text.match(/(?:血压|BP)\s*[:：]?\s*(\d{0,3})\s*\/\s*(\d{0,3})\s*(?:mmHg)?/i)
  if (bp) {
    form.systolic = (bp[1] ?? '').trim()
    form.diastolic = (bp[2] ?? '').trim()
  } else {
    const single = text.match(/(?:血压|BP)\s*[:：]?\s*(\d{2,3})\s*(?:mmHg)?/i)
    if (single) {
      form.systolic = single[1] ?? ''
    }
  }

  form.spo2 = take(text, /(?:SpO[₂2]|血氧(?:饱和度)?)\s*[:：]?\s*(\d{2,3})\s*%?/i)
  form.pain = take(text, /(?:疼痛评分|疼痛)\s*[:：]?\s*(\d{1,2})\s*(?:\/\s*10)?/i)

  const generalMatch = text.match(GENERAL_PATTERN)
  if (generalMatch?.[1]) {
    form.general = stripLeadingPunctuation(generalMatch[1])
  }
  const focusedMatch = text.match(FOCUSED_PATTERN)
  if (focusedMatch?.[1]) {
    form.focused = stripLeadingPunctuation(focusedMatch[1])
  }

  // 非结构化自由文本：未命中任何结构化片段时完整保留原文到 focused。
  if (!form.focused) {
    const hasStructured = Boolean(
      form.temperature || form.pulse || form.respiration || form.systolic
      || form.diastolic || form.spo2 || form.pain || form.general,
    )
    if (!hasStructured) {
      form.focused = text.trim()
      return form
    }
    let residual = text
    residual = residual.replace(GENERAL_PATTERN, ' ')
    residual = residual.replace(/(?:生命体征)\s*[:：]?/gi, ' ')
    residual = residual.replace(/(?:体温|T)\s*[:：]?\s*-?\d+(?:\.\d+)?\s*(?:℃|°C|C)?/gi, ' ')
    residual = residual.replace(/(?:脉搏|心率|HR)\s*[:：]?\s*\d+\s*(?:次\/分|bpm)?/gi, ' ')
    residual = residual.replace(/(?:呼吸|RR)\s*[:：]?\s*\d+\s*(?:次\/分|bpm)?/gi, ' ')
    residual = residual.replace(/(?:血压|BP)\s*[:：]?\s*\d{0,3}\s*\/\s*\d{0,3}\s*(?:mmHg)?/gi, ' ')
    residual = residual.replace(/(?:血压|BP)\s*[:：]?\s*\d{2,3}\s*(?:mmHg)?/gi, ' ')
    residual = residual.replace(/(?:SpO[₂2]|血氧(?:饱和度)?)\s*[:：]?\s*\d{2,3}\s*%?/gi, ' ')
    residual = residual.replace(/(?:疼痛评分|疼痛)\s*[:：]?\s*\d{1,2}\s*(?:\/\s*10)?/gi, ' ')
    residual = stripLeadingPunctuation(residual.replace(/\s+/g, ' '))
    if (residual) {
      form.focused = residual
    }
  }

  return form
}

/**
 * 仅序列化已填写项，绝不自动填充"正常"等未测量结论。
 */
export function serializePhysicalExam(form: PhysicalExamForm): string {
  const temperature = form.temperature.trim()
  const pulse = form.pulse.trim()
  const respiration = form.respiration.trim()
  const systolic = form.systolic.trim()
  const diastolic = form.diastolic.trim()
  const spo2 = form.spo2.trim()
  const pain = form.pain.trim()

  const vitals: string[] = []
  if (temperature) vitals.push(`体温 ${temperature} ℃`)
  if (pulse) vitals.push(`脉搏 ${pulse} 次/分`)
  if (respiration) vitals.push(`呼吸 ${respiration} 次/分`)
  if (systolic || diastolic) vitals.push(`血压 ${systolic}/${diastolic} mmHg`)
  if (spo2) vitals.push(`SpO₂ ${spo2}%`)
  if (pain) vitals.push(`疼痛评分 ${pain}/10`)

  const sections: string[] = []
  if (vitals.length > 0) {
    sections.push(`生命体征：${vitals.join('，')}`)
  }
  const general = form.general.trim()
  if (general) {
    sections.push(`一般情况：${general}`)
  }
  const focused = form.focused.trim()
  if (focused) {
    sections.push(`重点查体：${focused}`)
  }
  return sections.join('；')
}
