export interface OrderItemTemplate {
  itemCode: string
  itemName: string
  aliases: string[]
  itemType: 'DRUG'
  routeCode: string
  frequencyCode: string
  unit: string
  unitPrice: number
  durationDays: number
  highRisk: boolean
  skinTestRequired: boolean
}

export interface OrderItemCompletion {
  itemName: string
  itemCode: string
  routeCode: string
  frequencyCode: string
  unit: string
  unitPrice: number
  durationDays: number
  highRisk: boolean
  skinTestRequired: boolean
  source: 'catalog' | 'heuristic' | 'none'
}

export const ORDER_ITEM_CATALOG: readonly OrderItemTemplate[] = [
  {
    itemCode: 'XY-TB101',
    itemName: '注射用头孢呋辛钠',
    aliases: ['头孢呋辛', '头孢呋辛钠'],
    itemType: 'DRUG',
    routeCode: 'IVGTT',
    frequencyCode: 'BID',
    unit: '支',
    unitPrice: 18.5,
    durationDays: 5,
    highRisk: false,
    skinTestRequired: true,
  },
  {
    itemCode: 'XY-ASP102',
    itemName: '阿司匹林肠溶片',
    aliases: ['阿司匹林', '拜阿司匹灵', '肠溶阿司匹林'],
    itemType: 'DRUG',
    routeCode: 'PO',
    frequencyCode: 'QD',
    unit: '片',
    unitPrice: 0.35,
    durationDays: 30,
    highRisk: false,
    skinTestRequired: false,
  },
  {
    itemCode: 'XY-OME103',
    itemName: '奥美拉唑肠溶胶囊',
    aliases: ['奥美拉唑', '洛赛克'],
    itemType: 'DRUG',
    routeCode: 'PO',
    frequencyCode: 'QD',
    unit: '粒',
    unitPrice: 1.8,
    durationDays: 14,
    highRisk: false,
    skinTestRequired: false,
  },
  {
    itemCode: 'XY-MET104',
    itemName: '盐酸二甲双胍片',
    aliases: ['二甲双胍', '格华止'],
    itemType: 'DRUG',
    routeCode: 'PO',
    frequencyCode: 'BID',
    unit: '片',
    unitPrice: 0.42,
    durationDays: 30,
    highRisk: false,
    skinTestRequired: false,
  },
  {
    itemCode: 'XY-HEP105',
    itemName: '低分子肝素钙注射液',
    aliases: ['低分子肝素', '低分子肝素钙'],
    itemType: 'DRUG',
    routeCode: 'SC',
    frequencyCode: 'QD',
    unit: '支',
    unitPrice: 32,
    durationDays: 7,
    highRisk: true,
    skinTestRequired: false,
  },
  {
    itemCode: 'XY-BUD106',
    itemName: '吸入用布地奈德混悬液',
    aliases: ['布地奈德', '普米克令舒', '布地奈德混悬液'],
    itemType: 'DRUG',
    routeCode: 'INH',
    frequencyCode: 'BID',
    unit: '支',
    unitPrice: 15,
    durationDays: 5,
    highRisk: false,
    skinTestRequired: false,
  },
  {
    itemCode: 'XY-PIP107',
    itemName: '注射用哌拉西林钠他唑巴坦钠',
    aliases: ['哌拉西林他唑巴坦', '哌拉西林', '特治星'],
    itemType: 'DRUG',
    routeCode: 'IVGTT',
    frequencyCode: 'TID',
    unit: '支',
    unitPrice: 48,
    durationDays: 7,
    highRisk: false,
    skinTestRequired: true,
  },
  {
    itemCode: 'XY-LEV108',
    itemName: '左氧氟沙星氯化钠注射液',
    aliases: ['左氧氟沙星', '可乐必妥'],
    itemType: 'DRUG',
    routeCode: 'IVGTT',
    frequencyCode: 'QD',
    unit: '瓶',
    unitPrice: 36,
    durationDays: 5,
    highRisk: false,
    skinTestRequired: false,
  },
  {
    itemCode: 'XY-NS109',
    itemName: '0.9%氯化钠注射液',
    aliases: ['生理盐水', '0.9%氯化钠注射液'],
    itemType: 'DRUG',
    routeCode: 'IVGTT',
    frequencyCode: 'QD',
    unit: '瓶',
    unitPrice: 4.5,
    durationDays: 1,
    highRisk: false,
    skinTestRequired: false,
  },
  {
    itemCode: 'XY-GS110',
    itemName: '5%葡萄糖注射液',
    aliases: ['葡萄糖注射液', 'GS', '5%葡萄糖注射液'],
    itemType: 'DRUG',
    routeCode: 'IVGTT',
    frequencyCode: 'QD',
    unit: '瓶',
    unitPrice: 5.2,
    durationDays: 1,
    highRisk: false,
    skinTestRequired: false,
  },
  {
    itemCode: 'XY-AMO111',
    itemName: '阿莫西林胶囊',
    aliases: ['阿莫西林', '羟氨苄青霉素'],
    itemType: 'DRUG',
    routeCode: 'PO',
    frequencyCode: 'TID',
    unit: '粒',
    unitPrice: 0.6,
    durationDays: 7,
    highRisk: false,
    skinTestRequired: true,
  },
  {
    itemCode: 'XY-IBU112',
    itemName: '布洛芬缓释胶囊',
    aliases: ['布洛芬', '芬必得'],
    itemType: 'DRUG',
    routeCode: 'PO',
    frequencyCode: 'BID',
    unit: '粒',
    unitPrice: 0.8,
    durationDays: 5,
    highRisk: false,
    skinTestRequired: false,
  },
  {
    itemCode: 'XY-NIF113',
    itemName: '硝苯地平控释片',
    aliases: ['硝苯地平', '拜新同'],
    itemType: 'DRUG',
    routeCode: 'PO',
    frequencyCode: 'QD',
    unit: '片',
    unitPrice: 1.2,
    durationDays: 30,
    highRisk: false,
    skinTestRequired: false,
  },
  {
    itemCode: 'XY-INS114',
    itemName: '门冬胰岛素注射液',
    aliases: ['门冬胰岛素', '诺和锐'],
    itemType: 'DRUG',
    routeCode: 'SC',
    frequencyCode: 'TID',
    unit: '支',
    unitPrice: 65,
    durationDays: 30,
    highRisk: true,
    skinTestRequired: false,
  },
  {
    itemCode: 'XY-H115',
    itemName: '盐酸奥司他韦胶囊',
    aliases: ['奥司他韦', '达菲'],
    itemType: 'DRUG',
    routeCode: 'PO',
    frequencyCode: 'BID',
    unit: '粒',
    unitPrice: 12,
    durationDays: 5,
    highRisk: false,
    skinTestRequired: false,
  },
  {
    itemCode: 'XY-DEX116',
    itemName: '地塞米松磷酸钠注射液',
    aliases: ['地塞米松', '氟美松'],
    itemType: 'DRUG',
    routeCode: 'IVP',
    frequencyCode: 'QD',
    unit: '支',
    unitPrice: 2.5,
    durationDays: 3,
    highRisk: false,
    skinTestRequired: false,
  },
  {
    itemCode: 'XY-FUR117',
    itemName: '呋塞米注射液',
    aliases: ['呋塞米', '速尿'],
    itemType: 'DRUG',
    routeCode: 'IVP',
    frequencyCode: 'QD',
    unit: '支',
    unitPrice: 3.2,
    durationDays: 3,
    highRisk: false,
    skinTestRequired: false,
  },
  {
    itemCode: 'XY-CRO118',
    itemName: '注射用头孢曲松钠',
    aliases: ['头孢曲松', '头孢曲松钠'],
    itemType: 'DRUG',
    routeCode: 'IVGTT',
    frequencyCode: 'BID',
    unit: '支',
    unitPrice: 25,
    durationDays: 5,
    highRisk: false,
    skinTestRequired: true,
  },
  {
    itemCode: 'XY-INS119',
    itemName: '甘精胰岛素注射液',
    aliases: ['甘精胰岛素', '来得时'],
    itemType: 'DRUG',
    routeCode: 'SC',
    frequencyCode: 'QD',
    unit: '支',
    unitPrice: 80,
    durationDays: 30,
    highRisk: true,
    skinTestRequired: false,
  },
  {
    itemCode: 'XY-CAG120',
    itemName: '葡萄糖酸钙注射液',
    aliases: ['葡萄糖酸钙'],
    itemType: 'DRUG',
    routeCode: 'IVGTT',
    frequencyCode: 'QD',
    unit: '支',
    unitPrice: 6,
    durationDays: 3,
    highRisk: false,
    skinTestRequired: false,
  },
]

