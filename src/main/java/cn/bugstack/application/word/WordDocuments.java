package cn.bugstack.application.word;

import cn.bugstack.office.docx.render.AsposeWordsLicenseLoader;
import cn.bugstack.office.docx.style.StyleRegistry;
import cn.bugstack.office.docx.style.FormFormatStandard;
import cn.bugstack.office.docx.style.WordStyleTemplate;
import com.aspose.words.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import javax.imageio.ImageIO;
import javax.imageio.stream.ImageInputStream;
import java.io.*;
import java.nio.file.Path;
import java.util.*;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Converts the approved, ordered draft blocks to and from Word. No source-specific content generation. */
public final class WordDocuments {
    private static final JsonNodeFactory JSON=JsonNodeFactory.instance;
    private static final int MAX_UPLOAD=32*1024*1024, MAX_EXPANDED=160*1024*1024, MAX_IMAGE=12*1024*1024;
    private static final int MAX_BLOCKS=20000, MAX_CELLS=120000, MAX_TEXT=4_000_000;
    private WordDocuments() {}

    /**
     * 判断规格表中的标识列，以便在窄列为编号预留空间。
     * @param title 列标题
     * @return 是否为已知的编号列
     */
    public static boolean identifierColumn(String title) {
        return title != null && title.strip().matches("(?i)(需求|验证|用例|测试用例)(编号|标识|ID)");
    }

    /**
     * 从 Word 提取按正文顺序排列的标题、段落、表格和图像。
     * @param bytes 原文件内容，最大 32 MiB
     * @param filename 上传文件名，扩展名必须与内容格式一致
     * @return 包含标题及 blocks 数组的结构化文档
     * @throws IllegalArgumentException 文件为空、超限或格式不符
     * @throws IOException 文档解析失败
     */
    public static ObjectNode parse(byte[] bytes,String filename) throws IOException {
        if(bytes==null || bytes.length==0 || bytes.length>MAX_UPLOAD)throw new IllegalArgumentException("Word 文件大小须在 1 字节至 32 MiB 之间");
        String name=filename==null?"":filename.toLowerCase(Locale.ROOT);
        if(!name.endsWith(".docx") && !name.endsWith(".doc")) throw new IllegalArgumentException("请选择 DOCX 或 DOC 文件");
        if(name.endsWith(".docx"))checkPackage(bytes);
        try {
            AsposeWordsLicenseLoader.applyConfiguredLicense();
            var options=new LoadOptions();options.setResourceLoadingCallback(args->ResourceLoadingAction.SKIP);
            var document=new Document(new ByteArrayInputStream(bytes),options);
            if(document.getOriginalLoadFormat()!=LoadFormat.DOCX && document.getOriginalLoadFormat()!=LoadFormat.DOC)
                throw new IllegalArgumentException("文件内容与 Word 格式不符");
            return parseDocument(document,Path.of(filename).getFileName().toString().replaceFirst("(?i)\\.docx?$",""));
        } catch(IllegalArgumentException|IOException e){throw e;}
        catch(Exception e){throw new IOException("无法解析 Word 文档",e);}
    }

    private static void checkPackage(byte[] bytes) throws IOException {
        int entries=0;long expanded=0;boolean main=false;
        try(var zip=new ZipInputStream(new ByteArrayInputStream(bytes))) {
            byte[] buf=new byte[8192];
            for(ZipEntry e;(e=zip.getNextEntry())!=null;) {
                if(++entries>10000)throw new IllegalArgumentException("文档包文件数过多");
                if(e.getName().equals("word/document.xml"))main=true;
                for(int n;(n=zip.read(buf))!=-1;) {
                    expanded+=n;
                    if(expanded>MAX_EXPANDED)throw new IllegalArgumentException("文档解压后过大");
                }
            }
        }
        if(!main)throw new IllegalArgumentException("文件缺少 Word 正文");
    }

