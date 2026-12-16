# 评估报告生成智能体落地方案

建议在 `omni_office` 内增加评估报告工作流，沿用现有门户的选数、方案确认和报告审阅交互。工作流负责数据快照、章节计划、生成进度、证据和版本。逐章撰写沿用 `StructuredReportAiApplication` 的模板与校验逻辑，定版后把 `DocumentSpec` 交给现有 Generation Job 生成 Word。

首期以「复盘评估报告」走通一条完整链路，支持主评估结果、可选历史对比、逐章生成、证据查看、手工修订和 Word 导出。业务系统接口名称、数据版本语义和单点登录方式尚待联调确认。开发先用与拟议接口同结构的本地样例，最终验收使用评估系统提供的测试结果。

## 1. 模块与职责

| 位置 | 实现内容 |
| --- | --- |
| `application/assessment` | 新增 `AssessmentReportApplication`，编排数据解析、方案确认、章节生成、审阅与定版。定义评估数据读取、报告持久化与导出的接口。 |
| `application/ai/report` | 提取大纲解析、单章生成和全文组装能力。单章返回 `BlockSpec` 和已校验的 `factRefs`。现有 `generate` 组合这三个步骤，继续返回 `DocumentSpec`。 |
| `application/external/http` | 通过现有 HTTP 服务注册 `/v1/assessment-reports`，接入现有认证、对象授权和 OpenAPI。报告工作台调用 JSON 接口。 |
| `application/external/assessment` | 实现上游评估系统客户端与 PostgreSQL 仓储。导出适配器提交现有 `DOCUMENT_SPEC` 任务，沿用任务状态、配额、文档校验、工件存储和下载接口。 |
| 门户 `/report/` | 首页负责选数，工作台展示进度和用户操作，右侧文档区展示方案、正文及证据。历史对话由服务端报告列表恢复。 |

