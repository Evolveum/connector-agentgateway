/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 */

package com.evolveum.polygon.agent.agentgateway;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.matching.RequestPatternBuilder;
import com.github.tomakehurst.wiremock.stubbing.Scenario;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import org.identityconnectors.framework.api.ConnectorFacade;
import org.identityconnectors.framework.common.exceptions.AlreadyExistsException;
import org.identityconnectors.framework.common.exceptions.ConnectorException;
import org.identityconnectors.framework.common.exceptions.InvalidAttributeValueException;
import org.identityconnectors.framework.common.exceptions.UnknownUidException;
import org.identityconnectors.framework.common.objects.AttributeBuilder;
import org.identityconnectors.framework.common.objects.AttributeDeltaBuilder;
import org.identityconnectors.framework.common.objects.Name;
import org.identityconnectors.framework.common.objects.OperationOptions;
import org.identityconnectors.framework.common.objects.OperationOptionsBuilder;
import org.identityconnectors.framework.common.objects.Uid;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

import static com.evolveum.polygon.agent.agentgateway.ConnectorTestSupport.ACCESS_KEY;
import static com.evolveum.polygon.agent.agentgateway.ConnectorTestSupport.AGENT;
import static com.evolveum.polygon.agent.agentgateway.ConnectorTestSupport.MCP_SERVER;
import static com.evolveum.polygon.agent.agentgateway.ConnectorTestSupport.fixture;
import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.delete;
import static com.github.tomakehurst.wiremock.client.WireMock.deleteRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.patch;
import static com.github.tomakehurst.wiremock.client.WireMock.patchRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.put;
import static com.github.tomakehurst.wiremock.client.WireMock.putRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertThrows;
import static org.testng.Assert.assertTrue;
import static org.testng.Assert.expectThrows;

/**
 * Create and delete of access keys and kagent agents against WireMock. The ConfigMap and the error responses were
 * recorded from the local Kubernetes API, the errors with server-side dry runs.
 */
public class WriteMockTest {