    private static ObjectNode parseDocument(Document doc,String filename) throws Exception {
        Set<Table> tocTables=Collections.newSetFromMap(new IdentityHashMap<>());
        Set<Paragraph> tocFields=Collections.newSetFromMap(new IdentityHashMap<>());
        List<Field> fields=new ArrayList<>();
        for(Field f:doc.getRange().getFields())if(f instanceof FieldToc)fields.add(f);
        for(Field f:fields) {
            Paragraph start=(Paragraph)f.getStart().getAncestor(NodeType.PARAGRAPH);
            tocFields.add(start);
            Table host=(Table)start.getAncestor(NodeType.TABLE);
            if(host!=null)tocTables.add(host);
            f.remove();
        }
        Object[] controls=doc.getChildNodes(NodeType.STRUCTURED_DOCUMENT_TAG,true).toArray();
        for(Object control:controls)((StructuredDocumentTag)control).removeSelfOnly();
        var draft=JSON.objectNode();ArrayNode blocks=draft.putArray("blocks");
        boolean atFront=true;double titleSize=0;ObjectNode titleBlock=null;
        ObjectNode contents=null;
        boolean breakBefore=false;
        Map<String,String> cachedEntries=new LinkedHashMap<>();
        for(Field f:doc.getRange().getFields())if(f instanceof FieldTC && "A".equals(((FieldTC)f).getTypeIdentifier())) {
            String entry=((FieldTC)f).getText();
            if(entry!=null && entry.contains("　"))cachedEntries.put(entry.substring(0,entry.indexOf('　')),entry.substring(entry.indexOf('　')+1));
        }
        for(Section section:doc.getSections())for(Node node=section.getBody().getFirstChild();node!=null;node=node.getNextSibling()) {
            if(node instanceof Table) {
                ObjectNode table=readTable((Table)node);
                if(tocTables.contains(node) || contents!=null && contents==blocks.path(blocks.size()-1) && isContentsTable(table.path("rows"))) {
                    table.put("role","toc").put("title",contents==null?"目录":contents.path("text").asText("目录"));
                    if(tocTables.contains(node)) {
                        ArrayNode rows=table.putArray("rows");
                        rows.addArray().add("章节").add("主要内容").add("页码");
                        cachedEntries.forEach((label,note)->rows.addArray().add(label).add(note).add(""));
                    }
                    if(contents!=null && contents==blocks.path(blocks.size()-1)){
                        if(contents.path("pageBreakBefore").asBoolean())table.put("pageBreakBefore",true);
                        blocks.remove(blocks.size()-1);
                    }
                }
                contents=null;if(breakBefore)table.put("pageBreakBefore",true);
                breakBefore=false;blocks.add(table);atFront=false;
            } else if(node instanceof Paragraph) {
                Paragraph p=(Paragraph)node;String text=plain(p);
                String tight=text.replaceAll("\\s+","");
                boolean tocTitle=tight.equals("目录") || tight.equalsIgnoreCase("contents") || tight.equalsIgnoreCase("tableofcontents");
                if(tocTitle || tocFields.contains(p)) {
                    if(contents==null){contents=blocks.addObject().put("type","paragraph").put("role","toc").put("text",tocTitle?text:"目录");}
                    if(breakBefore)contents.put("pageBreakBefore",true);
                    breakBefore=false;atFront=false;continue;
                }
                int styleId=p.getParagraphFormat().getStyleIdentifier();
                int level=styleId==StyleIdentifier.TITLE || styleId==StyleIdentifier.SUBTITLE ? 0 : level(p);
                if(contents!=null && (isTocEntry(p) || level==0 && text.matches(".*(?:[.．…·]{2,}|\\t).*[0-9ivxlcdmIVXLCDM]+$")))continue;
                if(text.isEmpty() && p.getChildNodes(NodeType.SHAPE,true).getCount()==0) {
                    if(p.getText().indexOf('\f')>=0){atFront=false;breakBefore=true;}
                    continue;
                }
                contents=null;
                if(level>0)atFront=false;
                int before=blocks.size();
                ObjectNode item;
                if(p.getChildNodes(NodeType.SHAPE,true).getCount()!=0 || p.getChildNodes(NodeType.GROUP_SHAPE,true).getCount()!=0) {
                    appendInline(p,blocks,level);atFront=false;
                } else if(!text.isEmpty()) {
                    item=textBlock(blocks,text,level);
                    int style=p.getParagraphFormat().getStyleIdentifier();
                    boolean title=style==StyleIdentifier.TITLE;
                    if(title || atFront && blocks.size()<=8 && text.length()<=120 && p.getParagraphFormat().getAlignment()==ParagraphAlignment.CENTER) {
                        double size=title?10000:p.getRuns().getCount()==0?0:p.getRuns().get(0).getFont().getSize();
                        if(atFront)item.put("role","cover");
                        if((title || size>=16) && size>titleSize){titleSize=size;titleBlock=item;}
                    }
                    if(level==0 && (style==StyleIdentifier.CAPTION || text.matches("^(?:表|图|Figure|Table)\\s*[0-9０-９]+(?:[.．-][0-9０-９]+)*[\\s　：:、].{1,110}$"))) {
                        item.put("role",text.matches("^(?:表|Table).*")?"tableCaption":"figureCaption");
                    }
                }
                if(blocks.size()>before && (breakBefore || p.getParagraphFormat().getPageBreakBefore()))
                    ((ObjectNode)blocks.get(before)).put("pageBreakBefore",true);
                breakBefore=p.getText().indexOf('\f')>=0;
                if(breakBefore)atFront=false;
            }
            if(blocks.size()>MAX_BLOCKS)throw new IllegalArgumentException("文档块数量过多");
        }
        if(titleBlock!=null){titleBlock.put("type","paragraph").remove("level");titleBlock.put("role","title");draft.put("title",titleBlock.path("text").asText());}
        else {
            String title=doc.getBuiltInDocumentProperties().getTitle();
            draft.put("title",title==null || title.isBlank()?filename:title.strip());
        }
        verify(draft);return draft;
    }

