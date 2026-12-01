package cn.bugstack.application.template;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import javax.xml.XMLConstants;
import java.util.*;

/** Resolves native Word story references against the style and theme parts from the same revision. */
final class WordRecognitionFormats {
    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;
    private static final JsonNode NONE = MissingNode.getInstance();
    private static final String WORD = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";
    private static final String REL = "http://schemas.openxmlformats.org/officeDocument/2006/relationships";
    private static final List<String> GROUPS = List.of("tblPr", "tblPrEx", "trPr", "tcPr", "pPr", "rPr");
    private final JsonNode snapshot;
    private final JsonNode definitions;
    private final JsonNode defaults;
    private final JsonNode theme;
    private final String themeLanguage;
    private final Map<JsonNode,JsonNode> overrideProperties = new HashMap<>();
    private final Map<String,List<JsonNode>> styleChains = new HashMap<>();
    private final Map<String,List<String>> children = new HashMap<>();
    private final Map<String,Integer> childIndices = new HashMap<>();
    private final Map<String,int[]> cellBounds = new HashMap<>();

    WordRecognitionFormats(JsonNode document) {
        this(document, null);
    }

    WordRecognitionFormats(JsonNode document, String eastAsiaThemeLanguage) {
        snapshot = document.path("format").path("native");
        definitions = snapshot.path("definitions");
        defaults = def(snapshot, "docDefaults");
        themeLanguage = eastAsiaThemeLanguage;
        JsonNode resources = snapshot.path("resources");
        String themePart = resources.has("word/theme/theme1.xml") ? "word/theme/theme1.xml" : null;
        if (themePart == null) {
            Iterator<String> parts = resources.fieldNames();
            while (parts.hasNext()) {
                String part = parts.next();
                if (part.startsWith("word/theme/")) { themePart = part; break; }
            }
        }
        theme = themePart == null ? NONE : child(def(resources, themePart), "themeElements");
        snapshot.path("stories").fields().forEachRemaining(story -> {
            JsonNode nodes = story.getValue().path("nodes");
            nodes.fieldNames().forEachRemaining(ref -> {
                String group = key(story.getKey(), parent(ref)) + ":" + nodes.path(ref).path("type").asText();
                List<String> siblings = children.computeIfAbsent(group, ignored -> new ArrayList<>());
                childIndices.put(key(story.getKey(), ref), siblings.size());
                siblings.add(ref);
            });
            nodes.fields().forEachRemaining(entry -> {
                if (!"tr".equals(entry.getValue().path("type").asText())) return;
                String row = entry.getKey();
                int col = integer(val(child(def(entry.getValue(), "trPr"), "gridBefore")), 0);
                for (String cell : siblings(story.getKey(), row, "tc")) {
                    JsonNode props = def(nodes.path(cell), "tcPr");
                    int span = Math.max(1, integer(val(child(props, "gridSpan")), 1));
                    cellBounds.put(key(story.getKey(), cell), new int[]{col, col + span});
                    col += span;
                }
            });
        });
    }

    String named(String story, String ref) {
        JsonNode n = node(story, ref);
        String explicit = n.path("styleId").textValue();
        if (style(explicit).isObject()) return explicit;
        String type = n.path("type").asText();
        String defaultType = Map.of("p","paragraph", "r","character", "tbl","table").get(type);
        if (defaultType != null) {
            String id = snapshot.path("defaultStyles").path(defaultType).textValue();
            if (style(id).isObject()) return id;
        }
        if (Set.of("r", "tc", "tr").contains(type)) return named(story, parent(ref));
        return null;
    }

    String origin(String story, String ref) {
        String id = named(story, ref);
        if (id == null) return null;
        JsonNode n = node(story, ref);
        if (id.equals(n.path("styleId").textValue())) return "explicit";
        String type = Map.of("p","paragraph", "r","character", "tbl","table").get(n.path("type").asText());
        return type != null && id.equals(snapshot.path("defaultStyles").path(type).textValue()) ? "default" : "inherited";
    }

