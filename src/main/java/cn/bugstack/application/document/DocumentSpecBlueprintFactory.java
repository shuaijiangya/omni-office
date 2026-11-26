package cn.bugstack.application.document;

import cn.bugstack.export.definition.ReportBlueprint;
import cn.bugstack.export.definition.ReportLayout;
import cn.bugstack.export.definition.ReportStyleProfile;
import cn.bugstack.protocol.document.DocumentLayoutSpec;
import cn.bugstack.protocol.document.DocumentSpec;
import cn.bugstack.office.docx.style.StyleProfile;
import cn.bugstack.office.docx.style.WordStyleTemplate;
import cn.bugstack.protocol.document.DocumentStyleProfile;
import cn.bugstack.office.docx.model.DocxPageOrientation;
import cn.bugstack.office.docx.model.DocxPaperSize;

/**
 * 将 DocumentSpec 的公开版式选项转换为现有报告蓝图。
 */
public final class DocumentSpecBlueprintFactory {

    public ReportBlueprint create(DocumentSpec spec) {
        if (spec == null || spec.getMetadata() == null || spec.getLayout() == null) {
            throw new IllegalArgumentException("document spec metadata and layout must not be null");
        }
        DocumentLayoutSpec source = spec.getLayout();
        ReportLayout.Builder layout = ReportLayout.builder()
                .styleProfile(styleProfile(source))
                .headingNumberingEnabled(source.isHeadingNumberingEnabled())
                .bodyTitle(source.isBodyTitleEnabled())
                .pageNumberFooter(source.isPageNumberFooterEnabled())
                .modulePageNumberStart(source.getBodyPageNumberStart())
                .pageSetup(DocxPaperSize.valueOf(source.getPaperSize()),
                        DocxPageOrientation.valueOf(source.getOrientation()),
                        source.getTopMarginPoints(), source.getRightMarginPoints(),
                        source.getBottomMarginPoints(), source.getLeftMarginPoints());
        if (source.getTableOfContentsDepth() != null) {
            layout.tableOfContents(source.getTableOfContentsDepth());
        }
        if (hasText(source.getHeaderText())) {
            layout.header(source.getHeaderText());
        } else if (source.getFormFormat() != null) {
            for (var region : source.getFormFormat().path("regions")) {
                if ("页眉".equals(region.path("area").asText()) && "整个区域".equals(region.path("scope").asText())) {
                    layout.header(spec.getMetadata().getTitle());
                    break;
                }
            }
        }
        if (hasText(source.getFooterText())) {
            layout.footer(source.getFooterText());
        }
        if (spec.getCover() != null) {
            layout.cover(spec.getCover().getDocumentName(), spec.getCover().getProjectName(),
                    spec.getCover().getVersion());
        }
        spec.getRevisionHistory().forEach(item -> layout.revision(
                item.getVersion(), item.getDate(), item.getDescription(), item.getAuthor()));
        spec.getApprovals().forEach(item -> layout.approval(item.getRole(), item.getPerson(), item.getDate()));
        return ReportBlueprint.builder("dynamic-document", "Dynamic Document", spec.getSchemaVersion())
                .title(spec.getMetadata().getTitle())
                .metadata(spec.getMetadata().getAuthor(), spec.getMetadata().getSubject())
                .layout(layout.build())
                .build();
    }

    private boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }

    private StyleProfile styleProfile(DocumentLayoutSpec layout) {
        DocumentStyleProfile profile = layout.getStyleProfile();
        if (profile.usesWordTemplate()) {
            WordStyleTemplate base = WordStyleTemplate.valueOf(profile.name());
            if (layout.getFormFormat() != null || layout.getResolvedStyleTemplate() != null || layout.getCaptionChapterNumbering() != null) {
                var imported = layout.getResolvedStyleTemplate();
                var selected = java.util.Map.copyOf(layout.getWordStyles());
                com.fasterxml.jackson.databind.JsonNode format = layout.getFormFormat() == null ? null : layout.getFormFormat().deepCopy();
                Boolean chapterNumbers = layout.getCaptionChapterNumbering();
                return () -> {
                    var registry = new cn.bugstack.office.docx.style.StyleRegistry(base, selected, imported, format);
                    registry.setCaptionChapterNumbering(chapterNumbers);
                    return registry;
                };
            }
            return base.withStyles(layout.getWordStyles());
        }
        return ReportStyleProfile.valueOf(profile.name());
    }
}