    private static int level(Paragraph p) {
        int outline=p.getParagraphFormat().getOutlineLevel();
        return outline>=OutlineLevel.LEVEL_1 && outline<=OutlineLevel.LEVEL_9?outline-OutlineLevel.LEVEL_1+1:0;
    }

    private static String plain(Paragraph p) throws Exception {
        return p.toString(SaveFormat.TEXT).replace("\u0007","").replace("\u000b","\n").replace("\f","").strip();
    }

    private static boolean isTocEntry(Paragraph p) {
        int style=p.getParagraphFormat().getStyleIdentifier();
        return style>=StyleIdentifier.TOC_1 && style<=StyleIdentifier.TOC_9;
    }

    private static boolean isContentsTable(JsonNode rows) {
        if(rows.isEmpty())return false;
        for(JsonNode header:rows.path(0)) {
            String s=header.asText().replaceAll("\\s+","");
            if(s.equals("页码") || s.equalsIgnoreCase("page") || s.equalsIgnoreCase("pages"))return true;
        }
        return false;
    }

    private static ObjectNode textBlock(ArrayNode blocks,String text,int level) {
        ObjectNode result=blocks.addObject().put("type",level>0?"heading":"paragraph").put("text",text);
        if(level>0)result.put("level",level);
        return result;
    }

    private static void appendInline(Paragraph paragraph,ArrayNode blocks,int level) throws Exception {
        StringBuilder text=new StringBuilder();
        int code=0;
        for(Node n=paragraph.getFirstChild();n!=null;n=n.nextPreOrder(paragraph)) {
            if(n.getNodeType()==NodeType.FIELD_START)code++;
            if(n.getNodeType()==NodeType.FIELD_SEPARATOR || n.getNodeType()==NodeType.FIELD_END)code=Math.max(0,code-1);
            if(code>0 || n.getAncestor(NodeType.GROUP_SHAPE)!=null || n.getAncestor(NodeType.SHAPE)!=null)continue;
            if(n instanceof Run)text.append(((Run)n).getText());
            if(n instanceof ShapeBase) {
                if(!text.toString().isBlank()){textBlock(blocks,text.toString().strip(),level);text.setLength(0);level=0;}
                blocks.add(readImage((ShapeBase)n));
            }
        }
        if(!text.toString().isBlank())textBlock(blocks,text.toString().strip(),level);
    }

    private static ObjectNode readImage(ShapeBase drawing) throws Exception {
        byte[] image=null;String mime="image/png";
        if(drawing instanceof Shape && ((Shape)drawing).hasImage()) {
            ImageData data=((Shape)drawing).getImageData();int kind=data.getImageType();
            if(kind==ImageType.PNG || kind==ImageType.JPEG) {
                image=data.getImageBytes();mime=kind==ImageType.PNG?"image/png":"image/jpeg";
            }
        }
        if(image==null) {
            if(drawing.getWidth()*drawing.getHeight()>16_000_000)throw new IllegalArgumentException("图形尺寸过大");
            var output=new ByteArrayOutputStream();
            drawing.getShapeRenderer().save(output,new ImageSaveOptions(SaveFormat.PNG));image=output.toByteArray();
        }
        checkImage(image,mime);
        return JSON.objectNode().put("type","image").put("mime",mime).put("data",Base64.getEncoder().encodeToString(image))
                .put("alt",Objects.toString(drawing.getAlternativeText(),""));
    }

    private static ObjectNode readTable(Table table) throws Exception {
        ObjectNode block=JSON.objectNode().put("type","table");ArrayNode rows=block.putArray("rows");
        for(Row row:table.getRows()) {
            ArrayNode cells=rows.addArray();
            for(Cell cell:row.getCells()) {
                List<String> text=new ArrayList<>();ArrayNode nested=JSON.arrayNode();
                for(Node child=cell.getFirstChild();child!=null;child=child.getNextSibling()) {
                    if(child instanceof Paragraph) {
                        Paragraph p=(Paragraph)child;
                        text.add(plain(p));appendInline(p,nested,0);
                    } else if(child instanceof Table)nested.add(readTable((Table)child));
                }
                String cellText = String.join("\n",text).strip();
                cells.add(cellText);
                boolean complex=false;
                for(JsonNode sub:nested)if(!"paragraph".equals(sub.path("type").asText()))complex=true;
                if (complex) {
                    String key = (rows.size()-1)+","+(cells.size()-1);
                    block.with("cellBlocks").set(key, nested);
                    block.with("cellSourceText").put(key, cellText);
                }
            }
        }
        return block;
    }

    /**
     * 在内存中渲染 Word 预览，禁止加载外部资源。
     * @param word 非空 Word 二进制内容
     * @return PDF 文件字节
     * @throws IllegalArgumentException 文件为空
     * @throws IOException 转换失败
     */
    public static byte[] pdf(byte[] word)throws IOException {
        if (word == null || word.length == 0) throw new IllegalArgumentException("Word 文件不能为空");
        try {
            AsposeWordsLicenseLoader.applyConfiguredLicense();
            var out=new ByteArrayOutputStream();
            var options=new LoadOptions();
            options.setResourceLoadingCallback(args->ResourceLoadingAction.SKIP);
            new Document(new ByteArrayInputStream(word),options).save(out,SaveFormat.PDF);return out.toByteArray();
        }catch(Exception failure){throw new IOException("无法生成报告分页预览",failure);}
    }