    ObjectNode direct(String story, String ref) {
        JsonNode n = node(story, ref);
        Properties props = new Properties();
        StringBuilder raw = new StringBuilder();
        for (String group : GROUPS) {
            JsonNode definition = def(n, group);
            if (!definition.isObject()) continue;
            props.apply(group, definition, false);
            raw.append(xml(definition));
        }
        ObjectNode result = project(props, n.path("type").asText());
        if (raw.length() != 0) result.put("raw_ooxml", raw.toString());
        return result;
    }

    ObjectNode effective(String story, String ref) {
        return effective(story, ref, NONE);
    }

    ObjectNode effective(String story, String ref, JsonNode override) {
        JsonNode n = node(story, ref);
        String type = n.path("type").asText();
        Properties props = new Properties();
        props.apply("rPr", child(child(defaults, "rPrDefault"), "rPr"), false);
        props.apply("pPr", child(child(defaults, "pPrDefault"), "pPr"), false);
        String table = ancestor(story, ref, "tbl");
        if (table != null) applyTable(props, story, table, ref);
        String paragraph = ancestor(story, ref, "p");
        if (paragraph != null && ("p".equals(type) || "r".equals(type))) {
            applyStyle(props, named(story, paragraph));
            if ("r".equals(type)) {
                String id = named(story, ref);
                if ("character".equals(attr(style(id), "type"))) applyStyle(props, id);
            }
            JsonNode directParagraph = def(node(story, paragraph), "pPr");
            // w:pPr/w:rPr formats the paragraph mark, not the runs inside the paragraph.
            props.apply("pPr", directParagraph, false, "p".equals(type));
        }
        if ("r".equals(type)) props.apply("rPr", def(n, "rPr"), false);
        if (override != null && override.isObject() && !override.isEmpty()) {
            JsonNode nativeProps = overrideProperties.computeIfAbsent(override,
                    cn.bugstack.application.template.importer.WordParagraphStyle::nativeProperties);
            if ("p".equals(type)) props.applyOverride(nativeProps);
            else if ("r".equals(type)) props.apply("rPr",child(nativeProps,"rPr"),false);
        }
        ObjectNode out = project(props, type);
        if ("p".equals(type) || "r".equals(type)) {
            if (!out.has("bold")) out.put("bold", 0);
            if (!out.has("italic")) out.put("italic", 0);
            if (props.get("rPr","color").isMissingNode()) out.put("color", "auto");
        }
        if ("p".equals(type)) {
            if (!out.has("alignment")) {
                JsonNode bidi = props.get("pPr","bidi");
                out.put("alignment",bidi.isObject() && on(val(bidi)) ? "right" : "left");
            }
            JsonNode spacing = props.get("pPr","spacing");
            for (String side : List.of("before","after")) {
                if (attr(spacing,side) == null && attr(spacing,side + "Lines") == null
                        && !enabled(spacing,side + "Autospacing")) out.put(side + "_pt",0.0);
            }
            if (!out.has("line_rule")) out.put("line_rule","multiple").put("line_value",1.0);
            JsonNode indent = props.get("pPr","ind");
            if (attr(indent,"startChars") == null && attr(indent,"leftChars") == null
                    && attr(indent,"start") == null && attr(indent,"left") == null) out.put("indent_left_pt",0.0);
            if (attr(indent,"firstLineChars") == null && attr(indent,"hangingChars") == null
                    && attr(indent,"firstLine") == null && attr(indent,"hanging") == null) out.put("indent_first_pt",0.0);
        }
        return out;
    }

