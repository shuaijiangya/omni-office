package cn.bugstack.application.template;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import static org.junit.jupiter.api.Assertions.*;

class WordWorkspaceStorageTest {
    @TempDir Path tenant;
    private static final ObjectMapper JSON=new ObjectMapper();

    @Test void choosesInstalledProviderByTypeAndRejectsUnknownTypes() throws Exception {
        var config=java.util.Map.of("OMNI_WORD_DB_TYPE","test-extension","UNRELATED","private");
        var first=WordWorkspaceStores.open(tenant,config);
        first.write(WordWorkspaceStore.Change.insert(WordWorkspaceStore.Kind.STYLE,"","one",JSON.createObjectNode().put("name","扩展")));
        var restarted=WordWorkspaceStores.open(tenant,config);
        assertEquals("扩展",restarted.get(WordWorkspaceStore.Kind.STYLE,"","one").path("name").asText());
        assertThrows(IllegalArgumentException.class,()->WordWorkspaceStores.open(tenant,java.util.Map.of("OMNI_WORD_DB_TYPE","missing-driver")));
    }

    @Test void switchesFromSqliteToPostgresAndBackPreservingVersionsAndRevisionGuards() throws Exception {
        Path root=Files.createDirectories(tenant.resolve("public"));
        var sqlite=java.util.Map.of("OMNI_WORD_DB_TYPE","sqlite");
        var store=WordWorkspaceStores.open(root,sqlite);
        Path docs=root.resolve("word-content-templates");
        byte[] original;
        try(var in=getClass().getResourceAsStream("/word-content/paginated-table.docx")) {original=in.readAllBytes();}
        var files=new FileWordContentTemplates(docs,null,store,"");
        var imported=files.importWord("样表.docx",".docx",original);
        String source=imported.required("templateId").asText();
        String heading=imported.at("/sections/0/sourceAnchor").textValue();
        String table=imported.at("/sections/0/blocks/1/sourceAnchor").textValue();
        var baseline=files.recognitionStyles(source,heading,table,0,1);
        assertEquals("Verification",baseline.at("/paragraphs/0/plain_text").textValue());
        assertEquals("Heading1",baseline.at("/paragraphs/0/named_style_id").textValue());
        assertEquals("OK",baseline.at("/cellText/0/text_value").textValue());
        var report=files.reports().create(source,"跨库验收");
        String id=report.required("id").asText();
        var request=JSON.createObjectNode().put("expectedRevision",0);
        var published=files.reports().publish(id,request);
        byte[] before=Files.readAllBytes(files.reports().artifact(id,1,false));
        String target=baseline.at("/cellText/0/paragraph_anchor").asText();
        var edit=JSON.createObjectNode().put("anchor",target).put("revision",0);
        edit.putObject("style").put("sizePt",12);
        files.saveParagraphStyle(source,edit);
        var edited=files.recognitionStyles(source,heading,table,0,1);
        assertEquals(12,edited.at("/cellText/0/size_pt").asDouble());
        try(var pg=io.zonky.test.db.postgres.embedded.EmbeddedPostgres.builder().start()) {
            var postgres=java.util.Map.of("OMNI_WORD_DB_TYPE","postgres","OMNI_WORD_DB_URL",pg.getJdbcUrl("postgres","postgres"),"OMNI_WORD_DB_USERNAME","postgres");
            var pgStore=WordWorkspaceStores.open(root,postgres);
            assertThrows(java.io.IOException.class,()->pgStore.get(WordWorkspaceStore.Kind.REPORT,"",id));
            int count=WordWorkspaceStores.copy(root,sqlite,postgres);
            assertEquals(5,count);
            try(var db=pg.getPostgresDatabase().getConnection()) { assertCopiedRecognition(db,source); }
            assertThrows(java.io.IOException.class,()->WordWorkspaceStores.copy(root,sqlite,postgres));
            var other=WordWorkspaceStores.open(tenant.resolve("other"),postgres);
            assertTrue(other.list(WordWorkspaceStore.Kind.REPORT,"").isEmpty());
            var pgFiles=new FileWordContentTemplates(docs,null,pgStore,"");
            assertSameRecognition(edited,pgFiles.recognitionStyles(source,heading,table,0,1));
            assertEquals(published,pgFiles.reports().read(id));
            assertArrayEquals(before,Files.readAllBytes(pgFiles.reports().artifact(id,1,false)));
            assertArrayEquals(original,Files.readAllBytes(pgFiles.source(source)));
            var draft=published.with("draft").put("prompt","数据库切换后编辑");
            var save=JSON.createObjectNode().put("expectedRevision",1);
            save.set("draft",draft); pgFiles.reports().save(id,save);
            assertThrows(java.util.ConcurrentModificationException.class,()->pgFiles.reports().save(id,save));
            var invalid=WordWorkspaceStore.Change.compare(WordWorkspaceStore.Kind.REPORT,"",id,0,published);
            var extra=WordWorkspaceStore.Change.insert(WordWorkspaceStore.Kind.VERSION_DRAFT,id,"2",draft);
            assertThrows(java.util.ConcurrentModificationException.class,()->pgStore.write(extra,invalid));
            assertThrows(java.nio.file.NoSuchFileException.class,()->pgStore.get(WordWorkspaceStore.Kind.VERSION_DRAFT,id,"2"));
            assertThrows(java.io.IOException.class,()->WordWorkspaceStores.copy(root,postgres,sqlite));
            Files.move(root.resolve("word-workspace.sqlite"),root.resolve("original.sqlite"));
            assertEquals(count,WordWorkspaceStores.copy(root,postgres,sqlite));
            try(var db=DriverManager.getConnection("jdbc:sqlite:"+root.resolve("word-workspace.sqlite"))) {
                assertCopiedRecognition(db,source);
            }
            var reopened=new FileWordContentTemplates(docs);
            assertSameRecognition(edited,reopened.recognitionStyles(source,heading,table,0,1));
            edit.put("revision",1).putObject("style");
            reopened.saveParagraphStyle(source,edit);
            assertEquals(baseline.at("/cellText/0/size_pt"),reopened.recognitionStyles(source,null,table,0,1).at("/cellText/0/size_pt"));
            assertEquals("数据库切换后编辑",reopened.reports().read(id).at("/draft/prompt").asText());
            assertArrayEquals(before,Files.readAllBytes(reopened.reports().artifact(id,1,false)));
        }
    }

