import type { App } from 'vue'
import { ElAlert } from 'element-plus/es/components/alert/index.mjs'
import { ElButton } from 'element-plus/es/components/button/index.mjs'
import { ElCard } from 'element-plus/es/components/card/index.mjs'
import { ElCheckbox, ElCheckboxGroup } from 'element-plus/es/components/checkbox/index.mjs'
import { ElCollapse, ElCollapseItem } from 'element-plus/es/components/collapse/index.mjs'
import { ElConfigProvider } from 'element-plus/es/components/config-provider/index.mjs'
import { ElDatePicker } from 'element-plus/es/components/date-picker/index.mjs'
import { ElDescriptions, ElDescriptionsItem } from 'element-plus/es/components/descriptions/index.mjs'
import { ElDialog } from 'element-plus/es/components/dialog/index.mjs'
import { ElDrawer } from 'element-plus/es/components/drawer/index.mjs'
import { ElEmpty } from 'element-plus/es/components/empty/index.mjs'
import { ElForm, ElFormItem } from 'element-plus/es/components/form/index.mjs'
import { ElInput } from 'element-plus/es/components/input/index.mjs'
import { ElInputNumber } from 'element-plus/es/components/input-number/index.mjs'
import { ElLoading } from 'element-plus/es/components/loading/index.mjs'
import { ElMenu, ElMenuItem } from 'element-plus/es/components/menu/index.mjs'
import { ElMessage } from 'element-plus/es/components/message/index.mjs'
import { ElMessageBox } from 'element-plus/es/components/message-box/index.mjs'
import { ElOption, ElSelect } from 'element-plus/es/components/select/index.mjs'
import { ElPagination } from 'element-plus/es/components/pagination/index.mjs'
import { ElRadio, ElRadioButton, ElRadioGroup } from 'element-plus/es/components/radio/index.mjs'
import { ElSpace } from 'element-plus/es/components/space/index.mjs'
import { ElStep, ElSteps } from 'element-plus/es/components/steps/index.mjs'
import { ElSwitch } from 'element-plus/es/components/switch/index.mjs'
import { ElTable, ElTableColumn } from 'element-plus/es/components/table/index.mjs'
import { ElTabPane, ElTabs } from 'element-plus/es/components/tabs/index.mjs'
import { ElTag } from 'element-plus/es/components/tag/index.mjs'
import { ElTimeline, ElTimelineItem } from 'element-plus/es/components/timeline/index.mjs'

/**
 * 显式按需注册全站使用的 Element Plus 组件与 v-loading 指令，
 * 避免全量 app.use(ElementPlus) 将未使用组件打入产物。
 * 同时作为 Vite 构建时 element-plus 桶入口的按需转发层，
 * 防止其他文件的 ElMessage/ElMessageBox 导入拉入完整组件安装器。
 */
export function registerElementPlus(app: App): void {
  app.use(ElAlert)
  app.use(ElButton)
  app.use(ElCard)
  app.use(ElCheckbox)
  app.use(ElCheckboxGroup)
  app.use(ElCollapse)
  app.use(ElCollapseItem)
  app.use(ElConfigProvider)
  app.use(ElDatePicker)
  app.use(ElDescriptions)
  app.use(ElDescriptionsItem)
  app.use(ElDialog)
  app.use(ElDrawer)
  app.use(ElEmpty)
  app.use(ElForm)
  app.use(ElFormItem)
  app.use(ElInput)
  app.use(ElInputNumber)
  app.use(ElLoading)
  app.use(ElMenu)
  app.use(ElMenuItem)
  app.use(ElOption)
  app.use(ElPagination)
  app.use(ElRadio)
  app.use(ElRadioButton)
  app.use(ElRadioGroup)
  app.use(ElSelect)
  app.use(ElSpace)
  app.use(ElStep)
  app.use(ElSteps)
  app.use(ElSwitch)
  app.use(ElTable)
  app.use(ElTableColumn)
  app.use(ElTabPane)
  app.use(ElTabs)
  app.use(ElTag)
  app.use(ElTimeline)
  app.use(ElTimelineItem)
}

export {
  ElAlert,
  ElButton,
  ElCard,
  ElCheckbox,
  ElCheckboxGroup,
  ElCollapse,
  ElCollapseItem,
  ElConfigProvider,
  ElDatePicker,
  ElDescriptions,
  ElDescriptionsItem,
  ElDialog,
  ElDrawer,
  ElEmpty,
  ElForm,
  ElFormItem,
  ElInput,
  ElInputNumber,
  ElLoading,
  ElMenu,
  ElMenuItem,
  ElMessage,
  ElMessageBox,
  ElOption,
  ElPagination,
  ElRadio,
  ElRadioButton,
  ElRadioGroup,
  ElSelect,
  ElSpace,
  ElStep,
  ElSteps,
  ElSwitch,
  ElTable,
  ElTableColumn,
  ElTabPane,
  ElTabs,
  ElTag,
  ElTimeline,
  ElTimelineItem,
}
