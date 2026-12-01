package cn.bugstack.application.template;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.*;
import java.util.UUID;
import static cn.bugstack.application.template.WordWorkspaceStore.Kind.*;

/** 首次启用数据库时读取旧工作台的发布记录。目录中的临时文件和未发布的版本不属于业务记录。 */
final class WordWorkspaceLegacy {
    private static final ObjectMapper JSON=new ObjectMapper();
    interface Sink { void put(WordWorkspaceStore.Kind kind,String owner,String id,ObjectNode data) throws IOException; }

    static void read(Path docs,Path styles,Path reports,Sink sink) throws IOException {
        if (Files.isDirectory(docs)) try (DirectoryStream<Path> dirs=Files.newDirectoryStream(docs)) {
            for (Path d:dirs) {
                String id=d.getFileName().toString();
                if (!uuid(id) || !Files.isDirectory(d)) continue;
                ObjectNode doc=object(d.resolve("template.json"));
                sink.put(DOCUMENT,"",id,doc);
                var summary=Files.exists(d.resolve("summary.json"))?object(d.resolve("summary.json")):
                        JSON.createObjectNode().put("templateId",id).put("name",doc.path("name").asText())
                                .put("sectionCount",doc.path("sections").size());
                sink.put(DOCUMENT_SUMMARY,"",id,summary);
            }
        }
        if (Files.isDirectory(styles)) try (DirectoryStream<Path> files=Files.newDirectoryStream(styles,"*.json")) {
            for (Path f:files) {
                String name=f.getFileName().toString(), id=name.substring(0,name.length()-5);
                if (uuid(id)) sink.put(STYLE,"",id,object(f));
            }
        }
        if (Files.isDirectory(reports)) try (DirectoryStream<Path> dirs=Files.newDirectoryStream(reports)) {
            for (Path dir:dirs) {
                String id=dir.getFileName().toString();
                if (!uuid(id) || !Files.isDirectory(dir)) continue;
                ObjectNode report=object(dir.resolve("report.json"));
                String src=report.path("sourceId").asText();
                if (!id.equals(report.path("id").asText()) || !uuid(src) || !report.path("versions").isArray())
                    throw new IOException("旧报告索引无效："+dir);
                sink.put(REPORT,"",id,report);
                sink.put(SOURCE_SNAPSHOT,id,src,object(dir.resolve("records").resolve(src).resolve("template.json")));
                for (JsonNode v:report.path("versions")) {
                    String token=v.path("storage").asText();
                    if (!token.startsWith("version-") || !uuid(token.substring(8)) || v.path("number").asInt()<=0)
                        throw new IOException("旧版本索引无效："+dir);
                    Path version=dir.resolve(token);
                    String number=v.required("number").asText();
                    sink.put(VERSION_DRAFT,id,number,object(version.resolve("draft.json")));
                    Path materials=version.resolve("material-supplements.json");
                    if (Files.exists(materials)) sink.put(VERSION_MATERIALS,id,number,object(materials));
                }
            }
        }
    }
    private static ObjectNode object(Path file) throws IOException {
        var data=JSON.readTree(file.toFile());
        if (data==null || !data.isObject()) throw new IOException("无法迁移业务记录："+file);
        return (ObjectNode)data;
    }
    private static boolean uuid(String s) {
        try { return UUID.fromString(s).toString().equals(s); }
        catch (IllegalArgumentException ex) { return false; }
    }
}