    private void applyTable(Properties props, String story, String table, String ref) {
        List<JsonNode> styles = chain(named(story, table));
        styles.forEach(props::applyTableStyle);
        String row = ancestor(story, ref, "tr");
        String cell = ancestor(story, ref, "tc");
        // A nested table starts its own conditional-formatting context.
        if (row != null && !parent(row).equals(table)) row = null;
        if (cell != null && !parent(cell).equals(row)) cell = null;
        JsonNode tblPr = def(node(story, table), "tblPr");
        JsonNode rowNode = row == null ? NONE : node(story, row);
        JsonNode rowExceptions = def(rowNode, "tblPrEx");
        JsonNode look = child(rowExceptions, "tblLook");
        if (look.isMissingNode()) look = child(tblPr, "tblLook");
        if (look.isMissingNode()) look = props.get("tblPr","tblLook");
        for (String condition : conditions(story, table, row, cell, look, props)) {
            for (JsonNode style : styles) {
                for (JsonNode entry : style.path("children"))
                    if (isWord(entry, "tblStylePr") && condition.equals(attr(entry, "type"))) props.applyTableStyle(entry);
            }
        }
        props.apply("tblPr", tblPr, false);
        props.apply("tblPr", rowExceptions, false);
        props.apply("trPr", def(rowNode, "trPr"), false);
        if (cell != null) props.apply("tcPr", def(node(story, cell), "tcPr"), false);
    }

    private List<String> conditions(String story, String table, String row, String cell,
                                    JsonNode look, Properties props) {
        List<String> active = new ArrayList<>();
        active.add("wholeTable");
        if (row == null) return active;
        int index = childIndices.get(key(story, row));
        int count = siblings(story, table, "tr").size();
        int flags = hex(attr(look, "val"), look.isMissingNode() ? 0x04A0 : 0);
        boolean first = flag(look, "firstRow", flags, 0x20);
        boolean last = flag(look, "lastRow", flags, 0x40);
        boolean firstCol = flag(look, "firstColumn", flags, 0x80);
        boolean lastCol = flag(look, "lastColumn", flags, 0x100);
        boolean firstRow = first && index == 0, lastRow = last && index == count - 1;
        boolean left = false, right = false;
        if (!firstRow && !lastRow && !flag(look, "noHBand", flags, 0x200)) {
            int band = Math.max(1, integer(val(props.get("tblPr", "tblStyleRowBandSize")), 1));
            active.add((index - (first ? 1 : 0)) / band % 2 == 0 ? "band1Horz" : "band2Horz");
        }
        if (cell != null) {
            int[] bounds = cellBounds.get(key(story, cell));
            int width = def(node(story, table), "tblGrid").path("children").size();
            if (width == 0) {
                List<String> cells = siblings(story, row, "tc");
                width = cellBounds.get(key(story, cells.get(cells.size() - 1)))[1]
                        + integer(val(child(def(node(story,row),"trPr"),"gridAfter")),0);
            }
            left = firstCol && bounds[0] == 0;
            right = lastCol && bounds[1] == width;
            if (!left && !right && !flag(look, "noVBand", flags, 0x400)) {
                int band = Math.max(1, integer(val(props.get("tblPr", "tblStyleColBandSize")), 1));
                active.add((bounds[0] - (firstCol ? 1 : 0)) / band % 2 == 0 ? "band1Vert" : "band2Vert");
            }
        }
        if (left) active.add("firstCol");
        if (right) active.add("lastCol");
        if (firstRow) active.add("firstRow");
        if (lastRow) active.add("lastRow");
        if (left && firstRow) active.add("nwCell");
        if (right && firstRow) active.add("neCell");
        if (left && lastRow) active.add("swCell");
        if (right && lastRow) active.add("seCell");
        return active;
    }

    private void applyStyle(Properties props, String id) {
        chain(id).forEach(props::applyStyle);
    }

    private List<JsonNode> chain(String id) {
        if (id == null) return List.of();
        return styleChains.computeIfAbsent(id, initial -> {
            LinkedList<JsonNode> result = new LinkedList<>();
            Set<String> seen = new HashSet<>();
            for (String current = initial; current != null && seen.add(current); ) {
                JsonNode definition = style(current);
                if (!definition.isObject()) break;
                result.addFirst(definition);
                current = val(child(definition, "basedOn"));
            }
            return result;
        });
    }

