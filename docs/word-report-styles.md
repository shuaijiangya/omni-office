# 文档格式规范

本项目按成果类别选择 Word 样式。规范取自 2026 年 11 月 25 日工程化文档审核平台项目 **cs0901** 的「标准管理 → 形式标准配置 → 文档格式配置」。每一项保留配置值、启用开关和错误级别。导出使用所选类别的启用值，禁用项沿用所选 Word 样板。查看 [六类完整规则 JSON](../src/main/resources/word-styles/1.0/form-format.json)。

## 成果类别

| 选择值 | 成果名称 | 启用 / 可见基础规则 | 一级标题 | 正文行距 |
| --- | --- | --- | --- | --- |
| SRS | 软件需求规格说明 | 76 / 110 | 黑体小四，常规，左对齐 | 1.5 倍 |
| SDD | 软件设计说明 | 110 / 110 | 黑体三号，加粗，两端对齐 | 1.5 倍 |
| STD | 软件测试说明 | 110 / 110 | 黑体三号，加粗，居中 | 20 倍 |
| STR | 软件测试报告 | 110 / 110 | 黑体三号，加粗，居中 | 20 倍 |
| SUM | 软件用户手册 | 110 / 110 | 黑体三号，加粗，居中 | 10 倍 |
| SDSR | 软件研制总结报告 | 110 / 110 | 黑体三号，加粗，居中 | 20 倍 |

页面默认选中 SRS。项目将既有评估报告入口 `ASSESSMENT_WORD` 映射到这一类别。六类均有四级标题和三级目录。STD、STR、SUM、SDSR 的正文行距汇总以“倍”显示，编辑框缺少模式，JSON 保留倍数，Word 按倍数输出。页面上的“全部”汇总启用规则。

## 可配置字段

| 页面分组 | 配置对象 | 可设置的内容 |
| --- | --- | --- |
| 目录 | 目录标题、目录正文、目录页码 | 标题字体、字号、加粗、颜色、对齐。条目中西文字体、字号、加粗、颜色、对齐、行距、段前和段后。目录层级、页码格式与对齐 |
| 标题 | 标题层级、逐级标题 | 各级独立设置中西文字体、字号、颜色、加粗、对齐、缩进、行距和段前段后 |
| 正文 | 正文段落 | 中西文字体、字号、加粗、颜色、对齐、缩进、行距和段前段后 |
| 表格 | 表头文字、表内容文字 | 两组各自配置与正文对应的十项属性 |
| 图 | 图片所在段落 | 图片对齐、以字符计的缩进 |
| 题注 | 表注、图注 | 两组各自配置与正文对应的十项属性 |
| 补充区域配置 | 页眉、页脚、封面、目录标题、目录条目、各级标题、正文、表头文字、表格内文字、表注、图注 | 整个区域或具名局部规则。可设置中西文字体、中文字号、文字颜色、加粗、斜体、对齐、行距、段前段后 |

五至十级标题由用户按需定义。在「文档格式配置 → 标题」中将「标题层级」调到所需级数，页面会展示直至该级的各级标题表单。每级可独立设置中文字体、西文字体、字号、字体颜色、加粗、对齐、缩进、行距、段前间距和段后间距。配置项验收以这些表单可编辑为准，各报告类别无需预填五至十级标题的样式值。

基础缩进有首行、悬挂和无，数量以字符计。基础行距有单倍、1.5 倍、多倍和固定值；多倍用倍数，固定值用磅。补充区域的行距有多倍、固定值和最小值。字号可选中文字号或页面列出的磅值。目录层级选 1 至 3，标题层级选 1 至 10。Word 原生标题大纲支持九层，当前六种配置均在此范围内。补充区域的 11 种对象均已核对，六类当前均无启用的补充规则或具名局部规则。

页边距、纸张、封面题名、图表编号、脚注等继续由报告请求和 Word 样板决定。目录页码的数字格式和对齐作用于目录节页脚的 PAGE 域。页面规则的错误级别为提示、警告、严重，导入比较沿用字段自己的级别。

## 一级标题的具体定义

SRS 的 `categories.SRS.rules.heading1` 如下。常规字重由 `bold.value = false` 表示，`enabled = true` 表示执行这条要求。段前和段后保存的数值均为 0，开关关闭时由样板决定实际间距。

