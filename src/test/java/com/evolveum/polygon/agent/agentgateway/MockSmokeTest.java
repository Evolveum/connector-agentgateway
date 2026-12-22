/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 */

package com.evolveum.polygon.agent.agentgateway;

import com.github.tomakehurst.wiremock.WireMockServer;
import org.identityconnectors.framework.api.ConnectorFacade;
import org.identityconnectors.framework.common.objects.ConnectorObject;
import org.identityconnectors.framework.common.objects.Name;
import org.identityconnectors.framework.common.objects.ObjectClass;
import org.identityconnectors.framework.common.objects.OperationOptionsBuilder;
import org.identityconnectors.framework.common.objects.filter.FilterBuilder;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.util.ArrayList;
import java.util.List;

import static com.evolveum.polygon.agent.agentgateway.ConnectorTestSupport.values;
import static com.evolveum.polygon.agent.agentgateway.ConnectorTestSupport.AGENT;
import static com.evolveum.polygon.agent.agentgateway.ConnectorTestSupport.fixture;
import static com.evolveum.polygon.agent.agentgateway.ConnectorTestSupport.ACCESS_KEY;
import static com.evolveum.polygon.agent.agentgateway.ConnectorTestSupport.MCP_SERVER;
import static com.evolveum.polygon.agent.agentgateway.ConnectorTestSupport.byUid;
import static com.evolveum.polygon.agent.agentgateway.ConnectorTestSupport.get;
import static com.evolveum.polygon.agent.agentgateway.ConnectorTestSupport.searchAll;
import static com.evolveum.polygon.agent.agentgateway.ConnectorTestSupport.uids;
import static com.evolveum.polygon.agent.agentgateway.ConnectorTestSupport.value;
import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;

/**
 * Smoke tests against WireMock that serves Kubernetes API responses recorded from the local test environment
 * (agent-management repository): one labelled ConfigMap with three access keys and two AgentgatewayBackend objects.
 * In the recordings the key hashes are replaced by fake values, managed fields are removed, and the ConfigMap got
 * one extra entry without keyHash, which must be skipped.
 */
public class MockSmokeTest {

    private static final String CONFIGMAPS = "/api/v1/namespaces/agent-demo/configmaps";
    private static final String BACKENDS = "/apis/agentgateway.dev/v1alpha1/namespaces/agent-demo/agentgatewaybackends";
    private static final String AGENTS = "/apis/kagent.dev/v1alpha2/namespaces/kagent/agents";
    private static final String TOKEN = "test-token";

    private static WireMockServer server;

    private ConnectorFacade facade;

    @BeforeClass
    public static void startServer() {
        server = new WireMockServer(wireMockConfig().dynamicPort());
        server.start();
    }

    @AfterClass
    public static void stopServer() {
        server.stop();
    }

