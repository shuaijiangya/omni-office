package cn.bugstack.application.template;

import java.nio.file.Path;
import java.util.Map;

/** 第三方工作台存储适配器通过 Java ServiceLoader 注册，启动时按 OMNI_WORD_DB_TYPE 选择。 */
public interface WordWorkspaceStoreProvider {
    /** 返回适配器唯一的小写类型名。sqlite、postgres 和 postgresql 是内建类型。 */
    String type();

    /**
     * 创建仅服务于一个租户的仓储实例。
     * @param tenantDirectory 当前租户的绝对目录，原 Word 和 PDF 仍从此目录读取
     * @param configuration 与 OMNI_WORD_DB_ 前缀匹配的配置，包含类型及连接参数
     * @return 遵循工作台事务、缺失记录及修订冲突约定的存储端口
     */
    WordWorkspaceStore open(Path tenantDirectory,Map<String,String> configuration);
}
