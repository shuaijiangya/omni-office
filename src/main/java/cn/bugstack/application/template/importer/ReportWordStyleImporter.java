package cn.bugstack.application.template.importer;

import cn.bugstack.application.completion.SourceDocxStructureExtractor;
import cn.bugstack.office.docx.style.WordStyleTemplate;
import cn.bugstack.office.docx.style.FormFormatStandard;
import com.aspose.words.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Builds a content-free report template from native Word styles and representative formatted paragraphs. */
public final class ReportWordStyleImporter {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Map<String, String> ROLES = roles();
    private static final Pattern HEADING_NAME = Pattern.compile("(?i)^(?:heading|标题)\\s*([1-9])$");
    private static final Pattern DECIMAL_HEADING = Pattern.compile("^(\\d+(?:\\.\\d+){1,8})[、.．\\s]+\\S.*");
    private static final Pattern CHAPTER = Pattern.compile("^第[零〇一二三四五六七八九十百千0-9]+([章节])\\s*.*");
    private static final Pattern CAPTION = Pattern.compile("^(图|表|Figure|Table)\\s*[0-9一二三四五六七八九十]+.*", Pattern.CASE_INSENSITIVE);
    private static final Pattern CAPTION_NUMBER = Pattern.compile("^(?:图|表|Figure|Table)\\s*[0-9]+(-[0-9]+)?\\s+", Pattern.CASE_INSENSITIVE);

    public static final class Result {
        public final ObjectNode description;
        public final byte[] document;
        private Result(ObjectNode description, byte[] document) {
            this.description = description;
            this.document = document;
        }
    }

    private static Map<String, String> roles() {
        Map<String, String> names = new LinkedHashMap<>();
        names.put("title", "Title");
        names.put("subtitle", "Subtitle");
        for (int i = 1; i <= 9; i++) names.put("heading" + i, "Heading " + i);
        names.put("body", "Body Text");
        names.put("table", "Table Grid");
        names.put("figure", "Report Figure");
        names.put("tableHeader", "Report Table Header");
        names.put("tableBody", "Report Table Body");
        names.put("figureCaption", "Caption");
        names.put("tableCaption", "Table Caption");
        names.put("tocTitle", "TOC Heading");
        names.put("header", "Header");
        names.put("footer", "Footer");
        return names;
    }

    public Result parse(Path path) {
        return parse(path, "SRS");
    }