    @BeforeMethod
    public void setUp() {
        server.resetAll();
        server.stubFor(get(urlPathEqualTo(CONFIGMAPS))
                .withQueryParam("labelSelector", equalTo("agentgateway.dev/apikey=true"))
                .willReturn(okJson(fixture("configmaps.json"))));
        server.stubFor(get(urlPathEqualTo(BACKENDS)).willReturn(okJson(fixture("backends.json"))));
        server.stubFor(get(urlPathEqualTo(AGENTS)).willReturn(okJson(fixture("agents.json"))));
        server.stubFor(get(urlPathEqualTo(AGENTS + "/research-agent")).willReturn(okJson(fixture("agent_research-agent.json"))));
        server.stubFor(get(urlPathEqualTo(BACKENDS + "/everything")).willReturn(okJson(fixture("backend_everything.json"))));
        server.stubFor(get(urlPathEqualTo(BACKENDS + "/unknown")).willReturn(aResponse().withStatus(404)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"kind\":\"Status\",\"status\":\"Failure\",\"reason\":\"NotFound\",\"code\":404}")));
        facade = ConnectorTestSupport.newFacade("http://localhost:" + server.port(), TOKEN, false);
    }

    @Test
    public void accessKeysAreUnrolledFromTheConfigMap() {
        var keys = searchAll(facade, ACCESS_KEY);

        // The entry "notes" has no keyHash and is not an access key.
        assertEquals(uids(keys), List.of("gateway-access-keys/legacy-script", "gateway-access-keys/research-agent",
                "gateway-access-keys/support-agent"));

        var support = byUid(keys, "gateway-access-keys/support-agent");
        assertEquals(support.getName().getNameValue(), "support-agent");
        assertEquals(value(support, "keyHash"), "sha256:" + "1".repeat(64));
        assertEquals(value(support, "agent"), "kagent/support-agent");
        assertEquals(value(support, "owner"), "alice");
        assertEquals(value(support, "configMap"), "gateway-access-keys");
        assertEquals(value(support, "namespace"), "agent-demo");
    }

    @Test
    public void keyWithoutOwnerHasNoOwnerAndNoAgent() {
        var legacy = byUid(searchAll(facade, ACCESS_KEY), "gateway-access-keys/legacy-script");

        assertEquals(legacy.getName().getNameValue(), "legacy-script");
        assertNull(value(legacy, "owner"));
        assertNull(value(legacy, "agent"));
    }

    @Test
    public void accessKeyIsFoundByUid() {
        var research = get(facade, ACCESS_KEY, "gateway-access-keys/research-agent");

        assertNotNull(research);
        assertEquals(value(research, "owner"), "bob");
    }

    @Test
    public void unknownAccessKeyUidReturnsNothing() {
        assertNull(get(facade, ACCESS_KEY, "gateway-access-keys/unknown"));
    }

    /** midPoint searches by __NAME__ to find the conflicting object after a create ends with "already exists". */
    @Test
    public void everyClassIsFoundByName() {
        assertEquals(findByName(ACCESS_KEY, "research-agent"), List.of("gateway-access-keys/research-agent"));
        assertEquals(findByName(MCP_SERVER, "everything"), List.of("everything"));
        assertEquals(findByName(AGENT, "research-agent"), List.of("research-agent"));
    }

    @Test
    public void accessKeyNameIsComparedAsAWhole() {
        assertEquals(findByName(ACCESS_KEY, "unknown"), List.of());
        // A UID is not a name, and a part of a name is not enough.
        assertEquals(findByName(ACCESS_KEY, "gateway-access-keys/research-agent"), List.of());
        assertEquals(findByName(ACCESS_KEY, "research"), List.of());
    }

    @Test
    public void mcpServersAreReadFromBackends() {
        var servers = searchAll(facade, MCP_SERVER);

        assertEquals(uids(servers), List.of("everything", "website-fetcher"));

        var everything = byUid(servers, "everything");
        assertEquals(everything.getName().getNameValue(), "everything");
        assertEquals(value(everything, "namespace"), "agent-demo");
        assertEquals(value(everything, "targetName"), "everything");
        assertEquals(value(everything, "service"), "mcp-everything");
        assertEquals(value(everything, "port"), 3001);
        assertEquals(value(everything, "mcpPath"), "/mcp");
        assertEquals(value(everything, "protocol"), "StreamableHTTP");

        var fetcher = byUid(servers, "website-fetcher");
        assertEquals(value(fetcher, "service"), "mcp-website-fetcher");
        assertEquals(value(fetcher, "port"), 80);
        assertEquals(value(fetcher, "mcpPath"), "/sse");
        assertEquals(value(fetcher, "protocol"), "SSE");
    }

    @Test
    public void mcpServerIsReadByUid() {
        var everything = get(facade, MCP_SERVER, "everything");

        assertNotNull(everything);
        assertEquals(value(everything, "service"), "mcp-everything");
        server.verify(getRequestedFor(urlPathEqualTo(BACKENDS + "/everything")));
    }

    @Test
    public void unknownMcpServerReturnsNothing() {
        assertNull(get(facade, MCP_SERVER, "unknown"));
    }

    @Test
    public void testConnectionReadsTheBackendList() {
        facade.test();

        server.verify(getRequestedFor(urlPathEqualTo(BACKENDS)).withHeader("Authorization", equalTo("Bearer " + TOKEN)));
    }

    @Test
    public void everyRequestCarriesTheBearerToken() {
        searchAll(facade, ACCESS_KEY);
        searchAll(facade, MCP_SERVER);

        server.verify(getRequestedFor(urlPathEqualTo(CONFIGMAPS)).withHeader("Authorization", equalTo("Bearer " + TOKEN)));
        server.verify(getRequestedFor(urlPathEqualTo(BACKENDS)).withHeader("Authorization", equalTo("Bearer " + TOKEN)));
    }

    @Test
    public void kagentAgentsAreReadWithToolsAndKey() {
        var agents = searchAll(facade, AGENT);

        assertEquals(uids(agents), List.of("agent-created-using-gui", "research-agent", "support-agent"));
        var support = byUid(agents, "support-agent");
        assertEquals(values(support, "mcpServers"), List.of("everything", "website-fetcher"));
        assertEquals(value(support, "accessKey"), "support-agent");
        assertEquals(value(support, "modelConfig"), "company-model");
        assertEquals(value(support, "type"), "Declarative");
        assertEquals(value(support, "ready"), "True");
        // The agent created in the kagent UI sends no key.
        var gui = byUid(agents, "agent-created-using-gui");
        assertEquals(values(gui, "mcpServers"), List.of("website-fetcher", "everything"));
        assertNull(value(gui, "accessKey"));
    }

    @Test
    public void kagentAgentIsReadByUid() {
        var agent = get(facade, AGENT, "research-agent");

        assertNotNull(agent);
        assertEquals(value(agent, "systemMessage"), "You read public web pages.");
        assertEquals(value(agent, "accessKey"), "research-agent");
    }

    private List<String> findByName(ObjectClass objectClass, String name) {
        var results = new ArrayList<ConnectorObject>();
        facade.search(objectClass, FilterBuilder.equalTo(new Name(name)), results::add, new OperationOptionsBuilder().build());
        return uids(results);
    }
}
