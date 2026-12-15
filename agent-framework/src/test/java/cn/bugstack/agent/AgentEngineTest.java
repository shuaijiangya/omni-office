package cn.bugstack.agent;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static cn.bugstack.agent.AgentEngine.*;

class AgentEngineTest {
    @Test void plansAgainstObservationsAndReportsRecoverableFailures() throws Exception {
        List<String> events=new ArrayList<>();
        var engine=AgentEngine.<StringBuilder>builder()
            .tool("read",Access.READ,(s,b)->"found")
            .tool("write",Access.DRAFT,(s,b)->{
                if(s.length()==0){s.append("1");throw new Retryable("invalid shape");}
                return "done";
            }).build();
        var result=engine.run(new StringBuilder(),(s,h)->{
            assertThrows(UnsupportedOperationException.class,()->h.clear());
            if(h.isEmpty())return "read";
            return h.get(h.size()-1).summary().equals("done")?null:"write";
        },new Limits(3,Duration.ofSeconds(2),Access.DRAFT),()->false,e->events.add(e.phase().name()));
        assertEquals(3,result.size());
        assertEquals(List.of("STARTED","SUCCEEDED","STARTED","REJECTED","STARTED","SUCCEEDED"),events);
        assertEquals("invalid shape",result.get(1).summary());
    }
    @Test void refusesUnknownToolsWriteInReadModeAndExhaustedBudget(){
        var e=AgentEngine.<StringBuilder>builder().tool("write",Access.DRAFT,(s,b)->s.append("x").toString()).build();
        var s=new StringBuilder();
        assertThrows(SecurityException.class,()->e.run(s,(v,h)->"write",new Limits(2,Duration.ofSeconds(2),Access.READ),()->false,x->{}));
        assertThrows(IllegalArgumentException.class,()->e.run(s,(v,h)->"shell",new Limits(1,Duration.ofSeconds(1),Access.DRAFT),()->false,x->{}));
        assertEquals(0,s.length());
        assertThrows(LimitReached.class,()->e.run(s,(v,h)->"write",new Limits(2,Duration.ofSeconds(2),Access.DRAFT),()->false,x->{}));
        assertEquals("xx",s.toString());
    }
    @Test void cancellationAndDeadlineStopTheNextDecision(){
        var stop=new AtomicBoolean();var now=new AtomicLong();
        var e=AgentEngine.<String>builder().clock(now::get)
            .tool("slow",Access.READ,(s,b)->{now.set(1000);return "ok";})
            .tool("stop",Access.READ,(s,b)->{stop.set(true);return "";}).build();
        var limit=new Limits(3,Duration.ofNanos(100),Access.READ);
        assertThrows(LimitReached.class,()->e.run("",(s,h)->"slow",limit,stop::get,x->{}));
        assertThrows(CancellationException.class,()->e.run("",(s,h)->"stop",limit,stop::get,x->{}));
    }
    @Test void toolFailureDoesNotExposePrivateExceptionDetails(){
        var events=new ArrayList<Event>();
        var e=AgentEngine.<String>builder().tool("fail",Access.READ,(s,b)->{throw new IllegalStateException("secret");}).build();
        assertThrows(IllegalStateException.class,()->e.run("",(s,h)->"fail",new Limits(2,Duration.ofSeconds(1),Access.READ),()->false,events::add));
        assertEquals(Phase.FAILED,events.get(1).phase());
        assertFalse(events.get(1).summary().contains("secret"));
    }
}
