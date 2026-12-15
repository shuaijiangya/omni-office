# Word 报告智能体

打开[报告工作台](http://127.0.0.1:18149/)，选择内容模板、样式模板，输入要求。可以在「参考资料」上传或勾选已有材料。生成后从右侧对话修改，在「编辑范围」中可以限定一个章节。核对改动后确认生成版本。左侧章节目录用于跳转。

## 上传模板和按章节修订

从项目根目录启动带 AgentScope 的 Spring Boot 工作台。以下示例采用 JDK 21，工作区默认保存在 `.report-studio/workspace`。

```bash
# 先将 JAVA_HOME 指向 JDK 17 或更新的版本，并准备主工程的 Aspose 依赖。
scripts/run-report-studio.sh
```

自由撰写、语义定位和自然语言改写沿用[现有模型配置](../src/main/java/cn/bugstack/application/external/http/McpHttpServerMain.java)。启动前设置 `OMNI_OFFICE_OLLAMA_MODEL`，或设置 `OMNI_OFFICE_OPENAI_MODEL` 及对应的接口和密钥。模型会收到提示词、选定材料的节选和相关模板内容。使用外部模型前请核对材料的可发送范围。

| 操作 | 工作台行为 |
| --- | --- |
| 按模板生成 | 选择或上传含 Word 标题的 DOCX。逐章撰写，普通表保持原表头，分组表按样例行复用合并单元格与格式。章节按原顺序合并。 |
| 只修改指定章节 | 选择修改范围，也可以用提示词定位。可额外选择一个不重叠的只读参考章节。原文存入 V0.0，提案确认后才创建 V0.1。放弃提案不会改变原稿。 |
| 按附录 J 生成 | 仅供符合附录 J 结构的需求规格说明使用。继续走原有专用导出流程。 |

选择目标章节后，精确指令如 `追加一段“异常时保留原始记录。”`、`删除段落“旧版说明。”` 和 `将段落“旧版说明。”改为“新版说明。”` 可在本地完成。删除和替换需要该范围内的完整段落唯一匹配。无匹配或存在同名歧义时，系统保留原稿。

### 模板和成品校验

1. [内容与样式](../src/main/java/cn/bugstack/application/template/importer/NativeTemplateDraft.java) 从文档库取得章节、段落、样表和原生样式。应用库中的排版修订，冻结 DOCX 与 SHA-256。标题、封面、图片和嵌入对象保持原样。新段落继承当前节样式，缺少样段时使用原稿正文或默认样式。无样表的新表采用文档网格表或默认表样式。
2. [章节撰写](../src/main/java/cn/bugstack/application/reportagent/TemplateChapters.java) 将模型输出限制在文本和单元格，校验块类型、表头、行列与原行号。漏表、错列、空数据行和残留占位符会触发本章重试。复杂域、纵向合并和嵌套表按受保护内容处理，检查结果提示复核原文。
3. [逐项核对](../src/main/java/cn/bugstack/application/reportagent/TemplateCoverage.java) 在新稿生成后把提示词分句，要求模型逐项定位引文或列出缺项。程序验证引用是否能在指定段落或单元格逐字找到。超过 80 条或核对输入超过 6 万字符时提示分章复核。引文确实存在只说明可以追溯，业务判断仍需复核。
4. [成品检查](../src/main/java/cn/bugstack/application/reportagent/WordDeliveryCheck.java) 在保存新版本前回读 DOCX 正文顺序、段落和表格，检查原生样式与其他包部件，实际渲染 PDF，记录分页、跨页表格及嵌入对象。导出或回读失败不会覆盖旧版本。图表中的业务含义和视觉遮挡仍需通过分页预览检查。
5. 通过右侧「核对」定位引文和单元格。点击「带入修订」把缺项加入助手输入框，核实范围后手动发送。保存修订后可以对照初稿的引文位置和原文，查看哪些证据已经变化。此操作不会重新运行模型评审。

### 用接口创建模板稿

调用 `POST /v1/word-content-templates/import?fileName=...` 上传 DOCX，或从 `GET /v1/word-content-templates` 选取 `templateId`。调用 `GET /v1/report-agent/authoring/templates/{templateId}/outline` 获取标题和稳定的章节 ID。用 `POST /v1/report-agent/authoring` 创建对话。每次新操作分配新的 `clientTurnId`，重试同一个请求时使用相同值。

可先用相同的输入请求 `POST /v1/report-agent/authoring/preflight`，省略 `clientTurnId`，明确指定 `templateMode` 为 `generate` 或 `edit`。这个[本地检查](../src/main/java/cn/bugstack/application/reportagent/ReportPreflight.java)复用创建流程的模板识别、样式解析、章节范围和资料摘录规则。返回的 `ready` 表示输入符合提交条件，模型配置需要单独检查。提交时带回 `templateRevision`，搭配样式模板时同时带回 `styleTemplateRevision`，包括数值为 0 的版本。遇到 HTTP 409 时应重新获取模板并核对输入。

```json
{
  "documentType": "design",
  "templateMode": "generate",
  "templateId": "<文档库模板 ID>",
  "prompt": "说明材料上传、校验和回执查询的设计，按样表填写类、方法及输入输出。",
  "clientTurnId": "draft-example-001"
}
```

改为 `"templateMode":"edit"` 即可从已有正文开始修订。可传 `targetId` 和 `referenceId`，分别限定写入范围和补充只读上下文。轮询 `GET /v1/report-agent/authoring/{id}`。状态为 `pending` 时检查 `pending.changes`，再向该地址下的 `/actions` 提交 `action`（`apply` 或 `discard`）、`proposalId`、`expectedRevision` 和新的 `clientTurnId`。通过 `/versions/{version}/document.docx` 下载对应版本。

### 单章重新生成与导出核对

对已有模板报告向 `POST /v1/report-agent/authoring/{id}/actions` 提交以下结构。请用当前稿的 `revision` 和标题块的实际 ID 替换示例值。

```json
{
  "action": "regenerate",
  "clientTurnId": "regenerate-001",
  "expectedRevision": 5,
  "targetId": "sec-s0-b5",
  "referenceId": "sec-s0-b1",
  "tableOnly": true,
  "prompt": "按现有接口表重新填写输入、输出与异常处理。"
}
```

`targetId` 必填，覆盖当前章及子章。可省略 `referenceId` 和 `prompt`。只读参考与目标范围不得重叠。可选的 `tableOnly` 仅适用于含可编辑表格的末级章，会移除该章可编辑的段落。程序按冻结样表填表、比对范围并生成提案，等待 `apply` 或 `discard`。无变化时直接回到 `ready`。提交过程中可取消，失败后可以重试。

已保存版本使用 `/versions/{version}`，手工编辑后的工作稿使用 `/working/{revision}`。在相同路径下分别获取 `quality`、`sources`、`preview.pdf` 和 `document.docx`。修订号过期返回 HTTP 409，应重新获取当前稿再核对。清单的 `ready` 表示可下载，`review` 提示复核，`blocked` 时不提供该稿的下载操作。需求比对沿用初稿引文，以已关联的位置变化提示人工复核。

溯源结果包含 `sources` 和 `links`。关联按 `id` 指向报告块，`row` 和 `column` 从 0 开始。用 `source` 对应资料的 `ref`，按 UTF-16 偏移截取 `excerpt.slice(start, end)` 得到 `quote`。原件页码及原始行号从 1 开始。模型只选择候选编号，程序取回原句并检查关键字、代码和数字。历史稿无精确位置时可查摘录及相同文字。模型建议仍需结合语境核实。

## 工程与运行

从[根工程](../pom.xml)使用 JDK 17 以上版本构建，推荐 JDK 21。四个模块随 Maven 一起导入。

| 模块 | 职责 |
| --- | --- |
| [report-studio](../report-studio) | Spring Boot 启动入口、工作台页面、模型配置和 HTTP 接口 |
| [agentscope-report](../agentscope-report) | AgentScope 编排、Word 生成与修订、双模板批量生成 |
| [office-app](../office-app/pom.xml) | 复用根目录 [src](../src) 中的模板、文档处理、存储与导出能力 |
| [agent-framework](../agent-framework) | 智能体任务调度和执行记录 |

[工作台运行方式与模型设置](report-studio.md#运行)

## 如何跟读一次生成

1. [SrsAuthoring](../src/main/java/cn/bugstack/application/reportagent/SrsAuthoring.java) 创建对话，验证请求编号，冻结所选材料的文字和表格节选，登记异步任务。数据库使用既有 WordWorkspaceStore 接口。实际 Word 文件保存在服务端，每版附带 SHA-256。
2. [WordReportAgent](../src/main/java/cn/bugstack/application/reportagent/WordReportAgent.java) 注册工具。每步结束后，next 检查任务类型、已写章节、上一步校验结果和剩余任务。自动大纲与附录 J 每轮最多 25 步、6 分钟。原生模板按块数计算步数上限，最长 30 分钟。模型请求带剩余时间。取消是协作式的，旧请求可能稍后才结束，版本比较能阻止它覆盖新状态。
3. 需求规格说明在未指定通用模板模式时走已有 SrsEdits 或 SrsTemplateDraft。选择附录 J 模式时由 SrsTemplateWord 保留原生章节、样表和编号。设计说明、通用报告走 [WordDraft](../src/main/java/cn/bugstack/application/reportagent/WordDraft.java)，按大纲逐章生成，校验段落、表格行列数一致性和材料编号。结构错误反馈给模型重试一次。检查点只保存通过校验的章节。失败后点「重试本轮」继续，重新发新要求则重新起草。
4. 带材料的设计说明、通用报告会复核正文中的事实陈述。修正片段必须能唯一匹配，禁止改动表格、标题和材料索引。工作台还会把部分找不到原文的结论用语列入「内容核对」。这些提示不证明事实真伪，数字、来源和可行性仍需人工复核。
5. [WordIntent](../src/main/java/cn/bugstack/application/reportagent/WordIntent.java) 用当前目录和上次确认的位置定位编辑意图。明确选择的章节优先。范围限定时，编辑模型收到该节及下属内容块、用户指定的只读参考和材料节选，服务端验证原始块 ID 和修改后范围外的内容。新增附录 J 能力需求走专门工具，相关检验与追踪一并列入提案。只读查询或目标不明时保留工作稿。
6. 工作台显示实际工具名、执行用时、结果和拒绝原因。提案经确认后写入新版本。手工修改可单独存版。历史恢复也创建新版本。[AgentWord](../src/main/java/cn/bugstack/application/reportagent/AgentWord.java) 渲染内置样式、原生表格、目录域和分节页码。

## 接口

前缀为 `/v1/report-agent`。已有 `/reports` 方案编排入口继续使用[原有流程](report-agent-execution.md)。

| 接口 | 用法 |
| --- | --- |
| POST /materials?filename=文件名 | 请求体为原始文件。GET /materials 列出材料 |
| POST /authoring/preflight | 检查模板、章节和资料，不创建文档。返回 sections、requirements、sources、issues、ready 和模板修订号 |
| POST /authoring | clientTurnId、documentType、prompt。可选 materialIds、templateId、templateMode、targetId 和 referenceId |
| GET /authoring/{id} | status、revision、jobId、outline、completedChapters、activeSteps、turns、pending、blocks、versions、review、verification |
| POST /authoring/{id}/turns | clientTurnId、expectedRevision、prompt，可选 targetId 和 referenceId。已有旧对话发送 agentMode=true 启用新工作台提案策略 |
| POST /authoring/{id}/actions | 附带请求编号和修订号。regenerate 需要 targetId。apply 或 discard 需要 proposalId。cancel 可带 jobId。其他操作有 retry、manual、save、publish、audit、restore |
| GET /authoring/{id}/versions/{version}/sources | 查该版本所用摘录和关联引文。末段改为 quality 获取导出清单 |
| GET /authoring/{id}/working/{revision}/sources | 查当前修订稿的引文。末段可换成 quality、document.docx 或 preview.pdf |
| GET /authoring/{id}/versions/{version}/document.docx | 下载固定版本，末段改为 preview.pdf 获取对应分页预览 |

示例请求

```json
{
  "clientTurnId": "sample-design-001",
  "documentType": "design",
  "prompt": "为数据管理平台编写软件设计说明，覆盖用户管理、数据采集、指标管理。按总体设计、模块类设计、内部接口三章组织，后两章各用一张表。",
  "materialIds": []
}
```

新对话使用新的 clientTurnId。重发同一个请求可复用原编号。文档类型为 srs、design、report。省略类型的旧 API 调用沿用原有需求规格说明策略。设计说明与通用报告目前使用内置样式，首轮规划 2 至 8 个一级章，后续可增加子节。每份材料最多读取 6000 字的文字与表格，最多选 6 份，图片不做 OCR。选择材料后对应节选会提供给已配置的模型。

## 验收用例

| 用例 | 应看到的结果 |
| --- | --- |
| 模型漏表、未知材料、工具异常、服务重启 | 拒绝不合格章节，未完成前不发布版本。重试保留合格章节 |
| 口语化新增“数据管理”模块 | 在附录 J 的 3.2 下按顺序编号，绑定原样表并更新检验和追踪 |
| 指定范围后模型请求修改另一章 | 拒绝越界操作，保留原工作稿 |
| 正文使用无依据的结论 | 触发材料复核，部分结论用语可从内容核对定位到段落 |
| 末段接近页底 | 最后正文之后不会多写一个空段落，表格结尾保留必要段落 |

[模板生成与局部修改测试](../src/test/java/cn/bugstack/application/reportagent/TemplateAuthoringTest.java) · [AgentScope 端到端测试](../agentscope-report/src/test/java/cn/bugstack/agentscope/AuthoringRuntimeTest.java) · [框架单测](../agent-framework/src/test/java/cn/bugstack/agent/AgentEngineTest.java) · [生成与导出测试](../src/test/java/cn/bugstack/application/reportagent/WordReportAgentTest.java) · [附录 J 章节测试](../src/test/java/cn/bugstack/application/reportagent/SrsChapterTest.java) · [版本与并发测试](../src/test/java/cn/bugstack/application/reportagent/SrsAuthoringTest.java)
