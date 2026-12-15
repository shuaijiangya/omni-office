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

/** The caller fixes all file permissions and paths. A message selects only the evidence reader. */
public final class ReportAgent extends AgentBase {
    private final Path template;
    private final Path style;
    private final Path output;
    private final List<Path> sources;

    public ReportAgent(Path template, Path style, Path output, List<Path> sources) {
        super("OmniOfficeReport");
        this.template = template;
        this.style = style;
        this.output = output.toAbsolutePath().normalize();
        this.sources = List.copyOf(sources);
    }

    @Override
    protected Mono<Msg> doCall(List<Msg> messages) {
        if (messages.size() != 1) return Mono.error(new IllegalArgumentException("请选择一种材料来源"));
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
        return toolkit.getTool(name).callAsync(param).map(result -> {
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

    public static void main(String[] args) {
        if (args.length < 5) throw new IllegalArgumentException(
                "用法: 内容模板.json 样式模板.json 新输出目录 (--json 数据.json | --surefire 测试结果目录...)");
        ReportAgent agent = new ReportAgent(Path.of(args[0]), Path.of(args[1]), Path.of(args[2]),
                Arrays.stream(args, 4, args.length).map(Path::of).toList());
        Msg reply = agent.call(args[3]).block();
        System.out.println(reply.getTextContent());
    }
}