    private JsonNode style(String id) {
        return id == null ? NONE : def(snapshot.path("namedStyles"), id);
    }

    private JsonNode def(JsonNode node, String property) {
        String ref = node.path(property).textValue();
        return ref == null ? NONE : definitions.path(ref);
    }

    private JsonNode node(String story, String ref) {
        return ref == null ? NONE : snapshot.path("stories").path(story).path("nodes").path(ref);
    }

    private String ancestor(String story, String ref, String type) {
        for (String at = ref; at != null && !at.isEmpty(); at = parent(at))
            if (type.equals(node(story, at).path("type").textValue())) return at;
        return null;
    }

    private static String parent(String ref) {
        int end = ref.lastIndexOf('/');
        return end < 0 ? "" : ref.substring(0,end);
    }

    private static String key(String story, String ref) { return story + "|" + ref; }

    private List<String> siblings(String story, String parent, String type) {
        return children.getOrDefault(key(story, parent) + ":" + type, List.of());
    }

    /** Keep the winning OOXML property until projection so compound attributes inherit independently. */
    private static final class Properties {
        final ObjectNode groups = JSON.objectNode();

        JsonNode get(String group, String name) { return groups.path(group).path(name); }

        void applyOverride(JsonNode nativeProps) {
            // User edits replace the corresponding unit (lines vs points, character vs physical indent).
            JsonNode spacing = child(nativeProps,"spacing");
            for (String edge : List.of("before","after"))
                if (attr(spacing,edge) != null) clearAttributes("spacing",edge+"Lines");
            JsonNode indent = child(nativeProps,"ind");
            for (String edge : List.of("left","right")) {
                if (attr(indent,edge+"Chars") != null) {
                    String logical = edge.equals("left") ? "start" : "end";
                    clearAttributes("ind",edge,logical,logical+"Chars");
                }
            }
            if (attr(indent,"firstLineChars") != null || attr(indent,"hangingChars") != null)
                clearAttributes("ind","firstLine","hanging","firstLineChars","hangingChars");
            apply("pPr",nativeProps,false);
        }

        private void clearAttributes(String property,String... names) {
            JsonNode existing = get("pPr",property);
            if (!existing.path("attributes").isObject()) return;
            ObjectNode copy = existing.deepCopy();
            for (String name : names) ((ObjectNode)copy.get("attributes")).remove("w:"+name);
            groups.with("pPr").set(property,copy);
        }

        void applyTableStyle(JsonNode style) {
            // In table styles Word interprets a toggle as an absolute property.
            for (String group : GROUPS) apply(group, child(style, group), false);
        }

        void applyStyle(JsonNode style) {
            for (String group : GROUPS) apply(group, child(style, group), true);
        }

        void apply(String group, JsonNode block, boolean style) { apply(group, block, style, true); }

