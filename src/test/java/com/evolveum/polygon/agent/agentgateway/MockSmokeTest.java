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
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.List;

import static com.evolveum.polygon.agent.agentgateway.ConnectorTestSupport.values;
import static com.evolveum.polygon.agent.agentgateway.ConnectorTestSupport.AGENT;
import static com.evolveum.polygon.agent.agentgateway.ConnectorTestSupport.fixture;
import static com.evolveum.polygon.agent.agentgateway.ConnectorTestSupport.ACCESS_KEY;
import static com.evolveum.polygon.agent.agentgateway.ConnectorTestSupport.EGRESS_POLICY;
import static com.evolveum.polygon.agent.agentgateway.ConnectorTestSupport.HARNESS;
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
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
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
    private static final String KAGENT = "/apis/api.kagent.dev/v1alpha3/namespaces/kagent/";
    private static final String AGENTS = KAGENT + "agents";
    private static final String POLICIES = KAGENT + "egresspolicies";
    private static final String HARNESSES = KAGENT + "harnesses";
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
        server.stubFor(get(urlPathEqualTo(AGENTS + "/skills-test-agent")).willReturn(okJson(fixture("agent_skills-test-agent.json"))));
        stubListAndItems(POLICIES, "egresspolicies.json");
        stubListAndItems(HARNESSES, "harnesses.json");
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
        assertEquals(findByName(EGRESS_POLICY, "example-com"), List.of("example-com"));
        assertEquals(findByName(HARNESS, "kagent-default"), List.of("kagent-default"));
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

        assertEquals(uids(agents), List.of("agent-created-using-gui", "research-agent", "skills-test-agent",
                "support-agent"));
        var support = byUid(agents, "support-agent");
        assertEquals(values(support, "mcpServers"), List.of("everything", "website-fetcher"));
        assertEquals(value(support, "accessKey"), "support-agent");
        assertEquals(value(support, "description"), "Support agent with access to both MCP servers");
        assertEquals(value(support, "modelConfig"), "ollama-gemma4");
        assertEquals(value(support, "harness"), "kagent-default");
        assertNull(value(support, "template"));
        assertEquals(values(support, "egressPolicies"), List.of("access-key-support-agent"));
        assertEquals(value(support, "ready"), "True");
        // The agent created in the kagent UI has no key.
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

    @Test
    public void shellSkillsAndDomainsAreReadFromTheListAndByUid() {
        var agents = searchAll(facade, AGENT);

        for (var agent : List.of(byUid(agents, "skills-test-agent"), get(facade, AGENT, "skills-test-agent"))) {
            assertEquals(value(agent, "shell"), true);
            assertEquals(values(agent, "skills"), List.of("helm-release-management"));
            assertEquals(values(agent, "allowedDomains"), List.of("example.com"));
            assertEquals(values(agent, "egressPolicies"), List.of("example-com"));
        }
        // Every agent has a shell. The policy of the access key is not a domain for the shell.
        for (var agent : List.of(byUid(agents, "research-agent"), get(facade, AGENT, "research-agent"))) {
            assertEquals(value(agent, "shell"), true);
            assertEquals(values(agent, "skills"), List.of());
            assertEquals(values(agent, "allowedDomains"), List.of());
        }
    }

    @Test
    public void domainsComeFromAllPoliciesOfTheAgent() {
        // The policy of a key can open more than agentgateway. Such an address is a domain of the agent.
        stubItem(POLICIES, "access-key-wide", """
                {"destinations": [{"origin": "http://agentgateway-proxy.agentgateway-system.svc.cluster.local"},
                                  {"origin": "https://api.example.org:8443"}, {"origin": "https://example.com"}]}""");
        stubItem(POLICIES, "wildcard", "{\"destinations\": [{\"origin\": \"https://*.example.net\"}]}");
        stubAgents("""
                {"metadata": {"name": "many"}, "spec": {"egressPolicyRefs": [
                  {"name": "access-key-wide"}, {"name": "wildcard"}, {"name": "example-com"}, {"name": "missing"},
                  {"name": "other-kind", "group": "example.org", "kind": "NetworkRule"}]}}""");

        var agent = byUid(searchAll(facade, AGENT), "many");

        assertEquals(value(agent, "accessKey"), "wide");
        assertEquals(values(agent, "egressPolicies"), List.of("access-key-wide", "wildcard", "example-com", "missing"));
        assertEquals(values(agent, "allowedDomains"), List.of("api.example.org:8443", "example.com", "*.example.net"));
    }

    @Test
    public void shellDependsOnTheHarness() {
        stubItem(HARNESSES, "own-image", "{\"byo\": {}}");
        stubItem(HARNESSES, "coding", "{\"claude\": {}}");
        stubAgents("""
                {"metadata": {"name": "own"}, "spec": {"harnessRef": {"name": "own-image"}}},
                {"metadata": {"name": "coder"}, "spec": {"harnessRef": {"name": "coding"}}},
                {"metadata": {"name": "lost"}, "spec": {"harnessRef": {"name": "missing"}}}""");

        var agents = searchAll(facade, AGENT);

        assertNull(value(byUid(agents, "own"), "shell"), "Nothing is known about an own image");
        assertEquals(value(byUid(agents, "coder"), "shell"), true);
        assertNull(value(byUid(agents, "lost"), "shell"));
    }

    @Test
    public void agentWithASharedTemplateShowsTheTemplate() {
        stubAgents("""
                {"metadata": {"name": "shared"}, "spec": {"harnessRef": {"name": "kagent-default"},
                 "template": {"ref": {"name": "shared-research"}}}}""");

        var agent = byUid(searchAll(facade, AGENT), "shared");

        assertEquals(value(agent, "template"), "shared-research");
        assertNull(value(agent, "modelConfig"));
        assertEquals(values(agent, "mcpServers"), List.of());
    }

    @Test
    public void policiesAndHarnessesAreRead() {
        var policies = searchAll(facade, EGRESS_POLICY);
        assertEquals(uids(policies), List.of("access-key-research-agent", "access-key-support-agent", "example-com"));
        assertEquals(values(byUid(policies, "example-com"), "origins"), List.of("https://example.com"));
        assertEquals(values(get(facade, EGRESS_POLICY, "example-com"), "origins"), List.of("https://example.com"));

        assertEquals(uids(searchAll(facade, HARNESS)), List.of("kagent-default"));
        assertEquals(value(get(facade, HARNESS, "kagent-default"), "type"), "kagent");
    }

    private static void stubAgents(String items) {
        server.stubFor(get(urlPathEqualTo(AGENTS)).willReturn(okJson("{\"items\": [" + items + "]}")));
    }

    private static void stubItem(String path, String name, String spec) {
        server.stubFor(get(urlPathEqualTo(path + "/" + name))
                .willReturn(okJson("{\"metadata\": {\"name\": \"" + name + "\"}, \"spec\": " + spec + "}")));
    }

    /** Serves a recorded list and every object of it under its own address. Other names end with HTTP 404. */
    private static void stubListAndItems(String path, String fixture) {
        server.stubFor(get(urlPathMatching(path + "/.+")).willReturn(aResponse().withStatus(404)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"kind\":\"Status\",\"status\":\"Failure\",\"reason\":\"NotFound\",\"code\":404}")));
        server.stubFor(get(urlPathEqualTo(path)).willReturn(okJson(fixture(fixture))));
        for (var item : JsonMapper.shared().readTree(fixture(fixture)).path("items")) {
            server.stubFor(get(urlPathEqualTo(path + "/" + item.path("metadata").path("name").stringValue()))
                    .willReturn(okJson(item.toString())));
        }
    }

    private List<String> findByName(ObjectClass objectClass, String name) {
        var results = new ArrayList<ConnectorObject>();
        facade.search(objectClass, FilterBuilder.equalTo(new Name(name)), results::add, new OperationOptionsBuilder().build());
        return uids(results);
    }
}
