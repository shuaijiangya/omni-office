package cn.bugstack.application.word;

import cn.bugstack.office.docx.style.ImportedWordTemplate;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;

/** 原生样式导出的只读端口。实现方负责查找模板，文档库不访问会话库或业务数据库。 */
public interface WordStyleSource {
    /**
     * 取得已解析的文档版式。
     * @param id 样式模板标识
     * @param draft 本次排版覆盖项，没有覆盖项时传入空对象
     * @return 含样式配置和可选底稿标识的版式对象
     * @throws IOException 无法读取版式
     */
    ObjectNode reportLayout(String id, JsonNode draft) throws IOException;

    /**
     * 取得版式指定的原生底稿。
     * @param id 底稿标识
     * @return 已导入的原生 Word 模板
     * @throws IllegalArgumentException 标识为空或底稿不存在
     */
    ImportedWordTemplate openBase(String id);
}