    /**
     * 使用指定样式将结构化文档写为 DOCX。
     * @param draft 包含 title 和 blocks 的文档
     * @param styles 样式模板仓库
     * @param templateId 样式模板标识
     * @return DOCX 文件字节
     * @throws IllegalArgumentException 文档或样式参数不合法
     * @throws IOException 模板读取或导出失败
     */
    public static byte[] export(JsonNode draft,WordStyleSource styles,String templateId) throws IOException {
        if (draft == null || !draft.isObject()) throw new IllegalArgumentException("缺少文档内容");
        verify(draft);
        if(styles==null || templateId==null || templateId.isBlank())throw new IllegalArgumentException("请选择 Word 样式模板");
        ObjectNode layout=styles.reportLayout(templateId,JSON.objectNode());
        if (layout == null || layout.path("styleProfile").asText("").isBlank()) {
            throw new IllegalStateException("样式来源未返回有效的版式");
        }
        try {
            AsposeWordsLicenseLoader.applyConfiguredLicense();
            Map<String,String> selected=new HashMap<>();
            layout.path("wordStyles").fields().forEachRemaining(e->selected.put(e.getKey(),e.getValue().asText()));
            var profile=WordStyleTemplate.valueOf(layout.required("styleProfile").asText());
            var baseId = layout.path("styleTemplateBaseId").asText("");
            var base = baseId.isBlank() ? null : styles.openBase(baseId);
            if (layout.has("styleTemplateBaseId") && base == null) {
                throw new IllegalStateException("样式来源未返回指定的 Word 底稿");
            }
            var registry = new StyleRegistry(profile, selected, base, layout.get("formFormat"));
            try(InputStream input=registry.openWordTemplate()) {
                var doc=new Document(input);registry.applyConfiguredStyles(doc);
                Body body=doc.getFirstSection().getBody();body.removeAllChildren();body.ensureMinimum();
                return new Writer(doc,registry,draft,layout).write();
            }
        } catch(IOException|IllegalArgumentException e){throw e;}
        catch(Exception e){throw new IOException("无法按选定样式生成 Word",e);}
    }

    private static final class Writer {
        private final Document doc;
        private final DocumentBuilder b;
        private final StyleRegistry registry;
        private final JsonNode draft;
        private final int depth;
        private final Map<String,String> descriptions=new LinkedHashMap<>();
        private final boolean hasContents;
        private final boolean tableContents;
        private boolean emittedContents;
        private boolean hasListedHeading;
        private int sourceTitleCount;
        private boolean sourceHasReportTitle;
        private boolean markedTitle;
        private final JsonNode tocRules;
        private final List<Paragraph> directoryFooters = new ArrayList<>();
        private final Map<String,String> sourceNumbers = new HashMap<>();
        private final Map<Paragraph,String> numberedHeadings = new LinkedHashMap<>();
        private final String tableCaptionPosition;

        Writer(Document doc,StyleRegistry registry,JsonNode draft,JsonNode layout) throws Exception {
            this.doc=doc;this.b=new DocumentBuilder(doc);this.registry=registry;this.draft=draft;
            tableCaptionPosition = layout.path("tableCaptionPosition").asText();
            for (JsonNode section : draft.path("sections")) {
                if (section.hasNonNull("id") && !section.path("numberLabel").asText().isBlank())
                    sourceNumbers.put(section.get("id").asText(), section.get("numberLabel").asText());
            }
            JsonNode rules = registry.formRules();
            tocRules = rules == null ? MissingNode.getInstance() : rules.path("toc");
            int requested=tocRules.path("depth").asInt(layout.path("tableOfContentsDepth").asInt(3));
            depth=Math.min(9,Math.max(1,requested));
            boolean toc=false,table=false;
            for(JsonNode block:draft.path("blocks"))if("toc".equals(block.path("role").asText())) {
                toc=true;
                if("table".equals(block.path("type").asText())) {
                    table=true;
                    JsonNode rows=block.path("rows");int pageColumn=rows.path(0).size()-1;
                    for(int i=1;i<rows.size();i++) {
                        JsonNode row=rows.path(i);List<String> detail=new ArrayList<>();
                        for(int j=1;j<row.size();j++)if(j!=pageColumn && !row.path(j).asText().isBlank())detail.add(row.path(j).asText());
                        descriptions.put(row.path(0).asText(),String.join("　",detail));
                    }
                }
            }
            hasContents=toc;tableContents=table;
            for(JsonNode block:draft.path("blocks")) {
                if("title".equals(block.path("role").asText())) {
                    sourceTitleCount++;
                    sourceHasReportTitle|=draft.path("title").equals(block.path("text"));
                }
                if("heading".equals(block.path("type").asText()) && block.path("level").asInt()<=depth)
                    hasListedHeading=true;
            }
        }

