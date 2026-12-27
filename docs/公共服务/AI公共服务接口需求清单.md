# CareLink 公共 AI 服务接口需求清单

> V0.1 · 三组讨论稿 · 负责人：余组长（[Yu696](https://github.com/Yu696)）

> 当前记录挂号组 AI 导诊提出的需求。接口尚未实现，示例使用虚构数据。

## 1. 三组需求登记

**目前需要 2 个内部接口，覆盖 3 个导诊场景。** 流式追问按片段返回文本。症状提取与候选排序共用结构化输出接口，通过 `sceneCode` 区分输入和输出。

| 提出方 | 业务入口 | 场景编码 | 公共接口 | 来源编号 | 状态 |
| --- | --- | --- | --- | --- | --- |
| 挂号组 | 患者发送消息后，生成下一条追问 | `TRIAGE_FOLLOWUP` | AI-001 流式对话 | D14 | 已登记，待评审 |
| 挂号组 | 从患者描述中提取待确认症状 | `TRIAGE_EXTRACT` | AI-002 结构化输出 | D15 | 已登记，待评审 |
| 挂号组 | 在本院候选科室、医生中排序 | `TRIAGE_RANK` | AI-002 结构化输出 | D15 | 已登记，待评审 |
| 病历组 | 待补充 | — | — | — | 待提出需求 |
| 处方组 | 待补充 | — | — | — | 待提出需求 |

来源为挂号组 V0.3 的 [导诊依赖接口第 2.3 节](../yu/AI智能导诊服务/03_依赖接口.md)、[导诊对外接口](../yu/AI智能导诊服务/02_对外接口.md)和[导诊实体字段](../yu/AI智能导诊服务/01_实体类与字段.md)。D14、D15 是挂号组内部的依赖编号，跨组讨论时使用 AI-001、AI-002。

## 2. 职责与调用约定

| 责任方 | 负责内容 |
| --- | --- |
| 公共 AI 服务 | 连接模型、管理模型凭证和提示词版本、按场景生成结果、校验响应结构、统一返回错误与请求追踪号 |
| 挂号微服务内的 AI 导诊 | 核验就诊人权限、组织并脱敏对话、执行风险筛查、确认症状、查询本院真实候选、核验推荐结果、向前端展示并保存业务记录 |
| 预约功能 | 查询实时排班和号源，校验费用并创建订单。模型无权直接执行这些操作 |

两个接口仅供业务后端调用，使用项目统一的内部服务身份认证。请求体均为 `application/json`。公共 AI 服务按场景选择提示词，调用方只传业务所需内容，不传模型密钥、系统提示词、姓名、证件号、联系方式或完整患者档案。自由文本也须先脱敏。

| 字段 | 类型 | 约定 |
| --- | --- | --- |
| requestId | String | 调用方生成，每次逻辑调用唯一，最长 64 字符。响应原样返回，用于追踪，不使用患者 ID 代替 |
| sceneCode | String | 使用已登记的场景编码，调用方须具备对应权限 |
| modelVersion | String | 响应中记录实际使用的模型版本 |
| promptVersion | String | 响应中记录实际使用的提示词版本，供导诊在结果中追溯 |
| schemaVersion | String | 仅 AI-002 必填。与 sceneCode 共同确定输入输出结构，首版取 `"1"` |

## 3. AI-001 流式对话（D14）

**POST** `/internal/v1/ai/chat/stream`

**响应类型** `text/event-stream`

导诊接收 T008 消息后，根据需要调用本接口。`messages` 为按时间排序的非空数组，元素包含 `role` 和 `content`，角色限 `user`、`assistant`。`promptVersion` 可选，省略时使用该场景当前启用的版本。

### 请求示例

```json
{
  "requestId": "ai-followup-001",
  "sceneCode": "TRIAGE_FOLLOWUP",
  "messages": [
    {"role": "user", "content": "我想挂号，需要先提供什么信息？"}
  ]
}
```

### SSE 响应示例

```text
event: delta
data: {"requestId":"ai-followup-001","delta":"请描述主要的不适，"}

event: delta
data: {"requestId":"ai-followup-001","delta":"以及从什么时候开始。"}

event: done
data: {"requestId":"ai-followup-001","finishReason":"STOP","modelVersion":"demo-v1","promptVersion":"followup-v1"}

```

每帧以空行结束。`delta` 只包含本次新增文本。正常完成返回 `done`，异常返回 `error`，两种终止帧只出现一种。若连接意外断开且未收到终止帧，导诊将本次生成标为未完成。

**与前端 T010 的区别**　挂号后端接收公共 AI 流，校验展示内容后，将 `requestId + delta` 转换为前端的 `messageId + text`。风险提示和前端断线续传由导诊处理，重新订阅 T010 不重新调用模型。

## 4. AI-002 结构化输出（D15）

**POST** `/internal/v1/ai/structured`

**响应类型** `application/json`

请求必填 `requestId`、`sceneCode`、`schemaVersion` 和 `input`。成功时返回 `requestId`、`modelVersion`、`promptVersion` 和 `output`。以下示例展示业务字段，项目的统一响应外层待三组确认。

### 4.1 提取症状 · TRIAGE_EXTRACT

输入 `input.text` 为脱敏的患者描述。返回 `output.symptoms[]`，无可提取内容时返回空数组。

**请求**

```json
{
  "requestId": "ai-extract-001",
  "sceneCode": "TRIAGE_EXTRACT",
  "schemaVersion": "1",
  "input": {"text": "头疼两天了，没有发烧。"}
}
```

**响应**

```json
{
  "requestId": "ai-extract-001",
  "modelVersion": "demo-v1",
  "promptVersion": "extract-v1",
  "output": {
    "symptoms": [
      {"symptomName": "头疼", "duration": "两天", "presenceStatus": "PRESENT"},
      {"symptomName": "发烧", "presenceStatus": "DENIED"}
    ]
  }
}
```

| 症状字段 | 类型 | 必填 | 约定 |
| --- | --- | --- | --- |
| symptomName | String | 是 | 症状名称 |
| presenceStatus | String | 是 | PRESENT 表示存在，DENIED 表示明确否认，UNKNOWN 表示不确定。不能把未提及的症状当作明确否认 |
| bodyPart、duration、severity、frequency、description | String | 否 | 只记录患者描述中有依据的信息 |
| isPrimary | Boolean | 否 | 是否为主要症状，可省略 |

导诊按 E03 保存待确认项，写入 `sourceType=AI_EXTRACTED`、`confirmed=false`。模型不返回确认标记，只有患者或代办人通过 T018 确认后才能使用该版本继续分析。

### 4.2 候选排序 · TRIAGE_RANK

导诊在 T019 分析阶段，先通过 D06、D07 取得本院启用的科室与医生，再提交确认后的症状、候选 ID 和业务描述。医生姓名、患者身份、收费金额和余号无需发送。

**请求**

```json
{
  "requestId": "ai-rank-001",
  "sceneCode": "TRIAGE_RANK",
  "schemaVersion": "1",
  "input": {
    "symptoms": [{"symptomName":"示例症状","presenceStatus":"PRESENT"}],
    "departments": [{"deptId":"60001","serviceScope":"示例门诊服务"}],
    "doctors": [{"doctorId":"70001","deptId":"60001","specialty":"示例方向"}]
  }
}
```

**响应**

```json
{
  "requestId": "ai-rank-001",
  "modelVersion": "demo-v1",
  "promptVersion": "rank-v1",
  "output": {
    "departments": [{"deptId":"60001","rank":1,"reason":"候选科室的服务范围与输入描述匹配"}],
    "doctors": [{"doctorId":"70001","deptId":"60001","rank":1,"reason":"候选医生的擅长方向与输入描述匹配"}]
  }
}
```

- 科室按结果排序，医生在各科室内排序。`rank` 为从 1 开始的正整数，同一范围内不重复。`reason` 为简短展示理由，不提供诊断结论。
- 输出仅允许出现输入中已有的科室 ID 和医生与科室组合。无可用医生时返回 `doctors: []`，可保留有效科室。没有匹配科室时两个数组均为空。
- 导诊复核候选归属及当前状态，将 `rank`、`reason` 映射至 E05、E06 的 `recommendRank`、`recommendReason`。患者从 T021、T022 读取结果。风险筛查未通过时不展示常规推荐。

## 5. 异常与联调验收

| 场景 | 公共 AI 服务 | 挂号组验收标准 |
| --- | --- | --- |
| 场景、版本或请求结构无效 | 流开始前返回 HTTP 400 | 提示调用参数不匹配，不自动重试 |
| 内部身份无效或无场景权限 | HTTP 401 或 403 | 不发送给模型，不返回患者内容 |
| 流式生成中途失败 | 返回 error 帧，携带 requestId、errorCode、retryable | 不把部分输出标为完整回复，前端重连不重复生成 |
| 模型输出不符合约定 | HTTP 502，返回结构校验失败 | 不保存错误症状，不展示不存在的医生或科室 |
| 模型不可用或超时 | 流开始前返回 HTTP 503 或 504 | 保留已输入信息，提供人工入口，不自行推断风险已解除 |

错误体示例为 `{"requestId":"ai-rank-001","errorCode":"AI_OUTPUT_INVALID","retryable":false}`。正式错误码、超时上限和重试策略待统一确认。

## 6. 后续三组补充模板

每个新场景复制一份下表。先判断能否复用 AI-001 或 AI-002。若只是输入输出字段不同，优先补充场景和样例。需要新的调用方式时再分配公共接口编号。

| 登记项 | 提出方填写 |
| --- | --- |
| 提出小组、功能、联系人 | |
| 业务触发点与原需求编号 | |
| 希望 AI 完成的任务 | |
| 期望调用方式及可复用接口 | |
| 输入字段、类型、必填项、脱敏方式 | |
| 输出字段、类型、枚举、空结果含义 | |
| 一组虚构请求和期望响应 | |
| 超时或失败时的业务处理 | |
| 优先级、验收标准、联调时间 | |
| 公共 AI 负责人回填 | 接口编号、场景编码、版本、评审结论 |