```json
{
  "eastAsia": {"value": "黑体", "enabled": true, "severity": "严重"},
  "latin": {"value": "Times New Roman", "enabled": true, "severity": "提示"},
  "size": {"value": "小四", "enabled": true, "severity": "严重"},
  "color": {"value": "#000000", "enabled": true, "severity": "警告"},
  "bold": {"value": false, "enabled": true, "severity": "警告"},
  "alignment": {"value": "左对齐", "enabled": true, "severity": "警告"},
  "indent": {"value": {"mode": "无"}, "enabled": false, "severity": "提示"},
  "lineSpacing": {"value": {"mode": "1.5倍行距"}, "enabled": true, "severity": "警告"},
  "spaceBeforePt": {"value": 0, "enabled": false, "severity": "提示"},
  "spaceAfterPt": {"value": 0, "enabled": false, "severity": "提示"}
}
```

`options` 列出字体、字号、对齐、缩进、行距和错误级别。中文字号在写入 Word 时换算成磅，如小四为 12 磅、五号为 10.5 磅。固定行距用 `{"mode":"固定值","valuePt":20}`，悬挂缩进用 `{"mode":"悬挂缩进","chars":2}`。每个字段的独立开关同时控制排版和差异比较。

## 在导出中选择

导出请求指定 `"layout":{"styleProfile":"STR"}` 即可使用软件测试报告配置。结构化 AI 模板使用顶层 `styleProfile`。省略时沿用项目的 `DEFAULT`。若用户选择自己的 Word 样式，可在 `layout.wordStyles` 中指定用途，例如 `{"heading1":"Heading 1","tableHeader":"Normal","body":"Body Text"}`。显式传入的段落或表格样式、字符范围格式按原协议优先。

`GET /v1/document-specs/word-styles` 的 `formFormat` 返回本次规则快照，`profiles` 返回可用的 Word 段落、字符和表格样式。发布新快照后应用读取新值生成样板。在线配置页的后续修改需要重新同步到项目。

[评估报告 Word 样板](../src/main/resources/word-styles/1.0/assessment.docx) · [通用 Word 样板](../src/main/resources/word-styles/1.0/word.docx) · [完整导出请求](../src/main/resources/document-spec/1.0/example-word-styles.json)

## 保存和使用自定义格式模板

浏览器打开 `/word-style-templates` 会自动加载共享模板库。所有能访问此地址的人都可以导入 Word、编辑和保存共享模板，点击「刷新模板库」即可看到其他人新保存的模板。共享模板存放在 `OMNI_OFFICE_DATA_ROOT/tenants/public/word-style-templates/`。局域网部署可使用 `OMNI_OFFICE_HOST=0.0.0.0`，通过服务器的局域网地址访问。报告生成接口可以按共享模板 ID 生成报告。已有 API 客户端显式携带有效凭据时会访问对应租户的模板库。

| 操作 | 接口 |
| --- | --- |
| 获取所有内置格式及本租户保存的模板 | `GET /v1/word-style-templates` |
| 获取一份模板的规则和补充区域配置 | `GET /v1/word-style-templates/{id}` |
| 将名称、规则和补充区域另存为新的模板 | `POST /v1/word-style-templates` |
| 上传 Word 文件并保存为新模板 | `POST /v1/word-style-templates/import?name=<模板名>` |
| 更新已有自定义模板 | `PUT /v1/word-style-templates/{id}` |
| 删除导入或另存的模板 | `DELETE /v1/word-style-templates/{id}` |
| 按所选模板下载示例报告（DOCX） | `POST /v1/word-style-templates/{id}/export` |

选择模板后点击「导出 Word 报告」。每次导出会随机生成一组抽查数据，在正文和表格中使用相同的数值。页面上尚未保存的格式修改也会用于本次导出。接口传空请求体或 `{}` 时使用已保存的模板，传 `{"rules": …, "regions": …}` 时使用本次表单设置。

内置模板受保护。选择自定义模板后，点击「删除模板」并确认即可从库中移除。导入时生成的空白 Word 样板保留在磁盘，已有副本和已提交的生成任务可以继续使用。

服务将每份自定义模板原子写入 `OMNI_OFFICE_DATA_ROOT/tenants/<tenant>/word-style-templates/<id>.json`。文件中的 `name` 是用户填写的名称。报告请求的 `documentSpec.layout.styleTemplateId` 使用列表中的 ID。异步任务提交时保存模板内容，排队和重试使用同一份设置。Java 或结构化报告调用也可以传入 `formFormat` 快照，其中包含模板详情的 `rules` 和 `regions`，Java 文档版式选择 `WORD_NATIVE`。

补充区域可配置整区默认值。具名局部规则使用区域内的段落全文作为名称进行匹配，同一段落先应用区域默认值，再应用局部规则已启用的属性。十级标题保存为自定义 Word 段落样式 `Heading 10`，Word 原生大纲与自动多级编号支持前九级。