    public Result parse(Path path, String category) {
        WordStyleTemplate referenceTemplate = WordStyleTemplate.valueOf(category);
        if (!category.equals(referenceTemplate.category())) throw new IllegalArgumentException("Unknown form category " + category);
        Document source = new SourceDocxStructureExtractor().openValidated(path);
        try (InputStream base = referenceTemplate.open()) {
            // Looking up an absent built-in by name creates it in Aspose's collection.
            // Capture only the styles already present before merging or inspecting paragraphs.
            Map<String, Style> sourceStyles = new LinkedHashMap<>();
            for (Style style : source.getStyles()) sourceStyles.put(style.getName(), style);
            Document blank = new Document(base);
            ObjectNode expected = JSON.createObjectNode();
            var referenceRules = FormFormatStandard.rules(category);
            for (String role : ROLES.keySet()) {
                if (!referenceRules.has(role)) continue;
                Style reference = blank.getStyles().get(ROLES.get(role));
                ObjectNode def = expected.putObject(role);
                describeFont(reference.getFont(), def.putObject("font"));
                describeParagraph(reference.getParagraphFormat(), def.putObject("paragraph"));
            }
            blank.copyStylesFromTemplate(source);
            copyTheme(source.getTheme(), blank.getTheme());
            ObjectNode result = JSON.createObjectNode().put("schemaVersion", "1.0");
            ObjectNode layout = result.putObject("layout").put("styleProfile", "ASSESSMENT_WORD");
            ObjectNode selections = layout.putObject("wordStyles");
            ObjectNode definitions = result.putObject("templateStyles");
            ArrayNode issues = result.putArray("reviewIssues");
            Samples samples = new Samples();
            int bodySection = collect(source, samples);
            // Use the body section for the global header and footer. The TOC can have its own numbering.
            Samples bodyParts = new Samples();
            Section body = source.getSections().get(bodySection);
            for (int type : new int[]{HeaderFooterType.HEADER_PRIMARY, HeaderFooterType.FOOTER_PRIMARY}) {
                HeaderFooter part = effectivePart(body, type);
                if (part != null) collectPart(part, bodyParts);
            }
            for (Field field : source.getRange().getFields()) {
                if (!(field instanceof FieldToc)) continue;
                Section section = (Section) field.getStart().getAncestor(NodeType.SECTION);
                describeTocNumbering(section, result.putObject("tocPage"), issues);
                String range = ((FieldToc) field).getHeadingLevelRange();
                if (range != null && range.matches("1-[1-9]")) {
                    int depth = Integer.parseInt(range.substring(2));
                    result.put("tocDepth", depth);
                    layout.put("tableOfContentsDepth", depth);
                }
                break;
            }
            for (Map.Entry<String, String> entry : ROLES.entrySet()) {
                String role = entry.getKey();
                Sample sample = samples.best(role);
                if (bodyParts.formats.containsKey(role)) {
                    var preferred = bodyParts.best(role);
                    for (var choice : bodyParts.formats.get(role).entrySet()) {
                        if (choice.getValue() == preferred) sample = samples.formats.get(role).get(choice.getKey());
                    }
                }
                if ("tableCaption".equals(role) && sample != null) {
                    if (sample.paragraph.getPreviousSibling() instanceof Table) layout.put("tableCaptionPosition", "BELOW");
                    else if (sample.paragraph.getNextSibling() instanceof Table) layout.put("tableCaptionPosition", "ABOVE");
                }
                if (("tableCaption".equals(role) || "figureCaption".equals(role)) && sample != null) {
                    Matcher number = CAPTION_NUMBER.matcher(sample.paragraph.toString(SaveFormat.TEXT).strip());
                    if (number.find()) layout.put("captionChapterNumbering", number.group(1) != null);
                }
                Style style;
                String origin;
                if (sample == null) {
                    style = blank.getStyles().get(entry.getValue());
                    origin = sourceStyles.containsKey(entry.getValue()) ? "namedStyle" : "assessmentDefault";
                } else {
                    style = blank.getStyles().get(sample.styleName);
                    origin = sample.origin;
                    if (sample.paragraph != null) style = sampleStyle(blank, role, style, sample);
                    if (samples.distinct(role) > 1) issue(issues, role, "MULTIPLE_FORMATS");
                    if ("inferred".equals(origin)) issue(issues, role, "INFERRED_ROLE");
                }
                selections.put(role, style.getName());
                ObjectNode def = definitions.putObject(role);
                def.put("styleName", style.getName()).put("origin", origin).put("basedOn", style.getBaseStyleName());
                def.put("totalSamples", samples.total(role));
                if (sample != null) {
                    def.put("sourceStyleName", sample.styleName).put("sampleCount", sample.count);
                }
                def.put("type", "table".equals(role) ? "table" : "paragraph");
                describeFont(style.getFont(), def.putObject("font"));
                if ("table".equals(role)) {
                    com.aspose.words.TableStyle ts = (com.aspose.words.TableStyle) style;
                    def.put("conditionalStyles", ts.getConditionalStyles().getCount());
                    def.put("cellPaddingLeftPt", ts.getLeftPadding()).put("cellPaddingRightPt", ts.getRightPadding());
                } else {
                    describeParagraph(style.getParagraphFormat(), def.putObject("paragraph"));
                }
            }
            // These named styles have direct editor groups but are not renderer role selections.
            ObjectNode extra = result.putObject("formStyles");
            for (Style style : sourceStyles.values()) {
                if (style.getType() != StyleType.PARAGRAPH) continue;
                String role;
                if (style.getStyleIdentifier() == StyleIdentifier.TOC_1) role = "tocEntry";
                else if ("Heading 10".equals(style.getName())) role = "heading10";
                else continue;
                Sample sample = samples.best(role);
                ObjectNode def = extra.putObject(role).put("styleName", style.getName())
                        .put("sourceStyleName", style.getName()).put("totalSamples", samples.total(role));
                Style imported = blank.getStyles().get(style.getName());
                if (sample == null) def.put("origin", "namedStyle");
                else {
                    imported = sampleStyle(blank, role, imported, sample);
                    def.put("origin", sample.origin).put("sampleCount", sample.count);
                    if (samples.distinct(role) > 1) issue(issues, role, "MULTIPLE_FORMATS");
                }
                describeFont(imported.getFont(), def.putObject("font"));
                describeParagraph(imported.getParagraphFormat(), def.putObject("paragraph"));
            }
            for (int level = 2; level <= 9; level++) {
                Sample entry = samples.best("tocEntry" + level);
                if (entry != null) sampleStyle(blank, "tocEntry" + level, blank.getStyles().get("TOC " + level), entry);
            }
            writePages(source, blank, bodySection, layout, result.putArray("sectionLayouts"), issues);
            compareFormFormat(category, definitions, expected, referenceRules, result.putArray("standardDifferences"));
            result.put("comparisonCategory", category);
            ObjectNode catalog = result.putObject("availableStyles");
            ArrayNode paragraphs = catalog.putArray("paragraphStyles");
            ArrayNode characters = catalog.putArray("characterStyles");
            ArrayNode tables = catalog.putArray("tableStyles");
            for (Style style : blank.getStyles()) {
                if (style.getType() == StyleType.PARAGRAPH) paragraphs.add(style.getName());
                else if (style.getType() == StyleType.CHARACTER) characters.add(style.getName());
                else if (style.getType() == StyleType.TABLE) tables.add(style.getName());
            }
            ByteArrayOutputStream data = new ByteArrayOutputStream();
            blank.save(data, SaveFormat.DOCX);
            return new Result(result, data.toByteArray());
        } catch (Exception e) {
            throw new IllegalArgumentException("could not extract report styles from Word document", e);
        }
    }