        void apply(String group, JsonNode block, boolean style, boolean paragraphMark) {
            for (JsonNode prop : block.path("children")) {
                String tag = prop.path("tag").asText();
                if (tag.isEmpty()) continue;
                String name = tag.startsWith("w:") ? tag.substring(2) : tag;
                if (Set.of("pStyle","rStyle","tblStyle").contains(name)) continue;
                if (name.equals("rPr") && group.equals("pPr")) {
                    if (paragraphMark) apply("rPr", prop, style);
                    continue;
                }
                JsonNode prev = get(group, name);
                JsonNode merged = prop;
                if (style && group.equals("rPr") && (name.equals("b") || name.equals("i"))) {
                    if (!on(val(prop))) continue;
                    ObjectNode toggle = prop.deepCopy();
                    toggle.with("attributes").put("w:val", prev.isObject() && on(val(prev)) ? "0" : "1");
                    merged = toggle;
                } else if (prev.isObject() && Set.of("rFonts","lang","spacing","ind","tblLook").contains(name)) {
                    ObjectNode result = prev.deepCopy();
                    ObjectNode attrs = result.with("attributes");
                    if (name.equals("rFonts")) {
                        alternate(attrs, prop, "eastAsia","eastAsiaTheme");
                        alternate(attrs, prop, "ascii","asciiTheme");
                        alternate(attrs, prop, "hAnsi","hAnsiTheme");
                    } else if (name.equals("ind")) {
                        alternate(attrs, prop, "firstLine","hanging");
                        alternate(attrs, prop, "firstLineChars","hangingChars");
                        alternate(attrs, prop, "left","start");
                    }
                    JsonNode additions = prop.path("attributes");
                    if (additions.isObject()) attrs.setAll((ObjectNode)additions);
                    merged = result;
                }
                groups.with(group).set(name, merged);
            }
        }

        private static void alternate(ObjectNode attrs, JsonNode prop, String a, String b) {
            if (attr(prop,a) != null || attr(prop,b) != null) attrs.remove(List.of("w:" + a,"w:" + b));
        }
    }

    private ObjectNode project(Properties props, String type) {
        ObjectNode out = JSON.objectNode();
        boolean text = "p".equals(type) || "r".equals(type);
        if (text) {
            JsonNode fonts = props.get("rPr", "rFonts");
            String language = attr(props.get("rPr","lang"), "eastAsia");
            put(out, "font_east_asia", font(fonts, "eastAsia", language));
            put(out, "font_latin", first(font(fonts, "ascii", language), font(fonts, "hAnsi", language)));
            scaled(out, "size_pt", val(props.get("rPr","sz")), .5);
            for (String toggle : List.of("b","i")) {
                JsonNode value = props.get("rPr",toggle);
                if (value.isObject()) out.put("b".equals(toggle) ? "bold" : "italic", on(val(value)) ? 1 : 0);
            }
            put(out, "color", color(props.get("rPr","color"), false));
        }
        if ("p".equals(type)) {
            put(out, "alignment", val(props.get("pPr","jc")));
            JsonNode spacing = props.get("pPr","spacing");
            for (String side : List.of("before","after")) {
                if (attr(spacing,side+"Lines") == null && !enabled(spacing,side+"Autospacing"))
                    scaled(out,side+"_pt",attr(spacing,side),.05);
            }
            if (attr(spacing,"line") != null || attr(spacing,"lineRule") != null) {
                String rule = attr(spacing,"lineRule");
                rule = "exact".equals(rule) ? "exact" : "atLeast".equals(rule) ? "at_least" : "multiple";
                out.put("line_rule",rule);
                scaled(out,"line_value",attr(spacing,"line"),"multiple".equals(rule) ? 1 / 240.0 : .05);
            }
            JsonNode indent = props.get("pPr","ind");
            if (attr(indent,"leftChars") == null && attr(indent,"startChars") == null)
                scaled(out,"indent_left_pt",first(attr(indent,"start"),attr(indent,"left")), .05);
            if (attr(indent,"firstLineChars") == null && attr(indent,"hangingChars") == null) {
                String hanging = attr(indent,"hanging");
                scaled(out,"indent_first_pt",first(hanging,attr(indent,"firstLine")),hanging == null ? .05 : -.05);
            }
        }
        String group = Map.of("p","pPr", "r","rPr", "tc","tcPr", "tr","tblPr", "tbl","tblPr").get(type);
        if (group != null) {
            JsonNode shading = props.get(group, "shd");
            if (shading.isMissingNode() && "tc".equals(type)) shading = props.get("tblPr", "shd");
            put(out, "fill_color", color(shading, true));
        }
        if ("tc".equals(type)) put(out,"vertical_align",val(props.get("tcPr","vAlign")));
        if ("tbl".equals(type) || "tc".equals(type)) {
            boolean table = "tbl".equals(type);
            if (table) put(out,"alignment",val(props.get("tblPr","jc")));
            JsonNode width = props.get(table ? "tblPr" : "tcPr",table ? "tblW" : "tcW");
            if (width.isObject()) {
                String unit = first(attr(width,"type"), "dxa");
                String value = attr(width,"w");
                if ("dxa".equals(unit)) {
                    out.put("width_unit","pt");
                    scaled(out,"width_value",value,.05);
                } else if ("pct".equals(unit)) {
                    out.put("width_unit","pct");
                    if (value != null && value.endsWith("%"))
                        scaled(out,"width_value",value.substring(0,value.length()-1),1);
                    else scaled(out,"width_value",value,.02);
                } else if ("auto".equals(unit)) out.put("width_unit","auto");
            }
        }
        // Preserve inherited properties outside the relational projection, including borders, character
        // indents, theme references, complex-script fonts, spacing in lines, numbering and cell margins.
        ObjectNode extra = JSON.objectNode();
        List<String> applicable = text ? ("p".equals(type) ? List.of("pPr","rPr") : List.of("rPr"))
                : ("tc".equals(type) ? List.of("tcPr") : "tr".equals(type) ? List.of("trPr","tblPrEx") : List.of("tblPr"));
        for (String key : applicable) {
            JsonNode values = props.groups.path(key);
            if (!values.isMissingNode() && !values.isEmpty()) extra.set(key, values);
        }
        if (!extra.isEmpty()) out.put("extra_properties", extra.toString());
        return out;
    }