function normalize(value: string | null | undefined): string {
  return (value ?? '').trim().toLowerCase()
}

function matchRank(template: OrderItemTemplate, keyword: string): number {
  const name = normalize(template.itemName)
  const code = normalize(template.itemCode)
  const aliases = template.aliases.map(normalize)
  if (keyword === name || keyword === code || aliases.includes(keyword)) {
    return 0
  }
  if (name.startsWith(keyword) || code.startsWith(keyword)
    || aliases.some((alias) => alias.startsWith(keyword))) {
    return 1
  }
  if (name.includes(keyword) || code.includes(keyword)
    || aliases.some((alias) => alias.includes(keyword))) {
    return 2
  }
  return -1
}

export function suggestOrderItems(keyword: string, limit = 8): OrderItemTemplate[] {
  const normalized = normalize(keyword)
  if (!normalized || limit <= 0) {
    return []
  }
  return ORDER_ITEM_CATALOG
    .map((template, index) => ({ template, index, rank: matchRank(template, normalized) }))
    .filter((entry) => entry.rank >= 0)
    .sort((left, right) => left.rank - right.rank || left.index - right.index)
    .slice(0, limit)
    .map((entry) => entry.template)
}

function completionFromTemplate(template: OrderItemTemplate): OrderItemCompletion {
  return {
    itemName: template.itemName,
    itemCode: template.itemCode,
    routeCode: template.routeCode,
    frequencyCode: template.frequencyCode,
    unit: template.unit,
    unitPrice: template.unitPrice,
    durationDays: template.durationDays,
    highRisk: template.highRisk,
    skinTestRequired: template.skinTestRequired,
    source: 'catalog',
  }
}