    private static void compareFormFormat(String category, ObjectNode definitions, ObjectNode expected,
                                                com.fasterxml.jackson.databind.JsonNode rules, ArrayNode differences) {
        Map<String, String> properties = Map.ofEntries(
                Map.entry("eastAsia", "/font/eastAsia"), Map.entry("latin", "/font/latin"),
                Map.entry("size", "/font/sizePt"), Map.entry("bold", "/font/bold"), Map.entry("color", "/font/color"),
                Map.entry("alignment", "/paragraph/alignment"), Map.entry("lineSpacing", "/paragraph/lineSpacing"),
                Map.entry("spaceBeforePt", "/paragraph/spaceBeforePt"), Map.entry("spaceAfterPt", "/paragraph/spaceAfterPt"),
                Map.entry("indentChars", "/paragraph/leftIndentChars"), Map.entry("indent", "/paragraph/firstLineIndentChars"));
        expected.fieldNames().forEachRemaining(role -> rules.path(role).fieldNames().forEachRemaining(field -> {
            String property = properties.get(field);
            if (property == null || "assessmentDefault".equals(definitions.path(role).path("origin").asText())) return;
            String severity = FormFormatStandard.severity(category, role, field);
            compare(role, property, expected.path(role).at(property), definitions.path(role).at(property), severity, differences);
            if ("indent".equals(field)) {
                String left = "/paragraph/leftIndentChars";
                compare(role, left, expected.path(role).at(left), definitions.path(role).at(left), severity, differences);
            }
        }));
    }

    private static void compare(String role, String property, com.fasterxml.jackson.databind.JsonNode expected,
                                com.fasterxml.jackson.databind.JsonNode actual, String severity, ArrayNode differences) {
        if (!expected.equals(actual)) {
            ObjectNode item = differences.addObject().put("role", role).put("property", property).put("severity", severity);
            item.set("expected", expected);
            item.set("actual", actual);
        }
    }