        byte[] write() throws Exception {
            String title=draft.required("title").asText();doc.getBuiltInDocumentProperties().setTitle(title);
            b.moveToHeaderFooter(HeaderFooterType.HEADER_PRIMARY);style("header","Header");b.write(title);
            b.moveToDocumentEnd();
            if(!draft.path("srsAuthoring").asBoolean()){
                b.moveToHeaderFooter(HeaderFooterType.FOOTER_PRIMARY);style("footer","Footer");
                b.insertField("PAGE","");b.moveToDocumentEnd();
            }
            if(sourceTitleCount!=1 && !sourceHasReportTitle)writeTitle(title);
            boolean afterContents=false;
            JsonNode blocks = draft.required("blocks");
            Set<Integer> swapCaptions = captionSwaps(blocks);
            for (int i = 0; i < blocks.size(); i++) {
                JsonNode block = blocks.get(i);
                String role=block.path("role").asText("");
                if(!hasContents && !emittedContents && !(role.equals("cover") || role.equals("title"))) {
                    contents("目录",false);afterContents=true;
                }
                if(role.equals("toc")) {
                    if(!emittedContents){contents(block.path("title").asText(block.path("text").asText("目录")),block.path("type").asText().equals("table"));afterContents=true;}
                    continue;
                }
                if (afterContents) {
                    b.insertBreak(BreakType.SECTION_BREAK_NEW_PAGE);
                    configureNumbering(NumberStyle.ARABIC, false);
                } else if (block.path("pageBreakBefore").asBoolean()) b.insertBreak(BreakType.PAGE_BREAK);
                afterContents=false;
                if (swapCaptions.contains(i)) render(blocks.get(++i));
                render(block);
            }
            if(!emittedContents)contents("目录",false);
            if (draft.path("srsAuthoring").asBoolean()) {
                // writeln leaves a new cursor paragraph. It can occupy a page by itself.
                // Keep the mandatory final paragraph after a table.
                Paragraph tail=doc.getLastSection().getBody().getLastParagraph();
                if(tail!=null && tail==b.getCurrentParagraph() && !tail.hasChildNodes()
                        && tail.getPreviousSibling() instanceof Paragraph)tail.remove();
            }
            if (!numberedHeadings.isEmpty()) {
                doc.updateListLabels();
                for (var entry : numberedHeadings.entrySet()) {
                    Paragraph heading = entry.getKey();
                    String number = entry.getValue();
                    if (number.equals(heading.getListLabel().getLabelString())) {
                        Run run = heading.getRuns().get(0);
                        run.setText(run.getText().substring(number.length()).stripLeading());
                    }
                }
            }
            doc.updateFields();
            for (Object node : doc.getChildNodes(NodeType.PARAGRAPH, true)) {
                Paragraph paragraph = (Paragraph) node;
                if (!isTocEntry(paragraph)) continue;
                // Field refresh adds the Hyperlink character style over the template's TOC entry style.
                for (Run run : paragraph.getRuns()) run.getFont().clearFormatting();
                paragraph.getParagraphBreakFont().clearFormatting();
            }
            registry.applyConfiguredRegions(doc);
            if (draft.path("srsAuthoring").asBoolean()) {
                applySrsHeadersAndFooters();
                SrsTableFormatting.apply(doc);
            } else if (tocRules.has("pageNumberAlignment")) {
                int alignment = FormFormatStandard.alignment(tocRules.get("pageNumberAlignment").asText());
                for (Paragraph footer : directoryFooters) footer.getParagraphFormat().setAlignment(alignment);
            }
            doc.updatePageLayout();
            for(Field f:doc.getRange().getFields())if(f instanceof FieldToc)((FieldToc)f).updatePageNumbers();
            doc.updatePageLayout();
            var out=new ByteArrayOutputStream();doc.save(out,SaveFormat.DOCX);return out.toByteArray();
        }

        /** The SRS cover has its own section. The TOC and body keep their independent PAGE fields. */
        private void applySrsHeadersAndFooters() throws Exception {
            Section cover = doc.getFirstSection();
            for (int type : List.of(HeaderFooterType.FOOTER_PRIMARY, HeaderFooterType.FOOTER_FIRST,
                    HeaderFooterType.FOOTER_EVEN)) {
                HeaderFooter footer = cover.getHeadersFooters().getByHeaderFooterType(type);
                if (footer != null) footer.remove();
            }
            // Linked headers inherit the preceding section. Set direct formatting after region overrides.
            for (Object node : doc.getChildNodes(NodeType.HEADER_FOOTER, true)) {
                HeaderFooter story = (HeaderFooter) node;
                for (Object child : story.getChildNodes(NodeType.PARAGRAPH, true)) {
                    ParagraphFormat format = ((Paragraph) child).getParagraphFormat();
                    format.setAlignment(ParagraphAlignment.CENTER);
                    format.setLeftIndent(0);
                    format.setRightIndent(0);
                    format.setFirstLineIndent(0);
                }
            }
        }

