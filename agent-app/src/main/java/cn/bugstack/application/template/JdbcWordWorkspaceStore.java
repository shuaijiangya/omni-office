package cn.bugstack.application.template;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.*;
import java.sql.*;
import java.util.*;

/** JDBC 防腐层。租户隔离、数据库事务、格式迁移和修订冲突在此转换为工作台约定。 */
final class JdbcWordWorkspaceStore implements WordWorkspaceStore {
    interface Connections { Connection open() throws IOException,SQLException; }
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final String FILTER=" WHERE tenant=? AND kind=? AND owner=? AND id=?";
    private static final String INSERT="INSERT INTO word_records(tenant,kind,owner,id,revision,payload) VALUES(?,?,?,?,?,?)";
    private final Path root, docs, styles;
    private final String tenant;
    final boolean postgres;
    private final Connections connections;
    private final WordRecognitionIndex recognition;
    private boolean ready;

    JdbcWordWorkspaceStore(Path root,Path docs,Path styles,boolean postgres,Connections connections) {
        this.root=root; this.docs=docs; this.styles=styles; this.tenant=root.getFileName().toString();
        this.postgres=postgres; this.connections=connections;
        this.recognition=new WordRecognitionIndex(root,docs,tenant,postgres);
    }
    private Connection connect() throws SQLException,IOException {
        Connection c=connections.open();
        try {
            if (!postgres) try(Statement s=c.createStatement()) { s.execute("PRAGMA busy_timeout=15000"); s.execute("PRAGMA foreign_keys=ON"); }
            return c;
        } catch(SQLException e) { c.close(); throw e; }
    }
    /** 保证识别版本引用及随后读取的节点来自同一数据库快照。 */
    private Connection readSnapshot() throws SQLException,IOException {
        Connection c=connect();
        try {
            if(postgres)c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            c.setAutoCommit(false);
            return c;
        } catch(SQLException failure) {
            try {c.close();} catch(SQLException close) {failure.addSuppressed(close);}
            throw failure;
        }
    }
    public synchronized void prepare() throws IOException {
        if (ready) return;
        try(Connection c=connect()) {
            c.setAutoCommit(false);
            try {
                schema(c,true);
                c.commit();
                ready=true;
            } catch(IOException|SQLException|RuntimeException e) { rollback(c,e); throw e; }
        } catch(SQLException e) { throw new IOException("无法初始化工作台数据库",e); }
    }