function emptyCompletion(): OrderItemCompletion {
  return {
    itemName: '',
    itemCode: '',
    routeCode: '',
    frequencyCode: '',
    unit: '',
    unitPrice: 0,
    durationDays: 1,
    highRisk: false,
    skinTestRequired: false,
    source: 'none',
  }
}

function includesAny(text: string, needles: readonly string[]): boolean {
  return needles.some((needle) => text.includes(needle))
}

function stableBase36Hash(value: string): string {
  let hash = 2166136261
  for (let index = 0; index < value.length; index += 1) {
    hash ^= value.charCodeAt(index)
    hash = Math.imul(hash, 16777619)
  }
  return (hash >>> 0).toString(36).toUpperCase()
}

function inferRouteCode(name: string): string {
  if (includesAny(name, ['皮下', '胰岛素', '肝素'])) return 'SC'
  if (includesAny(name, ['雾化', '吸入'])) return 'INH'
  if (includesAny(name, ['静推', '静脉推注'])) return 'IVP'
  if (includesAny(name, ['肌注', '肌内'])) return 'IM'
  if (includesAny(name, ['舌下', '含服'])) return 'SL'
  if (includesAny(name, ['注射液', '注射用', '静滴', '静脉滴注', '输液', '氯化钠', '葡萄糖'])) return 'IVGTT'
  if (includesAny(name, ['口服', '片', '胶囊', '颗粒', '混悬', '糖浆', '肠溶', '缓释', '控释'])) return 'PO'
  return 'PO'
}

function inferFrequencyCode(name: string): 'QD' | 'BID' | 'TID' | 'QOD' {
  if (includesAny(name, ['雾化', '吸入'])) return 'BID'
  if (includesAny(name, ['注射液', '注射用', '头孢', '青霉素', '二甲双胍', '奥司他韦'])) return 'BID'
  if (includesAny(name, ['阿莫西林', '布洛芬', '甲硝唑'])) return 'TID'
  if (name.includes('隔日')) return 'QOD'
  return 'QD'
}

function inferUnit(name: string): string {
  if (includesAny(name, ['注射液', '注射用', '雾化'])) return '支'
  if (name.includes('片')) return '片'
  if (name.includes('胶囊')) return '粒'
  if (name.includes('颗粒')) return '袋'
  return '瓶'
}

export function completeOrderItem(keyword: string, limit = 8): OrderItemCompletion {
  const trimmed = (keyword ?? '').trim()
  if (!trimmed) {
    return emptyCompletion()
  }
  const normalized = trimmed.toLowerCase()
  const exact = ORDER_ITEM_CATALOG.find((template) => {
    const name = template.itemName.toLowerCase()
    const code = template.itemCode.toLowerCase()
    return name === normalized
      || code === normalized
      || template.aliases.some((alias) => alias.toLowerCase() === normalized)
  })
  if (exact) {
    return completionFromTemplate(exact)
  }
  const prefix = ORDER_ITEM_CATALOG.find((template) => {
    const name = template.itemName.toLowerCase()
    const code = template.itemCode.toLowerCase()
    return name.startsWith(normalized)
      || code.startsWith(normalized)
      || template.aliases.some((alias) => alias.toLowerCase().startsWith(normalized))
  })
  if (prefix) {
    return completionFromTemplate(prefix)
  }
  const fallback = suggestOrderItems(trimmed, 1)[0]
  if (fallback) {
    return completionFromTemplate(fallback)
  }
  const routeCode = inferRouteCode(trimmed)
  const frequencyCode = inferFrequencyCode(trimmed)
  return {
    itemName: trimmed,
    itemCode: `ORD-${stableBase36Hash(trimmed)}`,
    routeCode,
    frequencyCode,
    unit: inferUnit(trimmed),
    unitPrice: 0,
    durationDays: 1,
    highRisk: false,
    skinTestRequired: includesAny(trimmed, ['青霉素', '头孢', '皮试']),
    source: 'heuristic',
  }
}