        private Set<Integer> captionSwaps(JsonNode blocks) {
            Set<Integer> swaps = new HashSet<>();
            if (!tableCaptionPosition.equals("ABOVE") && !tableCaptionPosition.equals("BELOW")) return swaps;
            for (int start = 0; start < blocks.size();) {
                int end = start + 1;
                while (end < blocks.size() && adjacentTableCaption(blocks.get(end-1), blocks.get(end))) end++;
                // An odd alternating sequence has a caption or table with two possible partners.
                boolean captionFirst = "tableCaption".equals(blocks.get(start).path("role").asText());
                if ((end - start) % 2 == 0 && captionFirst != tableCaptionPosition.equals("ABOVE"))
                    for (int i = start; i < end; i += 2) swaps.add(i);
                start = end;
            }
            return swaps;
        }

        private boolean adjacentTableCaption(JsonNode first, JsonNode second) {
            if (second.path("pageBreakBefore").asBoolean() || !first.path("sectionId").equals(second.path("sectionId")))
                return false;
            JsonNode caption = "tableCaption".equals(first.path("role").asText()) ? first : second;
            JsonNode table = caption == first ? second : first;
            return "paragraph".equals(caption.path("type").asText()) && "tableCaption".equals(caption.path("role").asText())
                    && "table".equals(table.path("type").asText()) && !"toc".equals(table.path("role").asText());
        }

        private void contents(String label,boolean inTable) throws Exception {
            Body body = b.getCurrentSection().getBody();
            if (body.getFirstChild() != body.getLastChild() || b.getCurrentParagraph().hasChildNodes())
                b.insertBreak(BreakType.SECTION_BREAK_NEW_PAGE);
            int numberStyle = FormFormatStandard.PAGE_NUMBER_STYLES.getOrDefault(
                    tocRules.path("pageNumberFormat").asText(), NumberStyle.UPPERCASE_ROMAN);
            if (draft.path("srsAuthoring").asBoolean()) numberStyle = NumberStyle.UPPERCASE_ROMAN;
            configureNumbering(numberStyle, true);
            style("tocTitle","TOC Heading");
            b.getParagraphFormat().setOutlineLevel(OutlineLevel.BODY_TEXT);
            b.writeln(label);
            if(inTable){b.startTable();b.insertCell();b.getCellFormat().setPreferredWidth(PreferredWidth.fromPercent(100));}
            style("body","Body Text");b.getParagraphFormat().setOutlineLevel(OutlineLevel.BODY_TEXT);
            String code=inTable || !hasListedHeading?"\\f A \\h \\z":"\\o \"1-"+depth+"\" \\h \\z \\u";
            b.insertTableOfContents(code);
            if(inTable){b.endRow();b.endTable();}else b.writeln();
            emittedContents=true;
        }

        private void configureNumbering(int numberStyle, boolean directory) throws Exception {
            Section section = b.getCurrentSection();
            PageSetup setup = section.getPageSetup();
            setup.setPageNumberStyle(numberStyle);
            setup.setRestartPageNumbering(true);
            setup.setPageStartingNumber(1);
            setup.setDifferentFirstPageHeaderFooter(false);
            List<Integer> types = setup.getOddAndEvenPagesHeaderFooter()
                    ? List.of(HeaderFooterType.FOOTER_PRIMARY, HeaderFooterType.FOOTER_EVEN)
                    : List.of(HeaderFooterType.FOOTER_PRIMARY);
            for (int type : types) {
                HeaderFooter footer = section.getHeadersFooters().getByHeaderFooterType(type);
                if (footer == null) {
                    footer = new HeaderFooter(doc, type);
                    section.getHeadersFooters().add(footer);
                }
                footer.removeAllChildren();
                Paragraph paragraph = new Paragraph(doc);
                footer.appendChild(paragraph);
                b.moveTo(paragraph);
                style("footer", "Footer");
                b.insertField("PAGE", "");
                if (directory) directoryFooters.add(paragraph);
            }
            b.moveToDocumentEnd();
        }

        private void writeTitle(String text) throws Exception {
            style("title","Title");b.write(text);
            if(!hasListedHeading && !markedTitle && text.equals(draft.path("title").asText())) {
                // The document title supplies a real navigation target for a draft without section headings.
                addEntry(text,1);markedTitle=true;
            }
            b.writeln();
        }

        private void addEntry(String text,int level) throws Exception {
            FieldTC tc=(FieldTC)b.insertField(FieldType.FIELD_TOC_ENTRY,false);
            tc.setTypeIdentifier("A");tc.setEntryLevel(String.valueOf(level));tc.setText(text);
        }

        private void style(String role,String fallback) throws Exception {
            b.getParagraphFormat().clearFormatting();b.getFont().clearFormatting();
            String name=registry.selectedStyle(role,fallback);
            if(doc.getStyles().get(name)==null)name=fallback;
            b.getParagraphFormat().setStyleName(name);
            if(draft.path("srsAuthoring").asBoolean()){
                // Native blank documents otherwise inherit en-US even for the East Asian run.
                b.getFont().setLocaleIdFarEast(2052);
                b.getParagraphFormat().setFarEastLineBreakControl(true);
                b.getParagraphFormat().setHangingPunctuation(true);
            }
        }