    private String font(JsonNode fonts, String slot, String language) {
        String explicit = attr(fonts, slot);
        String ref = attr(fonts, slot + "Theme");
        if (ref == null) return explicit;
        String family = ref.startsWith("major") ? "majorFont" : ref.startsWith("minor") ? "minorFont" : null;
        if (family == null) return explicit;
        JsonNode scheme = child(child(theme,"fontScheme"),family);
        String element = ref.endsWith("EastAsia") ? "ea" : ref.endsWith("Bidi") ? "cs" : "latin";
        String face = attr(child(scheme,element),"typeface");
        if (face != null) return face;
        if ("ea".equals(element)) {
            String script = script(first(themeLanguage, language));
            if (script != null) {
                for (JsonNode choice : scheme.path("children"))
                    if ("font".equals(local(choice)) && script.equals(attr(choice,"script")))
                        return first(attr(choice,"typeface"),explicit);
            }
        }
        return explicit;
    }

    private static String script(String language) {
        if (language == null) return null;
        Locale locale = Locale.forLanguageTag(language.replace('_','-'));
        if (!locale.getScript().isEmpty()) return locale.getScript();
        switch (locale.getLanguage()) {
            case "ja": return "Jpan";
            case "ko": return "Hang";
            case "zh":
                switch (locale.getCountry()) {
                    case "TW": case "HK": case "MO": return "Hant";
                    case "CN": case "SG": return "Hans";
                    default: return null;
                }
            default: return null;
        }
    }

    private String color(JsonNode prop, boolean fill) {
        String value = attr(prop, fill ? "fill" : "val");
        String token = attr(prop, fill ? "themeFill" : "themeColor");
        if (token != null) {
            Map<String,String> aliases = Map.of("dark1","dk1", "light1","lt1", "dark2","dk2", "light2","lt2",
                    "background1","lt1", "background2","lt2", "text1","dk1", "text2","dk2",
                    "hyperlink","hlink", "followedHyperlink","folHlink");
            JsonNode entry = child(child(theme,"clrScheme"), aliases.getOrDefault(token, token));
            JsonNode rgb = child(entry,"srgbClr");
            String base = first(attr(rgb,"val"), attr(child(entry,"sysClr"),"lastClr"));
            if (base != null && base.matches("(?i)[a-f0-9]{6}")) {
                int tint = hex(attr(prop,fill ? "themeFillTint" : "themeTint"), -1);
                int shade = hex(attr(prop,fill ? "themeFillShade" : "themeShade"), -1);
                value = tint >= 0 || shade >= 0 ? transformColor(base,tint,shade) : base;
            }
        }
        if (value == null) return null;
        return value.matches("(?i)[a-f0-9]{6}") ? "#" + value.toUpperCase(Locale.ROOT) : value;
    }

