package cn.bugstack.application.diagram;

import cn.bugstack.application.artifact.DiagramArtifactReference;
import cn.bugstack.application.artifact.DiagramArtifactStore;
import cn.bugstack.office.diagram.api.VisioDiagramArtifact;
import cn.bugstack.office.diagram.api.VisioDiagramRenderer;
import cn.bugstack.office.diagram.model.DiagramDefinition;
import cn.bugstack.office.diagram.visio.VsdxDiagramRenderer;
import cn.bugstack.protocol.diagram.DiagramSpec;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** 默认图工件生成服务。 */
public final class DefaultDiagramGenerationService implements DiagramGenerationService {

    private final DiagramSpecValidator validator;
    private final DiagramSpecCompiler compiler;
    private final VisioDiagramRenderer renderer;
    private final DiagramArtifactStore artifactStore;

    /**
     * 使用内置 Visio 渲染器。
     * @param artifactStore 存储两份工件的实现
     * @throws IllegalArgumentException 存储实现为空
     */
    public DefaultDiagramGenerationService(DiagramArtifactStore artifactStore) {
        this(new DiagramSpecValidator(), new DiagramSpecCompiler(), new VsdxDiagramRenderer(), artifactStore);
    }

    /**
     * 指定校验、编译、渲染和存储实现。
     * @param validator 协议校验器
     * @param compiler 图结构编译器
     * @param renderer 同时生成 VSDX 和 PNG 的渲染器
     * @param artifactStore 工件存储
     * @throws IllegalArgumentException 任一依赖为空
     */
    public DefaultDiagramGenerationService(DiagramSpecValidator validator, DiagramSpecCompiler compiler,
                                           VisioDiagramRenderer renderer, DiagramArtifactStore artifactStore) {
        if (validator == null || compiler == null || renderer == null || artifactStore == null) {
            throw new IllegalArgumentException("diagram generation dependencies must not be null");
        }
        this.validator = validator;
        this.compiler = compiler;
        this.renderer = renderer;
        this.artifactStore = artifactStore;
    }

    @Override
    public DiagramArtifactReference generate(DiagramSpec spec) {
        if (spec == null) {
            throw new IllegalArgumentException("图描述不能为空");
        }
        validator.validate(spec).throwIfInvalid();
        DiagramDefinition definition = compiler.compile(spec);
        Path temporaryDirectory = null;
        try {
            temporaryDirectory = Files.createTempDirectory("omni-office-diagram-");
            VisioDiagramArtifact generated = renderer.render(definition, temporaryDirectory.resolve("diagram.vsdx"),
                    temporaryDirectory.resolve("preview.png"));
            // 验证两个输出后再写入存储，避免调用方拿到只有预览图的工件。
            if (generated == null || !hasData(generated.getVsdxPath()) || !hasData(generated.getPreviewPngPath())) {
                throw new IllegalStateException("Visio 渲染器未生成完整的 VSDX 和 PNG");
            }
            DiagramArtifactReference result = artifactStore.store(spec.getType(), generated.getVsdxPath(),
                    generated.getPreviewPngPath());
            if (result == null || result.getDiagramArtifactId() == null || result.getDiagramArtifactId().isBlank()
                    || result.getType() != spec.getType() || result.getVsdx() == null || result.getPreview() == null
                    || result.getVsdx().getSize() <= 0 || result.getPreview().getSize() <= 0) {
                throw new IllegalStateException("图工件存储未返回完整引用");
            }
            return result;
        } catch (IOException e) {
            throw new IllegalStateException("failed to generate diagram artifact", e);
        } finally {
            deleteIfExists(temporaryDirectory == null ? null : temporaryDirectory.resolve("diagram.vsdx"));
            deleteIfExists(temporaryDirectory == null ? null : temporaryDirectory.resolve("preview.png"));
            deleteIfExists(temporaryDirectory);
        }
    }

    private static boolean hasData(Path path) throws IOException {
        return path != null && Files.isRegularFile(path) && Files.size(path) > 0;
    }

    private void deleteIfExists(Path path) {
        if (path == null) {
            return;
        }
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // Temporary generation output is best-effort cleanup only.
        }
    }
}
