import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { createSSRApp, defineComponent, h, type App } from 'vue'
import { renderToString } from 'vue/server-renderer'
import type { EmrPatientBox, EmrRecord, EmrTimelineItem } from '../api/emr'
import type { AllergyProfileView } from '../api/allergy'
import EmrRecordBook from '../components/emr/EmrRecordBook.vue'
import {
  buildEmrBookPages,
  clampEmrBookPage,
  type EmrBookPage,
} from '../components/emr/emrPatientTimeline'

function boxOf(overrides: Partial<EmrPatientBox> = {}): EmrPatientBox {
  return {
    patientId: '10001',
    patientName: '张建国',
    encounterId: 'enc-1',
    inpatientNo: 'IP-20261223-1001',
    wardId: 'W01',
    bedId: '501-01',
    admissionDiagnosisName: '社区获得性肺炎',
    admissionTime: '2026-12-21T02:00:00Z',
    status: 'IN_HOSPITAL',
    allergyStatus: 'NONE_KNOWN',
    recordCount: 2,
    latestRecordDate: '2026-12-23',
    latestRecordTitle: '日常病程记录（入院第2天）',
    latestRecordStatus: 'DRAFT',
    latestRecordEmrCategory: 'INPATIENT',
    ...overrides,
  }
}

function recordOf(overrides: Partial<EmrRecord> = {}): EmrRecord {
  return {
    recordId: 'r-1',
    recordNo: 'EMR-20261223-1201',
    emrCategory: 'INPATIENT',
    encounterId: 'enc-1',
    registrationId: null,
    patientId: '10001',
    recordType: 'DAILY_COURSE',
    title: '日常病程记录（入院第2天）',
    recordDate: '2026-12-23',
    recordSeq: 2,
    templateId: '1',
    templateVersion: '1.0',
    authorDoctorId: '3001',
    departmentId: '1001',
    status: 'DRAFT',
    reviewStage: 'RESIDENT_DRAFT',
    dueRule: null,
    dueAt: null,
    qcStatus: null,
    qcReturnReason: null,
    qcRevisionNotice: false,
    currentVersionId: 'v-1',
    creationSource: 'MANUAL',
    signedAt: null,
    signedBy: null,
    archivedAt: null,
    version: 0,
    createdAt: '2026-12-23T01:00:00Z',
    ...overrides,
  }
}

function itemOf(record: EmrRecord, sections = [
  { code: 'chiefComplaint', title: '病情变化', content: '咳嗽较前减轻' },
]): EmrTimelineItem {
  return { record, latestVersionNo: 2, sections }
}

function allergyOf(status: string, items: AllergyProfileView['items'] = []): AllergyProfileView {
  return {
    patientId: '10001',
    allergyStatus: status,
    version: 1,
    reviewedBy: '3001',
    reviewedAt: '2026-12-23T00:00:00Z',
    updatedAt: '2026-12-23T00:00:00Z',
    items,
  }
}

function registerElementStubs(app: App) {
  app.component('ElButton', defineComponent({
    name: 'ElButton',
    inheritAttrs: false,
    setup(_, { attrs, slots }) {
      return () => h('button', { ...attrs, type: 'button' }, slots.default?.())
    },
  }))
  app.component('ElAlert', defineComponent({
    name: 'ElAlert',
    inheritAttrs: false,
    setup(_, { attrs }) {
      return () => h('div', { 'data-alert': attrs.type ?? '' }, typeof attrs.title === 'string' ? attrs.title : '')
    },
  }))
  app.component('ElTag', defineComponent({
    name: 'ElTag',
    inheritAttrs: false,
    setup(_, { attrs, slots }) {
      return () => h('span', { 'data-tag': String(attrs.type ?? '') }, slots.default?.())
    },
  }))
}

interface BookProps {
  patient: EmrPatientBox
  pages: EmrBookPage[]
  pageIndex: number
  allergyProfile: AllergyProfileView | null
  allergyLoading: boolean
  allergyError: string
  canOpenRecord: (item: EmrTimelineItem) => boolean
  readonlyHint?: (item: EmrTimelineItem) => string
}

async function renderBook(props: BookProps): Promise<string> {
  const app = createSSRApp(defineComponent({
    setup() {
      return () => h(EmrRecordBook, props)
    },
  }))
  app.config.warnHandler = () => undefined
  registerElementStubs(app)
  return renderToString(app)
}