        private void render(JsonNode block) throws Exception {
            String type=block.required("type").asText(), role=block.path("role").asText("");
            if(type.equals("heading")) {
                int level=block.path("level").asInt();String label=block.path("text").asText();
                style("heading"+level,"Heading "+level);
                b.getParagraphFormat().setOutlineLevel(OutlineLevel.LEVEL_1+level-1);b.write(label);
                String number = sourceNumbers.get(block.path("sectionId").asText());
                Paragraph heading = b.getCurrentParagraph();
                if (number != null && heading.getListFormat().isListItem() && heading.getRuns().getCount() > 0) {
                    String first = heading.getRuns().get(0).getText();
                    if (first.startsWith(number) && first.length() > number.length()
                            && Character.isWhitespace(first.charAt(number.length()))) numberedHeadings.put(heading, number);
                }
                if(tableContents && level<=depth) {
                    String note=descriptions.get(label);
                    addEntry(note==null || note.isBlank()?label:label+"　"+note,level);
                }
                b.writeln();
            } else if(type.equals("paragraph")) {
                String text=block.path("text").asText();
                switch(role) {
                    case "title":writeTitle(sourceTitleCount==1?draft.path("title").asText():text);return;
                    case "cover":style("subtitle","Subtitle");break;
                    case "tableCaption":style("tableCaption","Table Caption");break;
                    case "figureCaption":style("figureCaption","Caption");break;
                    default:style("body","Body Text");
                }
                b.writeln(text);
            } else if(type.equals("image")) {
                style("figure","Report Figure");
                Shape image=b.insertImage(Base64.getDecoder().decode(block.required("data").asText()));
                double width=b.getPageSetup().getPageWidth()-b.getPageSetup().getLeftMargin()-b.getPageSetup().getRightMargin();
                double height=b.getPageSetup().getPageHeight()-b.getPageSetup().getTopMargin()-b.getPageSetup().getBottomMargin();
                double scale=Math.min(1,Math.min(width/image.getWidth(),height/image.getHeight()));
                image.setWidth(image.getWidth()*scale);image.setHeight(image.getHeight()*scale);
                image.setAlternativeText(block.path("alt").asText(""));b.writeln();
                String caption = block.path("caption").asText("");
                if (!caption.isBlank()) {
                    style("figureCaption", "Caption");
                    b.writeln(caption);
                }
            } else if(type.equals("table")) {
                Table table=b.startTable();JsonNode rows=block.required("rows");
                int[] widths=columnWidths(rows.get(0));
                for(int i=0;i<rows.size();i++) {
                    JsonNode row=rows.path(i);
                    for(int j=0;j<row.size();j++) {
                        Cell cell=b.insertCell();b.getRowFormat().setHeadingFormat(i==0);
                        cell.getCellFormat().setPreferredWidth(PreferredWidth.fromPercent(widths[j]/50.0));
                        cellTextStyle(i == 0);
                        String key = i+","+j;
                        JsonNode nested = block.path("cellBlocks").path(key);
                        String text = row.path(j).asText();
                        if (nested.isArray()) {
                            renderComplexCell(nested, block.path("cellSourceText").path(key), text, i==0);
                        } else b.write(text);
                    }
                    b.endRow();
                }
                b.endTable();
                String tableStyle=registry.selectedStyle("table","Table Grid");
                if(doc.getStyles().get(tableStyle)!=null)table.setStyleName(tableStyle);
                table.setAllowAutoFit(true);
                table.setPreferredWidth(PreferredWidth.fromPercent(100));
                if (draft.path("srsAuthoring").asBoolean()) {
                    // Applying the table style can clear the builder's row settings.
                    for (int row = 0; row < table.getRows().getCount(); row++) {
                        Row current = table.getRows().get(row);
                        current.getRowFormat().setHeadingFormat(row == 0);
                        current.getRowFormat().setAllowBreakAcrossPages(current.getText().length() > 350);
                    }
                }
            }
        }

        // Word measures percentages in fiftieths. Keep the total at 5000 even for uneven divisions.
        private int[] columnWidths(JsonNode header){
            int count=header.size();
            int[] widths=new int[count];
            for(int j=0;j<count;j++)widths[j]=(j+1)*5000/count-j*5000/count;
            if(draft.path("srsAuthoring").asBoolean() && count==4){
                int ids=0;
                for(JsonNode cell:header)if(identifierColumn(cell.asText()))ids++;
                if(ids==2)for(int j=0;j<count;j++)
                    widths[j]=identifierColumn(header.get(j).asText())?800:1700;
            }
            return widths;
        }

        private void cellTextStyle(boolean header) throws Exception {
            style(header ? "tableHeader" : "tableBody", header ? "Report Table Header" : "Report Table Body");
        }

