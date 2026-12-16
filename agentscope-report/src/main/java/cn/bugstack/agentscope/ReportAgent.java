package cn.bugstack.agentscope;

import io.agentscope.core.agent.AgentBase;
import io.agentscope.core.interruption.InterruptContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;

/** 批量报告 Agent。输入输出路径由宿主指定，消息仅选择资料读取方式。 */
public final class ReportAgent extends AgentBase {
    private final Path template;
    private final Path style;
    private final Path output;
    private final List<Path> sources;

    /**
     * 构造一次批处理，固定两种模板、输出位置和资料清单。
     * @param template 内容模板 JSON
     * @param style 样式模板 JSON
     * @param output 新的输出目录
     * @param sources 业务数据文件或 Surefire 结果目录
     * @throws IllegalArgumentException 缺少模板、输出位置或资料
     */
    public ReportAgent(Path template, Path style, Path output, List<Path> sources) {
        super("OmniOfficeReport");
        ReportTools.validateInputs(template, style, sources);
        if (output == null || output.toString().isBlank() || output.toAbsolutePath().normalize().getParent() == null) {
            throw new IllegalArgumentException("请指定新输出目录");
        }
        this.template = template;
        this.style = style;
        this.output = output.toAbsolutePath().normalize();
        this.sources = List.copyOf(sources);
    }

    @Override
    protected Mono<Msg> doCall(List<Msg> messages) {
        if (messages == null || messages.size() != 1 || messages.get(0) == null
                || messages.get(0).getTextContent() == null) return Mono.error(new IllegalArgumentException("请选择一种材料来源"));
        String reader = switch (messages.get(0).getTextContent()) {
            case "--json" -> "read_business_data";
            case "--surefire" -> "audit_test_results";
            default -> throw new IllegalArgumentException("材料来源应为 --json 或 --surefire");
        };
        var run = new ReportTools(template, style, sources);
        var toolkit = new Toolkit();
        toolkit.registerTool(run);
        return Flux.just(reader, "assemble_templates", "export_word", "verify_word")
                .concatMap(name -> invoke(toolkit, name))
                .collectList()
                .flatMap(trace -> Mono.fromCallable(() -> {
                    run.publish(output, trace);
                    return Msg.builder().name(getName()).role(MsgRole.ASSISTANT)
                            .textContent(output.resolve("report.docx").toString()).build();
                }));
    }

    private Mono<Map<String, String>> invoke(Toolkit toolkit, String name) {
        // No model-supplied arguments. AgentTool.callAsync avoids loading the model
        // argument validator (networknt 2.x, incompatible with the Office compiler).
        var call = ToolUseBlock.builder().name(name).id(name).input(Map.of()).build();
        var param = ToolCallParam.builder().toolUseBlock(call).input(call.getInput()).agent(this).build();
        var tool = toolkit.getTool(name);
        if (tool == null) return Mono.error(new IllegalStateException("未注册批处理工具 " + name));
        return tool.callAsync(param).switchIfEmpty(Mono.error(new IllegalStateException("工具没有返回结果")))
                .map(result -> {
            if (result.getOutput() == null) throw new IllegalStateException("工具没有返回输出");
            String detail = result.getOutput().stream().filter(TextBlock.class::isInstance)
                    .map(TextBlock.class::cast).map(TextBlock::getText).findFirst().orElse("");
            if (result.getState() != ToolResultState.SUCCESS) {
                throw new IllegalStateException(name + " 执行失败 " + detail);
            }
            return Map.of("tool", name, "result", detail);
        });
    }

    @Override
    protected Mono<Msg> handleInterrupt(InterruptContext context, Msg... messages) {
        return Mono.error(new CancellationException("已取消报告生成"));
    }

    /**
     * 运行双模板批量导出。
     * @param args 依次为内容模板、样式模板、输出目录、读取模式及资料路径
     * @throws IllegalArgumentException 命令行参数缺失或无效
     */
    public static void main(String[] args) {
        if (args == null || args.length < 5 || Arrays.stream(args).anyMatch(arg -> arg == null || arg.isBlank())) throw new IllegalArgumentException(
                "用法: 内容模板.json 样式模板.json 新输出目录 (--json 数据.json | --surefire 测试结果目录...)");
        ReportAgent agent = new ReportAgent(Path.of(args[0]), Path.of(args[1]), Path.of(args[2]),
                Arrays.stream(args, 4, args.length).map(Path::of).toList());
        Msg reply = agent.call(args[3]).block();
        System.out.println(reply.getTextContent());
    }
}
