package cn.bugstack.application.reportagent;

import cn.bugstack.application.word.WordDocuments;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.*;
import java.util.regex.Pattern;
import static cn.bugstack.application.reportagent.AgentMaterials.JSON;

/** Read-only checks on the selected snapshot. Only explicit IDs are evidence of traceability. */
final class SrsReview {
    static final String CODE="[A-Za-z0-9][A-Za-z0-9_.-]{0,79}";
    static final Pattern ID_SEPARATOR=Pattern.compile("[、，,;；/／\\s]+");
    static final Pattern DEFINITION=Pattern.compile("^\\s*需求(?:编号|标识|ID)\\s*[:：]\\s*("+CODE+")",Pattern.CASE_INSENSITIVE);
    private static final Pattern OPEN=Pattern.compile("待确认|待核实|待补充|待定|\\bTBD\\b",Pattern.CASE_INSENSITIVE);
    private final ObjectNode result=JSON.createObjectNode();
    private final ArrayNode issues=result.putArray("issues"),pending=result.putArray("pending");
    private final ArrayNode business=result.putArray("business");
    private final Map<String,Location> definitions=new LinkedHashMap<>();
    private final Map<String,Map<String,Location>> tests=new LinkedHashMap<>(),traces=new LinkedHashMap<>();
    private final Set<String> duplicates=new HashSet<>();
    private boolean hasTests,hasTraces;
    private final Map<String,String> sources=new LinkedHashMap<>(),forward=new HashMap<>(),reverse=new HashMap<>();
    private final Map<String,Location> links438=new HashMap<>();
    static String token(JsonNode value,String prefix){
        var match=Pattern.compile("(?<![A-Za-z0-9_-])"+prefix+"-[0-9]+(?![A-Za-z0-9_-])").matcher(value.asText());
        return match.find()?match.group():"";
    }

    static boolean identifierColumn(String title){
        return WordDocuments.identifierColumn(title);
    }

    static final class Location {
        final String id,section;
        final int row,column;
        Location(JsonNode block,String section,int row,int column){
            this.id=block.path("id").asText();this.section=section;this.row=row;this.column=column;
        }
        void report(ArrayNode list,String message){
            var item=list.addObject().put("id",id).put("section",section).put("message",message);
            if(row>=0)item.put("row",row).put("column",column);
        }
    }

    static ObjectNode inspect(JsonNode blocks){
        var check=new SrsReview();
        String section="正文";
        for(JsonNode block:blocks){
            if(block.has("level"))section=block.path("text").asText();
            if(block.has("rows"))check.table(block,section);
            else{
                var loc=new Location(block,section,-1,-1);
                String value=block.path("text").asText();
                if(OPEN.matcher(value).find())loc.report(check.pending,value);
                var match=DEFINITION.matcher(value);
                if(match.find())check.define(match.group(1),loc);
            }
        }
        return check.compare();
    }

    private void define(String value,Location loc){
        String id=value.toUpperCase(Locale.ROOT);
        if(definitions.putIfAbsent(id,loc)!=null){
            duplicates.add(id);
            loc.report(issues,id+" 在正文中重复定义，请核对需求编号。");
        }
    }

