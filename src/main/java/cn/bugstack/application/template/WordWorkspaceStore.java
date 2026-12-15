package cn.bugstack.application.template;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.util.Map;

/** 工作台持久化端口。业务层只使用记录类型、所属报告、业务编号和修订号。 */
public interface WordWorkspaceStore {
    enum Kind { DOCUMENT, DOCUMENT_SUMMARY, STYLE, REPORT, SOURCE_SNAPSHOT, VERSION_DRAFT, VERSION_MATERIALS, EDIT_PLAN, EDIT_PLAN_INPUT,
        AGENT_MATERIAL, AGENT_MATERIAL_SUMMARY, AGENT_REPORT, AGENT_REPORT_SUMMARY }
    enum Operation { INSERT, UPDATE, COMPARE, DELETE }

    /** 初始化已配置的存储并完成旧数据迁移。 */
    void prepare() throws IOException;
    /** 仅检查记录是否已发布，供下载附件时验证可见性。 */
    void require(Kind kind,String owner,String id) throws IOException;
    /** 读取一条业务记录；找不到时抛出 NoSuchFileException 以沿用现有接口的 404 语义。 */
    ObjectNode get(Kind kind,String owner,String id) throws IOException;
    /** 查询当前租户内原件最新识别版本的段落和单元格文字样式。行和逻辑列从零开始。 */
    default ObjectNode recognitionStyles(String id, String anchor, String table, int row, int column) throws IOException {
        throw new UnsupportedOperationException("当前存储提供方不支持查询识别样式");
    }
    /** 按编号列出当前租户及所属报告下的指定类型，返回独立的可编辑对象。 */
    Map<String,ObjectNode> list(Kind kind,String owner) throws IOException;
    /** 原子提交本组变更；修订号不匹配时整组回滚并抛出 ConcurrentModificationException。 */
    void write(Change... changes) throws IOException;

    /** 供存储适配器执行的一次业务变更。更新和删除均可以要求匹配修订号。 */
    final class Change {
        public final Kind kind;
        public final String owner, id;
        public final JsonNode data;
        public final Long expected;
        public final Operation op;
        private Change(Kind kind,String owner,String id,JsonNode data,Long expected,Operation op) {
            this.kind=kind; this.owner=owner; this.id=id; this.data=data; this.expected=expected; this.op=op;
        }
        public static Change insert(Kind k,String owner,String id,JsonNode data) {
            return new Change(k,owner,id,data,null,Operation.INSERT);
        }
        public static Change update(Kind k,String owner,String id,JsonNode data) {
            return new Change(k,owner,id,data,null,Operation.UPDATE);
        }
        public static Change compare(Kind k,String owner,String id,long revision,JsonNode data) {
            return new Change(k,owner,id,data,revision,Operation.COMPARE);
        }
        public static Change delete(Kind k,String owner,String id) {
            return new Change(k,owner,id,null,null,Operation.DELETE);
        }
        public static Change delete(Kind k,String owner,String id,long revision) {
            return new Change(k,owner,id,null,revision,Operation.DELETE);
        }
    }
}
