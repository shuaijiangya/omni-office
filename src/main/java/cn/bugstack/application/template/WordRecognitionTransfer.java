package cn.bugstack.application.template;

import java.sql.*;
import java.util.*;

/** 复制租户下的所有识别版本，重映射目标库的版本主键。兼容空库和已有其他租户的目标库。 */
final class WordRecognitionTransfer {
    static Map<Long,Long> copy(Connection src,Connection dst,String tenant) throws SQLException {
        Map<Long,Long> ids=new LinkedHashMap<>();
        try(var get=src.prepareStatement("SELECT document_id,name FROM wc_document WHERE tenant=?");
            var insert=dst.prepareStatement("INSERT INTO wc_document(tenant,document_id,name) VALUES(?,?,?)")){
            get.setString(1,tenant);try(var rows=get.executeQuery()){while(rows.next()){
                insert.setString(1,tenant);insert.setString(2,rows.getString(1));insert.setString(3,rows.getString(2));insert.addBatch();
            }}insert.executeBatch();
        }
        try(var get=src.prepareStatement("SELECT revision_id,document_id,recognition_no,source_sha256,source_file_ref,fingerprint,is_current FROM wc_revision WHERE tenant=? ORDER BY revision_id");
            var insert=dst.prepareStatement("INSERT INTO wc_revision(tenant,document_id,recognition_no,source_sha256,source_file_ref,fingerprint,is_current) VALUES(?,?,?,?,?,?,?) RETURNING revision_id")){
            get.setString(1,tenant);try(var rows=get.executeQuery()){while(rows.next()){
                insert.setString(1,tenant);for(int i=2;i<=7;i++)insert.setObject(i,rows.getObject(i));
                try(var keys=insert.executeQuery()){keys.next();ids.put(rows.getLong(1),keys.getLong(1));}
            }}
        }
        for(var rev:ids.entrySet())for(String table:List.of("wc_style","wc_format","wc_node","wc_section","wc_paragraph","wc_table","wc_table_row","wc_cell","wc_run")){
            try(var get=src.prepareStatement("SELECT * FROM "+table+" WHERE revision_id=?"+(table.equals("wc_node")?" ORDER BY node_id":""))){
                get.setLong(1,rev.getKey());
                try(var rows=get.executeQuery()){
                    var md=rows.getMetaData();var cols=new ArrayList<String>();
                    for(int i=1;i<=md.getColumnCount();i++)cols.add(md.getColumnName(i));
                    String sql="INSERT INTO "+table+"("+String.join(",",cols)+") VALUES("+String.join(",",Collections.nCopies(cols.size(),"?"))+")";
                    try(var put=dst.prepareStatement(sql)){
                        while(rows.next()){
                            for(int i=1;i<=cols.size();i++)put.setObject(i,cols.get(i-1).equals("revision_id")?rev.getValue():rows.getObject(i));
                            put.addBatch();
                        }put.executeBatch();
                    }
                }
            }
        }
        return ids;
    }
}