    // Word tints and shades the luminance component in HSL and retains hue and saturation.
    private static String transformColor(String base, int tint, int shade) {
        if (tint == 255 || (tint < 0 && shade == 255)) return base;
        int rgb = Integer.parseInt(base, 16);
        double red = ((rgb >> 16) & 255) / 255.0, green = ((rgb >> 8) & 255) / 255.0, blue = (rgb & 255) / 255.0;
        double min = Math.min(red,Math.min(green,blue));
        double max = Math.max(red,Math.max(green,blue));
        double chroma = max - min;
        double luminance = (min + max) / 2;
        double saturation = chroma == 0 ? 0 : chroma / (1 - Math.abs(2*luminance - 1));
        double hue = 0;
        if (chroma != 0) {
            if (max == red) hue = (green - blue) / chroma;
            else if (max == green) hue = 2 + (blue - red) / chroma;
            else hue = 4 + (red - green) / chroma;
        }
        // Legacy Office HLS colors use a 0..240 range.
        hue = Math.round(((hue + 6) % 6) * 40) / 240.0;
        luminance = Math.floor(luminance * 240) / 240.0;
        saturation = Math.round(saturation * 240) / 240.0;
        double light = tint >= 0 ? 1 - (1 - luminance) * tint / 255.0 : luminance * shade / 255.0;
        double amplitude = saturation * Math.min(light, 1 - light);
        int result = 0;
        for (int offset : new int[]{0,8,4}) {
            double k = (offset + 12 * hue) % 12;
            double channel = light - amplitude * Math.max(-1,Math.min(1,Math.min(k-3,9-k)));
            result = (result << 8) | Math.min(255, Math.max(0, (int)(channel*255 + 1e-9)));
        }
        return String.format(Locale.ROOT,"%06X",result);
    }

    private static void put(ObjectNode out,String key,String value) {
        if (value != null) out.put(key,value);
    }

    private static void scaled(ObjectNode out, String key, String value, double factor) {
        if (value == null) return;
        try {
            // Strict OOXML permits a unit-qualified physical size in place of twips/half-points.
            double scale = factor;
            for (String unit : List.of("pt","in","cm","mm","pc","pi")) {
                if (value.endsWith(unit)) {
                    scale = Math.copySign(Map.of("pt",1.0, "in",72.0, "cm",72/2.54, "mm",72/25.4,
                            "pc",12.0, "pi",12.0).get(unit),factor);
                    value = value.substring(0,value.length()-2);
                    break;
                }
            }
            double numeric = Double.parseDouble(value) * scale;
            if (Double.isFinite(numeric)) out.put(key,numeric);
        } catch (NumberFormatException ignored) { /* The native property remains available. */ }
    }

    private static String val(JsonNode prop) { return attr(prop,"val"); }

    private static String attr(JsonNode prop, String name) {
        JsonNode attrs = prop.path("attributes");
        String value = attrs.path("w:"+name).asText(attrs.path(name).textValue());
        return value == null || value.isBlank() ? null : value;
    }

    private static String first(String a, String b) { return a == null ? b : a; }

    private static boolean on(String value) {
        return value == null || "1".equals(value) || "true".equalsIgnoreCase(value) || "on".equalsIgnoreCase(value);
    }

    private static boolean enabled(JsonNode prop, String name) {
        String value = attr(prop,name);
        return value != null && on(value);
    }