    private void schema(Connection c,boolean migrate) throws SQLException,IOException {
        try(Statement s=c.createStatement()) {
            if (postgres) s.execute("SELECT pg_advisory_xact_lock(673501822)");
            s.execute("CREATE TABLE IF NOT EXISTS word_schema(tenant TEXT PRIMARY KEY, version INTEGER NOT NULL)");
            s.execute("CREATE TABLE IF NOT EXISTS word_records(tenant TEXT NOT NULL,kind TEXT NOT NULL,owner TEXT NOT NULL,id TEXT NOT NULL,revision BIGINT NOT NULL,payload TEXT NOT NULL,PRIMARY KEY(tenant,kind,owner,id))");
            boolean fresh;
            try(var claim=c.prepareStatement("INSERT INTO word_schema(tenant,version) VALUES(?,1) ON CONFLICT(tenant) DO NOTHING")) {
                claim.setString(1,tenant); fresh=claim.executeUpdate()==1;
            }
            int version;
            try(var q=c.prepareStatement("SELECT version FROM word_schema WHERE tenant=?")) {
                q.setString(1,tenant);
                try(var rows=q.executeQuery()) { if(!rows.next() || (version=rows.getInt(1))<1 || version>3) throw new IOException("工作台数据库版本不受支持"); }
            }
            if(version<3)WordRecognitionIndex.install(c,postgres);
            if (fresh && migrate) {
                if (postgres && Files.isRegularFile(root.resolve("word-workspace.sqlite")))
                    throw new IOException("本租户已有 SQLite 数据，请先执行 WordWorkspaceCopy 向 PostgreSQL 迁移");
                WordWorkspaceLegacy.read(docs,styles,root.resolve("word-reports"),
                    (kind,owner,id,value)->{
                        try { apply(c,Change.insert(kind,owner,id,value)); }
                        catch(SQLException e) { throw new IOException("迁移旧记录失败："+kind+" "+id,e); }
                    });
            }
            if(version<3) {
                recognition.migrate(c);
                try(var marker=c.prepareStatement("UPDATE word_schema SET version=3 WHERE tenant=?")){
                    marker.setString(1,tenant);marker.executeUpdate();
                }
            }
        }
    }
    private static void rollback(Connection c,Exception e) {
        try { c.rollback(); } catch(SQLException failure) { e.addSuppressed(failure); }
    }
    public ObjectNode get(Kind kind,String owner,String id) throws IOException {
        prepare();
        try(Connection c=readSnapshot(); var q=c.prepareStatement("SELECT payload FROM word_records"+FILTER)) {
            key(q,1,kind,owner,id);
            try(var rows=q.executeQuery()) {
                if (!rows.next()) throw new NoSuchFileException(kind+"/"+id);
                return recognition.unpack(c,id,(ObjectNode)JSON.readTree(rows.getString(1)));
            }
        } catch(SQLException e) {throw new IOException("读取工作台记录失败："+kind,e);}
    }
    public void require(Kind kind,String owner,String id) throws IOException {
        prepare();
        try(Connection c=connect();var q=c.prepareStatement("SELECT 1 FROM word_records"+FILTER)) {
            key(q,1,kind,owner,id);
            try(var rows=q.executeQuery()) { if (!rows.next()) throw new NoSuchFileException(kind+"/"+id); }
        } catch(SQLException e) { throw new IOException("查询工作台记录失败："+kind,e); }
    }