    private static void copyTheme(Theme from, Theme to) {
        copyThemeFonts(from.getMajorFonts(), to.getMajorFonts());
        copyThemeFonts(from.getMinorFonts(), to.getMinorFonts());
        ThemeColors source = from.getColors(), target = to.getColors();
        target.setAccent1(source.getAccent1());
        target.setAccent2(source.getAccent2());
        target.setAccent3(source.getAccent3());
        target.setAccent4(source.getAccent4());
        target.setAccent5(source.getAccent5());
        target.setAccent6(source.getAccent6());
        target.setDark1(source.getDark1());
        target.setDark2(source.getDark2());
        target.setLight1(source.getLight1());
        target.setLight2(source.getLight2());
        target.setHyperlink(source.getHyperlink());
        target.setFollowedHyperlink(source.getFollowedHyperlink());
    }

    private static void copyThemeFonts(ThemeFonts from, ThemeFonts to) {
        to.setLatin(from.getLatin());
        to.setEastAsian(from.getEastAsian());
        to.setComplexScript(from.getComplexScript());
    }

    private static int collect(Document doc, Samples samples) throws Exception {
        int bodySection = -1;
        for (int i = 0; i < doc.getSections().getCount(); i++) {
            Section section = doc.getSections().get(i);
            for (HeaderFooter part : section.getHeadersFooters()) collectPart(part, samples);
            for (Object node : section.getBody().getChildNodes(NodeType.ANY, true)) {
                if (node instanceof Table && ((Table) node).getAncestor(NodeType.TABLE) == null) {
                    String name = ((Table) node).getStyleName();
                    if (name != null && !name.isEmpty()) samples.addTable(name);
                }
                if (!(node instanceof Paragraph)) continue;
                Paragraph p = (Paragraph) node;
                if (p.getAncestor(NodeType.TABLE) != null) {
                    Row row = (Row) p.getAncestor(NodeType.ROW);
                    if (row != null && !p.toString(SaveFormat.TEXT).trim().isEmpty()) {
                        samples.add(row.isFirstRow() || row.getRowFormat().getHeadingFormat() ? "tableHeader" : "tableBody", p, "content");
                    }
                    continue;
                }
                if (p.getChild(NodeType.SHAPE, 0, false) != null) {
                    samples.add("figure", p, "content");
                    continue;
                }
                if (p.getAncestor(NodeType.SHAPE) != null
                        || p.getAncestor(NodeType.FOOTNOTE) != null) continue;
                String text = p.toString(SaveFormat.TEXT).trim();
                if (text.isEmpty()) continue;
                String role = role(p, text);
                if (role == null) continue;
                boolean inferred = role.startsWith("?");
                if (inferred) role = role.substring(1);
                if (bodySection < 0 && role.startsWith("heading")) bodySection = i;
                samples.add(role, p, inferred ? "inferred" : "content");
            }
        }
        return Math.max(0, bodySection);
    }

    private static void collectPart(HeaderFooter part, Samples samples) throws Exception {
        String role = part.isHeader() ? "header" : "footer";
        for (Object node : part.getChildNodes(NodeType.PARAGRAPH, true)) {
            Paragraph p = (Paragraph) node;
            if (!p.toString(SaveFormat.TEXT).trim().isEmpty() || p.getRange().getFields().getCount() > 0
                    || p.getChild(NodeType.SHAPE, 0, true) != null) samples.add(role, p, "content");
        }
    }

    private static HeaderFooter effectivePart(Section section, int type) throws Exception {
        for (Section s = section; s != null; s = (Section) s.getPreviousSibling()) {
            HeaderFooter part = s.getHeadersFooters().getByHeaderFooterType(type);
            if (part != null && !part.isLinkedToPrevious()) return part;
        }
        return null;
    }

