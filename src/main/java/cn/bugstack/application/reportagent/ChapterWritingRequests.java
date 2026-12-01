package cn.bugstack.application.reportagent;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;
import java.util.regex.Pattern;

/** Distribute the original wording before batching. A directive naming a chapter stays with that chapter. */
final class ChapterWritingRequests {
    private static final Pattern GLOBAL=Pattern.compile("^(?:请|要求)?(?:全文|全篇|整篇|所有章节|各章节|每一章|每章|整份报告)");
    private static final Pattern QUOTED=Pattern.compile("“([^”]*)”|「([^」]*)」|《([^》]*)》|\"([^\"]*)\"");

    static Map<String,String> forOutline(String prompt,JsonNode sections){
        Map<String,StringBuilder> requests=new LinkedHashMap<>();
        var titles=new HashSet<String>();
        for(JsonNode section:sections){requests.put(section.path("id").asText(),new StringBuilder());titles.add(section.path("title").asText());}
        Set<String> addressed=Set.of();
        for(String sentence:clauses(prompt)){
            String scopeText=QUOTED.matcher(sentence).replaceAll(q->{
                String value=q.group().substring(1,q.group().length()-1);
                return titles.contains(value)?java.util.regex.Matcher.quoteReplacement(value):" ";
            });
            if(GLOBAL.matcher(scopeText.strip()).find())addressed=Set.of();
            else{
                Set<String> named=new HashSet<>();
                for(JsonNode section:sections){
                    String title=section.path("title").asText();
                    if(!title.isBlank() && scopeText.contains(title))named.add(section.path("id").asText());
                }
                if(!named.isEmpty())addressed=named;
            }
            for(var entry:requests.entrySet())
                if(addressed.isEmpty() || addressed.contains(entry.getKey()))entry.getValue().append(sentence);
            if(!sentence.endsWith("，") && !sentence.endsWith(","))addressed=Set.of();
        }
        Map<String,String> result=new HashMap<>();requests.forEach((id,b)->result.put(id,b.toString().strip()));
        return result;
    }

    private static List<String> clauses(String text){
        var list=new ArrayList<String>();int start=0;var quotes=new ArrayDeque<Character>();
        for(int i=0;i<text.length();i++){
            char c=text.charAt(i);
            if(!quotes.isEmpty() && c==quotes.peek())quotes.pop();
            else if(c=='“')quotes.push('”');
            else if(c=='「')quotes.push('」');
            else if(c=='《')quotes.push('》');
            else if(c=='"')quotes.push('"');
            if(quotes.isEmpty() && "，,。；;！？!?\n".indexOf(c)>=0){
                list.add(text.substring(start,i+1));start=i+1;
            }
        }
        if(start<text.length())list.add(text.substring(start));
        return list;
    }
    private ChapterWritingRequests(){}
}