    public Map<String,ObjectNode> list(Kind kind,String owner) throws IOException {
        prepare();
        Map<String,ObjectNode> result=new LinkedHashMap<>();
        try(Connection c=readSnapshot();var q=c.prepareStatement("SELECT id,payload FROM word_records WHERE tenant=? AND kind=? AND owner=? ORDER BY id")) {
            q.setString(1,tenant); q.setString(2,kind.name()); q.setString(3,owner);
            try(var rows=q.executeQuery()) { while(rows.next()) result.put(rows.getString(1),recognition.unpack(c,rows.getString(1),(ObjectNode)JSON.readTree(rows.getString(2)))); }
        } catch(SQLException e) {throw new IOException("列出工作台记录失败："+kind,e);}
        return result;
    }
    public void write(Change... changes) throws IOException {
        prepare();
        try(Connection c=connect()) {
            c.setAutoCommit(false);
            try { for(Change change:changes) apply(c,change); c.commit(); }
            catch(SQLException|IOException|RuntimeException e) { rollback(c,e); throw e; }
        } catch(SQLException e) {throw new IOException("工作台事务提交失败",e);}
    }
    private void key(PreparedStatement s,int start,Kind kind,String owner,String id) throws SQLException {
        s.setString(start,tenant); s.setString(start+1,kind.name()); s.setString(start+2,owner); s.setString(start+3,id);
    }
    private void apply(Connection c,Change change) throws SQLException,IOException {
        int n;
        if (change.op==Operation.DELETE) {
            String sql="DELETE FROM word_records"+FILTER+(change.expected==null?"":" AND revision=?");
            try(var s=c.prepareStatement(sql)) {
                key(s,1,change.kind,change.owner,change.id);
                if(change.expected!=null)s.setLong(5,change.expected);
                n=s.executeUpdate();
            }
        } else {
            if(change.data==null || !change.data.isObject()) throw new IllegalArgumentException("业务记录须为 JSON 对象");
            long revision=change.kind==Kind.REPORT || change.kind==Kind.AGENT_REPORT || change.kind==Kind.EDIT_PLAN || change.kind==Kind.STYLE
                    ?change.data.path("revision").asLong():change.data.at("/paragraphStyles/revision").asLong();
            String payload=JSON.writeValueAsString(recognition.pack(c,change.kind.name(),change.owner,change.id,(ObjectNode)change.data));
            if(change.op==Operation.INSERT) {
                try(var s=c.prepareStatement(INSERT)) {
                    key(s,1,change.kind,change.owner,change.id); s.setLong(5,revision); s.setString(6,payload); s.executeUpdate();
                }
                return;
            }
            String sql="UPDATE word_records SET revision=?,payload=?"+FILTER+(change.expected==null?"":" AND revision=?");
            try(var s=c.prepareStatement(sql)) {
                s.setLong(1,revision); s.setString(2,payload); key(s,3,change.kind,change.owner,change.id);
                if(change.expected!=null) s.setLong(7,change.expected);
                n=s.executeUpdate();
            }
        }
        if(n==0 && change.expected!=null) throw new ConcurrentModificationException("草稿或文档已更新，请刷新后重试");
        if(n==0) throw new NoSuchFileException(change.kind+"/"+change.id);
        if(change.op==Operation.DELETE && change.kind==Kind.DOCUMENT) recognition.removeDocument(c,change.id);
    }
    @Override public ObjectNode recognitionStyles(String id,String anchor,String table,int row,int column) throws IOException {
        prepare();
        try(Connection c=readSnapshot()){return recognition.query(c,id,anchor,table,row,column);}
        catch(SQLException e){throw new IOException("查询文档识别样式失败",e);}
    }
    int copyTo(JdbcWordWorkspaceStore target) throws IOException {
        prepare();
        try(Connection src=readSnapshot();Connection dst=target.connect()) {
            dst.setAutoCommit(false);
            try {
                target.schema(dst,false);
                // 写锁和空库检查在同一事务内，防止迁移覆盖目标中的并发修改。
                try(var lock=dst.prepareStatement("UPDATE word_schema SET version=version WHERE tenant=?")) {
                    lock.setString(1,tenant); lock.executeUpdate();
                }
                try(var count=dst.prepareStatement("SELECT COUNT(*) FROM word_records WHERE tenant=?")) {
                    count.setString(1,tenant);
                    try(var r=count.executeQuery()) { r.next(); if(r.getLong(1)!=0) throw new IOException("目标租户已有业务数据，未执行复制"); }
                }
                var revisions=WordRecognitionTransfer.copy(src,dst,tenant);
                int total=0;
                try(var read=src.prepareStatement("SELECT kind,owner,id,revision,payload FROM word_records WHERE tenant=?");
                        var insert=dst.prepareStatement(INSERT)) {
                    read.setString(1,tenant);
                    try(var r=read.executeQuery()) { while(r.next()) {
                        insert.setString(1,tenant); insert.setString(2,r.getString(1)); insert.setString(3,r.getString(2));
                        insert.setString(4,r.getString(3)); insert.setLong(5,r.getLong(4)); String payload=r.getString(5);
                        if(WordRecognitionIndex.recognized(r.getString(1))) {
                            ObjectNode record=(ObjectNode)JSON.readTree(payload);
                            if(record.has("_recognitionRevision")) {
                                Long mapped=revisions.get(record.get("_recognitionRevision").asLong());
                                if(mapped==null)throw new IOException("识别版本引用缺失");
                                record.put("_recognitionRevision",mapped);payload=record.toString();
                            }
                        }
                        insert.setString(6,payload);
                        insert.executeUpdate(); total++;
                    } }
                }
                dst.commit(); return total;
            } catch(IOException|SQLException|RuntimeException e) { rollback(dst,e); throw e; }
        } catch(SQLException e) {throw new IOException("复制租户工作台数据库失败",e);}
    }
}
