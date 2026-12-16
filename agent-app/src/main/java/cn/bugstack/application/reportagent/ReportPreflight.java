package cn.bugstack.application.reportagent;

import cn.bugstack.application.word.WordDeliveryCheck;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;

import static cn.bugstack.application.reportagent.AgentMaterials.JSON;

/** Describe the actual inputs. Do not generate text, write a draft, or infer business coverage. */
final class ReportPreflight {
    private static final Pattern REQUESTS_SOURCE=Pattern.compile(
            "(?:根据|依据|参照|结合|使用|基于|请按|按照|参考)\\s*(?:我选择的|已选的?|所选的?|已上传的?|我上传的|上传的)?(?:附件|参考资料|上传文件|资料中的|所附文件)");
    private ReportPreflight(){}

    static ObjectNode inspect(ObjectNode state,JsonNode record){
        var info=state.required("contentTemplate");
        boolean editing="edit".equals(info.path("mode").asText());
        var result=JSON.createObjectNode().put("name",state.path("title").asText())
                .put("mode",info.path("mode").asText()).put("profile",info.path("profile").asText())
                .put("templateRevision",info.path("styleRevision").asInt())
                .put("frontMatter",record.path("frontMatter").size());
        if(info.has("styleTemplateRevision"))result.set("styleTemplateRevision",info.get("styleTemplateRevision"));
        var issues=result.putArray("issues");
        String prompt=state.at("/job/prompt").asText();
        boolean ready=!prompt.isBlank() && prompt.length()<=6000;
        if(!ready)issues.add("请填写 1 至 6,000 字的具体要求。");
        var items=TemplateCoverage.requirements(prompt);
        result.set("requirements",items);
        if(!editing && items.size()>TemplateCoverage.MAX_ITEMS)
            issues.add("要求超过 "+TemplateCoverage.MAX_ITEMS+" 项，生成后无法逐项自动核对。可合并重复要求或分批修订。");
        if(WordDeliveryCheck.placeholder(prompt))issues.add("输入中含有占位符，请确认是否需要替换成实际内容。");
        if(state.path("sources").isEmpty() && REQUESTS_SOURCE.matcher(prompt).find())
            issues.add("要求提到了附件或参考资料，当前尚未选择资料。如果已在要求中写明依据，可直接继续。");
        describeSections(state,result,issues,editing);
        describeSources(state,result,issues);
        return result.put("ready",ready);
    }

    private static void describeSections(ObjectNode state,ObjectNode result,ArrayNode issues,boolean editing){
        var blocks=state.required("templateBlocks");
        Set<Integer> planned=new HashSet<>();
        if(!editing)for(var s:new TemplateChapters(state).plan().path("sections"))planned.add(s.path("index").asInt());
        int target=WordIntent.index(blocks,state.at("/job/targetId").asText());
        int reference=WordIntent.index(blocks,state.at("/job/referenceId").asText());
        int targetEnd=target<0?-1:SrsChapterEdits.end(blocks,target);
        int refEnd=reference<0?-1:SrsChapterEdits.end(blocks,reference);
        var sections=result.putArray("sections");
        int tables=0,locked=0,lockedTables=0,targets=0,targetTables=0;
        for(int i=0;i<blocks.size();){
            var heading=blocks.get(i);
            String role;
            if(!editing)role=planned.contains(sections.size())?"write":"heading";
            else if(i>=reference && i<refEnd)role="reference";
            else if(target<0)role="locate";
            else if(i>=target && i<targetEnd){role="target";targets++;}
            else role="keep";
            var section=sections.addObject().put("title",heading.path("text").asText())
                    .put("number",heading.path("number").asText()).put("level",heading.path("level").asInt())
                    .put("role",role);
            int paragraphs=0,protectedCount=0;
            var samples=section.putArray("tablePlans");
            boolean placeholder=WordDeliveryCheck.placeholder(heading.path("text").asText());
            for(i++;i<blocks.size() && !blocks.get(i).has("level");i++){
                var block=blocks.get(i);
                if(block.path("locked").asBoolean()){
                    protectedCount++;
                    if(block.has("rows"))lockedTables++;
                    placeholder|=WordDeliveryCheck.placeholder(block.toString());
                }else if(block.has("rows")){
                    var rows=block.required("rows");
                    boolean grouped=block.path("variableRows").asBoolean();
                    var sample=samples.addObject().put("rows",rows.size()).put("grouped",grouped);
                    // The first row in a grouped form may contain example values beside labels.
                    if(!grouped)sample.set("headers",rows.get(0));
                }else paragraphs++;
            }
            section.put("paragraphs",paragraphs).put("tables",samples.size()).put("protected",protectedCount);
            if(placeholder)issues.add("「"+section.path("title").asText()+"」的标题或保护内容含占位符，请先在原稿中核对。");
            tables+=samples.size();
            if("target".equals(role))targetTables+=samples.size();
            locked+=protectedCount;
        }
        result.put("writeCount",planned.size()).put("targetCount",targets).put("targetTables",targetTables)
                .put("tableCount",tables).put("protectedCount",locked).put("protectedTables",lockedTables);
        if(lockedTables>0)issues.add(lockedTables+" 张复杂表格将保留原文。如需填写，请先检查嵌套表格、纵向合并或特殊内容。");
    }

    private static void describeSources(ObjectNode state,ObjectNode result,ArrayNode issues){
        var list=result.putArray("sources");
        var seen=new HashMap<String,String>();
        int truncated=0,duplicates=0;
        for(var source:state.path("sources")){
            var item=list.addObject();
            for(String field:new String[]{"ref","name","truncated","simulated"})item.set(field,source.get(field));
            item.set("excerpt",state.path("evidence").get(list.size()-1).required("excerpt"));
            if(source.path("truncated").asBoolean())truncated++;
            String digest=source.path("sha256").asText();
            if(digest.isEmpty())continue;
            String previous=seen.putIfAbsent(digest,source.path("ref").asText());
            if(previous!=null){item.put("duplicateOf",previous);duplicates++;}
        }
        if(truncated>0)issues.add(truncated+" 份资料仅使用前 6,000 字以内的摘录，请核对关键内容是否包含在内。");
        if(duplicates>0)issues.add(duplicates+" 份资料与已选文件内容相同，可移除重复文件。");
    }
}