目录及补充区域的设置值更改后会自动勾选该项。区域字号从下拉框选择，例如五号对应 `sizePt: 10.5`。旧模板的非标准字号会保留为当前选项。启用目录格式且模板没有指定目录层级时，默认收录前三层标题。显式关闭目录层级会跳过目录。

## 上传 Word 到模板库

在「Word 样式模板」页点击「导入 Word」并选择一份 `.doc` 或 `.docx` 文件（最大 25 MiB）。导入完成后会打开以文件名命名的新模板。在「查看 Word 解析结果」里可以核对每个用途的来源，以及需要确认的标题或页面设置。修改名称、字体、字号或段落规则后点击「保存修改」，也可「另存为新模板」。

接口接收 Word 原始文件字节，DOC 使用 `application/msword`，DOCX 使用 `application/vnd.openxmlformats-officedocument.wordprocessingml.document`。用查询参数 `name` 指定模板名，成功返回 HTTP 201。新报告使用返回的 `id` 作为 `documentSpec.layout.styleTemplateId`。复制导入模板时，在创建请求的 `sourceTemplateId` 指定原模板 ID，同时传入当前名称、规则和区域配置。

服务在租户的模板目录保存去除正文的 Word 样板及可编辑 JSON。主题、自定义命名样式、表格条件样式以及表单无法精确表达的缩进等属性保存在原生样板中。表单按字号映射显示识别值，例如 22 磅显示为二号。同一用途出现多种格式时采用代表样式，推断结果和回退样式均可在页面查看。修改或另存时共用原生样板，每份模板独立保存规则。生成任务在提交时固定当时的规则和样板引用。

## 从已上传的源文档生成有保留期的样式工件

1. 通过 `POST /v1/source-documents` 上传 Word 原始字节，取响应中的 `sourceArtifactId`。支持 DOCX 和旧版 DOC，上限 25 MiB。
2. 用同一主体调用 `POST /v1/source-documents/{sourceArtifactId}/style-template`，无需请求体。可加查询参数 `?category=STR` 指定比较基线，省略时使用 SRS；响应的 `comparisonCategory` 记录实际类别。上传和解析都使用 `source-docx:upload` 权限，可在没有 AI 模型的环境运行。
3. 将响应中的整个 `layout` 放入新报告的 `documentSpec.layout`，通过现有文档导出或 `DOCUMENT_SPEC` 生成任务生成报告。调用方可以从 `availableStyles` 选择同类型样式并修改 `layout.wordStyles`。模板归上传主体所有，有效期见 `artifact.expiresAt`。通过 `GET /artifacts/{artifactId}` 可下载可独立保存的空白 Word 样板。

| 返回字段 | 含义 |
| --- | --- |
| `layout` | 可直接提交的版式，含样板工件 ID、21 项用途映射、纸张、方向及以磅计的页边距 |
| `templateStyles` | 按用途列出实际字体、字号、对齐、缩进、段距、行距、分页属性。表格保留原生命名表格样式和条件样式 |
| `availableStyles` | 样板中可选的段落、字符和表格样式名称 |
| `sectionLayouts` | 每个 Word 节的页面尺寸和页边距。`selected` 标识用于新报告的节 |
| `standardDifferences` | 可解析的段落与所选类别启用规则的差异，含用途、属性、应有值、实际值和页面错误级别。比较范围包括标题、正文、目录标题、图、表头、表内文字和题注 |
| `reviewIssues` | 推断的标题、同一用途的多种格式、分节页面差异及无法用当前导出协议表示的尺寸 |
| `artifact` | 仅含样式的空白 DOCX 工件、SHA-256 和有效期 |

例如，读取 `templateStyles.heading1.font.sizePt` 可获得一级标题字号。`paragraph.lineSpacing` 在固定或最小行距时给出磅值 `valuePt`，在多倍行距时给出倍数 `valueLines`。命名样式和实际段落格式不一致时，解析器把代表性段落的字体和段落属性保存为独立样式。Word 中的强调文字仍可在新报告的对应文字范围单独设置。

解析优先使用 Word 大纲级别。常见的“第一章”“一、”“（一）”或多级数字标题可按文本推断，标记为 `inferred`。同一用途优先采用明确识别且出现次数最多的格式，并在并列时取首次出现的格式。缺少使用样例的用途会记录命名样式或内置样板来源。导出协议使用整篇页面设置，源文件各节不一致时取第一处章节标题所在节，缺少章节标题时取第一节。新报告的正文、图表数据、页眉文字和页码规则由新报告提供。