    private void table(JsonNode block,String section){
        JsonNode rows=block.get("rows"),header=rows.path(0);
        boolean variable=block.path("variableRows").asBoolean();
        for(int r=variable?0:1;r<rows.size();r++)for(int c=0;c<rows.get(r).size();c++){
            String text=rows.get(r).get(c).asText();
            if(OPEN.matcher(text).find())
                new Location(block,section,r,c).report(pending,variable?text:header.path(c).asText()+" · "+text);
        }
        String binding=block.path("binding").asText();
        if(!binding.isEmpty()){
            if(binding.equals("capability")){
                String id=token(SrsTableLayout.cell(block,1,1),"SRS");
                var loc=new Location(block,section,Math.max(0,SrsTableLayout.row(block,1)),Math.max(0,SrsTableLayout.col(block,1)));
                if(id.isEmpty()){loc.report(issues,"能力需求缺少编号。");return;}
                define(id,loc);sources.put(id,token(SrsTableLayout.cell(block,2,1),"USR"));
                var ids=Pattern.compile("(?<![A-Za-z0-9_-])V-[0-9]+(?![A-Za-z0-9_-])").matcher(SrsTableLayout.cell(block,6,1).asText());
                var refs=new LinkedHashMap<String,Location>();
                while(ids.find())refs.put(ids.group(),new Location(block,section,SrsTableLayout.row(block,6),SrsTableLayout.col(block,1)));
                if(refs.isEmpty())loc.report(issues,id+" 未引用检验编号。");
                else traces.put(id,refs);
            }else if(binding.equals("qualification")){
                hasTests=true;
                for(int r=1;r<rows.size();r++){
                    var row=rows.get(r);String id=token(row.path(SrsTableLayout.col(block,0)),"SRS"),v=token(row.path(SrsTableLayout.col(block,4)),"V");
                    var pos=new Location(block,section,r,0);
                    if(id.isEmpty() || v.isEmpty())pos.report(issues,"请核对检验表的需求编号和检验编号。");
                    else if(tests.computeIfAbsent(id,k->new LinkedHashMap<>()).putIfAbsent(v,pos)!=null)
                        pos.report(issues,id+" 的检验编号重复。");
                    for(int original=2;original<=3;original++){
                        int col=SrsTableLayout.col(block,original);
                        if(row.path(col).asText().isBlank())
                            new Location(block,section,r,Math.max(0,col)).report(business,id+" 缺少检验条件或通过判据。");
                    }
                }
            }else if(binding.equals("forward") || binding.equals("reverse")){
                boolean f=binding.equals("forward");
                var links=f?forward:reverse;
                for(int r=1;r<rows.size();r++){
                    int col=SrsTableLayout.col(block,f?2:0);
                    var row=rows.get(r);String id=token(row.path(col),"SRS"),src=token(row.path(SrsTableLayout.col(block,f?0:1)),"USR");
                    var pos=new Location(block,section,r,Math.max(0,col));links438.put(id,pos);
                    if(id.isEmpty() || src.isEmpty() || links.putIfAbsent(id,src)!=null)pos.report(issues,"追踪表的来源或需求编号为空或重复。");
                }
            }
            return;
        }
        var roles=new SrsTableLayout.Roles(header,section);
        int req=roles.req,test=roles.test;
        boolean trace=roles.trace,definitionsTable=roles.definition,links=roles.links && test>=0;
        hasTests|=links && !trace;
        hasTraces|=links && trace;
        for(int r=1;r<rows.size();r++){
            JsonNode row=rows.get(r);
            if(!links && !definitionsTable)continue;
            String id=row.path(req).asText().strip().toUpperCase(Locale.ROOT);
            var loc=new Location(block,section,r,req);
            if(links && !id.matches(CODE)){
                String[] ids=ID_SEPARATOR.split(id,-1);
                if(ids.length>1 && Arrays.stream(ids).allMatch(key->key.matches(CODE))){
                    for(String one:ids)relation(row,block,section,r,one,roles);
                    continue;
                }
            }
            if(!id.matches(CODE)){
                loc.report(issues,"请核对本行的需求编号，当前无法自动匹配。");continue;
            }
            if(definitionsTable){define(id,loc);continue;}
            relation(row,block,section,r,id,roles);
        }
    }
    private void relation(JsonNode row,JsonNode block,String section,int r,String id,SrsTableLayout.Roles roles){
        int test=roles.test,expected=roles.expected,method=roles.method;
        boolean trace=roles.trace;
        if(!trace){
            if(method>=0 && row.path(method).asText().isBlank())
                new Location(block,section,r,method).report(business,id+" 缺少验证步骤，请给出输入和触发条件。");
            if(expected<0){
                if(r==1)new Location(block,section,0,test).report(business,"验证表未识别到预期结果列，请核对通过条件写在哪里。");
            }else{
                String value=row.path(expected).asText().strip();
                if(value.isEmpty() || value.matches("(?:计算|执行|处理|运行|功能|验证|测试|输出|返回|显示)*(?:结果)?(?:正确|正常|成功|符合预期|通过)(?:[，,、]异常(?:返回)?提示)?[。！]?"))
                    new Location(block,section,r,expected).report(business,id+" 未给出可复核的预期结果，请补充具体数值、状态或错误反馈。");
            }
        }
        var relation=trace?traces:tests;
        var position=new Location(block,section,r,test);
        for(String code:ID_SEPARATOR.split(row.path(test).asText().strip().toUpperCase(Locale.ROOT),-1)){
            if(!code.matches(CODE)){position.report(issues,id+" 的验证编号为空或无法识别。");continue;}
            if(relation.computeIfAbsent(id,key->new LinkedHashMap<>()).putIfAbsent(code,position)!=null)
                position.report(issues,id+" 与 "+code+" 的对应关系重复。");
        }
    }

    private ObjectNode compare(){
        if(!sources.isEmpty()){
            hasTraces=!forward.isEmpty() && !reverse.isEmpty();
            for(var item:sources.entrySet()){
                String id=item.getKey(),source=item.getValue();
                if(source.isEmpty() || !source.equals(forward.get(id)) || !source.equals(reverse.get(id))){
                    links438.getOrDefault(id,definitions.get(id)).report(issues,id+" 的来源与正向、逆向追踪表不一致。");
                    duplicates.add(id);
                }
            }
            for(String id:links438.keySet())if(!sources.containsKey(id))
                links438.get(id).report(issues,id+" 在追踪表中没有对应的能力需求。");
        }
        Set<String> ids=new LinkedHashSet<>(definitions.keySet());
        ids.addAll(tests.keySet());ids.addAll(traces.keySet());
        int matched=0;
        for(String id:ids){
            Map<String,Location> expected=tests.getOrDefault(id,Map.of()),actual=traces.getOrDefault(id,Map.of());
            Location source=definitions.get(id);
            if(source==null){
                var pos=expected.isEmpty()?actual:expected;
                pos.values().iterator().next().report(issues,id+" 在表中有记录，未找到相应的正文定义。");
            }else if(expected.isEmpty()){
                source.report(issues,id+" 未找到验证项。");
            }else if(actual.isEmpty()){
                source.report(issues,id+" 未找到追踪记录。");
            }else if(!expected.keySet().equals(actual.keySet())){
                Location pos=actual.entrySet().stream().filter(e->!expected.containsKey(e.getKey()))
                        .map(Map.Entry::getValue).findFirst().orElse(actual.values().iterator().next());
                pos.report(issues,id+" 的验证表为 "+String.join("、",expected.keySet())+"，追踪表为 "+String.join("、",actual.keySet())+"。");
            }else if(!duplicates.contains(id))matched++;
        }
        return result.put("requirements",definitions.size()).put("matched",matched)
                .put("hasTests",hasTests).put("hasTraces",hasTraces);
    }
}
