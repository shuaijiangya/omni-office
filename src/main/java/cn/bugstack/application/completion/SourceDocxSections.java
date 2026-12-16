package cn.bugstack.application.completion;

import cn.bugstack.office.docx.render.AsposeWordsLicenseLoader;
import com.aspose.words.Document;
import com.aspose.words.Node;
import com.aspose.words.NodeCollection;
import com.aspose.words.NodeType;
import com.aspose.words.OutlineLevel;
import com.aspose.words.Paragraph;
import com.aspose.words.Section;
import com.aspose.words.StyleIdentifier;
import com.aspose.words.Table;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 从原始段落和表格索引恢复章节顺序，不推断写作意图。 */
public final class SourceDocxSections {
    private SourceDocxSections() {}

    /**
     * 按源文档顺序，将段落和表格归入最近的 Word 语义标题。
     * @param source 原始 Word 文件
     * @param snapshot 同一文件的结构快照
     * @return 按原文出现顺序排列的只读章节列表
     * @throws IllegalArgumentException 缺少输入、无法读取文档或没有可定位的文字
     */
    public static List<Module> read(Path source, DocumentStructureSnapshot snapshot) {
        if (source == null || snapshot == null) throw new IllegalArgumentException("缺少源文档或结构快照");
        try {
            AsposeWordsLicenseLoader.applyConfiguredLicense();
            Document document = new SourceDocxStructureExtractor().openValidated(source);
            Map<String, SourceParagraphSnapshot> paragraphIndex = new HashMap<>();
            for (SourceParagraphSnapshot paragraph : snapshot.getParagraphs()) {
                paragraphIndex.put(paragraph.getParagraphId(), paragraph);
            }
            NodeCollection allTables = document.getChildNodes(NodeType.TABLE, true);
            Map<Integer, SourceTableSnapshot> tableIndex = new HashMap<>();
            for (SourceTableSnapshot table : snapshot.getTables()) tableIndex.put(table.getTableIndex(), table);
            List<Module> modules = new ArrayList<>();
            Module current = null;
            for (int sectionIndex = 0; sectionIndex < document.getSections().getCount(); sectionIndex++) {
                Section section = document.getSections().get(sectionIndex);
                NodeCollection children = section.getBody().getChildNodes(NodeType.ANY, false);
                for (int childIndex = 0; childIndex < children.getCount(); childIndex++) {
                    Node child = children.get(childIndex);
                    if (child instanceof Paragraph) {
                        SourceParagraphSnapshot paragraph = paragraphIndex.get(
                                "paragraph-s" + sectionIndex + "-b" + childIndex);
                        if (paragraph == null) continue;
                        int level = ((Paragraph) child).getParagraphFormat().getOutlineLevel();
                        if (level >= OutlineLevel.LEVEL_1 && level <= OutlineLevel.LEVEL_9
                                && ((Paragraph) child).getParagraphFormat().getStyleIdentifier()
                                != StyleIdentifier.TITLE
                                && !paragraph.getText().trim().isEmpty()) {
                            if (current != null && current.body.stream()
                                    .allMatch(item -> item.getText().trim().isEmpty())
                                    && current.tables.isEmpty()
                                    && level > current.level) current.headingOnlyParent = true;
                            current = new Module(paragraph, level);
                            modules.add(current);
                        } else if (current != null) {
                            current.body.add(paragraph);
                        }
                    } else if (child instanceof Table && current != null) {
                        for (int index = 0; index < allTables.getCount(); index++) {
                            if (allTables.get(index) == child && tableIndex.containsKey(index)) {
                                current.tables.add(tableIndex.get(index));
                                break;
                            }
                        }
                    }
                }
            }
            // 没有标题样式时以首个非空段落为锚点，保证后续操作仍指向原文位置。
            if (modules.isEmpty()) {
                Module fallback = null;
                for (int sectionIndex = 0; sectionIndex < document.getSections().getCount(); sectionIndex++) {
                    NodeCollection children = document.getSections().get(sectionIndex)
                            .getBody().getChildNodes(NodeType.ANY, false);
                    for (int childIndex = 0; childIndex < children.getCount(); childIndex++) {
                        Node child = children.get(childIndex);
                        if (child instanceof Paragraph) {
                            SourceParagraphSnapshot paragraph = paragraphIndex.get(
                                    "paragraph-s" + sectionIndex + "-b" + childIndex);
                            if (paragraph == null || paragraph.getText().trim().isEmpty()) continue;
                            if (fallback == null) fallback = new Module(paragraph, OutlineLevel.LEVEL_1);
                            else fallback.body.add(paragraph);
                        } else if (child instanceof Table && fallback != null) {
                            for (int index = 0; index < allTables.getCount(); index++) {
                                if (allTables.get(index) == child && tableIndex.containsKey(index)) {
                                    fallback.tables.add(tableIndex.get(index));
                                    break;
                                }
                            }
                        }
                    }
                }
                if (fallback == null) throw new IllegalArgumentException("uploaded DOCX has no text anchor");
                modules.add(fallback);
            }
            return List.copyOf(modules);
        } catch (Exception failure) {
            throw new IllegalArgumentException("failed to build source DOCX heading modules", failure);
        }
    }

    /** 一个 Word 标题以及其后的正文和表格。 */
    public static final class Module {
        private final SourceParagraphSnapshot heading;
        private final int level;
        private boolean headingOnlyParent;
        private final List<SourceParagraphSnapshot> body = new ArrayList<>();
        private final List<SourceTableSnapshot> tables = new ArrayList<>();

/**
         * 定位章节在源文件中的标题。
         * @return 当前章节的标题段落或首个文字锚点
         */
        public SourceParagraphSnapshot getHeading() { return heading; }

/**
         * 读取显示标题。
         * @return 标题原文
         */
        public String getTitle() { return heading.getText(); }

/**
         * 判断是否是仅划分层级的父章节。
         * @return 仅含子标题而没有正文和表格时为真
         */
        public boolean isHeadingOnlyParent() { return headingOnlyParent; }

/**
         * 按文档顺序读取正文。
         * @return 章节内的正文段落
         */
        public List<SourceParagraphSnapshot> getBody() { return List.copyOf(body); }

/**
         * 按文档顺序读取表格。
         * @return 章节内的表格
         */
        public List<SourceTableSnapshot> getTables() { return List.copyOf(tables); }

        private Module(SourceParagraphSnapshot heading, int level) {
            this.heading = heading;
            this.level = level;
        }

    }
}
