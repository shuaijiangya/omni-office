package cn.bugstack.application.template;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.*;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.ServiceLoader;
import java.util.HashMap;

/** 存储组合入口。每个租户使用独立 SQLite 文件，或 PostgreSQL 内独立的租户键。 */
public final class WordWorkspaceStores {
    private WordWorkspaceStores() {}
    public static WordWorkspaceStore forDocuments(Path dir) {
        Path path=dir.toAbsolutePath().normalize();
        boolean conventional=path.endsWith("word-content-templates") || path.endsWith("records");
        Path tenant=conventional?path.getParent():path;
        return configured(tenant,path,tenant.resolve("word-style-templates"),System.getenv());
    }
    public static WordWorkspaceStore forStyles(Path dir) {
        Path path=dir.toAbsolutePath().normalize();
        Path tenant=path.endsWith("word-style-templates")?path.getParent():path;
        return configured(tenant,tenant.resolve("word-content-templates"),path,System.getenv());
    }

    /** 为启动配置创建供应方，延迟打开连接，以免启动未使用的租户。 */
    public static WordWorkspaceStore open(Path tenant,Map<String,String> config) {
        return configured(tenant,tenant.resolve("word-content-templates"),tenant.resolve("word-style-templates"),config);
    }
    private static WordWorkspaceStore configured(Path tenant,Path docs,Path styles,Map<String,String> config) {
        Path root=tenant.toAbsolutePath().normalize();
        String type=config.getOrDefault("OMNI_WORD_DB_TYPE","sqlite").strip().toLowerCase(Locale.ROOT);
        switch(type) {
            case "sqlite":
                return new JdbcWordWorkspaceStore(root,docs,styles,false,()->{
                    java.nio.file.Files.createDirectories(root);
                    return DriverManager.getConnection("jdbc:sqlite:"+root.resolve("word-workspace.sqlite"));
                });
            case "postgres":
            case "postgresql":
                String url=config.get("OMNI_WORD_DB_URL");
                if (url==null || !url.startsWith("jdbc:postgresql:"))
                    throw new IllegalArgumentException("PostgreSQL 工作台存储需要 OMNI_WORD_DB_URL");
                Properties properties=new Properties();
                if (config.containsKey("OMNI_WORD_DB_USERNAME")) properties.setProperty("user",config.get("OMNI_WORD_DB_USERNAME"));
                if (config.containsKey("OMNI_WORD_DB_PASSWORD")) properties.setProperty("password",config.get("OMNI_WORD_DB_PASSWORD"));
                return new JdbcWordWorkspaceStore(root,docs,styles,true,()->DriverManager.getConnection(url,properties));
            default:
                WordWorkspaceStoreProvider match=null;
                for (var provider:ServiceLoader.load(WordWorkspaceStoreProvider.class)) {
                    if (!type.equals(provider.type())) continue;
                    if (match!=null) throw new IllegalArgumentException("工作台存储适配器类型重复："+type);
                    match=provider;
                }
                if (match==null) throw new IllegalArgumentException("未知的 OMNI_WORD_DB_TYPE："+type);
                Map<String,String> options=new HashMap<>();
                config.forEach((key,value)->{ if(key.startsWith("OMNI_WORD_DB_")) options.put(key,value); });
                return match.open(root,Map.copyOf(options));
        }
    }

    /** 停止写入后在同一租户的两种数据库间复制；目标已有业务记录时拒绝覆盖。 */
    public static int copy(Path tenant,Map<String,String> from,Map<String,String> to) throws IOException {
        WordWorkspaceStore source=open(tenant,from), target=open(tenant,to);
        if (!(source instanceof JdbcWordWorkspaceStore) || !(target instanceof JdbcWordWorkspaceStore))
            throw new IllegalArgumentException("内置复制命令支持 SQLite 与 PostgreSQL，其他适配器请使用其迁移工具");
        JdbcWordWorkspaceStore jdbcSource=(JdbcWordWorkspaceStore)source, jdbcTarget=(JdbcWordWorkspaceStore)target;
        if (jdbcSource.postgres==jdbcTarget.postgres)
            throw new IllegalArgumentException("迁移的源和目标须为不同的数据库类型");
        return jdbcSource.copyTo(jdbcTarget);
    }
}