    private static void describeTocNumbering(Section section, ObjectNode out, ArrayNode issues) throws Exception {
        int style = section.getPageSetup().getPageNumberStyle();
        search: for (int type : new int[]{HeaderFooterType.FOOTER_PRIMARY, HeaderFooterType.HEADER_PRIMARY,
                HeaderFooterType.FOOTER_FIRST, HeaderFooterType.HEADER_FIRST, HeaderFooterType.FOOTER_EVEN, HeaderFooterType.HEADER_EVEN}) {
            HeaderFooter part = effectivePart(section, type);
            if (part == null) continue;
            for (Field field : part.getRange().getFields()) {
                if (field.getType() != FieldType.FIELD_PAGE) continue;
                for (int code : field.getFormat().getGeneralFormats()) {
                    if (code == GeneralFormat.ARABIC) style = NumberStyle.ARABIC;
                    if (code == GeneralFormat.UPPERCASE_ROMAN) style = NumberStyle.UPPERCASE_ROMAN;
                    if (code == GeneralFormat.LOWERCASE_ROMAN) style = NumberStyle.LOWERCASE_ROMAN;
                }
                int align = field.getStart().getParentParagraph().getParagraphFormat().getAlignment();
                for (String name : java.util.List.of("左对齐", "居中对齐", "右对齐", "两端对齐")) {
                    if (align == FormFormatStandard.alignment(name)) out.put("pageNumberAlignment", name);
                }
                break search;
            }
        }
        for (var entry : FormFormatStandard.PAGE_NUMBER_STYLES.entrySet()) {
            if (entry.getValue() == style) out.put("pageNumberFormat", entry.getKey());
        }
        if (!out.has("pageNumberFormat")) issue(issues, "toc", "UNSUPPORTED_PAGE_NUMBER_FORMAT");
    }

    static String role(Paragraph p, String text) {
        ParagraphFormat f = p.getParagraphFormat();
        String name = f.getStyleName();
        int id = f.getStyleIdentifier();
        if (id == StyleIdentifier.TITLE) return "title";
        if (id == StyleIdentifier.SUBTITLE) return "subtitle";
        if (id == StyleIdentifier.TOC_HEADING) return "tocTitle";
        if (id >= StyleIdentifier.TOC_1 && id <= StyleIdentifier.TOC_9) {
            int level = id - StyleIdentifier.TOC_1 + 1;
            return level == 1 ? "tocEntry" : "tocEntry" + level;
        }
        if (text.matches("目\\s*录")) return "?tocTitle";
        if (name.matches("(?i)TOC\\s*[1-9]") || "Report Figure".equals(name)) return null;
        if (f.getOutlineLevel() >= OutlineLevel.LEVEL_1 && f.getOutlineLevel() <= OutlineLevel.LEVEL_9)
            return "heading" + (f.getOutlineLevel() + 1);
        Matcher namedHeading = HEADING_NAME.matcher(name);
        if (namedHeading.matches()) return "heading" + namedHeading.group(1);
        if ("Heading 10".equals(name)) return "heading10";
        if ("Table Caption".equalsIgnoreCase(name)) return "tableCaption";
        Matcher caption = CAPTION.matcher(text);
        if (caption.matches() && (id == StyleIdentifier.CAPTION || text.length() < 100)) {
            String label = caption.group(1);
            String role = label.equals("表") || label.equalsIgnoreCase("Table") ? "tableCaption" : "figureCaption";
            return id == StyleIdentifier.CAPTION ? role : "?" + role;
        }
        if (id == StyleIdentifier.CAPTION)
            return p.getNextSibling() instanceof Table ? "tableCaption" : "figureCaption";
        if (p.getListFormat().isListItem()) return null;
        if (text.length() <= 80) {
            if (text.matches("^[一二三四五六七八九十百]+、.{1,45}")) return "?heading1";
            if (text.matches("^[（(][一二三四五六七八九十百]+[）)].{1,45}")) return "?heading2";
            Matcher chapter = CHAPTER.matcher(text);
            if (chapter.matches()) return chapter.group(1).equals("章") ? "?heading1" : "?heading2";
            Matcher number = DECIMAL_HEADING.matcher(text);
            if (number.matches()) return "?heading" + number.group(1).split("\\.").length;
        }
        return "body";
    }

    private static final class Sample {
        final String styleName;
        final String origin;
        final Paragraph paragraph;
        final Font font;
        int count;
        Sample(String styleName, String origin, Paragraph p, Font font) {
            this.styleName = styleName;
            this.origin = origin;
            this.paragraph = p;
            this.font = font;
        }
    }

    private static final class Samples {
        final Map<String, Map<ObjectNode, Sample>> formats = new LinkedHashMap<>();

