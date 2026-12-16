package cn.bugstack.application.reportagent;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertThrows;

class AgentBoundaryTest {
    @Test void absentRouteAndStoreAreRejectedAtTheEntryPoint() {
        assertThrows(IllegalArgumentException.class, () -> AgentRoutes.dispatch(null, "/materials", "GET", null));
        assertThrows(IllegalArgumentException.class, () -> AgentRoutes.artifactFilename(null));
        assertThrows(IllegalArgumentException.class, () -> new AgentReports(null, null, null, null));
    }

    @Test void agentDoesNotLoadTheHttpServerOrSpring() {
        var loader = getClass().getClassLoader();
        for (String name : java.util.List.of("cn.bugstack.application.external.http.McpHttpServerMain",
                "cn.bugstack.studio.StudioApplication", "org.springframework.boot.SpringApplication")) {
            assertThrows(ClassNotFoundException.class, () -> Class.forName(name, false, loader));
        }
    }

    @Test void missingToolOutputIsAnIntegrationError() {
        var session = new OfficeAgent("reviewer", "审核", "业务核对", req -> "{}",
                AgentMaterials.JSON::createObjectNode, () -> false, 4);
        session.tool("read", "读取", Map.of(), arg -> null);
        assertThrows(IllegalStateException.class, () -> session.invoke("read", AgentMaterials.JSON.createObjectNode()));
    }

    @Test void toolCannotBeReplayedAfterRetirementOrLeakDecisionContext() throws Exception {
        var context = AgentMaterials.JSON.createObjectNode().put("report", "test");
        var session = new OfficeAgent("reviewer", "审核", "业务核对", req ->
                "{\"tool\":\"read\",\"arguments\":{}}", () -> context, () -> false, 4);
        session.tool("read", "读取", Map.of(), arg -> "ok");
        var schemas = AgentMaterials.JSON.createArrayNode();
        schemas.addObject().put("name", "read");
        session.decide(schemas, AgentMaterials.JSON.createArrayNode());
        org.junit.jupiter.api.Assertions.assertEquals(1, context.size());
        session.retire("read");
        assertThrows(IllegalArgumentException.class, () -> session.invoke("read", AgentMaterials.JSON.createObjectNode()));
        assertThrows(IllegalStateException.class, () -> session.decide(schemas, AgentMaterials.JSON.createArrayNode()));
    }

    @Test void invalidToolDefinitionCannotEnterTheToolkit() {
        var session = new OfficeAgent("reviewer", "审核", "业务核对", req -> "{}",
                AgentMaterials.JSON::createObjectNode, () -> false, 4);
        assertThrows(IllegalArgumentException.class, () -> session.tool("x", "read", Map.of(), null));
        assertThrows(IllegalArgumentException.class, () -> session.tool("", "read", Map.of(), arg -> ""));
        assertThrows(IllegalArgumentException.class, () -> session.decide(null, null));
    }
}
