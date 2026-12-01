package cn.bugstack.application.template;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/** 停服后迁移一个租户的工作台记录，附件保留在该租户原来的目录。 */
public final class WordWorkspaceCopy {
    private WordWorkspaceCopy() {}
    public static void main(String[] args) throws Exception {
        if (args.length!=1) throw new IllegalArgumentException("请指定一个租户数据目录");
        Path tenant=Path.of(args[0]).toRealPath();
        int count=WordWorkspaceStores.copy(tenant,config("OMNI_WORD_SOURCE_"),config("OMNI_WORD_TARGET_"));
        System.out.println("已复制 "+count+" 条工作台记录。");
    }
    private static Map<String,String> config(String prefix) {
        Map<String,String> config=new HashMap<>();
        for(String key:new String[]{"TYPE","URL","USERNAME","PASSWORD"}) {
            String value=System.getenv(prefix+key);
            if (value!=null) config.put("OMNI_WORD_DB_"+key,value);
        }
        if (!config.containsKey("OMNI_WORD_DB_TYPE")) throw new IllegalArgumentException("缺少 "+prefix+"TYPE");
        return config;
    }
}