    private void assertCopiedRecognition(Connection db, String source) throws Exception {
        // Check the copy before opening the target store, which could perform a migration on first use.
        String sql="SELECT s.version,r.recognition_no,c.text_value,c.size_pt FROM word_schema s "
                +"JOIN wc_revision r ON r.tenant=s.tenant JOIN wc_v_cell_text_style c ON c.revision_id=r.revision_id "
                +"WHERE s.tenant=? AND r.document_id=? AND r.is_current=1 AND c.row_index=0 AND c.logical_column=1";
        try(var query=db.prepareStatement(sql)) {
            query.setString(1,"public");
            query.setString(2,source);
            try(var row=query.executeQuery()) {
                assertTrue(row.next());
                assertEquals(3,row.getInt("version"));
                assertEquals(2,row.getInt("recognition_no"));
                assertEquals(12,row.getDouble("size_pt"));
                assertEquals("OK",row.getString("text_value"));
                assertFalse(row.next());
            }
        }
    }

    private void assertSameRecognition(ObjectNode expected, ObjectNode actual) {
        ObjectNode left=expected.deepCopy(), right=actual.deepCopy();
        for (ObjectNode result : java.util.List.of(left,right)) {
            // Surrogate revision IDs may be reassigned by the destination database.
            long revision=result.remove("revisionId").asLong();
            assertTrue(revision>0);
            for (String name : java.util.List.of("paragraphs","runs","cellText")) {
                for (JsonNode row : result.required(name)) {
                    assertEquals(revision,((ObjectNode)row).remove("revision_id").asLong());
                }
            }
        }
        assertTrue(left.equals((a,b)->a.isNumber() && b.isNumber()
                ? a.decimalValue().compareTo(b.decimalValue()) : a.equals(b)?0:1,right),
                ()->"Expected "+left+" but found "+right);
    }

    @Test void failedMigrationCanBeRetriedWithoutPartiallyPublishingRecords() throws Exception {
        Path docs=Files.createDirectories(tenant.resolve("word-content-templates"));
        String id="00000000-0000-4000-8000-000000000002";
        Path dir=Files.createDirectories(docs.resolve(id));
        Files.writeString(dir.resolve("template.json"),"{}");
        Files.writeString(dir.resolve("summary.json"),"broken");
        var store=WordWorkspaceStores.open(tenant,java.util.Map.of());
        assertThrows(java.io.IOException.class,()->store.list(WordWorkspaceStore.Kind.DOCUMENT,""));
        JSON.writeValue(dir.resolve("summary.json").toFile(),JSON.createObjectNode().put("templateId",id));
        assertEquals(1,store.list(WordWorkspaceStore.Kind.DOCUMENT,"").size());
        assertEquals(id,store.get(WordWorkspaceStore.Kind.DOCUMENT_SUMMARY,"",id).path("templateId").asText());
    }

    @Test void migratesLegacyStylesOnceAndKeepsEditsAcrossRestart() throws Exception {
        Path styles=Files.createDirectories(tenant.resolve("word-style-templates"));
        String id="00000000-0000-4000-8000-000000000001";
        var old=JSON.createObjectNode().put("name","旧模板");
        old.putObject("rules"); old.putArray("regions");
        Path legacy=styles.resolve(id+".json");
        JSON.writeValue(legacy.toFile(),old);
        var library=new FileWordFormatTemplates(styles);
        assertEquals("旧模板",library.read(id).path("name").asText());
        assertTrue(Files.isRegularFile(tenant.resolve("word-workspace.sqlite")));
        library.save(id,old.deepCopy().put("name","新模板"));
        assertEquals("旧模板",JSON.readTree(legacy.toFile()).path("name").asText());
        assertEquals("新模板",new FileWordFormatTemplates(styles).read(id).path("name").asText());
        library.delete(id);
        assertThrows(java.nio.file.NoSuchFileException.class,()->new FileWordFormatTemplates(styles).read(id));
    }
}
