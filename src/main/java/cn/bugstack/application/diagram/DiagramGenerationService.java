package cn.bugstack.application.diagram;

import cn.bugstack.application.artifact.DiagramArtifactReference;
import cn.bugstack.protocol.diagram.DiagramSpec;

/** 从 DiagramSpec 生成并持久化 VSDX/PNG 工件。 */
public interface DiagramGenerationService {

    /**
     * 校验节点和连线，生成同源的可编辑图与预览并交给工件存储。
     *
     * @param spec 具有版本、图类型、节点和连线的图描述
     * @return 包含工件标识、VSDX 与 PNG 元数据的持久引用
     * @throws IllegalArgumentException 描述为空或图结构不合法
     * @throws IllegalStateException 未生成完整文件或未得到有效的持久引用
     */
    DiagramArtifactReference generate(DiagramSpec spec);
}
