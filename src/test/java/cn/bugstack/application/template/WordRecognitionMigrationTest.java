package cn.bugstack.application.template;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.sql.*;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class WordRecognitionMigrationTest {
    @TempDir Path tenant;

    @Test void uncertainOriginalPageRangeRemainsQueryableWithoutInventingAnExactPage() throws Exception {
        var docs=new FileWordContentTemplates(tenant.resolve("word-content-templates"));
        var record=importTwoCellDocument(docs);
        String id=record.required("templateId").asText();
        var range=record.with("source").with("pagination").with("byAnchor").putObject("s0-b0")
                .put("earliestStartPage",1).put("latestStartPage",2)
                .put("earliestEndPage",1).put("latestEndPage",2);
        var store=WordWorkspaceStores.open(tenant,Map.of());
        record.with("source").put("sha256","a".repeat(64));
        store.write(WordWorkspaceStore.Change.update(WordWorkspaceStore.Kind.DOCUMENT,"",id,record));
        assertEquals(range,store.get(WordWorkspaceStore.Kind.DOCUMENT,"",id).at("/source/pagination/byAnchor/s0-b0"));
        try(var db=DriverManager.getConnection("jdbc:sqlite:"+tenant.resolve("word-workspace.sqlite"));
            var st=db.createStatement();
            var r=st.executeQuery("SELECT start_page,end_page FROM wc_v_paragraph_style WHERE plain_text='开头' ORDER BY revision_id DESC LIMIT 1")) {
            assertTrue(r.next());assertNull(r.getObject(1));assertNull(r.getObject(2));
        }
    }

    @Test void upgradesAnExistingVersionOneDatabaseWithoutReadingHistoricalJsonFiles() throws Exception {
        Path sourceRoot=tenant.resolve("source"), target=Files.createDirectories(tenant.resolve("old"));
        var files=new FileWordContentTemplates(sourceRoot.resolve("word-content-templates"));
        byte[] bytes;
        try(var in=getClass().getResourceAsStream("/word-content/paginated-table.docx")) {bytes=in.readAllBytes();}
        var source=files.importWord("分页.docx",".docx",bytes);
        String id=source.required("templateId").asText();
        Path dir=Files.createDirectories(target.resolve("word-content-templates").resolve(id));Files.write(dir.resolve("source.docx"),bytes);
        String url="jdbc:sqlite:"+target.resolve("word-workspace.sqlite");
        try(var db=DriverManager.getConnection(url);var stmt=db.createStatement()){
            stmt.execute("CREATE TABLE word_schema(tenant TEXT PRIMARY KEY,version INTEGER NOT NULL)");
            stmt.execute("INSERT INTO word_schema VALUES('old',1)");
            stmt.execute("CREATE TABLE word_records(tenant TEXT,kind TEXT,owner TEXT,id TEXT,revision BIGINT,payload TEXT,PRIMARY KEY(tenant,kind,owner,id))");
            try(var put=db.prepareStatement("INSERT INTO word_records VALUES('old','DOCUMENT','',?,0,?)")){
                put.setString(1,id);put.setString(2,source.toString());put.executeUpdate();
            }
        }
        for(int boot=0;boot<2;boot++){
            var store=WordWorkspaceStores.open(target,Map.of());
            assertEquals(source,store.get(WordWorkspaceStore.Kind.DOCUMENT,"",id));
            try(var db=DriverManager.getConnection(url);var stmt=db.createStatement()){
                try(var r=stmt.executeQuery("SELECT COUNT(*) FROM wc_revision WHERE is_current=1")){r.next();assertEquals(1,r.getInt(1));}
                try(var r=stmt.executeQuery("SELECT payload FROM word_records WHERE kind='DOCUMENT'")){
                    r.next();var stored=new ObjectMapper().readTree(r.getString(1));assertTrue(stored.required("sections").isEmpty());
                    assertTrue(stored.required("_recognitionRevision").asLong()>0);
                }
                try(var r=stmt.executeQuery("PRAGMA foreign_key_check")){assertFalse(r.next());}
            }
        }
    }

    private com.fasterxml.jackson.databind.node.ObjectNode importTwoCellDocument(FileWordContentTemplates docs) throws Exception {
        var source = new com.aspose.words.Document();
        var builder = new com.aspose.words.DocumentBuilder(source);
        builder.getFont().setSize(11);
        builder.writeln("开头");
        builder.writeln("");
        builder.startTable();
        builder.insertCell(); builder.write("功能");
        builder.insertCell(); builder.write("相邻"); builder.insertCell(); builder.endRow(); builder.endTable();
        Path file=tenant.resolve("样本.docx"); source.save(file.toString());
        return docs.importWord("样本.docx",".docx",Files.readAllBytes(file));
    }

    @Test void currentViewsFollowOnlyTheEditedParagraphAndPreserveFrozenRevisions() throws Exception {
        var docs=new FileWordContentTemplates(tenant.resolve("word-content-templates"));
        var record=importTwoCellDocument(docs);
        String id=record.required("templateId").asText();
        String url="jdbc:sqlite:"+tenant.resolve("word-workspace.sqlite");
        var mapper=new ObjectMapper();
        try(var db=DriverManager.getConnection(url);var stmt=db.createStatement()) {
            String table,anchor,adjacent;
            try(var row=stmt.executeQuery("SELECT table_anchor FROM wc_v_cell_text_style WHERE text_value='功能'")){
                assertTrue(row.next());table=row.getString(1);
            }
            try(var row=stmt.executeQuery("SELECT source_anchor FROM wc_v_paragraph_style WHERE plain_text='功能'")){
                assertTrue(row.next());anchor=row.getString(1);
            }
            try(var row=stmt.executeQuery("SELECT source_anchor FROM wc_v_paragraph_style WHERE plain_text='相邻'")){
                assertTrue(row.next());adjacent=row.getString(1);
            }
            var before=docs.recognitionStyles(id,anchor,table,0,0);
            long baseline=before.path("revisionId").asLong();
            assertEquals(11,before.at("/cellText/0/size_pt").asDouble());
            var edit=mapper.createObjectNode().put("anchor",anchor).put("revision",0);
            edit.putObject("style").put("sizePt",12);
            docs.saveParagraphStyle(id,edit);
            var reopened=new FileWordContentTemplates(tenant.resolve("word-content-templates"));
            var after=reopened.recognitionStyles(id,anchor,table,0,0);
            assertEquals(12,after.at("/cellText/0/size_pt").asDouble());
            assertEquals(12,after.at("/runs/0/size_pt").asDouble());
            assertEquals(12,after.at("/paragraphs/0/size_pt").asDouble());
            assertEquals(1,after.path("styleRevision").asInt());
            assertEquals(anchor,after.at("/cellText/0/paragraph_anchor").asText());
            long edited=after.path("revisionId").asLong(); assertNotEquals(baseline,edited);
            assertEquals(11,reopened.recognitionStyles(id,adjacent,null,0,0).at("/runs/0/size_pt").asDouble());
            assertEquals(12,reopened.recognitionStyles(id,null,table,0,0).at("/cellText/0/size_pt").asDouble());
            var report=docs.reports().create(id,"已调整字号");
            edit.put("revision",1).putObject("style");
            reopened.saveParagraphStyle(id,edit);
            var cleared=reopened.recognitionStyles(id,anchor,null,0,0);
            assertEquals(2,cleared.path("styleRevision").asInt());
            assertEquals(11,cleared.at("/runs/0/size_pt").asDouble());
            assertEquals(baseline,cleared.path("revisionId").asLong());
            var empty=reopened.recognitionStyles(id,null,table,0,2).at("/cellText/0");
            assertTrue(empty.get("run_id").isNull());
            assertTrue(empty.hasNonNull("paragraph_native_ref"));
            var emptyEdit=mapper.createObjectNode().put("anchor",empty.required("paragraph_anchor").asText()).put("revision",2);
            emptyEdit.putObject("style").put("sizePt",15).put("keepNext",true);
            reopened.saveParagraphStyle(id,emptyEdit);
            var emptyAfter=reopened.recognitionStyles(id,null,table,0,2).at("/cellText/0");
            assertEquals(15,emptyAfter.path("size_pt").asDouble());
            assertEquals(0,emptyAfter.path("indent_left_pt").asDouble(-1));
            assertTrue(emptyAfter.path("extra_properties").asText().contains("keepNext"));
            try(var row=stmt.executeQuery("SELECT size_pt FROM wc_v_run_style WHERE revision_id="+edited+" AND text_value='功能'")){
                assertTrue(row.next());assertEquals(12,row.getDouble(1));
            }
            var frozen=docs.reports().read(report.required("id").asText()).required("sourceRecord");
            assertEquals(12,frozen.at("/paragraphStyles/byAnchor/"+anchor+"/sizePt").asInt());
        }
    }

    @Test void upgradesVersionTwoOverlaysAndRepairsBlankAnchorsOnTheOriginalRevision() throws Exception {
        var docs=new FileWordContentTemplates(tenant.resolve("word-content-templates"));
        var record=importTwoCellDocument(docs);
        String id=record.required("templateId").asText();
        var report=docs.reports().create(id,"旧快照");
        var mapper=new ObjectMapper();
        String url="jdbc:sqlite:"+tenant.resolve("word-workspace.sqlite");
        String blank=null;
        for(var slot:record.at("/format/bindings"))
            if("p2".equals(slot.path("styleRef").asText()) || "p2/r1".equals(slot.path("styleRef").asText()))
                blank=slot.path("anchor").asText();
        assertNotNull(blank);
        long baseline;
        try(var db=DriverManager.getConnection(url);var stmt=db.createStatement()) {
            try(var row=stmt.executeQuery("SELECT revision_id FROM wc_revision WHERE is_current=1")) {
                assertTrue(row.next());baseline=row.getLong(1);
            }
            stmt.executeUpdate("UPDATE wc_node SET source_anchor=NULL WHERE native_ref='p2' AND story='word/document.xml'");
            for(String kind:new String[]{"DOCUMENT","SOURCE_SNAPSHOT"}) {
                com.fasterxml.jackson.databind.node.ObjectNode envelope;
                try(var q=stmt.executeQuery("SELECT payload FROM word_records WHERE kind='"+kind+"'")) {
                    assertTrue(q.next());envelope=(com.fasterxml.jackson.databind.node.ObjectNode)mapper.readTree(q.getString(1));
                }
                int size="DOCUMENT".equals(kind)?12:14;
                envelope.with("paragraphStyles").put("revision",1).with("byAnchor").putObject(blank).put("sizePt",size);
                try(var put=db.prepareStatement("UPDATE word_records SET revision=1,payload=? WHERE kind=?")) {
                    put.setString(1,envelope.toString());put.setString(2,kind);put.executeUpdate();
                }
            }
            stmt.executeUpdate("UPDATE word_schema SET version=2");
        }
        // Simulate two cold starts; the upgrade must be transactional and idempotent.
        for(int boot=0;boot<2;boot++) {
            var store=WordWorkspaceStores.open(tenant,Map.of());
            var query=store.recognitionStyles(id,blank,null,0,0);
            assertEquals(12,query.at("/paragraphs/0/size_pt").asDouble());
            assertEquals(1,query.path("styleRevision").asInt());
            var snapshot=store.get(WordWorkspaceStore.Kind.SOURCE_SNAPSHOT,report.required("id").asText(),id);
            assertEquals(14,snapshot.at("/paragraphStyles/byAnchor/"+blank+"/sizePt").asInt());
            try(var db=DriverManager.getConnection(url);var stmt=db.createStatement()) {
                try(var count=stmt.executeQuery("SELECT COUNT(*) FROM wc_revision")) {count.next();assertEquals(3,count.getInt(1));}
                try(var row=stmt.executeQuery("SELECT source_anchor FROM wc_v_paragraph_style WHERE revision_id="+baseline+" AND native_ref='p2'")) {
                    assertTrue(row.next());assertEquals(blank,row.getString(1));
                }
                long frozen;
                try(var row=stmt.executeQuery("SELECT payload FROM word_records WHERE kind='SOURCE_SNAPSHOT'")) {
                    row.next();frozen=mapper.readTree(row.getString(1)).path("_recognitionRevision").asLong();
                }
                try(var row=stmt.executeQuery("SELECT size_pt FROM wc_v_paragraph_style WHERE revision_id="+frozen+" AND native_ref='p2'")) {
                    assertTrue(row.next());assertEquals(14,row.getDouble(1));
                }
            }
        }
    }

    @Test void importedDocumentBecomesQueryableAndFrozenSnapshotSurvivesDeletion() throws Exception {
        var docs=new FileWordContentTemplates(tenant.resolve("word-content-templates"));
        byte[] source;
        try(var in=getClass().getResourceAsStream("/word-content/paginated-table.docx")) { source=in.readAllBytes(); }
        var doc=docs.importWord("分页.docx",".docx",source);
        String id=doc.required("templateId").asText();
        var reports=docs.reports();var report=reports.create(id,"样本");
        try(var db=DriverManager.getConnection("jdbc:sqlite:"+tenant.resolve("word-workspace.sqlite"));var query=db.createStatement()) {
            try(var rows=query.executeQuery("SELECT count(*) FROM sqlite_schema WHERE type='table' AND name GLOB 'wc_*'")) {
                assertTrue(rows.next());assertEquals(11,rows.getInt(1));
            }
            try(var rows=query.executeQuery("SELECT plain_text FROM wc_v_paragraph_style WHERE role='heading'")) {
                assertTrue(rows.next());assertEquals(doc.at("/sections/0/title").asText(),rows.getString(1));
            }
            try(var rows=query.executeQuery("SELECT count(*) FROM wc_v_cell_text_style WHERE text_value IS NOT NULL")) {
                assertTrue(rows.next());assertTrue(rows.getInt(1)>0);
            }
            docs.delete(id);
            assertEquals(doc,reports.read(report.required("id").asText()).required("sourceRecord"));
            try(var rows=query.executeQuery("PRAGMA foreign_key_check")) { assertFalse(rows.next()); }
        }
    }
}
