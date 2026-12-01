package cn.bugstack.application.reportagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;
import static cn.bugstack.application.reportagent.AgentMaterials.JSON;

/** Versioned public-library drill fixtures and evidence rules for the exercise workspace. */
final class ReaderExercise {
    static final String CURRENT="本场", PAST="同口径历史", BACKGROUND="背景", OUTSIDE="排除";
    static final String METRIC="首次解决率", DEFINITION="首次受理即解决的有效咨询单数 / 有效咨询单数";
    static final String RULE="须同时给出两个入选年度、相同的首次解决率指标、各年的登记值和实际变化（百分点）。";
    static final String BOUNDARY="仅比较同口径的读者咨询单。到馆人数只作背景；资料不足时保留缺口，不能据此归责。";
    static final String EXAMPLE="读者咨询台复核记录。2025年首次解决率为80%，2026年首次解决率为85%，同口径提高5个百分点。指标口径为"+DEFINITION+"。";
    static final String HISTORY="custom-reader-history", EVIDENCE="custom-reader-evidence";
    static final String[] KEYS={"desk26","desk25","visits24","exhibit"};
    private static final String[] NAMES={"2026读者咨询台演练","2025读者咨询台演练","2024到馆读者统计","展陈盘点"};
    private static final int[] YEARS={2026,2025,2024,2026}, COUNTS={320,240,120,32};
    private static final String[] DEFINITIONS={"desk-v1","desk-v1","visits-v2","inventory-v1"};
    private static final Map<String,Integer> REGISTERED=Map.of("desk26/desk-v1",85,"desk25/desk-v1",80);
    private static final List<String> COLUMNS=List.of("记录编号","年度","场次","口径版本","登记事项","复核单号");
    private static final List<String> SNAPSHOTS=List.of(AgentReports.sha(fixture(0)),AgentReports.sha(fixture(1)));
    static String name(int i){return NAMES[i]+"（模拟）.csv";}
    static byte[] fixture(int i){
        StringBuilder csv=new StringBuilder("记录编号,年度,场次,口径版本,登记事项,复核单号\n");
        for(int n=1;n<=COUNTS[i];n++)csv.append(KEYS[i]).append('-').append(n).append(',').append(YEARS[i])
                .append(',').append(KEYS[i]).append(',').append(DEFINITIONS[i]).append(',')
                .append(i<2?(n%2==0?"借阅咨询":"检索咨询"):NAMES[i]).append(',')
                .append(n==1 && i==2?"":"R-"+KEYS[i]+"-"+n).append('\n');
        return csv.toString().getBytes(StandardCharsets.UTF_8);
    }
    static ObjectNode inspect(JsonNode material){
        String key=material.path("source").path("exerciseBatch").asText();
        JsonNode rows=material.at("/blocks/0/rows");
        if(key.isEmpty() && rows.size()>1){
            List<String> header=new ArrayList<>();rows.get(0).forEach(c->header.add(c.asText().strip()));
            if(header.equals(COLUMNS))key=rows.path(1).path(2).asText();
        }
        int i=Arrays.asList(KEYS).indexOf(key);
        var batch=JSON.createObjectNode().put("id",material.get("id").asText()).put("name",material.get("name").asText())
                .put("key",key).put("sha256",material.path("sha256").asText());
        if(i<0)return batch.put("key","").put("scope","补充材料").put("count",0);
        var issues=batch.putArray("issues");
        int missing=0,invalid=0;var ids=new HashSet<String>();
        for(int r=1;r<rows.size();r++){
            JsonNode row=rows.get(r);
            boolean noRef=row.path(5).asText().isBlank();if(noRef)missing++;
            boolean bad=row.path(0).asText().isBlank() || !ids.add(row.path(0).asText()) ||
                    row.path(1).asInt()!=YEARS[i] || !key.equals(row.path(2).asText()) || !DEFINITIONS[i].equals(row.path(3).asText());
            if(bad)invalid++;
            if((noRef||bad) && issues.size()<40)issues.addObject().put("row",r+1).put("recordId",row.path(0).asText())
                    .put("problem",(bad?"编号、年度、场次或口径异常。":"")+(noRef?"缺少复核单号。":""));
        }
        batch.put("year",YEARS[i]).put("definition",DEFINITIONS[i]).put("count",Math.max(0,rows.size()-1))
                .put("missingReferences",missing).put("invalidRows",invalid).put("scope",i==3?OUTSIDE:i==2?BACKGROUND:PAST);
        Integer rate=REGISTERED.get(key+"/"+DEFINITIONS[i]);
        if(rate!=null && invalid==0 && SNAPSHOTS.get(i).equals(batch.path("sha256").asText()))
            batch.put("rate",rate).put("register","读者服务指标登记册 / "+key+" / "+DEFINITIONS[i]);
        return batch;
    }
    static void plan(ObjectNode r,ArrayNode batches,String choice,boolean reset){
        ObjectNode x=r.with("exercise");
        if(!Set.of("auto","compare","single").contains(choice))throw new IllegalArgumentException("未知报告模板");
        x.put("choice",choice);
        var eligible=new ArrayList<ObjectNode>();int total=0,matched=0;var loaded=new HashSet<String>();
        for(JsonNode b:batches){
            String key=b.path("key").asText();
            if(!key.isEmpty() && !loaded.add(key))throw new IllegalArgumentException("场次 "+key+" 被重复选用，请为该场次保留一份数据。");
            total+=b.path("count").asInt();
            if(b.has("rate"))matched++;
            if("desk-v1".equals(b.path("definition").asText()))eligible.add((ObjectNode)b);
        }
        if(eligible.isEmpty())throw new IllegalArgumentException("请至少选用一场读者咨询台演练作为本场数据");
        eligible.sort(Comparator.comparingInt((JsonNode n)->n.path("year").asInt()).reversed());
        boolean singleIntent=Pattern.compile("(只|仅)(写|看|分析|采用|评估|用|保留)?(本场|本年度|当年|当期)|不(做|需要|作)?跨年").matcher(r.path("prompt").asText()).find();
        boolean recommended=eligible.size()>1 && !singleIntent;
        boolean compare=choice.equals("compare") || choice.equals("auto") && recommended;
        boolean oldCompare=x.path("compare").asBoolean();
        x.put("compare",compare).put("total",total).put("recommended",recommended?"跨年度复盘评估报告":"单场服务评估报告")
                .put("template",compare?"跨年度复盘评估报告":"单场服务评估报告")
                .put("reason",eligible.size()+" 场咨询台演练入选，"+matched+" 场匹配到原件版本和登记结果。"+(recommended?"可核对跨年变化。":"本次范围适合集中说明单场服务情况。"));
        for(int i=0;i<eligible.size();i++)eligible.get(i).put("scope",i==0?CURRENT:compare?PAST:OUTSIDE);
        x.set("batches",batches);x.withArray("evidence");
        var sections=JSON.createArrayNode();
        if(reset || !r.has("sections")){
            String[] titles={"评估摘要","评估范围与资料","读者服务演练概况","登记质量","咨询受理情况","首次解决情况","服务记录复核","待核事项","复盘小结"};
            for(int i=0;i<titles.length;i++)add(sections,"custom-reader-"+i,titles[i],"根据本次读者服务登记，说明"+titles[i]);
            add(sections,EVIDENCE,"证据与口径说明","列出登记册、记录范围及可比较的口径");
        }else sections=r.required("sections").deepCopy();
        if(compare && (reset || !oldCompare) && !contains(sections,HISTORY))add(sections,HISTORY,"多年度读者服务变化分析","核对相同口径下两年的首次解决率和变化");
        if(!compare && oldCompare)for(int i=sections.size()-1;i>=0;i--)if(HISTORY.equals(sections.get(i).path("id").asText()))sections.remove(i);
        ReviewTemplate.configure(r,sections);
        assess(r);
    }
    private static boolean contains(JsonNode sections,String id){for(JsonNode s:sections)if(id.equals(s.path("id").asText()))return true;return false;}
    private static void add(ArrayNode a,String id,String title,String focus){a.addObject().put("id",id).put("title",title).put("level",1).put("focus",focus);}
    static boolean comparable(JsonNode b){return CURRENT.equals(b.path("scope").asText()) || PAST.equals(b.path("scope").asText());}
    // Preserve the year/value association when a comparison table stores the years across columns.
    static String comparisonRows(JsonNode rows){
        if(!rows.isArray() || rows.size()<2)return "";
        Map<Integer,String> years=new LinkedHashMap<>();int metric=-1,change=-1,definition=-1;
        JsonNode header=rows.get(0);
        for(int c=0;c<header.size();c++){
            String label=header.get(c).asText().strip();
            if(label.matches("20[0-9]{2}年?"))years.put(c,label.substring(0,4));
            if(Set.of("指标","指标名称","项目").contains(label))metric=c;
            if(Set.of("变化","同比变化","变化事实","变化（百分点）").contains(label))change=c;
            if(label.contains("口径"))definition=c;
        }
        if(years.size()<2 || metric<0 || change<0 || definition<0)return "";
        var text=new StringBuilder();
        for(int i=1;i<rows.size();i++){
            JsonNode row=rows.get(i);if(!METRIC.equals(row.path(metric).asText().strip()))continue;
            String basis=row.path(definition).asText().replace(" ","");
            if(!(basis.equals("desk-v1") || basis.equals(DEFINITION.replace(" ","")) || basis.equals("同口径")))continue;
            for(var year:years.entrySet())text.append(year.getValue()).append("年").append(METRIC).append("为").append(row.path(year.getKey()).asText()).append('，');
            text.append("同口径").append(row.path(change).asText()).append("。\n");
        }
        return text.toString();
    }
    static boolean validates(JsonNode x,String text){
        List<JsonNode> rows=new ArrayList<>();for(JsonNode b:x.path("batches"))if(comparable(b))rows.add(b);
        if(rows.size()!=2 || rows.stream().anyMatch(b->!b.has("rate")) || !rows.get(0).path("definition").equals(rows.get(1).path("definition")))return false;
        rows.sort(Comparator.comparingInt(n->n.get("year").asInt()));
        String clean=text.replaceAll("\\s+","").replace('％','%');
        for(JsonNode b:rows){
            String pair=b.get("year")+"年?(?:的)?(?:读者咨询台)?(?:首次解决率)?(?:为|是|达|记录为|[:：，,])?"+b.get("rate")+"(?:\\.0+)?%";
            if(!Pattern.compile(pair).matcher(clean).find())return false;
        }
        int delta=rows.get(1).get("rate").asInt()-rows.get(0).get("rate").asInt();
        return clean.contains(METRIC) && (clean.contains("同口径") || clean.contains(DEFINITION.replace(" ","")))
                && Pattern.compile((delta>=0?"(?:提高|上升|增加|增长|提升)":"(?:下降|减少|降低)")+"了?"+Math.abs(delta)+"(?:\\.0+)?个百分点").matcher(clean).find()
                && !Pattern.compile("(未|没有|并非|不是|预计|假设|目标|不同口径|非同口径)").matcher(clean).find();
    }
    static void assess(ObjectNode r){
        var x=r.with("exercise");var mapping=x.putArray("mapping");int covered=0;
        JsonNode[] inherited=new JsonNode[10];inherited[0]=r.get("materialIds");
        boolean[] assigned=new boolean[10];
        boolean comparison=contains(r.path("sections"),HISTORY);
        Set<String> verifiedEvidence=new HashSet<>();
        for(JsonNode evidence:x.path("evidence")){
            boolean valid=comparison && validates(x,evidence.path("text").asText());
            if(valid)verifiedEvidence.add(evidence.get("id").asText());
            ((ObjectNode)evidence).put("validation",comparison?(valid?"通过跨年校验":"未满足跨年校验"):"本方案无需跨年校验");
        }
        for(JsonNode section:r.path("sections")){
            int level=section.path("level").asInt();
            JsonNode ids=section.path("materialIds").isEmpty()?inherited[level-1]:section.get("materialIds");inherited[level]=ids;
            assigned[level]=!section.path("materialIds").isEmpty() || assigned[level-1];
            var requiredNames=new HashSet<String>();section.path("requiredSources").forEach(n->requiredNames.add(n.asText()));
            Set<String> selected=new HashSet<>();ids.forEach(id->selected.add(id.asText()));
            String id=section.path("id").asText();boolean historical=HISTORY.equals(id), evidence=EVIDENCE.equals(id);
            var item=mapping.addObject().put("sectionId",id).put("title",section.path("title").asText());
            var refs=item.putArray("sources");var names=new HashSet<String>();int current=0,history=0;boolean hasRate=false;
            for(JsonNode b:x.path("batches")){
                if(!selected.contains(b.get("id").asText()))continue;
                String scope=b.path("scope").asText();
                if(CURRENT.equals(scope)){current++;hasRate|=b.has("rate");}
                if(PAST.equals(scope))history++;
                if(CURRENT.equals(scope) || PAST.equals(scope) && (historical||evidence) || evidence && BACKGROUND.equals(scope)
                        || scope.equals("补充材料") && !isEvidence(x,b.get("id").asText())
                        && (assigned[level] || requiredNames.contains(b.path("name").asText()))){
                    refs.add(b.get("id"));names.add(b.path("name").asText());
                }
            }
            boolean proof=false;
            for(JsonNode e:x.path("evidence"))if(selected.contains(e.path("id").asText())){
                boolean verified=historical && verifiedEvidence.contains(e.get("id").asText());
                boolean requested=requiredNames.contains(e.path("name").asText());
                if(verified || requested){
                    proof|=verified;refs.add(e.get("id"));names.add(e.path("name").asText());
                }
            }
            String gap=current==0?"缺少本场同口径的读者服务登记。":historical && (history==0||!proof)?RULE:"";
            if(current>0 && "custom-reader-5".equals(id) && !hasRate)gap="本场材料与指标登记册中的原件版本不符，请核对并选用已登记的完整场次数据。";
            for(JsonNode req:section.path("requiredSources"))if(!names.contains(req.asText()))gap+=" 缺少 "+req.asText();
            if(gap.isEmpty())covered++;
            String reason=historical?"新增：本次需解释跨年度服务变化。":evidence?"新增：保留指标口径和证据来源。":id.startsWith("custom-reader-")?"沿用报告基础结构。":"按本次方案新增。";
            item.put("gap",gap).put("reason",x.path("adjustments").path(id).asText(reason));
        }
        x.put("covered",covered);
    }
    static void noteChanges(ObjectNode r,JsonNode proposal){
        var notes=r.with("exercise").with("adjustments");
        for(JsonNode change:proposal.path("changes")){
            String id=change.path("section").asText();
            if("add".equals(change.path("kind").asText()))
                for(JsonNode s:r.path("sections"))if(s.get("title").equals(change.get("after")))id=s.get("id").asText();
            if(!id.isEmpty())notes.put(id,"按生成要求调整："+proposal.path("instruction").asText());
        }
    }
    static boolean isEvidence(JsonNode x,String id){for(JsonNode e:x.path("evidence"))if(id.equals(e.path("id").asText()))return true;return false;}
    static void requireReady(JsonNode r){
        if(!r.has("exercise"))return;
        for(JsonNode m:r.at("/exercise/mapping"))if(!m.path("gap").asText().isEmpty())
            throw new IllegalArgumentException("「"+m.path("title").asText()+"」"+m.path("gap").asText());
    }
    static ObjectNode planEvidence(JsonNode r){
        JsonNode x=r.required("exercise");var result=JSON.createObjectNode().put("covered",x.path("covered").asInt())
                .put("sections",x.path("mapping").size()).put("verifiedComparison",false);
        var gaps=result.putArray("gaps");
        for(JsonNode m:x.path("mapping")){
            if(!m.path("gap").asText().isEmpty())gaps.addObject().set(m.path("title").asText(),m.get("gap"));
            else if(HISTORY.equals(m.path("sectionId").asText()))result.put("verifiedComparison",true).set("comparisonChapter",m.get("title"));
        }
        return result;
    }
    static ArrayNode writingSources(JsonNode r,ArrayNode originals){
        var result=JSON.createArrayNode();Map<String,JsonNode> byId=new HashMap<>();originals.forEach(m->byId.put(m.get("id").asText(),m));
        for(JsonNode b:r.at("/exercise/batches")){
            String id=b.get("id").asText(),scope=b.path("scope").asText();
            if(OUTSIDE.equals(scope))continue;
            if(scope.equals("补充材料")){result.add(byId.get(id));continue;}
            var source=result.addObject().put("id",id).put("name",b.get("name").asText());var blocks=source.putArray("blocks");
            String summary=scope+"。模拟数据。"+b.get("year")+"年，登记"+b.get("count")+"条。口径版本 "+b.path("definition").asText()+"。"
                    +"本批原件质量核验：结构异常 "+b.path("invalidRows").asInt()+" 条，缺少复核单号 "+b.path("missingReferences").asInt()+" 条。";
            if(comparable(b) && b.has("rate"))summary+=METRIC+" "+b.get("rate")+"%。口径为"+DEFINITION+"。复用自"+b.path("register").asText()+"。";
            else if(comparable(b))summary+="本批材料没有匹配的已登记指标结果。";
            else summary+="仅用于解释口径差异。";
            blocks.addObject().put("type","paragraph").put("text",summary);
        }
        return result;
    }
    private ReaderExercise(){}
}