        void add(String role, Paragraph p, String origin) {
            Font font = p.getParagraphFormat().getStyle().getFont();
            int longest = 0;
            for (Run run : p.getRuns()) {
                int length = run.getText().trim().length();
                if (length > longest) {
                    longest = length;
                    font = run.getFont();
                }
            }
            ObjectNode key = JSON.createObjectNode().put("style", p.getParagraphFormat().getStyleName()).put("origin", origin);
            describeFont(font, key.putObject("font"));
            describeParagraph(p.getParagraphFormat(), key.putObject("paragraph"));
            put(role, key, new Sample(p.getParagraphFormat().getStyleName(), origin, p, font));
        }

        void addTable(String styleName) {
            put("table", JSON.createObjectNode().put("style", styleName), new Sample(styleName, "content", null, null));
        }

        void put(String role, ObjectNode key, Sample sample) {
            formats.computeIfAbsent(role, ignored -> new LinkedHashMap<>()).computeIfAbsent(key, ignored -> sample).count++;
        }

        int distinct(String role) { return formats.get(role).size(); }

        int total(String role) {
            return formats.getOrDefault(role, java.util.Collections.emptyMap()).values().stream()
                    .mapToInt(sample -> sample.count).sum();
        }

        Sample best(String role) {
            Sample best = null;
            for (Sample s : formats.getOrDefault(role, java.util.Collections.emptyMap()).values()) {
                if (best == null || ("inferred".equals(best.origin) && !"inferred".equals(s.origin))
                        || (s.origin.equals(best.origin) && s.count > best.count)) best = s;
            }
            return best;
        }
    }

    private static Style sampleStyle(Document blank, String role, Style base, Sample sample) {
        Font f = sample.font;
        ParagraphFormat p = sample.paragraph.getParagraphFormat();
        ObjectNode actual = JSON.createObjectNode(), named = JSON.createObjectNode();
        describeFont(f, actual.putObject("font"));
        describeParagraph(p, actual.putObject("paragraph"));
        describeFont(base.getFont(), named.putObject("font"));
        describeParagraph(base.getParagraphFormat(), named.putObject("paragraph"));
        int outlineLevel = role.startsWith("heading") ? Integer.parseInt(role.substring("heading".length())) - 1 : p.getOutlineLevel();
        if (actual.equals(named) && outlineLevel == base.getParagraphFormat().getOutlineLevel()) return base;
        Style style = base;
        if (ROLES.containsKey(role)) {
            style = blank.getStyles().addCopy(base);
            String name = "Report " + role;
            for (int n = 2; blank.getStyles().get(name) != null; n++) name = "Report " + role + " " + n;
            style.setName(name);
        }
        Font target = style.getFont();
        target.setNameAscii(f.getNameAscii());
        target.setNameOther(f.getNameOther());
        target.setNameFarEast(f.getNameFarEast());
        target.setSize(f.getSize());
        target.setColor(f.getColor());
        target.setBold(f.getBold());
        target.setItalic(f.getItalic());
        target.setUnderline(f.getUnderline());
        ParagraphFormat format = style.getParagraphFormat();
        format.setAlignment(p.getAlignment());
        format.setFirstLineIndent(p.getFirstLineIndent());
        format.setLeftIndent(p.getLeftIndent());
        format.setRightIndent(p.getRightIndent());
        format.setCharacterUnitFirstLineIndent(p.getCharacterUnitFirstLineIndent());
        format.setCharacterUnitLeftIndent(p.getCharacterUnitLeftIndent());
        format.setCharacterUnitRightIndent(p.getCharacterUnitRightIndent());
        format.setSpaceBefore(p.getSpaceBefore());
        format.setSpaceAfter(p.getSpaceAfter());
        format.setLineSpacingRule(p.getLineSpacingRule());
        format.setLineSpacing(p.getLineSpacing());
        format.setKeepTogether(p.getKeepTogether());
        format.setKeepWithNext(p.getKeepWithNext());
        format.setPageBreakBefore(p.getPageBreakBefore());
        format.setOutlineLevel(outlineLevel);
        return style;
    }

    private static void describeFont(Font f, ObjectNode out) {
        out.put("eastAsia", f.getNameFarEast()).put("latin", f.getNameAscii()).put("sizePt", f.getSize())
                .put("bold", f.getBold()).put("italic", f.getItalic()).put("underline", Underline.toString(f.getUnderline()));
        java.awt.Color color = f.getColor();
        if (color != null) out.put("color", String.format(Locale.ROOT, "#%06X", color.getRGB() & 0xffffff));
    }