    private static final String CONFIG_MAPS = "/api/v1/namespaces/agent-demo/configmaps";
    private static final String CONFIG_MAP = CONFIG_MAPS + "/gateway-access-keys";
    private static final String SECRETS = "/api/v1/namespaces/kagent/secrets";
    private static final String AGENTS = "/apis/kagent.dev/v1alpha2/namespaces/kagent/agents";
    private static final String TOKEN = "test-token";
    private static final String CONFLICT =
            "{\"kind\":\"Status\",\"status\":\"Failure\",\"reason\":\"Conflict\",\"code\":409}";
    private static final JsonMapper JSON = JsonMapper.shared();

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
        server.stubFor(get(urlPathEqualTo(CONFIG_MAP)).willReturn(okJson(fixture("configmap_gateway-access-keys.json"))));
        server.stubFor(post(urlPathEqualTo(SECRETS)).willReturn(aResponse().withStatus(201)
                .withHeader("Content-Type", "application/json").withBody("{\"kind\":\"Secret\",\"apiVersion\":\"v1\"}")));
        server.stubFor(delete(urlPathEqualTo(SECRETS)).willReturn(okJson("{\"kind\":\"SecretList\",\"items\":[]}")));
        server.stubFor(patch(urlPathEqualTo(CONFIG_MAP)).willReturn(okJson(fixture("configmap_gateway-access-keys.json"))));
        facade = ConnectorTestSupport.newFacade("http://localhost:" + server.port(), TOKEN, false);
    }

    @Test
    public void accessKeyIsCreatedAsSecretAndHash() throws Exception {
        var uid = facade.create(ACCESS_KEY, Set.of(new Name("docs-agent"),
                AttributeBuilder.build("agent", "kagent/docs-agent"),
                AttributeBuilder.build("owner", "carol")), options());

        assertEquals(uid.getUidValue(), "gateway-access-keys/docs-agent");

        var secret = body(single(postRequestedFor(urlPathEqualTo(SECRETS))));
        assertEquals(secret.path("metadata").path("name").stringValue(), "access-key-docs-agent");
        assertEquals(secret.path("metadata").path("labels").path("agentgateway.dev/access-key").stringValue(),
                "docs-agent");
        var authorization = secret.path("stringData").path("authorization").stringValue();
        assertTrue(authorization.matches("Bearer ak-[0-9a-f]{48}"), "Unexpected key format");

        var patchRequest = single(patchRequestedFor(urlPathEqualTo(CONFIG_MAP)));
        assertEquals(patchRequest.getHeader("Content-Type"), "application/json-patch+json");
        assertEquals(patchRequest.getHeader("Authorization"), "Bearer " + TOKEN);
        var operations = body(patchRequest);
        assertEquals(operations.path(0).path("op").stringValue(), "test");
        assertEquals(operations.path(0).path("value").stringValue(), "334095");
        assertEquals(operations.path(1).path("op").stringValue(), "add");
        assertEquals(operations.path(1).path("path").stringValue(), "/data/docs-agent");
        var entry = JSON.readTree(operations.path(1).path("value").stringValue());
        var key = authorization.substring("Bearer ".length());
        assertEquals(entry.path("keyHash").stringValue(), "sha256:" + sha256(key),
                "The ConfigMap must hold the hash of the key in the Secret");
        assertEquals(entry.path("metadata"), JSON.readTree(
                "{\"name\": \"docs-agent\", \"agent\": \"kagent/docs-agent\", \"owner\": \"carol\"}"));
    }

    @Test
    public void existingKeyIsNotOverwritten() {
        assertThrows(AlreadyExistsException.class,
                () -> facade.create(ACCESS_KEY, Set.of(new Name("support-agent")), options()));
        server.verify(0, postRequestedFor(urlPathEqualTo(SECRETS)));
        server.verify(0, patchRequestedFor(urlPathEqualTo(CONFIG_MAP)));
    }

    @Test
    public void existingSecretStopsTheCreate() {
        server.stubFor(post(urlPathEqualTo(SECRETS)).willReturn(aResponse().withStatus(409)
                .withHeader("Content-Type", "application/json").withBody(fixture("status_agent_exists.json"))));

        assertThrows(AlreadyExistsException.class,
                () -> facade.create(ACCESS_KEY, Set.of(new Name("docs-agent")), options()));
        server.verify(0, patchRequestedFor(urlPathEqualTo(CONFIG_MAP)));
    }

    @Test
    public void failedPatchRemovesTheNewSecret() {
        // 422: the resourceVersion test failed, another client changed the ConfigMap.
        server.stubFor(patch(urlPathEqualTo(CONFIG_MAP)).willReturn(aResponse().withStatus(422)
                .withHeader("Content-Type", "application/json").withBody(fixture("status_invalid.json"))));

        assertThrows(ConnectorException.class,
                () -> facade.create(ACCESS_KEY, Set.of(new Name("docs-agent")), options()));
        server.verify(deleteRequestedFor(urlPathEqualTo(SECRETS))
                .withQueryParam("labelSelector", equalTo("agentgateway.dev/access-key=docs-agent")));
    }

    @Test
    public void keyNameMustBeAKubernetesName() {
        assertThrows(InvalidAttributeValueException.class,
                () -> facade.create(ACCESS_KEY, Set.of(new Name("Docs_Agent")), options()));
        assertThrows(InvalidAttributeValueException.class, () -> facade.create(ACCESS_KEY,
                Set.of(new Name("docs-agent"), AttributeBuilder.build("keyHash", "sha256:00")), options()));
        server.verify(0, anyRequestedFor(anyUrl()));
    }

    @Test
    public void accessKeyIsRevoked() {
        facade.delete(ACCESS_KEY, new Uid("gateway-access-keys/legacy-script"), options());

        server.verify(getRequestedFor(urlPathEqualTo(CONFIG_MAP)));
        server.verify(deleteRequestedFor(urlPathEqualTo(SECRETS))
                .withQueryParam("labelSelector", equalTo("agentgateway.dev/access-key=legacy-script")));
        server.verify(patchRequestedFor(urlPathEqualTo(CONFIG_MAP))
                .withHeader("Content-Type", equalTo("application/json-patch+json"))
                .withRequestBody(equalToJson("[{\"op\": \"remove\", \"path\": \"/data/legacy-script\"}]")));
    }

    @Test
    public void revokingAnUnknownKeyFails() {
        server.stubFor(patch(urlPathEqualTo(CONFIG_MAP)).willReturn(aResponse().withStatus(422)
                .withHeader("Content-Type", "application/json").withBody(fixture("status_invalid.json"))));

        assertThrows(UnknownUidException.class,
                () -> facade.delete(ACCESS_KEY, new Uid("gateway-access-keys/docs-agent"), options()));
    }

    @Test
    public void revokeChangesOnlyAccessKeyConfigMaps() {
        // A ConfigMap without the label agentgateway.dev/apikey=true holds no access keys and must stay unchanged.
        server.stubFor(get(urlPathEqualTo(CONFIG_MAPS + "/other")).willReturn(okJson("""
                {"kind": "ConfigMap", "apiVersion": "v1",
                 "metadata": {"name": "other", "namespace": "agent-demo", "resourceVersion": "1"},
                 "data": {"legacy-script": "value"}}""")));

        assertThrows(UnknownUidException.class,
                () -> facade.delete(ACCESS_KEY, new Uid("other/legacy-script"), options()));
        server.verify(0, deleteRequestedFor(urlPathEqualTo(SECRETS)));
        server.verify(0, patchRequestedFor(urlPathEqualTo(CONFIG_MAPS + "/other")));
    }

    @Test
    public void revokeInAMissingConfigMapFails() {
        server.stubFor(get(urlPathEqualTo(CONFIG_MAPS + "/missing")).willReturn(aResponse().withStatus(404)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"kind\":\"Status\",\"status\":\"Failure\",\"reason\":\"NotFound\",\"code\":404}")));

        assertThrows(UnknownUidException.class,
                () -> facade.delete(ACCESS_KEY, new Uid("missing/legacy-script"), options()));
        server.verify(0, deleteRequestedFor(urlPathEqualTo(SECRETS)));
    }

    @Test
    public void malformedAccessKeyUidIsRejected() {
        assertThrows(UnknownUidException.class, () -> facade.delete(ACCESS_KEY, new Uid("legacy-script"), options()));
        assertThrows(UnknownUidException.class,
                () -> facade.delete(ACCESS_KEY, new Uid("../secrets/legacy-script"), options()));
        server.verify(0, anyRequestedFor(anyUrl()));
    }

    @Test
    public void agentIsCreatedWithToolsAndKey() {
        server.stubFor(post(urlPathEqualTo(AGENTS)).willReturn(aResponse().withStatus(201)
                .withHeader("Content-Type", "application/json").withBody(fixture("agent_research-agent.json"))));

        var uid = facade.create(AGENT, Set.of(new Name("docs-agent"),
                AttributeBuilder.build("description", "Reads documentation"),
                AttributeBuilder.build("modelConfig", "ollama-gemma4"),
                AttributeBuilder.build("systemMessage", "You read documentation pages."),
                AttributeBuilder.build("mcpServers", "website-fetcher"),
                AttributeBuilder.build("accessKey", "docs-agent")), options());

        assertEquals(uid.getUidValue(), "docs-agent");
        server.verify(postRequestedFor(urlPathEqualTo(AGENTS)).withRequestBody(equalToJson("""
                {"apiVersion": "kagent.dev/v1alpha2", "kind": "Agent",
                 "metadata": {"name": "docs-agent", "namespace": "kagent"},
                 "spec": {"type": "Declarative", "description": "Reads documentation",
                          "declarative": {"modelConfig": "ollama-gemma4",
                                          "systemMessage": "You read documentation pages.",
                                          "tools": [{"type": "McpServer",
                                                     "mcpServer": {"apiGroup": "kagent.dev", "kind": "RemoteMCPServer",
                                                                   "name": "website-fetcher"},
                                                     "headersFrom": [{"name": "Authorization",
                                                                      "valueFrom": {"type": "Secret",
                                                                                    "name": "access-key-docs-agent",
                                                                                    "key": "authorization"}}]}]}}}""")));
    }

    @Test
    public void accessKeyWithoutMcpServersIsRejected() {
        // Only the MCP tools send the key, so an agent without tools would silently lose it.
        assertThrows(InvalidAttributeValueException.class, () -> facade.create(AGENT,
                Set.of(new Name("docs-agent"), AttributeBuilder.build("accessKey", "docs-agent")), options()));
        server.verify(0, anyRequestedFor(anyUrl()));
    }

    @Test
    public void existingAgentIsReported() {
        server.stubFor(post(urlPathEqualTo(AGENTS)).willReturn(aResponse().withStatus(409)
                .withHeader("Content-Type", "application/json").withBody(fixture("status_agent_exists.json"))));

        assertThrows(AlreadyExistsException.class,
                () -> facade.create(AGENT, Set.of(new Name("research-agent")), options()));
    }

    @Test
    public void agentIsDeleted() {
        server.stubFor(delete(urlPathEqualTo(AGENTS + "/docs-agent")).willReturn(okJson("{\"kind\":\"Status\"}")));

        facade.delete(AGENT, new Uid("docs-agent"), options());

        server.verify(deleteRequestedFor(urlPathEqualTo(AGENTS + "/docs-agent")));
    }

    @Test
    public void mcpServersStayReadOnly() {
        assertThrows(UnsupportedOperationException.class,
                () -> facade.create(MCP_SERVER, Set.of(new Name("demo-tools")), options()));
        assertThrows(UnsupportedOperationException.class, () -> facade.updateDelta(MCP_SERVER, new Uid("everything"),
                Set.of(AttributeDeltaBuilder.build("port", 80)), options()));
        assertThrows(UnsupportedOperationException.class,
                () -> facade.delete(MCP_SERVER, new Uid("everything"), options()));
        server.verify(0, anyRequestedFor(anyUrl()));
    }

    @Test
    public void accessKeyOwnerIsChangedAndTheHashStays() {
        facade.updateDelta(ACCESS_KEY, new Uid("gateway-access-keys/research-agent"),
                Set.of(AttributeDeltaBuilder.build("owner", "carol")), options());

        var operations = body(single(patchRequestedFor(urlPathEqualTo(CONFIG_MAP))));
        assertEquals(operations.path(0).path("op").stringValue(), "test");
        assertEquals(operations.path(0).path("value").stringValue(), "334095");
        assertEquals(operations.path(1).path("op").stringValue(), "replace");
        assertEquals(operations.path(1).path("path").stringValue(), "/data/research-agent");
        var entry = JSON.readTree(operations.path(1).path("value").stringValue());
        assertEquals(entry.path("keyHash").stringValue(),
                entryInFixture("research-agent").path("keyHash").stringValue());
        assertEquals(entry.path("metadata"), JSON.readTree(
                "{\"name\": \"research-agent\", \"agent\": \"kagent/research-agent\", \"owner\": \"carol\"}"));
        server.verify(0, postRequestedFor(urlPathEqualTo(SECRETS)));
        server.verify(0, deleteRequestedFor(urlPathEqualTo(SECRETS)));
    }

    @Test
    public void emptyReplaceRemovesTheOwner() {
        facade.updateDelta(ACCESS_KEY, new Uid("gateway-access-keys/research-agent"),
                Set.of(AttributeDeltaBuilder.build("owner", List.of())), options());

        var operations = body(single(patchRequestedFor(urlPathEqualTo(CONFIG_MAP))));
        var entry = JSON.readTree(operations.path(1).path("value").stringValue());
        assertEquals(entry.path("metadata"), JSON.readTree(
                "{\"name\": \"research-agent\", \"agent\": \"kagent/research-agent\"}"));
    }

    @Test
    public void unchangedKeyIsNotWritten() {
        facade.updateDelta(ACCESS_KEY, new Uid("gateway-access-keys/research-agent"),
                Set.of(AttributeDeltaBuilder.build("owner", "bob")), options());

        server.verify(0, patchRequestedFor(urlPathEqualTo(CONFIG_MAP)));
    }

    @Test
    public void nameAndHashOfAKeyCannotChange() {
        var uid = new Uid("gateway-access-keys/research-agent");
        assertThrows(InvalidAttributeValueException.class, () -> facade.updateDelta(ACCESS_KEY, uid,
                Set.of(AttributeDeltaBuilder.build(Name.NAME, "other")), options()));
        assertThrows(InvalidAttributeValueException.class, () -> facade.updateDelta(ACCESS_KEY, uid,
                Set.of(AttributeDeltaBuilder.build("keyHash", "sha256:00")), options()));
        server.verify(0, patchRequestedFor(urlPathEqualTo(CONFIG_MAP)));
    }

    @Test
    public void concurrentChangeOfTheKeyIsReported() {
        server.stubFor(patch(urlPathEqualTo(CONFIG_MAP)).willReturn(aResponse().withStatus(422)
                .withHeader("Content-Type", "application/json").withBody(fixture("status_invalid.json"))));

        var e = expectThrows(ConnectorException.class, () -> facade.updateDelta(ACCESS_KEY,
                new Uid("gateway-access-keys/research-agent"), Set.of(AttributeDeltaBuilder.build("owner", "carol")),
                options()));

        assertTrue(e.getMessage().contains("changed by another client"), e.getMessage());
    }

    @Test
    public void changeOfAnUnknownKeyFails() {
        assertThrows(UnknownUidException.class, () -> facade.updateDelta(ACCESS_KEY,
                new Uid("gateway-access-keys/docs-agent"), Set.of(AttributeDeltaBuilder.build("owner", "carol")),
                options()));
        server.verify(0, patchRequestedFor(urlPathEqualTo(CONFIG_MAP)));
    }

    @Test
    public void agentModelIsChangedAndTheRestStays() {
        stubAgent(fixture("agent_research-agent.json"));

        facade.updateDelta(AGENT, new Uid("research-agent"),
                Set.of(AttributeDeltaBuilder.build("modelConfig", "company-model")), options());

        var written = body(single(putRequestedFor(urlPathEqualTo(AGENTS + "/research-agent"))));
        var read = JSON.readTree(fixture("agent_research-agent.json"));
        assertEquals(written.path("metadata").path("resourceVersion").stringValue(), "399404",
                "The write must carry the resourceVersion that was read");
        assertEquals(written.path("spec").path("declarative").path("modelConfig").stringValue(), "company-model");
        assertEquals(written.path("spec").path("declarative").path("tools"),
                read.path("spec").path("declarative").path("tools"));
        assertEquals(written.path("spec").path("declarative").path("systemMessage"),
                read.path("spec").path("declarative").path("systemMessage"));
    }

    @Test
    public void newMcpServerGetsTheKeyAndOtherToolsStay() {
        stubAgent(agentWithMoreTools());

        facade.updateDelta(AGENT, new Uid("research-agent"),
                Set.of(AttributeDeltaBuilder.build("mcpServers", List.of("everything"), null)), options());

        var tools = body(single(putRequestedFor(urlPathEqualTo(AGENTS + "/research-agent"))))
                .path("spec").path("declarative").path("tools");
        assertEquals(tools.size(), 3);
        assertEquals(tools.path(0), JSON.readTree(agentWithMoreTools()).path("spec").path("declarative")
                .path("tools").path(0), "The tool of a server that stays is kept with all its fields");
        assertEquals(tools.path(1).path("type").stringValue(), "Agent", "A tool of another type stays");
        assertEquals(tools.path(2), JSON.readTree("""
                {"type": "McpServer",
                 "mcpServer": {"apiGroup": "kagent.dev", "kind": "RemoteMCPServer", "name": "everything"},
                 "headersFrom": [{"name": "Authorization",
                                  "valueFrom": {"type": "Secret", "name": "access-key-research-agent",
                                                "key": "authorization"}}]}"""));
    }

    @Test
    public void newAccessKeyIsSentByEveryMcpTool() {
        stubAgent(agentWithMoreTools());

        facade.updateDelta(AGENT, new Uid("research-agent"),
                Set.of(AttributeDeltaBuilder.build("accessKey", "docs-agent")), options());

        var tools = body(single(putRequestedFor(urlPathEqualTo(AGENTS + "/research-agent"))))
                .path("spec").path("declarative").path("tools");
        assertEquals(tools.path(0).path("headersFrom"), JSON.readTree("""
                [{"name": "X-Tenant", "valueFrom": {"type": "Secret", "name": "tenant", "key": "id"}},
                 {"name": "Authorization",
                  "valueFrom": {"type": "Secret", "name": "access-key-docs-agent", "key": "authorization"}}]"""),
                "Other headers stay, the key header is replaced");
        assertEquals(tools.path(0).path("mcpServer").path("toolNames").size(), 1);
        assertEquals(tools.path(1), JSON.readTree(agentWithMoreTools()).path("spec").path("declarative")
                .path("tools").path(1));
    }

    @Test
    public void lastMcpServerOfAnAgentWithAKeyCannotBeRemoved() {
        stubAgent(fixture("agent_research-agent.json"));

        assertThrows(InvalidAttributeValueException.class, () -> facade.updateDelta(AGENT, new Uid("research-agent"),
                Set.of(AttributeDeltaBuilder.build("mcpServers", null, List.of("website-fetcher"))), options()));
        server.verify(0, putRequestedFor(urlPathEqualTo(AGENTS + "/research-agent")));
    }

    @Test
    public void conflictIsRetriedWithAFreshRead() {
        // The kagent controller writes the status after a create, so the first write often gets HTTP 409.
        server.stubFor(get(urlPathEqualTo(AGENTS + "/research-agent"))
                .willReturn(okJson(fixture("agent_research-agent.json"))));
        server.stubFor(put(urlPathEqualTo(AGENTS + "/research-agent")).inScenario("conflict")
                .whenScenarioStateIs(Scenario.STARTED).willSetStateTo("retried")
                .willReturn(aResponse().withStatus(409).withHeader("Content-Type", "application/json")
                        .withBody(CONFLICT)));
        server.stubFor(put(urlPathEqualTo(AGENTS + "/research-agent")).inScenario("conflict")
                .whenScenarioStateIs("retried")
                .willReturn(okJson(fixture("agent_research-agent.json"))));

        facade.updateDelta(AGENT, new Uid("research-agent"),
                Set.of(AttributeDeltaBuilder.build("description", "Changed")), options());

        server.verify(2, getRequestedFor(urlPathEqualTo(AGENTS + "/research-agent")));
        server.verify(2, putRequestedFor(urlPathEqualTo(AGENTS + "/research-agent")));
    }

    @Test
    public void lastingConflictIsReported() {
        stubAgent(fixture("agent_research-agent.json"));
        server.stubFor(put(urlPathEqualTo(AGENTS + "/research-agent")).willReturn(aResponse().withStatus(409)
                .withHeader("Content-Type", "application/json").withBody(CONFLICT)));

        var e = expectThrows(ConnectorException.class, () -> facade.updateDelta(AGENT, new Uid("research-agent"),
                Set.of(AttributeDeltaBuilder.build("description", "Changed")), options()));

        assertTrue(e.getMessage().contains("changed by another client"), e.getMessage());
        server.verify(3, putRequestedFor(urlPathEqualTo(AGENTS + "/research-agent")));
    }

    @Test
    public void agentNameCannotChange() {
        assertThrows(InvalidAttributeValueException.class, () -> facade.updateDelta(AGENT, new Uid("research-agent"),
                Set.of(AttributeDeltaBuilder.build(Name.NAME, "other-agent")), options()));
        // midPoint may send the current name with the derived __NAME__. Nothing else changes, so no request is sent.
        facade.updateDelta(AGENT, new Uid("research-agent"),
                Set.of(AttributeDeltaBuilder.build(Name.NAME, "research-agent")), options());
        server.verify(0, anyRequestedFor(anyUrl()));
    }

    @Test
    public void changeOfAnUnknownAgentFails() {
        server.stubFor(get(urlPathEqualTo(AGENTS + "/docs-agent")).willReturn(aResponse().withStatus(404)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"kind\":\"Status\",\"status\":\"Failure\",\"reason\":\"NotFound\",\"code\":404}")));

        assertThrows(UnknownUidException.class, () -> facade.updateDelta(AGENT, new Uid("docs-agent"),
                Set.of(AttributeDeltaBuilder.build("description", "Changed")), options()));
    }

    private static void stubAgent(String body) {
        server.stubFor(get(urlPathEqualTo(AGENTS + "/research-agent")).willReturn(okJson(body)));
        server.stubFor(put(urlPathEqualTo(AGENTS + "/research-agent")).willReturn(okJson(body)));
    }

    /**
     * The recorded research-agent with what the connector must keep: a list of allowed tool names and a second header
     * on its MCP tool, and a tool of another type.
     */
    private static String agentWithMoreTools() {
        var agent = (ObjectNode) JSON.readTree(fixture("agent_research-agent.json"));
        var tools = (ArrayNode) agent.path("spec").path("declarative").path("tools");
        var mcpTool = (ObjectNode) tools.path(0);
        ((ObjectNode) mcpTool.path("mcpServer")).putArray("toolNames").add("fetch");
        ((ArrayNode) mcpTool.path("headersFrom")).insert(0, JSON.readTree("""
                {"name": "X-Tenant", "valueFrom": {"type": "Secret", "name": "tenant", "key": "id"}}"""));
        tools.add(JSON.readTree("{\"type\": \"Agent\", \"agent\": {\"name\": \"helper-agent\"}}"));
        return JSON.writeValueAsString(agent);
    }

    private static JsonNode entryInFixture(String entry) {
        var configMap = JSON.readTree(fixture("configmap_gateway-access-keys.json"));
        return JSON.readTree(configMap.path("data").path(entry).stringValue());
    }

    private static LoggedRequest single(RequestPatternBuilder pattern) {
        var found = server.findAll(pattern);
        assertEquals(found.size(), 1, "Requests matching " + pattern);
        return found.getFirst();
    }

    private static JsonNode body(LoggedRequest request) {
        return JSON.readTree(request.getBodyAsString());
    }

    private static String sha256(String value) throws Exception {
        return HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    private static OperationOptions options() {
        return new OperationOptionsBuilder().build();
    }
}