当前 `StructuredReportAiApplication` 在整篇调用中逐章组装文档，`factRefs` 用于校验本章事实范围。新工作流需要把这层映射写入草稿和定版记录。现有 `AI_TEMPLATE` 模式按 `DocumentTemplateSpec` 填充业务数据。首期的结构化报告使用一份版本化的内置章节写作模板。 [逐章生成实现](../agent-app/src/main/java/cn/bugstack/application/ai/report/StructuredReportAiApplication.java#L88) · [现有任务执行模式](../service-app/src/main/java/cn/bugstack/application/generation/GenerationJobApplication.java#L751)

```mermaid
flowchart LR
    UI[评估报告工作台] --> API[评估报告 API]
    API --> Flow[报告工作流]
    Flow --> Source[评估结果读取接口]
    Flow --> DB[(快照 方案 草稿 版本)]
    Flow --> AI[现有结构化 AI 逐章生成]
    Flow --> Spec[定版 DocumentSpec 与证据索引]
    Spec --> Job[现有 Generation Job]
    Job --> Files[Word 与工件下载]
```

## 2. 用户操作与状态流转

| 报告状态 | 服务端动作 | 工作台交互 |
| --- | --- | --- |
| `ANALYZING` 解析数据 | 校验来源权限，读取指定版本的评估结果，固化事实快照。检查指标口径、单位、时间范围和材料覆盖情况。 | 选定一个主评估结果，可加历史结果。填写补充要求后点击「开始智能生成」。 |
| `PLAN_REVIEW` 确认方案 | 根据已发布模板与事实分类生成目录、章节写作要求和材料映射。返回缺项、可比范围及推荐理由。 | 「打开报告方案」后调整章节、补充材料并重新校验。选择「采用方案并开始生成」时锁定当前方案修订号。 |
| `GENERATING` 生成章节 | 按冻结后的大纲逐章调用模型，每章校验并提交结果。根据已完成章节数发布进度。遇到缺项或执行失败时保留已生成章节。 | 正文逐章可预览。材料不足时定位到受影响的章节。可恢复的执行失败提供重试入口。 |
| `NEEDS_INPUT` 待补充 | 保存 `sectionId`、待补问题和缺失来源。补充后产生新事实快照及方案修订，由用户重新确认。输入摘要相同的已完成章节可复用。 | 查看问题，补充文字或重新选择评估结果，然后继续生成。 |
| `FAILED` 执行失败 | 保存失败步骤和错误码，并标记是否可重试。重试后回到该步骤所属阶段。 | 查看失败原因。可重试时从失败的步骤继续。 |
| `DRAFT_REVIEW` 审阅草稿 | 组装全文，校验目录、业务数值、证据和图表来源。按草稿修订号提交章节编辑。 | 预览全文、按章编辑，从引用编号打开证据。「完成本次报告」确认当前修订。 |
| `FINALIZED` 已定版 | 一次事务写入不可变报告版本，包含所用事实、方案、`DocumentSpec` 和证据索引。 | 查看历史版本、导出指定版本。继续修订时从该版创建新草稿。 |

报告状态与导出状态各自持久化。一次 Word 导出失败时，用户可以直接重试该版本的导出。首期「完成本次报告」由报告作者操作。若业务要求独立审批，在定版前增加审批动作并绑定具体草稿修订号。

## 3. 事实快照、报告方案与证据

### 评估数据契约

建议上游提供可选评估结果清单，以及按 `resultId + resultVersion` 读取详情的接口。选择项同时携带 `exerciseId` 和 `sessionId`，服务端向上游核验归属。读取结果至少包含评估对象、时间范围、完成状态、指标值、单位、计算口径版本及来源定位。若上游只有当前结果，适配器保存本次读取的内容、时间与摘要，报告绑定该快照。

工作流将详情归一化为报告事实，给每项分配稳定的 `factId`。例如，同一指标的统计范围、单位和口径完全一致时才计算变化。缺失或口径不一致时，方案给出明确原因，正文可分别呈现两个结果及其口径。指标补算由既有评估服务返回带口径的结果，首期接口以读取已计算结果为基线。

```json
{
  "factId": "metric-availability-r1",
  "metricCode": "systemAvailability",
  "value": 98.2,
  "unit": "%",
  "definitionVersion": "v2",
  "source": { "resultId": "result-102", "version": "r1", "location": "指标结果/可用率" }
}
```

### 方案与写作

- **模板。** 复用现有章节模板的 `id`、`level`、`prompt`、`dataRefs`、`allowedBlocks`。在业务层配置必需的材料类型、版式和指标表图规则。首期使用受审查的内置模板。多模板上线后，按报告用途和材料覆盖排序并展示推荐依据。
- **方案。** `planRevision` 保存模板 ID 与版本、展开后的稳定 `sectionId`、章节顺序、事实引用范围、材料缺口及 `snapshotId`。必需材料齐备才允许采用方案。文字补充记录作者和来源，材料内容纳入新快照。文件解析接入后用同一套覆盖校验。
- **生成。** 后端把单章的事实投影到 `dataRefs` 下，沿用现有结构化 JSON 响应及单章校正重试。首期模型负责描述正文和列表。正式指标表和图由后端直接用快照中的数值组装成 `TableBlockSpec` 和 `ChartBlockSpec`。正文中的量化结论使用报告服务提供的指标引用，由服务端填入数值与单位。
- **追溯。** 保存 `sectionId + blockId → factId[] → 来源位置`。模型返回的 JSON Pointer 先通过已有的范围校验，再解析到对应 `factId`。报告关键判断带证据标记和原生 Word 脚注，证据附录汇总结果版本及来源位置。人工编辑受影响的块时重新确认其证据绑定。引用有效性由程序校验，结论是否得到材料支持由用户审阅。 [现有章节模板字段](structured-report-ai.md) · [现有事实引用校验](../agent-app/src/main/java/cn/bugstack/application/ai/report/StructuredReportAiApplication.java#L404)

## 4. 持久化、并发与恢复

| 存储 | 关键字段 |
| --- | --- |
| `assessment_report` | `tenant_id`、`report_id`、`owner_id`、业务状态、当前 `snapshot_id`、`plan_revision`、`draft_revision`、`draft_payload` 和 `row_version`。草稿 JSON 保存正文块、证据绑定和审阅状态。 |
| `assessment_report_snapshot` | `snapshot_id`、原选项、来源版本清单、规范化事实 JSON、内容摘要。新增一条记录表示数据范围或材料变化。 |
| `assessment_report_plan` | `report_id + plan_revision`、模板版本、快照、展开后的目录、材料覆盖、确认人和时间。 |
| `assessment_report_step` | 报告、方案修订、步骤类型、章节 ID、输入摘要、状态、尝试次数与租约。保存章节块、证据关系和待补问题。 |
| `assessment_report_version` | `report_id + version`、定版者、时间、`planRevision`、`snapshotId`、冻结的 `documentSpec`、证据索引与摘要。 |
| `assessment_report_export` | 报告版本、格式、请求主体、导出状态、`generation_job_id` 和工件 URI。 |
| `assessment_report_command` | 租户、主体、操作和幂等键组成唯一键。保存规范化请求摘要与返回的资源标识。 |

使用 PostgreSQL 保存工作流状态和 JSON 明细。创建报告、采用方案和定版使用 `Idempotency-Key`，业务变更与幂等记录在同一事务提交。更新方案或草稿时提交 `expectedRevision`，落库使用乐观并发校验。相同幂等键与相同请求返回原资源，请求内容不同或修订号过期返回 `409`。租户与主体来自现有认证上下文，读取报告、证据和工件时按资源校验权限。保留期内的正式版本及其引用快照一并保留，便于回查和重新导出。

解析、写作和核验步骤写入持久化队列，由有界 Worker 领取。章节身份由报告、方案修订和章节 ID 确定。输入摘要包含章节配置和所引用事实的内容，也包含明确依赖的上游章节结果。领取时锁定任务，执行模型时释放事务，提交时核对租约令牌和当前方案修订。重启后恢复过期租约，复用输入相同的已提交章节。只有依赖变更的章节与汇总需要重新生成。 [现有 PostgreSQL 任务租约实现](../service-app/src/main/java/cn/bugstack/application/generation/PostgresGenerationJobRepository.java)

定版时校验 `DocumentSpec`、证据映射和当前草稿修订，并冻结全文。导出时先保存导出请求，再使用从导出记录 ID 派生的稳定幂等键提交 `DOCUMENT_SPEC` 任务。提交成功后写回 `jobId`。中断恢复时以原请求主体和幂等键重放，可取得同一任务。失败重试或工件过期后再次导出时，新建导出尝试。草稿预览直接读取结构化章节块，Word 来自对应定版版本的 `DocumentSpec`。 [现有异步导出契约](../README.md#统一-generation-job-rest-api)

## 5. 首期 API

选数页通过 `GET /v1/assessment-report-sources` 按演训、场次和游标查询当前用户可用的评估结果。下表路径以 `/v1/assessment-reports` 为前缀。需要异步处理的写操作返回 `202`，并带回报告或导出请求的位置。查询接口返回错误码、阶段和用户可以采取的操作。

| 接口 | 请求与响应 |
| --- | --- |
| `POST /` | 传 `primaryResult`、`comparisonResults`、`intent`。返回 `reportId` 与 `ANALYZING`。 |
| `GET /` | 按当前主体、状态和游标查询，供历史对话使用。 |
| `GET /{id}` | 返回状态、当前修订号、章节进度、问题、可用操作与版本摘要。生成中前端按 2 秒起步轮询，离开页面停止。 |
| `PATCH /{id}/sources` | 在方案确认或待补充阶段修改数据范围。重新读取事实并生成新方案修订。 |
| `GET/PATCH /{id}/plan` | 读取或修订模板、目录和材料绑定。写操作携带 `expectedRevision`。 |
| `POST /{id}/materials` | 提交文字材料，返回新的材料引用与受影响章节。重新校验后更新方案修订。 |
| `POST /{id}/plan/confirm` | 采用指定 `planRevision`，校验材料并提交章节生成。 |
| `POST /{id}/retry` | 重试报告中失败的可恢复执行步骤。材料缺失时走补充材料流程。 |
| `GET /{id}/draft` · `PATCH /{id}/draft/sections/{sectionId}` | 读取结构化草稿与证据索引，或修订一章的正文和证据绑定。 |
| `POST /{id}/finalize` | 按指定 `draftRevision` 定版，返回正式 `version`。 |
| `GET /{id}/versions/{version}` | 读取定版快照及证据索引。 |
| `POST /{id}/revisions` | 从指定正式版本创建新草稿。存在进行中的草稿时返回冲突。 |
| `POST /{id}/versions/{version}/exports` · `GET /{id}/versions/{version}/exports/{exportId}` | 提交指定格式的导出，查询状态并取得现有受控工件下载地址。首期开放 `DOCX`。 |

## 6. 正式 Word 版式与验收

评估报告可选择 `ASSESSMENT_WORD` 或 `WORD_NATIVE`。Java 导出从对应的 Word 样板创建文档，按用户选择的样式生成标题、正文、表格和题注。样式目录可由门户读取，报告方案及定版请求应保存 `layout.styleProfile` 和 `layout.wordStyles`。[Word 样式定义、字段和样板](word-report-styles.md)

评估样板采用「形式标准配置 → 文档格式配置」中 SRS 的已启用规则，报告也可按成果类别选择其他五套配置。验收覆盖逐级标题、正文缩进和倍数行距、三级目录、页码域、独立表头和表内文字样式。证据来源和图表单位由业务装配层提供。门户中的样式选择和业务证据自动绑定属于工作流接入项。

## 7. 开发顺序与验收

| 顺序 | 开发任务 | 可验收结果 |
| --- | --- | --- |
| 1. 打通生成内核 | 用固定模板和版本化样例实现逐章生成、证据保存、确定性组装和 Word 导出。 | `.docx` 按第 6 节完成格式回读与渲染验证，导出中的指标与样例快照一致。 |
| 2. 接入任务与页面 | 引入 PostgreSQL 状态流转、任务恢复、版本化审阅及导出复用，替换工作台的模拟阶段。 | 从选数走到下载。材料不足能补充后继续。刷新页面或重启服务后已完成章节仍可查看。重复确认不产生重复版本，并发编辑能发现版本冲突。 |
| 3. 联调真实评估数据 | 接通评估结果清单和按版本读取接口，核验门户登录与租户边界。 | 真实测试结果可追溯到来源版本。口径不同的样本只分别展示数据。无权用户无法读取报告、来源或下载工件。 |
| 4. 扩充原型能力 | 依次接入本地材料解析、逐章自然语言修订、PDF 导出和多模板后台。模板后台沿用草稿、审核、发布和样例渲染的治理模式。 | 自然语言修订先形成待确认稿。历史报告能按绑定版本查看。发布新版模板后，新任务可选择该版本。 |

首期回归重点是上游超时、模型返回越界 `factRefs`、章节中断恢复、双击确认、草稿并发编辑、跨租户读取和导出提交中断。 [现有逐章测试](../agent-app/src/test/java/cn/bugstack/application/ai/report/StructuredReportAiApplicationTest.java) · [现有任务测试](../service-app/src/test/java/cn/bugstack/application/generation/GenerationJobApplicationTest.java)
