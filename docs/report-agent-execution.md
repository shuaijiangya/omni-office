# 报告智能体执行流程与源码

工作台入口为 `/report-agent/`。在 IDE 中跟读一次完整执行，可以从 [ImportedReportPlanTest 的第一个用例][example] 开始。它导入一份有重复标题和表格的 Word 内容模板，选择两份材料，将其中一章限定为《明细.txt》，生成草稿，人工改一个单元格，然后打开导出的 DOCX 校对这一行。

## 从上传到定稿

下表中的接口省略前缀 `/v1/report-agent`，`R` 表示 `/reports/{id}`。创建以后的报告写请求都携带上一次响应的 `revision`。

| 操作 | HTTP 请求 | 负责执行的代码与结果 |
| --- | --- | --- |
| 上传或选材料 | `POST /materials?filename=…`，或 `GET /materials` | [McpHttpServer.agentApi][http] 接收文件原始字节。[AgentReports.upload][upload] 调用 [AgentMaterials.parse][parse]，保存原件、内容块和摘要。创建方案时使用响应里的材料 `id`。从外部资料库导入时走 `POST /document-library/import`。 |
| 新建报告方案 | `POST /reports` | [创建表单][create-ui] 提交 `materialIds`、`prompt` 和所选模板。[AgentReports.create][create] 创建 `status=plan`、`revision=1` 的记录。导入内容模板用 `contentTemplateId`，内置预设用 `contentTemplate`，Word 样式模板用 `templateId`。 |
| 按章选材、调要求、看样式 | `PUT R` | [模板与章节设置][template-ui] 用章节 `id` 保存 `sections`，可区分同名章节。[ReviewTemplate][outline] 从导入模板提取标题层级和表格位置。章节优先用自己的选材，其次继承最近上级，最后使用报告选材。[样式面板][style-ui] 另行读取所选样式配置和字号等字典。 |
| 开始逐章生成 | `POST R/generation/start`，循环 `POST R/generation/next` | [生成按钮][generate-ui] 先保存待提交的改动。[AgentReports.advance][advance] 校验章节材料并创建进度记录。[startChapterLoop][loop] 驱动下一批，[ReviewDraft.compose][compose] 按选材和写作要求分组，校验结果后按章节顺序组装正文、题注、表格及模板指定的图。全部完成时返回 `status=draft` 和 `blocks`。 |
| 人工修订草稿 | `PUT R` | [savePending][save-ui] 仅提交变动字段。改正文或单元格时，`blocks` 字段携带编辑后的完整数组；[AgentReports.save][save] 校验后保存。若改动的是生成要求、选材或章节，已有草稿会标记 `needsGeneration`。 |
| 用指令修订 | `POST R/instructions`，再发 `POST R/instructions/apply` 或 `…/discard` | [ReportInstruction.propose][instruction] 依据 `target=plan/document` 和可选章节 `scope` 提议变更。有改动的建议保存在 `pendingInstruction`，用户采用后才应用。单纯的问答直接记入对话。 |
| 确认定稿 | `POST R/confirm` | [AgentReports.confirm][confirm] 检查待处理指令、生成进度和草稿有效性。[WordDocuments.export][word] 读取所选样式模板，写入正文和表格，更新字段与页布局，生成 DOCX。随后保存版本号、文件名和 SHA-256，状态变为 `confirmed`。 |
| 下载或查看历史版本 | `POST R/export`，或 `GET R/versions/{revision}/document.docx` | [AgentReports.export][export] 读取定稿文件、核验摘要并返回字节。历史版本用定稿时的修订号；同路径的 `document.pdf` 从该版 Word 转为 PDF。草稿分页预览另用 `GET R/preview.pdf`。 |

## 哪些步骤使用模型

| 入口 | 输入和输出 | 模型任务 |
| --- | --- | --- |
| 模板逐章起草 | 本章实际选中的材料、章节要求和报告提示词 → 含章节 ID、正文和所需表格行的 JSON。[章节起草][compose] | `report_chapter_edit` |
| 普通报告按提示词摘编 | 既有材料块摘要与章节清单 → 各章采用的材料块编号。服务端按编号取回原块。普通报告选择 `source` 时直接沿用材料块。[材料摘编][editorial] | `report_agent_edit` |
| 方案策划与指令修订 | 提示词、当前方案或正文、选中范围 → 答复或可审阅的变更。创建内置模板方案时，页面会启用 `planFromPrompt`；导入模板走已识别的章节。[创建入口][create-ui]、[指令处理][instruction] | `report_edit_instruction` |

模板中的 `fixture` 章节由 [ReviewFixture][fixture] 提供标记过的样件，当前 `chart` 槽也由该类绘图。逐章执行每次 `next` 最多提交两批，每批最多五章。已成功保存的批次可在重新打开报告后继续；关闭页面会停止后续请求。增量重生成时，符合复用条件的章节保留原内容块，包括人工修改。[批次与复用判断][compose]