describe('EMR record book behavior', () => {
  it('builds profile + newest-first record pages without mutating input and clamps page index', () => {
    const older = itemOf(recordOf({
      recordId: 'old',
      title: '门诊复诊病历',
      emrCategory: 'OUTPATIENT',
      recordDate: '2024-03-18',
    }))
    const newer = itemOf(recordOf({
      recordId: 'new',
      title: '日常病程记录（入院第2天）',
      recordDate: '2026-12-23',
    }))
    const input = [older, newer]
    const pages = buildEmrBookPages(boxOf(), input)

    expect(pages).toHaveLength(3)
    expect(pages[0]).toMatchObject({
      key: 'profile',
      kind: 'PROFILE',
      index: 0,
      title: '患者档案与过敏史',
      recordId: null,
      item: null,
    })
    expect(pages[1]).toMatchObject({
      key: 'record:new',
      kind: 'RECORD',
      index: 1,
      title: '日常病程记录（入院第2天）',
      recordId: 'new',
    })
    expect(pages[1].item?.record.recordId).toBe('new')
    expect(pages[2]).toMatchObject({
      key: 'record:old',
      kind: 'RECORD',
      index: 2,
      title: '门诊复诊病历',
      recordId: 'old',
    })
    expect(input.map((row) => row.record.recordId)).toEqual(['old', 'new'])

    const untitled = itemOf(recordOf({ recordId: 'untitled', title: '' }))
    expect(buildEmrBookPages(boxOf(), [untitled])[1].title).toBe('未命名病历')
    expect(buildEmrBookPages(null, [newer])).toEqual([])
    expect(buildEmrBookPages(undefined, [newer])).toEqual([])
    const onlyProfile = buildEmrBookPages(boxOf(), [])
    expect(onlyProfile).toHaveLength(1)
    expect(onlyProfile[0].kind).toBe('PROFILE')

    expect(clampEmrBookPage(-5, 3)).toBe(0)
    expect(clampEmrBookPage(0, 3)).toBe(0)
    expect(clampEmrBookPage(1.9, 3)).toBe(1)
    expect(clampEmrBookPage(2, 3)).toBe(2)
    expect(clampEmrBookPage(9, 3)).toBe(2)
    expect(clampEmrBookPage(Number.NaN, 3)).toBe(0)
    expect(clampEmrBookPage(4, 0)).toBe(0)
    expect(clampEmrBookPage(4, -1)).toBe(0)
  })

  it('wires boundary disabled states, directory/keyboard turns, opening records and allergy retry', () => {
    const source = readFileSync(resolve(__dirname, '../components/emr/EmrRecordBook.vue'), 'utf8')

    expect(source).toContain(':disabled="currentIndex <= 0"')
    expect(source).toContain(':disabled="currentIndex >= totalPages - 1"')
    expect(source).toContain('@click="prevPage"')
    expect(source).toContain('@click="nextPage"')
    expect(source).toContain('@click="goTo(index)"')
    expect(source).toContain("emit('update:pageIndex', target)")
    expect(source).toContain("turnDirection.value = target > currentIndex.value ? 'next' : 'prev'")
    expect(source).toContain("event.key === 'ArrowLeft'")
    expect(source).toContain("event.key === 'ArrowRight'")
    expect(source).toContain('event.preventDefault()')
    expect(source).toContain('@keydown="handleKeydown"')
    expect(source).toContain('tabindex="0"')
    expect(source).toContain('role="region"')
    expect(source).toContain('aria-label="患者病历书本"')
    expect(source).toContain('aria-live="polite"')
    expect(source).toContain("emit('retry-allergy')")
    expect(source).toContain("emit('open-record', currentItem)")
    expect(source).toContain(':disabled="!canOpenRecord(currentItem)"')
    expect(source).toContain('readonlyHint?.(currentItem)')
    expect(source).toContain('mode="out-in"')
    expect(source).toContain("turnDirection === 'next' ? 'flip-next' : 'flip-prev'")
  })

  it('renders profile/allergy states and record pages with the latest badge, sections and action hints', async () => {
    const patient = boxOf()
    const older = itemOf(recordOf({
      recordId: 'old',
      title: '门诊复诊病历',
      emrCategory: 'OUTPATIENT',
      status: 'SIGNED',
      recordDate: '2024-03-18',
    }))
    const newer = itemOf(recordOf({
      recordId: 'new',
      title: '日常病程记录（入院第2天）',
    }))
    const pages = buildEmrBookPages(patient, [older, newer])

    const profileUnknown = await renderBook({
      patient,
      pages,
      pageIndex: 0,
      allergyProfile: allergyOf('UNKNOWN'),
      allergyLoading: false,
      allergyError: '',
      canOpenRecord: () => false,
    })
    expect(profileUnknown).toContain('张建国')
    expect(profileUnknown).toContain('IP-20261223-1001')
    expect(profileUnknown).toContain('患者档案与过敏史')
    expect(profileUnknown).toContain('过敏史未核实')
    expect(profileUnknown).toContain('过敏史未核实，禁止默认视为无过敏')
    expect(profileUnknown).not.toContain('未记录已知过敏')
    expect(profileUnknown).toContain('目录')
    expect(profileUnknown).toContain('第 1 / 3 页')

    const profileNone = await renderBook({
      patient,
      pages,
      pageIndex: 0,
      allergyProfile: allergyOf('NONE_KNOWN'),
      allergyLoading: false,
      allergyError: '',
      canOpenRecord: () => false,
    })
    expect(profileNone).toContain('未记录已知过敏')

    const profileError = await renderBook({
      patient,
      pages,
      pageIndex: 0,
      allergyProfile: null,
      allergyLoading: false,
      allergyError: '过敏史服务暂不可用',
      canOpenRecord: () => false,
    })
    expect(profileError).toContain('过敏史服务暂不可用')
    expect(profileError).toContain('重试')
    expect(profileError).toContain('过敏史未获取')

    const profileLoading = await renderBook({
      patient,
      pages,
      pageIndex: 0,
      allergyProfile: null,
      allergyLoading: true,
      allergyError: '',
      canOpenRecord: () => false,
    })
    expect(profileLoading).toContain('过敏史加载中')

    const recordHtml = await renderBook({
      patient,
      pages,
      pageIndex: 1,
      allergyProfile: allergyOf('NONE_KNOWN'),
      allergyLoading: false,
      allergyError: '',
      canOpenRecord: () => true,
      readonlyHint: () => '门诊病历请在门诊工作站编辑',
    })
    expect(recordHtml).toContain('最近')
    expect(recordHtml).toContain('住院病历')
    expect(recordHtml).toContain('草稿')
    expect(recordHtml).toContain('日常病程记录（入院第2天）')
    expect(recordHtml).toContain('病情变化')
    expect(recordHtml).toContain('咳嗽较前减轻')
    expect(recordHtml).toContain('打开病历/编辑')
    expect(recordHtml).toContain('门诊病历请在门诊工作站编辑')
    expect(recordHtml).not.toContain('暂无章节内容')

    const emptyRecordPage = buildEmrBookPages(patient, [itemOf(newer.record, [])])
    const emptyRecordHtml = await renderBook({
      patient,
      pages: emptyRecordPage,
      pageIndex: 1,
      allergyProfile: allergyOf('NONE_KNOWN'),
      allergyLoading: false,
      allergyError: '',
      canOpenRecord: () => true,
    })
    expect(emptyRecordHtml).toContain('暂无章节内容')
  })

  it('EmrWorkbenchView uses the record book, resets/clamps page index and keeps outpatient loading and editing', () => {
    const view = readFileSync(resolve(__dirname, '../views/EmrWorkbenchView.vue'), 'utf8')
    const book = readFileSync(resolve(__dirname, '../components/emr/EmrRecordBook.vue'), 'utf8')

    expect(view).toContain('EmrRecordBook')
    expect(view).toContain('buildEmrBookPages')
    expect(view).toContain('clampEmrBookPage')
    expect(view).toContain('const bookPageIndex = ref(0)')
    expect(view).toContain(':pages="bookPages"')
    expect(view).toContain(':page-index="bookPageIndex"')
    expect(view).toContain('@update:page-index="bookPageIndex = $event"')
    expect(view).toContain('@open-record="openTimelineRecord"')
    expect(view).toContain('@retry-allergy="timelineStation.refreshSelected()"')
    expect(view).toContain(':can-open-record="canOpenTimelineRecord"')
    expect(view).toContain(':readonly-hint="timelineReadonlyHint"')
    expect(view).toContain('timelineStation.selectedPatientId.value')
    expect(view).toContain('bookPageIndex.value = 0')
    expect(view).toContain('clampEmrBookPage(bookPageIndex.value, pages.length)')
    expect(view).not.toMatch(/v-for="\(item,\s*index\)\s+in\s+timelineStation\.timeline\.value"/)

    const mountStart = view.indexOf('onMounted(async () => {')
    const mountEnd = view.indexOf('\n})', mountStart)
    const mountBlock = view.slice(mountStart, mountEnd)
    expect(mountBlock).toContain('await editor.loadTemplates()')
    expect(mountBlock).toContain('if (editor.store.encounterId || editor.store.registrationId)')
    expect(mountBlock).toContain('await editor.loadRecords()')
    expect(mountBlock).toContain('await timelineStation.loadPatients()')
    expect(mountBlock.indexOf('await editor.loadRecords()'))
      .toBeLessThan(mountBlock.indexOf('await timelineStation.loadPatients()'))

    expect(view).toContain('const { canEditEmr, canUseAiAssistant } = useRolePermissions()')
    expect(view).toContain('editor.createRecord')
    expect(view).toContain('editor.saveDraft()')
    expect(view).toContain('editor.sign(attestation)')
    expect(view).toContain('editor.confirmArchive()')
    expect(view.includes("from '@/api") || view.includes('from "@/api')).toBe(false)
    expect(book.includes("from '@/api") || book.includes('from "@/api')).toBe(false)
    expect(book).not.toContain('storageUri')
    expect(book).not.toContain("baseURL: ''")
  })
})
