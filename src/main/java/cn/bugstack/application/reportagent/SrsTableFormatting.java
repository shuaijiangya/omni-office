package cn.bugstack.application.reportagent;

import com.aspose.words.*;
import java.awt.Color;
import java.util.HashSet;
import java.util.Set;

/** Final SRS layout rules, applied only to the generated document, before pagination. */
final class SrsTableFormatting {
    private SrsTableFormatting() {}

    static void apply(Document doc) throws Exception {
        Set<String> cleared = new HashSet<>();
        for (Object node : doc.getChildNodes(NodeType.TABLE, true)) {
            Table table = (Table) node;
            // Word can reapply header and band colors even after clearing direct cell shading.
            Style style = table.getStyle();
            while (style instanceof TableStyle && cleared.add(style.getName())) {
                TableStyle ts = (TableStyle) style;
                ts.getShading().clearFormatting();
                for (ConditionalStyle part : ts.getConditionalStyles()) {
                    part.getShading().clearFormatting();
                    part.getParagraphFormat().getShading().clearFormatting();
                    clearTextFill(part.getFont());
                }
                String base = style.getBaseStyleName();
                style = base == null || base.isEmpty() ? null : doc.getStyles().get(base);
            }
            table.clearShading();
            for (Row row : table.getRows()) for (Cell cell : row.getCells()) {
                cell.getCellFormat().setVerticalAlignment(CellVerticalAlignment.CENTER);
                for (Paragraph p : cell.getParagraphs()) {
                    ParagraphFormat format = p.getParagraphFormat();
                    format.setAlignment(ParagraphAlignment.CENTER);
                    format.setLeftIndent(0);
                    format.setRightIndent(0);
                    format.setFirstLineIndent(0);
                    format.getShading().clearFormatting();
                    for (Run run : p.getRuns()) clearTextFill(run.getFont());
                }
            }
        }
    }

    private static void clearTextFill(Font font) {
        font.getShading().clearFormatting();
        // A template with white text on a colored header must remain legible on plain paper.
        if (Color.WHITE.equals(font.getColor())) font.setColor(Color.BLACK);
    }
}
