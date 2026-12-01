package cn.bugstack.application.template;

import java.nio.file.Path;
import java.util.Map;

/** 集成测试使用与外部适配器 JAR 相同的 ServiceLoader 注册路径。 */
public final class TestWorkspaceProvider implements WordWorkspaceStoreProvider {
    public String type() { return "test-extension"; }
    public WordWorkspaceStore open(Path tenant,Map<String,String> settings) {
        if (settings.containsKey("UNRELATED")) throw new AssertionError("适配器不应收到工作台以外的配置");
        return WordWorkspaceStores.open(tenant,Map.of("OMNI_WORD_DB_TYPE","sqlite"));
    }
}
