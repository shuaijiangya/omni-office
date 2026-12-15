package cn.bugstack.application.reportagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;
import java.util.regex.Pattern;
import static cn.bugstack.application.reportagent.SrsTableLayout.*;

/** Resolve destructive edits against a single draft. Never send model-generated replacement tables to Word. */
final class SrsDeletions {
    private final SrsEdits draft;
    private final List<ObjectNode> blocks=new ArrayList<>();
    private final Map<String,ObjectNode> byId=new HashMap<>();
    private final Map<String,String> sections=new HashMap<>();
    private final Map<String,String> tableLabels=new HashMap<>();
    private final Map<String,Set<Integer>> rows=new LinkedHashMap<>(),columns=new LinkedHashMap<>();
    private final Set<String> remove=new LinkedHashSet<>(),requested=new LinkedHashSet<>(),deleted=new LinkedHashSet<>();
    private final Map<String,List<Definition>> definitions=new LinkedHashMap<>();
    private final Map<String,String> locations=new LinkedHashMap<>();
    private final Set<String> obsoleteData=new HashSet<>(),retainedData=new HashSet<>();
    private static final Pattern FIELD=Pattern.compile("^(?:前置条件|条件|输入|输出|行为|可观察行为|预期行为|异常|异常处理|边界条件|触发条件|后置条件|验收条件|处理逻辑)\\s*[:：].*");
    private static final Pattern LOCATION=Pattern.compile("("+SrsReview.CODE+")\\s*[，,]\\s*第\\s*([0-9]+(?:\\.[0-9]+)*)\\s*条");
    private static final Pattern ID_IN_TEXT=Pattern.compile("(?<![A-Za-z0-9_.-])"+SrsReview.CODE+"(?![A-Za-z0-9_.-])");
    private static final Pattern REQUIREMENT=Pattern.compile("(?:请)?(?:删除|移除|删掉)\\s*需求(?:编号)?[：:为\\s]*("+SrsReview.CODE+")"
            +"(?:[，,\\s]*(?:并)?(?:同步)?(?:清理|删除)关联的?(?:检验|验证)(?:和|、|及|与)追踪记录)?");
    private static final Pattern AXIS=Pattern.compile("(?:请)?(?:删除|移除|删掉)\\s*表\\s*(\\d{1,4})\\s*的?\\s*"
            +"(?:第\\s*(\\d{1,4})\\s*(行|条数据|列)|[「“\"]([^」”\"]{1,80})[」”\"]\\s*列)");
    private static final class Definition {
        final int index,row;
        Definition(int index,int row){this.index=index;this.row=row;}
    }
    static final class Refused extends IllegalArgumentException {
        Refused(String reason){super(reason+"，工作稿未更改。");}
    }
    SrsDeletions(SrsEdits draft){
        this.draft=draft;
        String section="正文";
        for(JsonNode node:draft.blocks){
            var b=(ObjectNode)node;
            if(b.has("level"))section=b.path("text").asText();
            blocks.add(b);byId.put(id(b),b);sections.put(id(b),section);
        }
        boolean numbered=blocks.stream().anyMatch(b->b.has("rows") && b.has("caption"));
        int index=0;
        for(var b:blocks)if(b.has("rows")){
            String fallback=numbered?sections.get(id(b)):"表 "+(++index)+"　"+sections.get(id(b));
            tableLabels.put(id(b),b.path("caption").asText(fallback));
        }
    }
    private static String id(JsonNode b){return b.path("id").asText();}
    private static String binding(JsonNode b){return b.path("binding").asText();}
    private static String slot(JsonNode b){return b.path("slot").asText();}
    private static String text(JsonNode b){return b.path("text").asText().strip();}
    private static String code(String value){return value.strip().toUpperCase(Locale.ROOT);}
    private String label(JsonNode b){return tableLabels.getOrDefault(id(b),sections.get(id(b)));}
    private static void mark(Map<String,Set<Integer>> cuts,String id,int index){
        cuts.computeIfAbsent(id,key->new TreeSet<>()).add(index);
    }
    private boolean removed(JsonNode b,int r){
        return remove.contains(id(b)) || rows.getOrDefault(id(b),Set.of()).contains(r);
    }

