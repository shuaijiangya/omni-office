package cn.bugstack.application.reportagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;
import static cn.bugstack.application.reportagent.AgentMaterials.JSON;

/** Keep the original Word cell coordinates when projecting a table onto its remaining rows and columns. */
final class SrsTableLayout {
    private SrsTableLayout(){}
    static int original(JsonNode table,String axis,int now){
        return table.path(axis).path(now).asInt(now);
    }
    private static int current(JsonNode table,String axis,int origin){
        JsonNode map=table.path(axis);
        if(!map.isArray())return origin;
        for(int i=0;i<map.size();i++)if(map.get(i).asInt()==origin)return i;
        return -1;
    }
    static int row(JsonNode b,int original){return current(b,"sourceRows",original);}
    static int col(JsonNode b,int original){return current(b,"sourceColumns",original);}
    static JsonNode cell(JsonNode b,int originalRow,int originalCol){
        return b.path("rows").path(row(b,originalRow)).path(col(b,originalCol));
    }
    static void appended(ObjectNode table){
        if(table.has("sourceRows")){
            ArrayNode map=table.withArray("sourceRows");
            map.add(map.get(map.size()-1).asInt()+1);
        }
    }
    static boolean project(ObjectNode table,Set<Integer> rows,Set<Integer> cols){
        ArrayNode old=table.withArray("rows");
        if(cols.size()>=old.get(0).size())throw new IllegalArgumentException("表格至少保留一列");
        ArrayNode data=JSON.createArrayNode(),rmap=JSON.createArrayNode(),cmap=JSON.createArrayNode();
        ObjectNode manual=JSON.createObjectNode();
        for(int c=0;c<old.get(0).size();c++)if(!cols.contains(c))cmap.add(original(table,"sourceColumns",c));
        for(int r=0;r<old.size();r++){
            if(rows.contains(r))continue;
            rmap.add(original(table,"sourceRows",r));
            ArrayNode next=data.addArray();
            for(int c=0;c<old.get(r).size();c++){
                if(cols.contains(c))continue;
                if(table.path("manual").path(r+"-"+c).asBoolean())manual.put((data.size()-1)+"-"+next.size(),true);
                next.add(old.get(r).get(c));
            }
        }
        boolean lost=manual.size()<table.path("manual").size();
        if(manual.isEmpty())table.remove("manual");else table.set("manual",manual);
        if(!rows.isEmpty())table.set("sourceRows",rmap);
        if(!cols.isEmpty())table.set("sourceColumns",cmap);
        table.set("rows",data);
        return lost;
    }

    /** Shared classification for ordinary SRS tables without the template's binding metadata. */
    static final class Roles {
        int req=-1,test=-1,expected=-1,method=-1;
        final boolean definition,links,trace;
        Roles(JsonNode header,String section){
            boolean validation=false,interfaceTable=false;
            int related=-1;
            for(int i=0;i<header.size();i++){
                String col=header.get(i).asText().strip();
                if(col.matches("(?i)(?:软件)?需求(编号|标识|ID)"))req=i;
                if(col.matches("(?i)(?:关联|对应)(?:软件)?需求(编号|标识|ID)?"))related=i;
                if(col.matches("(?i)(验证|用例|测试用例|检验|检验用例|验证用例|测试|检验项)(编号|标识|ID)"))test=i;
                if(col.matches("验证方法|检验方法|测试方法|预期结果|验证内容|通过准则|通过判据|检验条件"))validation=true;
                if(col.matches("预期结果|通过准则|通过判据|预期输出|验收标准"))expected=i;
                if(col.matches("验证方法|测试方法|验证内容|测试步骤|检验方法|检验条件"))method=i;
                if(col.matches("接口(编号|名称|标识|ID)|调用方|提供方|关联需求"))interfaceTable=true;
            }
            trace=section.matches(".*(追踪|追溯|跟踪).*");
            boolean checks=section.matches(".*(验证|合格性|测试|检验).*") || validation;
            if(req<0 && (checks || trace || test>=0))req=related;
            definition=req>=0 && test<0 && !trace && !checks && !interfaceTable;
            links=req>=0 && (checks || trace || test>=0);
        }
    }
}
