# 报告工作台

用户从文档记录新建一份具名报告。每份报告冻结创建时的原 Word 和样式，独立保存生成要求、资料、章策略、内容修改和样表方案。删除来源或打开其他项目不应影响已创建的报告。

| 用户动作 | 保存结果 | 验收 |
| --- | --- | --- |
| 保存草稿 | 版本号递增；检查写入时的草稿版本 | 两个窗口同时编辑时，较晚提交的过期修改收到 409 |
| 生成方案 | 向模型提供所选章的相关内容，保存待审正文和表格 | 默认沿用原文。手工可增加段落、删除方法、调整表格 |
| 预览并定版 | 冻结草稿、生成 Word，从同一文件排版 PDF，并保存检查结果 | 改提示词后可继续审阅旧版本，下载同版文件的 SHA-256 恒定 |
| 检查与交付 | 按章节显示修改、占位符和引用问题及其来源 | 已有引用缺失可带提示导出；新引入的严重问题可定位后修订 |

样表用例采用两个模块的三个类，方法数分别为 2、4、0。核对导出后的原生表数量、表题和书签、方法行、重复表头与固定区。论文和大型设计说明的本机排版页数应有明确的来源说明。

## 本次验收

- 使用服务已配置的模型生成测试报告。三个类分别生成了 2、4、0 条方法，第二个类的一处说明在定版前由用户界面或草稿接口编辑。重复下载版本 1 的文件哈希与版本索引相同，修改提示词后在 Chrome 定版的请求中没有模型生成调用。
- 用桌面《评估助手软件设计说明》的原件副本通过实际报告接口定版。修改版有 924 张顶层表和 1 张嵌套表，本机预览 362 页，预检有 4 条来自原件的警告。测试库独立于用户的文档库。
- 在独立报告中新加占位符，版本 1 可预览，下载返回 422 并能定位到所属章。填入资料后的版本 2 可以下载，版本 1 保留原检查结论。过期修订写入返回 409。

构建使用 Maven 3.6.3、JDK 11.0.17。先执行以下版本核对，再运行包含桌面原件的 51 项定向回归。

```sh
export JAVA_HOME=/Library/Java/JavaVirtualMachines/jdk-11.0.17.jdk/Contents/Home
/Users/luojiang/maven/apache-maven-3.6.3/bin/mvn -Dmaven.repo.local=/Users/luojiang/maven/repository -version
/Users/luojiang/maven/apache-maven-3.6.3/bin/mvn \
  -Dmaven.repo.local=/Users/luojiang/maven/repository \
  -Domni.fullTableSample="$HOME/Desktop/评估助手软件设计说明.docx" \
  -Domni.tableSample="$HOME/Desktop/评估助手软件设计说明.docx" \
  -Dtest=WordReportsTest,ReportTableExpansionTest,ReportPreflightTest,WordFormatLibraryHttpTest,WordContentPaginationTest,ServiceContractConsistencyTest test
/Users/luojiang/maven/apache-maven-3.6.3/bin/mvn -Dmaven.repo.local=/Users/luojiang/maven/repository test
```

定向回归全部通过。一次并行 Maven 构建期间运行定向测试曾遇到类文件缺失，改为独占构建目录后通过。全量测试中的既有 Ollama 实机用例需要 `target/adaptive-source-ollama/source.docx`，本机缺少该文件。