选择“读者服务演练”预设时，还会在起草前检查章节对应的材料。若某章仍有缺项，服务返回该章标题和缺项说明。补录材料走 `POST R/evidence`，重算覆盖情况后再开始生成。[演练缺项检查][coverage]

## 对接时要保留的两个值

- **报告的当前修订号 `revision`**。每次保存、推进、采用建议、确认都使用上一响应的值。收到 HTTP 409 时重新 `GET R` 并核对差异，避免覆盖另一位用户刚保存的改动。进度保存在报告记录里，使用 `generation.state`、`done`、`total` 展示；最后一次 `next` 移除 `generation`。[路由分发][routes]、[推进逻辑][advance]
- **定稿的修订号 `confirmedRevision`**。它定位一份具体 Word。业务记录通过 `WordWorkspaceStore` 保存，默认数据库是租户目录下的 `word-workspace.sqlite`。上传原件保存在 `report-agent/materials/`，定稿保存在 `report-agent/exports/{reportId}/`。再次编辑后仍能使用历史版本接口读取原定稿。[服务装配][wiring]、[存储配置][storage]、[定稿与读取][confirm]

## 单独运行完整示例

在项目根目录执行以下命令。用例使用临时工作区和固定模型回包，实际执行内容模板识别、SQLite 读写、章节生成、人工修改、Word 排版和下载字节回读。导出断言逐行检查 Word 表格，要求恰有一行的状态为“人工复核通过”，同一行的资料名称仍是“明细.txt”。[可运行的 Java 用例][example]

```sh
JAVA_HOME=/Library/Java/JavaVirtualMachines/jdk-11.0.17.jdk/Contents/Home \
  /Users/luojiang/maven/apache-maven-3.6.3/bin/mvn \
  -Dmaven.repo.local=/Users/luojiang/maven/repository \
  -pl agent-app -am -Dsurefire.failIfNoSpecifiedTests=false '-Dtest=ImportedReportPlanTest#bindsRecognizedHeadingsAndKeepsDecisionsAcrossReloadAndTemplateChanges' test
```

[example]: ../agent-app/src/test/java/cn/bugstack/application/reportagent/ImportedReportPlanTest.java#L33
[http]: ../service-app/src/main/java/cn/bugstack/application/external/http/McpHttpServer.java
[wiring]: ../service-app/src/main/java/cn/bugstack/application/external/ExternalDocumentToolApplication.java#L168
[storage]: ../agent-app/src/main/java/cn/bugstack/application/template/WordWorkspaceStores.java#L28
[routes]: ../agent-app/src/main/java/cn/bugstack/application/reportagent/AgentRoutes.java
[parse]: ../agent-app/src/main/java/cn/bugstack/application/reportagent/AgentMaterials.java#L19
[upload]: ../agent-app/src/main/java/cn/bugstack/application/reportagent/AgentReports.java#L137
[create]: ../agent-app/src/main/java/cn/bugstack/application/reportagent/AgentReports.java#L428
[save]: ../agent-app/src/main/java/cn/bugstack/application/reportagent/AgentReports.java#L561
[advance]: ../agent-app/src/main/java/cn/bugstack/application/reportagent/AgentReports.java#L681
[confirm]: ../agent-app/src/main/java/cn/bugstack/application/reportagent/AgentReports.java#L782
[export]: ../agent-app/src/main/java/cn/bugstack/application/reportagent/AgentReports.java#L813
[outline]: ../agent-app/src/main/java/cn/bugstack/application/reportagent/ReviewTemplate.java#L34
[compose]: ../agent-app/src/main/java/cn/bugstack/application/reportagent/ReviewDraft.java#L34
[instruction]: ../agent-app/src/main/java/cn/bugstack/application/reportagent/ReportInstruction.java#L28
[editorial]: ../agent-app/src/main/java/cn/bugstack/application/reportagent/AgentEditorial.java#L23
[fixture]: ../agent-app/src/main/java/cn/bugstack/application/reportagent/ReviewFixture.java
[coverage]: ../agent-app/src/main/java/cn/bugstack/application/reportagent/ReaderExercise.java#L196
[word]: ../src/main/java/cn/bugstack/application/word/WordDocuments.java
[create-ui]: ../service-app/src/main/resources/report-agent/app.js#L389
[save-ui]: ../service-app/src/main/resources/report-agent/app.js#L312
[generate-ui]: ../service-app/src/main/resources/report-agent/app.js#L569
[template-ui]: ../service-app/src/main/resources/report-agent/template-plan.js#L191
[style-ui]: ../service-app/src/main/resources/report-agent/template-plan.js#L73
[loop]: ../service-app/src/main/resources/report-agent/workflow.js#L268
