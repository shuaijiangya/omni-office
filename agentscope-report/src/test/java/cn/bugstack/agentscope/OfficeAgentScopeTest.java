package cn.bugstack.agentscope;

import cn.bugstack.application.reportagent.OfficeAgent;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.util.*;
import java.util.concurrent.atomic.*;
import static org.junit.jupiter.api.Assertions.*;

class OfficeAgentScopeTest {
    @Test void modelSelectsParameterizedToolsAndReceivesObservations() throws Exception {
        var mapper=new ObjectMapper();
        var seen=new ArrayList<String>();
        var calls=new AtomicInteger();
        var tools=new OfficeAgent("author","测试","测试",req->{
            var ctx=req.getContext();
            assertTrue(ctx.path("tools").toString().contains("read_section"),ctx.toString());
            if(calls.getAndIncrement()==0)return "{\"plan\":[\"读第2节\",\"检查文档\"],\"tool\":\"read_section\",\"arguments\":{\"section\":2}}";
            assertTrue(ctx.path("observations").toString().contains("预约规则"),ctx.toString());
            return "{\"tool\":\"validate_document\",\"arguments\":{}}";
        },mapper::createObjectNode,()->false,8);
        tools.tool("validate_document","校验",Map.of(),input->{
            seen.add("validate");tools.finish();return "完成";
        });
        tools.tool("read_section","读取",Map.of("section","integer"),input->{
            seen.add("read:"+input.path("section").asInt());return "预约规则";
        });
        new AuthoringRuntime().act(tools);
        assertEquals(List.of("read:2","validate"),seen);
        assertEquals(2,calls.get());
        assertEquals("读第2节",tools.plan().path(0).asText());
    }

    @Test void rejectsUnauthorizedToolsAndUnexpectedArgumentsBeforeDispatch() throws Exception {
        var mapper=new ObjectMapper();
        var invoked=new AtomicInteger();
        var session=new OfficeAgent("reviewer","复核","复核",req->
                "{\"tool\":\"submit_review\",\"arguments\":{\"issues\":[],\"write\":true}}",
                mapper::createObjectNode,()->false,3);
        session.tool("submit_review","复核",Map.of("issues","findings"),args->{
            invoked.incrementAndGet();session.finish();return "完成";
        });
        assertThrows(IllegalArgumentException.class,()->session.invoke("edit_section",mapper.createObjectNode()));
        assertThrows(IllegalArgumentException.class,()->session.invoke("submit_review",
                mapper.readTree("{\"issues\":[{\"ref\":1}]}")));
        assertThrows(Exception.class,()->new AuthoringRuntime().act(session));
        assertEquals(0,invoked.get());
        assertFalse(session.complete());
    }
}
