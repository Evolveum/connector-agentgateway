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
import static org.testng.Assert.assertFalse;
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
    private static final String AGENTS = "/apis/api.kagent.dev/v1alpha3/namespaces/kagent/agents";
    private static final String POLICIES = "/apis/api.kagent.dev/v1alpha3/namespaces/kagent/egresspolicies";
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
        server.stubFor(post(urlPathEqualTo(POLICIES)).willReturn(aResponse().withStatus(201)
                .withHeader("Content-Type", "application/json").withBody("{\"kind\":\"EgressPolicy\"}")));
        server.stubFor(delete(urlPathEqualTo(POLICIES)).willReturn(okJson("{\"kind\":\"EgressPolicyList\",\"items\":[]}")));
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

        assertEquals(body(single(postRequestedFor(urlPathEqualTo(POLICIES)))), JSON.readTree("""
                {"apiVersion": "api.kagent.dev/v1alpha3", "kind": "EgressPolicy",
                 "metadata": {"name": "access-key-docs-agent", "namespace": "kagent",
                              "labels": {"agentgateway.dev/access-key": "docs-agent",
                                         "app.kubernetes.io/managed-by": "midpoint"}},
                 "spec": {"destinations": [
                   {"origin": "http://agentgateway-proxy.agentgateway-system.svc.cluster.local",
                    "rules": [{"header": "Authorization",
                               "secretKeyRef": {"name": "access-key-docs-agent", "key": "authorization"}}]}]}}"""),
                "The policy names the Secret and never holds the key");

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
        server.verify(0, postRequestedFor(urlPathEqualTo(POLICIES)));
        server.verify(0, deleteRequestedFor(urlPathEqualTo(SECRETS)));
        server.verify(0, patchRequestedFor(urlPathEqualTo(CONFIG_MAP)));
    }

    @Test
    public void existingPolicyStopsTheCreateAndStays() {
        server.stubFor(post(urlPathEqualTo(POLICIES)).willReturn(aResponse().withStatus(409)
                .withHeader("Content-Type", "application/json").withBody(fixture("status_agent_exists.json"))));

        assertThrows(AlreadyExistsException.class,
                () -> facade.create(ACCESS_KEY, Set.of(new Name("docs-agent")), options()));
        server.verify(deleteRequestedFor(urlPathEqualTo(SECRETS))
                .withQueryParam("labelSelector", equalTo("agentgateway.dev/access-key=docs-agent")));
        server.verify(0, deleteRequestedFor(urlPathEqualTo(POLICIES)));
        server.verify(0, patchRequestedFor(urlPathEqualTo(CONFIG_MAP)));
    }

    @Test
    public void failedPolicyLeavesNoSecretAndNoPolicy() {
        // The answer is an error, but the policy can be stored already.
        server.stubFor(post(urlPathEqualTo(POLICIES)).willReturn(aResponse().withStatus(500)));

        assertThrows(ConnectorException.class,
                () -> facade.create(ACCESS_KEY, Set.of(new Name("docs-agent")), options()));
        for (var path : List.of(SECRETS, POLICIES)) {
            server.verify(deleteRequestedFor(urlPathEqualTo(path))
                    .withQueryParam("labelSelector", equalTo("agentgateway.dev/access-key=docs-agent")));
        }
        server.verify(0, patchRequestedFor(urlPathEqualTo(CONFIG_MAP)));
    }

    @Test
    public void failedPatchRemovesTheNewSecretAndPolicy() {
        // 422: the resourceVersion test failed, another client changed the ConfigMap.
        server.stubFor(patch(urlPathEqualTo(CONFIG_MAP)).willReturn(aResponse().withStatus(422)
                .withHeader("Content-Type", "application/json").withBody(fixture("status_invalid.json"))));

        assertThrows(ConnectorException.class,
                () -> facade.create(ACCESS_KEY, Set.of(new Name("docs-agent")), options()));
        for (var path : List.of(SECRETS, POLICIES)) {
            server.verify(deleteRequestedFor(urlPathEqualTo(path))
                    .withQueryParam("labelSelector", equalTo("agentgateway.dev/access-key=docs-agent")));
        }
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
        for (var path : List.of(SECRETS, POLICIES)) {
            server.verify(deleteRequestedFor(urlPathEqualTo(path))
                    .withQueryParam("labelSelector", equalTo("agentgateway.dev/access-key=legacy-script")));
        }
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
    public void revokeInAnotherConfigMapKeepsTheSecretAndPolicy() {
        // The Secret and the policy access-key-legacy-script belong to the entry in gateway-access-keys.
        server.stubFor(get(urlPathEqualTo(CONFIG_MAPS + "/other")).willReturn(okJson("""
                {"kind": "ConfigMap", "apiVersion": "v1",
                 "metadata": {"name": "other", "namespace": "agent-demo", "resourceVersion": "1",
                              "labels": {"agentgateway.dev/apikey": "true"}},
                 "data": {"legacy-script": "{}"}}""")));
        server.stubFor(patch(urlPathEqualTo(CONFIG_MAPS + "/other")).willReturn(okJson("{}")));

        facade.delete(ACCESS_KEY, new Uid("other/legacy-script"), options());

        server.verify(patchRequestedFor(urlPathEqualTo(CONFIG_MAPS + "/other")));
        for (var path : List.of(SECRETS, POLICIES)) {
            server.verify(0, deleteRequestedFor(urlPathEqualTo(path)));
        }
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
                {"apiVersion": "api.kagent.dev/v1alpha3", "kind": "Agent",
                 "metadata": {"name": "docs-agent", "namespace": "kagent"},
                 "spec": {"harnessRef": {"name": "kagent-default"},
                          "egressPolicyRefs": [{"name": "access-key-docs-agent"}],
                          "template": {"inline": {
                            "description": "Reads documentation",
                            "modelConfig": {"name": "ollama-gemma4"},
                            "systemPrompt": "You read documentation pages.",
                            "tools": [{"mcp": {"server": {"kind": "RemoteMCPServer",
                                                          "name": "website-fetcher"}}}]}}}}""")));
    }

    @Test
    public void agentWithoutAKeyHasNoPolicy() {
        server.stubFor(post(urlPathEqualTo(AGENTS)).willReturn(aResponse().withStatus(201)
                .withHeader("Content-Type", "application/json").withBody(fixture("agent_research-agent.json"))));

        facade.create(AGENT, Set.of(new Name("docs-agent"), AttributeBuilder.build("mcpServers", "everything")), options());

        var spec = body(single(postRequestedFor(urlPathEqualTo(AGENTS)))).path("spec");
        assertFalse(spec.has("egressPolicyRefs"));
        assertEquals(spec.path("template").path("inline").path("tools").size(), 1);
    }

    @Test
    public void accessKeyWithoutMcpServersIsRejected() {
        // The key works only for MCP servers, so it would have no effect on an agent without them.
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

        var written = writtenAgent();
        var read = (ObjectNode) JSON.readTree(fixture("agent_research-agent.json"));
        ((ObjectNode) read.path("spec").path("template").path("inline").path("modelConfig")).put("name", "company-model");
        assertEquals(written, read, "Only the model changes, the resourceVersion that was read stays");
    }

    @Test
    public void skillsAndDomainsStayAfterAChange() {
        server.stubFor(get(urlPathEqualTo(AGENTS + "/skills-test-agent"))
                .willReturn(okJson(fixture("agent_skills-test-agent.json"))));
        server.stubFor(put(urlPathEqualTo(AGENTS + "/skills-test-agent"))
                .willReturn(okJson(fixture("agent_skills-test-agent.json"))));

        facade.updateDelta(AGENT, new Uid("skills-test-agent"),
                Set.of(AttributeDeltaBuilder.build("description", "Changed"),
                        AttributeDeltaBuilder.build("mcpServers", List.of("everything"), null),
                        AttributeDeltaBuilder.build("accessKey", "docs-agent")), options());

        var written = body(single(putRequestedFor(urlPathEqualTo(AGENTS + "/skills-test-agent")))).path("spec");
        var read = JSON.readTree(fixture("agent_skills-test-agent.json")).path("spec");
        assertEquals(written.path("template").path("inline").path("description").stringValue(), "Changed");
        assertEquals(written.path("template").path("inline").path("skills"),
                read.path("template").path("inline").path("skills"));
        assertEquals(written.path("egressPolicyRefs"),
                JSON.readTree("[{\"name\": \"example-com\"}, {\"name\": \"access-key-docs-agent\"}]"));
    }

    @Test
    public void newMcpServerIsAddedAndOtherToolsStay() {
        stubAgent(agentWithMoreTools());

        facade.updateDelta(AGENT, new Uid("research-agent"),
                Set.of(AttributeDeltaBuilder.build("mcpServers", List.of("everything"), null)), options());

        var spec = writtenAgent().path("spec");
        var read = JSON.readTree(agentWithMoreTools()).path("spec");
        var tools = spec.path("template").path("inline").path("tools");
        var readTools = read.path("template").path("inline").path("tools");
        assertEquals(tools.size(), 3);
        assertEquals(tools.path(0), readTools.path(0), "The tool of a server that stays is kept with all its fields");
        assertEquals(tools.path(1), readTools.path(1), "A tool of another type stays");
        assertEquals(tools.path(2), JSON.readTree(
                "{\"mcp\": {\"server\": {\"kind\": \"RemoteMCPServer\", \"name\": \"everything\"}}}"));
        assertEquals(spec.path("egressPolicyRefs"), read.path("egressPolicyRefs"), "The key of the agent stays");
    }

    @Test
    public void allToolsOfAServerThatStaysAreKept() {
        // Two tools of one server are valid, for example reading without an approval and writing with one.
        var agent = (ObjectNode) JSON.readTree(agentWithMoreTools());
        var tools = (ArrayNode) agent.path("spec").path("template").path("inline").path("tools");
        var second = (ObjectNode) tools.path(0).deepCopy();
        ((ObjectNode) second.path("mcp")).put("requireApproval", true).putArray("tools").add("write");
        tools.add(second);
        stubAgent(JSON.writeValueAsString(agent));

        facade.updateDelta(AGENT, new Uid("research-agent"),
                Set.of(AttributeDeltaBuilder.build("mcpServers", List.of("everything"), null)), options());

        var written = writtenAgent().path("spec").path("template").path("inline").path("tools");
        assertEquals(written.size(), 4);
        for (var i = 0; i < 3; i++) {
            assertEquals(written.path(i), tools.path(i));
        }
        assertEquals(written.path(3).path("mcp").path("server").path("name").stringValue(), "everything");
    }

    @Test
    public void newModelDoesNotKeepTheNamespaceOfTheOldOne() {
        var agent = (ObjectNode) JSON.readTree(fixture("agent_research-agent.json"));
        ((ObjectNode) agent.path("spec").path("template").path("inline").path("modelConfig")).put("namespace", "models");
        stubAgent(JSON.writeValueAsString(agent));

        facade.updateDelta(AGENT, new Uid("research-agent"),
                Set.of(AttributeDeltaBuilder.build("modelConfig", "company-model")), options());

        assertEquals(writtenAgent().path("spec").path("template").path("inline").path("modelConfig"),
                JSON.readTree("{\"name\": \"company-model\"}"));
    }

    @Test
    public void newAccessKeyReplacesOnlyThePolicyOfTheKey() {
        stubAgent(agentWithMoreTools());

        facade.updateDelta(AGENT, new Uid("research-agent"),
                Set.of(AttributeDeltaBuilder.build("accessKey", "docs-agent")), options());

        var spec = writtenAgent().path("spec");
        assertEquals(spec.path("egressPolicyRefs"),
                JSON.readTree("[{\"name\": \"example-com\"}, {\"name\": \"access-key-docs-agent\"}]"));
        assertEquals(spec.path("template"), JSON.readTree(agentWithMoreTools()).path("spec").path("template"));
    }

    @Test
    public void removedAccessKeyLeavesNoEmptyList() {
        stubAgent(fixture("agent_research-agent.json"));

        facade.updateDelta(AGENT, new Uid("research-agent"),
                Set.of(AttributeDeltaBuilder.build("accessKey", List.of())), options());

        assertFalse(writtenAgent().path("spec").has("egressPolicyRefs"));
    }

    @Test
    public void onlyTheKeyOfAnAgentWithASharedTemplateCanChange() {
        var agent = (ObjectNode) JSON.readTree(fixture("agent_research-agent.json"));
        ((ObjectNode) agent.path("spec")).putObject("template").putObject("ref").put("name", "shared-research");
        stubAgent(JSON.writeValueAsString(agent));

        var e = expectThrows(InvalidAttributeValueException.class, () -> facade.updateDelta(AGENT,
                new Uid("research-agent"), Set.of(AttributeDeltaBuilder.build("systemMessage", "Changed")), options()));
        assertTrue(e.getMessage().contains("shared-research"), e.getMessage());
        server.verify(0, putRequestedFor(urlPathEqualTo(AGENTS + "/research-agent")));

        facade.updateDelta(AGENT, new Uid("research-agent"),
                Set.of(AttributeDeltaBuilder.build("accessKey", "docs-agent")), options());
        var spec = writtenAgent().path("spec");
        assertEquals(spec.path("egressPolicyRefs"), JSON.readTree("[{\"name\": \"access-key-docs-agent\"}]"));
        assertEquals(spec.path("template"), agent.path("spec").path("template"));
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
     * The recorded research-agent with what the connector must keep: a list of allowed tool names on its MCP tool, a
     * tool of another type and a policy with a domain.
     */
    private static String agentWithMoreTools() {
        var agent = (ObjectNode) JSON.readTree(fixture("agent_research-agent.json"));
        var spec = (ObjectNode) agent.path("spec");
        var tools = (ArrayNode) spec.path("template").path("inline").path("tools");
        ((ObjectNode) tools.path(0).path("mcp")).putArray("tools").add("fetch");
        tools.add(JSON.readTree("{\"subAgent\": {\"templateRef\": {\"name\": \"helper\"}}}"));
        ((ArrayNode) spec.path("egressPolicyRefs")).insert(0, JSON.readTree("{\"name\": \"example-com\"}"));
        return JSON.writeValueAsString(agent);
    }

    private static JsonNode writtenAgent() {
        return body(single(putRequestedFor(urlPathEqualTo(AGENTS + "/research-agent"))));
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
