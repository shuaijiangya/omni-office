package cn.bugstack.application.template;

import cn.bugstack.office.docx.style.FormFormatStandard;
import cn.bugstack.protocol.document.DocumentCoverSpec;
import cn.bugstack.protocol.document.DocumentLayoutSpec;
import cn.bugstack.protocol.document.DocumentSpec;
import cn.bugstack.protocol.document.SectionSpec;
import cn.bugstack.protocol.document.block.ParagraphBlockSpec;
import cn.bugstack.protocol.document.block.SubsectionBlockSpec;
import cn.bugstack.protocol.document.block.TableBlockSpec;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/** Sample content has no inline formatting. The selected Word template supplies its styles. */
public final class WordStyleSampleReport {
    private WordStyleSampleReport() {}

    public static DocumentSpec create(DocumentLayoutSpec layout) {
        var random = ThreadLocalRandom.current();
        int total = random.nextInt(25, 61);
        int missingDate = random.nextInt(1, 6);
        int missingOwner = random.nextInt(1, 5);
        int complete = total - missingDate - missingOwner;
        DocumentSpec spec = new DocumentSpec();
        spec.setLayout(layout);
        String title = "归档质量评估报告（示例）";
        spec.getMetadata().setTitle(title);
        DocumentCoverSpec cover = new DocumentCoverSpec();
        cover.setDocumentName(title);
        cover.setProjectName("项目记录抽查");
        cover.setVersion("1.0");
        spec.setCover(cover);

        SectionSpec results = new SectionSpec("归档记录抽查");
        results.addBlock(new ParagraphBlockSpec("本次抽取 " + total + " 份项目记录，逐份核对归档日期和经办人。"
                + "其中 " + complete + " 份两个字段均已填写，" + (total - complete) + " 份需要补录。"));
        TableBlockSpec table = new TableBlockSpec();
        table.setCaption("归档字段核对结果");
        table.setHeaders(List.of("核对结果", "记录数（份）", "处理意见"));
        table.setRows(List.of(List.of("字段完整", String.valueOf(complete), "保留原记录"),
                List.of("缺少归档日期", String.valueOf(missingDate), "对照交接单补录"),
                List.of("缺少经办人", String.valueOf(missingOwner), "由归档人员核实签名")));
        ParagraphBlockSpec followUp = new ParagraphBlockSpec("补录完成后，复核人员按记录编号回查交接单，登记复核日期后归档。");
        Integer depth = layout.getFormFormat() == null ? null
                : FormFormatStandard.enabledDepth(layout.getFormFormat().at("/rules/headings/depth"));
        if (Integer.valueOf(1).equals(depth)) results.addBlock(table).addBlock(followUp);
        else {
            SubsectionBlockSpec fields = new SubsectionBlockSpec("字段完整性").addBlock(table).addBlock(followUp);
            if (depth == null || depth >= 3) {
                fields.addBlock(new SubsectionBlockSpec("补录复核")
                        .addBlock(new ParagraphBlockSpec("复核通过后，在归档台账中记录复核人和完成日期。")));
            }
            results.addBlock(fields);
        }
        return spec.addSection(results);
    }
}