    private static void describeParagraph(ParagraphFormat p, ObjectNode out) {
        out.put("alignment", ParagraphAlignment.toString(p.getAlignment()).toLowerCase(Locale.ROOT))
                .put("firstLineIndentPt", p.getFirstLineIndent()).put("firstLineIndentChars", p.getCharacterUnitFirstLineIndent())
                .put("leftIndentPt", p.getLeftIndent()).put("rightIndentPt", p.getRightIndent())
                .put("leftIndentChars", p.getCharacterUnitLeftIndent()).put("rightIndentChars", p.getCharacterUnitRightIndent())
                .put("keepWithNext", p.getKeepWithNext()).put("keepTogether", p.getKeepTogether())
                .put("pageBreakBefore", p.getPageBreakBefore());
        if (p.getOutlineLevel() < OutlineLevel.BODY_TEXT) out.put("outlineLevel", p.getOutlineLevel() + 1);
        FormFormatStandard.describeSpacing(p, out);
    }

    private static void writePages(Document source, Document blank, int selected, ObjectNode layout,
                                   ArrayNode sections, ArrayNode issues) {
        PageSetup page = source.getSections().get(selected).getPageSetup();
        for (Section s : source.getSections()) {
            PageSetup p = s.getPageSetup();
            int sectionIndex = sections.size();
            ObjectNode entry = sections.addObject().put("sectionIndex", sectionIndex).put("selected", sectionIndex == selected);
            entry.put("widthPt", p.getPageWidth()).put("heightPt", p.getPageHeight());
            margins(p, entry);
            if (p.getPageWidth() != page.getPageWidth() || p.getPageHeight() != page.getPageHeight()
                    || p.getTopMargin() != page.getTopMargin() || p.getBottomMargin() != page.getBottomMargin()
                    || p.getLeftMargin() != page.getLeftMargin() || p.getRightMargin() != page.getRightMargin()) {
                if (!issues.findValuesAsText("code").contains("MIXED_SECTION_LAYOUTS")) issue(issues, "layout", "MIXED_SECTION_LAYOUTS");
            }
        }
        String paper = PaperSize.toString(page.getPaperSize()).toUpperCase(Locale.ROOT);
        if (!java.util.Set.of("A4", "A3", "LETTER").contains(paper)) {
            paper = "A4";
            issue(issues, "layout", "UNSUPPORTED_PAPER_SIZE");
        }
        layout.put("paperSize", paper).put("orientation", page.getOrientation() == Orientation.LANDSCAPE ? "LANDSCAPE" : "PORTRAIT");
        margins(page, layout);
        PageSetup target = blank.getFirstSection().getPageSetup();
        target.setPaperSize("A3".equals(paper) ? PaperSize.A3 : "LETTER".equals(paper) ? PaperSize.LETTER : PaperSize.A4);
        target.setOrientation(page.getOrientation());
        for (String edge : new String[]{"top", "bottom", "left", "right"}) {
            String key = edge + "MarginPoints";
            double v = layout.path(key).asDouble();
            if (v < 0 || v > 288) {
                layout.remove(key);
                issue(issues, key, "UNSUPPORTED_MARGIN");
            }
        }
        target.setTopMargin(layout.path("topMarginPoints").asDouble(72));
        target.setBottomMargin(layout.path("bottomMarginPoints").asDouble(72));
        target.setLeftMargin(layout.path("leftMarginPoints").asDouble(72));
        target.setRightMargin(layout.path("rightMarginPoints").asDouble(72));
    }

    private static void margins(PageSetup p, ObjectNode out) {
        out.put("topMarginPoints", p.getTopMargin()).put("bottomMarginPoints", p.getBottomMargin())
                .put("leftMarginPoints", p.getLeftMargin()).put("rightMarginPoints", p.getRightMargin());
    }

    private static void issue(ArrayNode issues, String role, String code) {
        issues.addObject().put("role", role).put("code", code);
    }
}