        private void renderComplexCell(JsonNode nested, JsonNode sourceText, String text, boolean header) throws Exception {
            List<String> original = new ArrayList<>();
            for (JsonNode child : nested) {
                if ("paragraph".equals(child.path("type").asText())) original.add(child.path("text").asText());
            }
            // Older drafts stored only the text runs, including runs on either side of inline pictures.
            boolean unchanged = sourceText.isTextual() ? text.equals(sourceText.textValue())
                    : text.equals(String.join("\n", original)) || text.equals(String.join("", original));
            if (unchanged) {
                for (JsonNode child : nested) {
                    if ("paragraph".equals(child.path("type").asText()) && child.path("role").asText().isEmpty()) {
                        cellTextStyle(header);
                        b.writeln(child.path("text").asText());
                    } else render(child);
                }
                return;
            }
            String[] lines = text.isEmpty() ? new String[0] : text.split("\\R", -1);
            int line = 0, slots = original.size();
            if (slots == 0) for (String added : lines) b.writeln(added);
            for (JsonNode child : nested) {
                if (!"paragraph".equals(child.path("type").asText())) {
                    render(child);
                    continue;
                }
                slots--;
                cellTextStyle(header);
                int end = slots == 0 ? lines.length : Math.min(line + 1, lines.length);
                while (line < end) b.writeln(lines[line++]);
            }
        }
    }

    private static void verify(JsonNode draft) {
        if(draft==null || !draft.isObject() || !draft.path("title").isTextual() || draft.path("title").asText().isBlank()
                || draft.path("title").asText().length()>500)throw new IllegalArgumentException("报告标题须为 1 至 500 个字符");
        int[] count=new int[4];
        verifyBlocks(draft.path("blocks"),count,0);
    }

    private static void verifyBlocks(JsonNode blocks,int[] count,int depth) {
        if(!blocks.isArray() || blocks.isEmpty() || depth>8)throw new IllegalArgumentException("Word 正文块无效或嵌套过深");
        for(JsonNode block:blocks) {
            if(++count[0]>MAX_BLOCKS)throw new IllegalArgumentException("文档块数量过多");
            String type=block.path("type").asText();
            switch(type) {
                case "heading":case "paragraph":
                    if(!block.path("text").isTextual())throw new IllegalArgumentException("段落需要文字");
                    if(type.equals("heading") && (!block.path("level").isIntegralNumber() || block.path("level").asInt()<1 || block.path("level").asInt()>9))
                        throw new IllegalArgumentException("标题层级须在 1 至 9 之间");
                    count[1]+=block.get("text").textValue().length();break;
                case "table":
                    if(!block.path("rows").isArray() || block.path("rows").isEmpty())throw new IllegalArgumentException("表格需要行");
                    for(JsonNode row:block.path("rows")) {
                        if(!row.isArray() || row.isEmpty() || row.size()>63)throw new IllegalArgumentException("Word 表格行须有 1 至 63 个单元格");
                        for(JsonNode cell:row) {
                            if(!cell.isTextual())throw new IllegalArgumentException("单元格需要文字");
                            count[1]+=cell.textValue().length();if(++count[2]>MAX_CELLS)throw new IllegalArgumentException("单元格数量过多");
                        }
                    }
                    for(JsonNode nested:block.path("cellBlocks"))verifyBlocks(nested,count,depth+1);
                    break;
                case "image":
                    if (block.has("caption") && !block.get("caption").isTextual())
                        throw new IllegalArgumentException("图注需要文字");
                    count[1] += block.path("caption").asText("").length();
                    String data=block.path("data").asText();
                    if(data.length()>4L*((MAX_IMAGE+2)/3))throw new IllegalArgumentException("图片过大");
                    byte[] bytes=Base64.getDecoder().decode(data);checkImage(bytes,block.path("mime").asText());
                    count[3]+=bytes.length;if(count[3]>MAX_UPLOAD)throw new IllegalArgumentException("图片总量过大");
                    break;
                default:throw new IllegalArgumentException("未知的 Word 正文块类型");
            }
            if(count[1]>MAX_TEXT)throw new IllegalArgumentException("报告文字过多");
        }
    }

    private static void checkImage(byte[] bytes,String mime) {
        if(bytes==null || bytes.length==0 || bytes.length>MAX_IMAGE || !Set.of("image/png","image/jpeg").contains(mime))
            throw new IllegalArgumentException("请使用有效的 PNG/JPEG 图片");
        try(ImageInputStream source=ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
            var readers=ImageIO.getImageReaders(source);
            if(!readers.hasNext())throw new IllegalArgumentException("无法读取图片");
            var reader=readers.next();
            try {
                reader.setInput(source,true,true);
                if(!("image/"+reader.getFormatName()).equalsIgnoreCase(mime) || (long)reader.getWidth(0)*reader.getHeight(0)>40_000_000)
                    throw new IllegalArgumentException("图片类型或尺寸无效");
            } finally {reader.dispose();}
        } catch(IOException e){throw new IllegalArgumentException("无效的图片",e);}
    }
}