    private static boolean flag(JsonNode look, String name, int bits, int mask) {
        String value = attr(look,name);
        return value == null ? (bits & mask) != 0 : on(value);
    }

    private static int integer(String value, int fallback) {
        try { return Integer.parseInt(value); } catch (NumberFormatException ex) { return fallback; }
    }

    private static int hex(String value, int fallback) {
        try { return Integer.parseInt(value,16); } catch (NumberFormatException ex) { return fallback; }
    }

    private static boolean isWord(JsonNode node, String name) {
        return ("w:"+name).equals(node.path("tag").textValue());
    }

    private static String local(JsonNode node) {
        String tag = node.path("tag").asText();
        return tag.substring(tag.startsWith("{") ? tag.lastIndexOf('}') + 1 : tag.indexOf(':') + 1);
    }

    private static JsonNode child(JsonNode node, String name) {
        for (JsonNode child : node.path("children"))
            if (name.equals(local(child))) return child;
        return NONE;
    }

    /** Recreate a standalone, namespace-qualified fragment from NativeWordStyles' canonical XML. */
    static String xml(JsonNode definition) {
        if (definition == null || !definition.has("tag")) return null;
        Map<String,String> prefixes = new LinkedHashMap<>();
        collectNamespaces(definition,prefixes);
        StringBuilder result = new StringBuilder();
        appendXml(result,definition,prefixes,true);
        return result.toString();
    }

    private static void collectNamespaces(JsonNode node, Map<String,String> prefixes) {
        qualified(node.path("tag").asText(),prefixes);
        node.path("attributes").fieldNames().forEachRemaining(n -> qualified(n,prefixes));
        for (JsonNode child : node.path("children")) if (child.isObject()) collectNamespaces(child,prefixes);
    }

    private static String qualified(String name, Map<String,String> prefixes) {
        if (name.startsWith("w:")) { prefixes.putIfAbsent(WORD,"w"); return name; }
        if (name.startsWith("r:")) { prefixes.putIfAbsent(REL,"r"); return name; }
        if (!name.startsWith("{")) return name;
        int end = name.lastIndexOf('}');
        String uri = name.substring(1,end);
        String prefix = prefixes.computeIfAbsent(uri, ns -> {
            if (XMLConstants.XML_NS_URI.equals(ns)) return "xml";
            if (ns.endsWith("/drawingml/2006/main") || ns.endsWith("/drawingml/main")) return "a";
            if (ns.equals("http://schemas.openxmlformats.org/markup-compatibility/2006")) return "mc";
            if (ns.equals("http://schemas.microsoft.com/office/word/2010/wordml")) return "w14";
            return "ns" + prefixes.size();
        });
        return prefix + ":" + name.substring(end+1);
    }

    private static void appendXml(StringBuilder out,JsonNode node,Map<String,String> prefixes,boolean root) {
        if (node.isTextual()) { out.append(escape(node.textValue(),false)); return; }
        String tag = qualified(node.path("tag").asText(),prefixes);
        out.append('<').append(tag);
        if (root) prefixes.forEach((uri,prefix) -> {
            if (!"xml".equals(prefix)) out.append(" xmlns:").append(prefix).append("=\"").append(escape(uri,true)).append('"');
        });
        node.path("attributes").fields().forEachRemaining(a ->
                out.append(' ').append(qualified(a.getKey(),prefixes)).append("=\"").append(escape(a.getValue().asText(),true)).append('"'));
        if (node.path("children").isEmpty()) { out.append("/>"); return; }
        out.append('>');
        for (JsonNode child : node.path("children")) appendXml(out,child,prefixes,false);
        out.append("</").append(tag).append('>');
    }

    private static String escape(String value,boolean attribute) {
        String escaped = value.replace("&","&amp;").replace("<","&lt;").replace(">","&gt;").replace("\r","&#13;");
        return attribute ? escaped.replace("\"","&quot;").replace("\n","&#10;").replace("\t","&#9;") : escaped;
    }
}
