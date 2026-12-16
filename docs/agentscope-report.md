# 用 AgentScope 和 Omni Office 生成双模板报告

## 按提示词生成和修改 Word

使用 `scripts/run-report-studio.sh` 启动[报告工作台](report-studio.md)。参阅[模板选择、局部修改与成品核对](word-report-agent.md)。以下命令行流程适用于已有结构化输入的批量报告。

## 生成报告

在项目根目录运行。`agentscope-report` 默认参与构建，使用 AgentScope Java 2.0.4，要求 JDK 17 以上。继续沿用主工程的本地 Aspose 依赖。脚本只在本地读写文件，无需 API Key、模型服务或数据库。

```bash
export MVN_BIN="$HOME/maven/apache-maven-3.6.3/bin/mvn"
export MAVEN_REPO_LOCAL="$HOME/maven/repository"
export JAVA_HOME="$(/usr/libexec/java_home -v 21)"

scripts/run-agentscope-report.sh \
  agentscope-report/templates/regression.json \
  agentscope-report/templates/brief-style.json \
  "target/report-$(date +%Y%m%d-%H%M%S)" \
  --surefire agent-framework/target/surefire-reports target/surefire-reports \
    agent-app/target/surefire-reports service-app/target/surefire-reports \
    agentscope-report/target/surefire-reports report-studio/target/surefire-reports
```

脚本显示 Maven 实际使用的 JDK，执行 `-pl agentscope-report -am -DskipTests package dependency:build-classpath`，然后启动 [ReportAgent](../agentscope-report/src/main/java/cn/bugstack/agentscope/ReportAgent.java)。输入目录要来自同一次测试。生成过程不会重跑测试。建议在独立副本中先执行 `clean test`，避免混入旧 XML 或删除仍需保留的 target 文件。测试失败时仍能依据已经产生的结果报告问题。未生成 XML 的模块不会被自动发现，报告范围以选定目录为准。

### 换成业务数据

用 `--json` 和一个文件替换上面的 `--surefire` 及目录。以下例子可直接运行，数据仅用于演示。

```bash
mkdir -p target
cat > target/usage.json <<'JSON'
{"period":"示例月份","usage":27}
JSON
cat > target/usage-template.json <<'JSON'
{
  "schemaVersion":"1.0","templateId":"water.usage","version":"1.0.0","name":"用水记录",
  "dataSchema":{
    "$schema":"https://json-schema.org/draft/2020-12/schema",
    "type":"object","required":["period","usage"],
    "properties":{"period":{"type":"string","minLength":1},"usage":{"type":"integer","minimum":0}}
  },
  "documentTemplate":{
    "schemaVersion":"1.0","metadata":{"title":"用水记录"},"layout":{"bodyTitleEnabled":true},
    "sections":[{"title":"抄表记录","blocks":[{"type":"paragraph","text":"{{period}}用水 {{usage}} 吨。"}]}]
  }
}
JSON
scripts/run-agentscope-report.sh target/usage-template.json \
  agentscope-report/templates/brief-style.json "target/usage-$(date +%Y%m%d-%H%M%S)" --json target/usage.json
```

业务 JSON 由调用方提供。系统检查字段、类型和模板约束，并记录输入文件 SHA-256。来源真实性由提供者负责。回归模板 `omni.regression` 只接受 `--surefire`，拒绝将手填汇总当成测试记录。

## 调用和校验边界

[AgentBase 工作流](../agentscope-report/src/main/java/cn/bugstack/agentscope/ReportAgent.java) 每次调用建立独立的 Toolkit，顺序执行[四步工具调用](../agentscope-report/src/main/java/cn/bugstack/agentscope/ReportTools.java)。报告中的数字由程序计算，叙述由内容模板决定，整个流程不调用大模型。批量流程直接调用已注册的无参工具，文件路径由调用方提供。

1. `audit_test_results` 按[用例明细](../agentscope-report/src/main/java/cn/bugstack/agentscope/SurefireEvidence.java)复算每个套件的 tests、failures、errors 和 skipped。发现空目录、重复套件、未知或冲突的用例状态、汇总不符、DOCTYPE 时停止。全跳过时通过率显示为“不适用”。跳过原因按记录的消息归类。普通业务走 `read_business_data`。
2. `assemble_templates` 调用底座的 [TemplateDocumentAssembler.assembleStyled](../src/main/java/cn/bugstack/application/template/TemplateDocumentAssembler.java)。[内容模板](../agentscope-report/templates/regression.json) 使用 DocumentTemplateSpec、JSON Schema、占位符、条件和循环。[样式模板](../agentscope-report/templates/brief-style.json) 使用工作台的 rules 和 regions 快照，通过 WordFormatConfig 校验后绑定到 WORD_NATIVE 样板。正文不得另设字体颜色、样式名或局部样式以覆盖快照。样式文件缺失、规则无效或全部禁用时停止。原有 assemble 接口保持兼容。
3. `export_word` 调用 Omni Office 的 DefaultDynamicDocumentExporter，写入 Word 原生标题、正文和表格。样式文件中的中文字体适用于 macOS，其他环境可按可用字体调整 eastAsia。
4. `verify_word` 用 AgentWord 回读，依次匹配一级标题、一级章节直属的普通段落与无合并单元格的表格，并检查残留占位符。嵌套子节、合并表和图形仍需另行复核。工具全部成功后才发布新目录。已有目录不会被覆盖。

`manifest.json` 保存两份模板和三个输出文件的 SHA-256。修改报告或模板后可重新计算摘要比对。摘要可识别文件变化，不能证明来源身份。回归模式的 `evidence.json` 保留每个 XML 的摘要、套件、用例名和状态，不复制系统属性列表、控制台输出或完整堆栈。业务模式下 `facts.json` 保留输入内容，分享前应检查其中的敏感信息。

## 验证命令

```bash
"$MVN_BIN" -Dmaven.repo.local="$MAVEN_REPO_LOCAL" -version
"$MVN_BIN" -Dmaven.repo.local="$MAVEN_REPO_LOCAL" \
  -pl agentscope-report -am -Dtest=StyledTemplateTest,DocumentTemplateApplicationTest,ReportAgentTest \
  -Dsurefire.failIfNoSpecifiedTests=false test
```