    // Only fully specified commands take this shortcut. Other requests use the conversation model.
    boolean exact(String prompt){
        String command=prompt.strip().replaceFirst("[。！!]$","").strip();
        var req=REQUIREMENT.matcher(command);
        if(req.matches()){requested.add(code(req.group(1)));return true;}
        String[] parts=command.split("[，,；;]\\s*(?:并|再|同时)?",-1);
        if(parts.length>120 || !Arrays.stream(parts).allMatch(p->AXIS.matcher(p.strip()).matches()))return false;
        for(String part:parts){
            var m=AXIS.matcher(part.strip());
            if(!m.matches())return false;
            ObjectNode target=null;
            Pattern caption=Pattern.compile("^表\\s*"+m.group(1)+"(?!\\d)");
            for(var b:blocks)if(b.has("rows") && caption.matcher(label(b)).find()){
                if(target!=null)throw new Refused("表号重复，请指定章节和表名");
                target=b;
            }
            if(target==null)throw new Refused("未找到表 "+m.group(1)+"，请核对正文题注中的表号");
            boolean row=m.group(4)==null && !"列".equals(m.group(3));
            int pos=-1;
            if(m.group(4)!=null){
                var header=target.at("/rows/0");
                for(int c=0;c<header.size();c++)if(header.get(c).asText().strip().equals(m.group(4))){
                    if(pos>=0)throw new Refused("列名重复，请指定第几列");
                    pos=c;
                }
                if(pos<0)throw new Refused("没有匹配的列名，请核对表头");
            }else pos=Integer.parseInt(m.group(2))-("条数据".equals(m.group(3))?0:1);
            plan(target.objectNode().put("op",row?"deleteRow":"deleteColumn").put("id",id(target)).put(row?"row":"column",pos));
        }
        return true;
    }
    boolean active(){return !(remove.isEmpty() && rows.isEmpty() && columns.isEmpty() && requested.isEmpty());}
    private void removeSection(int index){
        var b=blocks.get(index);
        int level=b.path("level").asInt();
        remove.add(id(b));
        if(level>0)for(int j=index+1;j<blocks.size() && blocks.get(j).path("level").asInt(99)>level;j++)
            remove.add(id(blocks.get(j)));
    }
    boolean plan(JsonNode op){
        String type=op.path("op").asText();
        if(!Set.of("deleteRow","deleteColumn","deleteRequirement","delete").contains(type))return false;
        if(type.equals("deleteRequirement")){
            String key=code(op.path("requirementId").asText(""));
            if(!key.matches(SrsReview.CODE))throw new Refused("请提供完整的需求编号");
            requested.add(key);return true;
        }
        var b=byId.get(op.path("id").asText());
        if(b==null)throw new Refused("找不到选定的内容块");
        if(type.equals("delete")){
            removeSection(blocks.indexOf(b));
            return true;
        }
        if(!b.has("rows"))throw new Refused("请选择要删除行列的表格");
        if(b.has("variableRows"))throw new Refused("分组表请修改单元格，避免破坏合并关系");
        boolean row=type.equals("deleteRow");
        JsonNode pos=op.path(row?"row":"column");
        JsonNode data=b.get("rows");
        if(!pos.isInt() || pos.asInt()<(row?1:0) || pos.asInt()>=(row?data.size():data.get(0).size()))
            throw new Refused(row?"行号超出范围或选中了表头":"列号超出范围");
        mark(row?rows:columns,id(b),pos.asInt());
        return true;
    }
    private void define(String key,int index,int r){
        if(key.matches(SrsReview.CODE))
            definitions.computeIfAbsent(code(key),k->new ArrayList<>()).add(new Definition(index,r));
    }
    private void index(){
        for(int i=0;i<blocks.size();i++){
            var b=blocks.get(i);
            if(!b.has("rows")){
                var m=SrsReview.DEFINITION.matcher(text(b));if(m.find())define(m.group(1),i,-1);
            }else if(binding(b).equals("capability")){
                define(SrsReview.token(cell(b,1,1),"SRS"),i,-1);
            }else if(binding(b).isEmpty()){
                var roles=new Roles(b.at("/rows/0"),sections.get(id(b)));
                if(roles.definition)for(int r=1;r<b.get("rows").size();r++)
                    define(b.get("rows").get(r).get(roles.req).asText().strip(),i,r);
            }
        }
    }
    private void deleteDefinition(Definition def){
        var b=blocks.get(def.index);
        if(def.row>=1){mark(rows,id(b),def.row);return;}
        if(b.has("level")){removeSection(def.index);return;}
        remove.add(id(b));
        if(binding(b).equals("capability")){
            // A generated 3.2.x heading belongs to this one capability, not the next one.
            if(def.index>0 && (def.index+1==blocks.size() || blocks.get(def.index+1).has("level"))){
                var previous=blocks.get(def.index-1);
                if(previous.has("level") && slot(b).startsWith("3.2.") && slot(previous).equals(slot(b)))remove.add(id(previous));
            }
        }else if(!b.has("level")){
            for(int j=def.index+1;j<blocks.size();j++){
                var next=blocks.get(j);
                if(next.has("level") || !FIELD.matcher(text(next)).matches())break;
                remove.add(id(next));
            }
        }
    }
    void finish(){
        if(!active())return;
        if(!draft.nativeTemplate())index();
        for(String key:requested){
            if(!definitions.containsKey(key))throw new Refused("未找到该需求的唯一定义，请核对需求编号");
        }
        for(var entry:definitions.entrySet()){
            var defs=entry.getValue();
            if(!requested.contains(entry.getKey()) && defs.stream().noneMatch(d->removed(blocks.get(d.index),d.row)))continue;
            if(defs.size()!=1)throw new Refused("存在重复的需求编号，请先核对定义");
            deleted.add(entry.getKey());deleteDefinition(defs.get(0));
        }
        if(!deleted.isEmpty()){
            draft.risks.add("删除需求 "+String.join("、",deleted)+" 并清理关联检验与追踪");
            reconcile();
            draft.risks.add("请复核系统概述等未标注编号的文字，这些内容会保留");
        }
        if(!remove.isEmpty())draft.risks.add("删除原有内容");
        if(!rows.isEmpty() || !columns.isEmpty())draft.risks.add("删除表格行或列");
        for(var b:blocks){
            if(remove.contains(id(b))){
                if(b.has("manual"))draft.risks.add("删除包含手工修改的内容");
                change(b,"删除 · "+label(b),b.has("rows")?readableRows(b.get("rows")):text(b),"",-1,-1);
            }else if(b.has("rows"))projectTable(b);
        }
        for(int i=draft.blocks.size()-1;i>=0;i--)
            if(remove.contains(id(draft.blocks.get(i))))draft.blocks.remove(i);
        if(!deleted.isEmpty())retainEmptySections();
        if(!remove.isEmpty() && !draft.nativeTemplate())refreshLabels();
    }
    private static String readableRows(JsonNode rows){
        var lines=new StringJoiner("\n");
        for(var row:rows){
            var cells=new StringJoiner("　");
            for(var cell:row)cells.add(cell.asText());
            lines.add(cells.toString());
        }
        return lines.toString();
    }
    private void retainEmptySections(){
        for(int i=draft.blocks.size()-1;i>=0;i--){
            JsonNode heading=draft.blocks.get(i);
            if(!heading.has("level") || (i+1<draft.blocks.size() &&
                    draft.blocks.get(i+1).path("level").asInt(99)>heading.get("level").asInt()))continue;
            String value=slot(heading).equals("3.4")?"本节暂无关联的内部接口，待确认。":"本节暂无已定义的需求，待确认。";
            var p=draft.blocks.objectNode().put("type","paragraph").put("id",UUID.randomUUID().toString().substring(0,12))
                    .put("text",value);
            if(heading.has("slot"))p.put("slot",slot(heading));
            draft.blocks.insert(i+1,p);
            change(p,"保留空章节 · "+text(heading),"",value,-1,-1);
        }
    }
    private void projectTable(ObjectNode b){
        Set<Integer> rr=rows.getOrDefault(id(b),Set.of()),cc=columns.getOrDefault(id(b),Set.of());
        if(rr.isEmpty() && cc.isEmpty())return;
        ArrayNode data=b.withArray("rows");
        if(cc.size()>=data.get(0).size())throw new Refused("表格至少需要保留一列");
        for(int r:rr){
            var values=new ArrayList<String>();
            for(int c=0;c<data.get(r).size();c++)values.add(data.get(0).get(c).asText()+"　"+data.get(r).get(c).asText());
            change(b,label(b)+" · 删除第 "+(r+1)+" 行",String.join("\n",values),"",r,0).put("axis","row");
        }
        for(int c:cc){
            List<String> values=new ArrayList<>();
            for(int r=1;r<data.size();r++)values.add("第 "+(r+1)+" 行　"+data.get(r).get(c).asText());
            change(b,label(b)+" · 删除第 "+(c+1)+" 列「"+data.get(0).get(c).asText()+"」",String.join("\n",values),"",0,c).put("axis","column");
        }
        if(project(b,rr,cc))draft.risks.add("删除包含手工修改的单元格");
    }
    private ObjectNode change(ObjectNode b,String kind,String before,String after,int r,int c){
        ObjectNode ch=draft.changes.addObject().put("id",id(b)).put("kind",kind).put("before",before).put("after",after);
        if(r>=0)ch.put("row",r).put("column",c);
        return ch;
    }
    private void replace(ObjectNode b,int r,int c,String value){
        boolean paragraph=r<0;
        String before=paragraph?b.path("text").asText():b.get("rows").get(r).get(c).asText();
        if(before.equals(value))return;
        if(b.path("manual").path(paragraph?"text":r+"-"+c).asBoolean())draft.risks.add("将同步更新手工修改的位置");
        change(b,label(b)+" · 更新关联引用",before,value,r,c);
        if(paragraph)b.put("text",value);
        else ((ArrayNode)b.get("rows").get(r)).set(c,com.fasterxml.jackson.databind.node.TextNode.valueOf(value));
    }
    private void reconcile(){
        List<String> allNames=new ArrayList<>(),keptNames=new ArrayList<>(),remaining=new ArrayList<>();
        for(var b:blocks)if(binding(b).equals("capability")){
            String key=SrsReview.token(cell(b,1,1),"SRS");
            String name=cell(b,1,1).asText().replaceFirst("^SRS-[0-9]+\\s*","").strip();
            allNames.add(name);
            if(!remove.contains(id(b))){
                keptNames.add(name);remaining.add(key);
                locations.put(key,"3.2."+remaining.size());
            }
        }
        String originalNames=String.join("、",allNames),names=String.join("、",keptNames);
        for(var b:blocks){
            if(remove.contains(id(b)))continue;
            if(!b.has("rows")){
                String value=text(b);
                if(slot(b).equals("3.4") && deleted.contains(value.split("[　\\s]",2)[0]))remove.add(id(b));
                if(slot(b).equals("3") && !originalNames.isEmpty() && value.startsWith("本次范围包括"+originalNames+"。"))
                    replace(b,-1,-1,value.replace("本次范围包括"+originalNames+"。",names.isEmpty()?"当前无已列明的能力需求。":"本次范围包括"+names+"。"));
                continue;
            }
            int column;
            switch(binding(b)){
                case "mode":
                    if(!allNames.equals(keptNames) && row(b,1)>0 && col(b,2)>=0 && !removed(b,row(b,1))
                            && cell(b,1,2).asText().matches("SRS-\\d+(?: 至 SRS-\\d+|(?:、SRS-\\d+)+)?"))
                        replace(b,row(b,1),col(b,2),String.join("、",remaining));
                    continue;
                case "external":
                    if(!originalNames.isEmpty() && row(b,2)>0 && col(b,1)>=0 && !removed(b,row(b,2))
                            && cell(b,2,1).asText().startsWith(originalNames+"的输入"))
                        replace(b,row(b,2),col(b,1),(names.isEmpty()?"业务":names)+cell(b,2,1).asText().substring(originalNames.length()));
                    continue;
                case "priority":case "qualification":case "reverse":column=col(b,0);break;
                case "forward":column=col(b,2);break;
                case "records":column=col(b,3);break;
                case "":
                    var roles=new Roles(b.at("/rows/0"),sections.get(id(b)));
                    if(!roles.links)continue;
                    column=roles.req;break;
                default:continue;
            }
            if(column<0)throw new Refused("缺少关联需求编号列，无法安全判断需要清理的记录");
            for(int r=1;r<b.get("rows").size();r++){
                if(removed(b,r))continue;
                var record=b.get("rows").get(r);
                String value=record.path(column).asText().strip();
                var location=LOCATION.matcher(value);
                boolean withLocation=location.matches();
                String target=code(withLocation?location.group(1):value);
                if(binding(b).equals("records")){
                    String key=record.path(col(b,1)).asText().strip();
                    if(!key.isEmpty())(deleted.contains(target)?obsoleteData:retainedData).add(key);
                }
                if(deleted.contains(target)){
                    mark(rows,id(b),r);
                }else if(withLocation && locations.containsKey(target) && location.group(2).startsWith("3.2.")){
                    replace(b,r,column,target+"，第 "+locations.get(target)+" 条");
                }else{
                    var keys=SrsReview.ID_SEPARATOR.split(value);
                    if(Arrays.stream(keys).anyMatch(k->!k.matches(SrsReview.CODE))){
                        var ids=ID_IN_TEXT.matcher(value);
                        while(ids.find())if(deleted.contains(code(ids.group())))
                            throw new Refused(label(b)+" 第 "+(r+1)+" 行的需求编号含有说明文字，请先明确关联编号");
                        continue;
                    }
                    var retained=new ArrayList<String>();
                    for(String key:keys)if(!deleted.contains(code(key)))retained.add(key);
                    if(retained.size()!=keys.length){
                        if(retained.isEmpty())mark(rows,id(b),r);
                        else replace(b,r,column,String.join("、",retained));
                    }
                }
            }
        }
        obsoleteData.removeAll(retainedData);
        for(var b:blocks)if(binding(b).equals("fields") && !remove.contains(id(b))){
            for(int r=1;r<b.get("rows").size();r++)
                if(obsoleteData.contains(b.get("rows").get(r).path(col(b,0)).asText().split("[　\\s]",2)[0]))mark(rows,id(b),r);
        }
    }
    private void refreshLabels(){
        int number=1,section=0;
        String oldSlot="",newSlot="";
        for(JsonNode node:draft.blocks){
            var b=(ObjectNode)node;
            if(b.has("level") && slot(b).matches("3\\.2\\.\\d+")){
                oldSlot=slot(b);newSlot="3.2."+(++section);b.put("number",newSlot);
            }
            if(!oldSlot.isEmpty() && slot(b).equals(oldSlot))b.put("slot",newSlot);
            if(b.has("rows") && b.has("caption"))
                b.put("caption",b.get("caption").asText().replaceFirst("^表\\s*[0-9]+","表 "+(++number)));
        }
    }
}
