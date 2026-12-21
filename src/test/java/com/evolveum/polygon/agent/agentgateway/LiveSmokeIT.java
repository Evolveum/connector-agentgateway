/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 */

package com.evolveum.polygon.agent.agentgateway;

import org.identityconnectors.framework.api.ConnectorFacade;
import org.identityconnectors.framework.common.exceptions.PermissionDeniedException;
import org.identityconnectors.framework.common.exceptions.UnknownUidException;
import org.identityconnectors.framework.common.objects.AttributeBuilder;
import org.identityconnectors.framework.common.objects.AttributeDeltaBuilder;
import org.identityconnectors.framework.common.objects.Name;
import org.identityconnectors.framework.common.objects.ObjectClass;
import org.identityconnectors.framework.common.objects.OperationOptionsBuilder;
import org.identityconnectors.framework.common.objects.Uid;
import org.testng.SkipException;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static com.evolveum.polygon.agent.agentgateway.ConnectorTestSupport.ACCESS_KEY;
import static com.evolveum.polygon.agent.agentgateway.ConnectorTestSupport.AGENT;
import static com.evolveum.polygon.agent.agentgateway.ConnectorTestSupport.MCP_SERVER;
import static com.evolveum.polygon.agent.agentgateway.ConnectorTestSupport.get;
import static com.evolveum.polygon.agent.agentgateway.ConnectorTestSupport.searchAll;
import static com.evolveum.polygon.agent.agentgateway.ConnectorTestSupport.uids;
import static com.evolveum.polygon.agent.agentgateway.ConnectorTestSupport.value;
import static com.evolveum.polygon.agent.agentgateway.ConnectorTestSupport.values;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/**
 * Live smoke tests against the Kubernetes API of the local test environment (agent-management repository).
 * They run in the {@code live-tests} profile and need:
 * <ul>
 *     <li>{@code AGENTGATEWAY_BASE_URL}, for example {@code https://localhost:16443},</li>
 *     <li>{@code AGENTGATEWAY_TOKEN_FILE}, a file with the token of the connector ServiceAccount,</li>
 *     <li>optionally {@code AGENTGATEWAY_TRUST_ALL_CERTIFICATES=true} for a cluster with its own CA, such as minikube.</li>
 * </ul>
 * The tests skip themselves when the first two are not set.
 *
 * <p>The write tests create an access key and an agent with their own names and delete them at the end, also when
 * the test fails. They skip themselves when the ServiceAccount has no write rights.</p>
 */
public class LiveSmokeIT {

    private ConnectorFacade facade;

    @BeforeClass
    public void setUp() throws IOException {
        var baseUrl = System.getenv("AGENTGATEWAY_BASE_URL");
        var tokenFile = System.getenv("AGENTGATEWAY_TOKEN_FILE");
        if (baseUrl == null || baseUrl.isBlank() || tokenFile == null || tokenFile.isBlank()) {
            throw new SkipException("AGENTGATEWAY_BASE_URL and AGENTGATEWAY_TOKEN_FILE are not set");
        }
        var token = Files.readString(Path.of(tokenFile)).strip();
        var trustAll = Boolean.parseBoolean(System.getenv("AGENTGATEWAY_TRUST_ALL_CERTIFICATES"));
        facade = ConnectorTestSupport.newFacade(baseUrl, token, trustAll);
    }

    @Test
    public void connectionAndTokenAreAccepted() {
        facade.test();
    }

    @Test
    public void accessKeysHaveHashesAndNoPlainKeys() {
        var keys = searchAll(facade, ACCESS_KEY);

        assertFalse(keys.isEmpty(), "No access keys found");
        for (var key : keys) {
            assertTrue(String.valueOf(value(key, "keyHash")).startsWith("sha256:"), "Key without a hash: " + key);
        }
        assertTrue(uids(keys).contains("gateway-access-keys/support-agent"), "Keys: " + uids(keys));
    }

    @Test
    public void accessKeyIsFoundByUid() {
        var support = get(facade, ACCESS_KEY, "gateway-access-keys/support-agent");

        assertNotNull(support);
        assertEquals(value(support, "agent"), "kagent/support-agent");
    }

    @Test
    public void sampleMcpServersAreFound() {
        var servers = uids(searchAll(facade, MCP_SERVER));

        assertTrue(servers.containsAll(List.of("everything", "website-fetcher")), "MCP servers: " + servers);
        assertEquals(value(get(facade, MCP_SERVER, "everything"), "service"), "mcp-everything");
    }

    @Test
    public void sampleAgentsAreFound() {
        var agents = uids(searchAll(facade, AGENT));
        assertTrue(agents.containsAll(List.of("support-agent", "research-agent")), "Agents: " + agents);
        var support = get(facade, AGENT, "support-agent");
        assertEquals(value(support, "accessKey"), "support-agent");
        assertEquals(values(support, "mcpServers"), List.of("everything", "website-fetcher"));
    }

    @Test
    public void accessKeyIsCreatedChangedAndRevoked() {
        var name = "connector-live-test";
        var uid = new Uid("gateway-access-keys/" + name);
        var options = new OperationOptionsBuilder().build();
        try {
            writeOrSkip(() -> facade.create(ACCESS_KEY, Set.of(new Name(name),
                    AttributeBuilder.build("owner", "live-test")), options));
            var created = get(facade, ACCESS_KEY, uid.getUidValue());
            assertNotNull(created, "Created key is not readable");
            assertTrue(String.valueOf(value(created, "keyHash")).matches("sha256:[0-9a-f]{64}"), "No hash");
            assertEquals(value(created, "owner"), "live-test");

            facade.updateDelta(ACCESS_KEY, uid, Set.of(AttributeDeltaBuilder.build("owner", "live-test-changed"),
                    AttributeDeltaBuilder.build("agent", "kagent/connector-live-test")), options);
            var changed = get(facade, ACCESS_KEY, uid.getUidValue());
            assertEquals(value(changed, "owner"), "live-test-changed");
            assertEquals(value(changed, "agent"), "kagent/connector-live-test");
            assertEquals(value(changed, "keyHash"), value(created, "keyHash"), "The hash must not change");

            facade.delete(ACCESS_KEY, uid, options);
            assertNull(get(facade, ACCESS_KEY, uid.getUidValue()), "Revoked key is still in the ConfigMap");
        } finally {
            deleteQuietly(ACCESS_KEY, uid);
        }
    }

    @Test
    public void agentIsCreatedChangedAndDeleted() {
        var name = "connector-live-test";
        var options = new OperationOptionsBuilder().build();
        try {
            writeOrSkip(() -> facade.create(AGENT, Set.of(new Name(name),
                    AttributeBuilder.build("description", "Created by the connector live test"),
                    AttributeBuilder.build("modelConfig", "ollama-gemma4"),
                    AttributeBuilder.build("systemMessage", "You answer with one word."),
                    AttributeBuilder.build("mcpServers", "website-fetcher"),
                    AttributeBuilder.build("accessKey", "research-agent")), options));
            var created = get(facade, AGENT, name);
            assertNotNull(created, "Created agent is not readable");
            assertEquals(values(created, "mcpServers"), List.of("website-fetcher"));
            assertEquals(value(created, "accessKey"), "research-agent");

            facade.updateDelta(AGENT, new Uid(name), Set.of(
                    AttributeDeltaBuilder.build("systemMessage", "You answer with two words."),
                    AttributeDeltaBuilder.build("mcpServers", List.of("everything"), null)), options);
            var changed = get(facade, AGENT, name);
            assertEquals(value(changed, "systemMessage"), "You answer with two words.");
            assertEquals(values(changed, "mcpServers"), List.of("website-fetcher", "everything"));
            assertEquals(value(changed, "accessKey"), "research-agent", "The new tool must send the key too");
            assertEquals(value(changed, "modelConfig"), "ollama-gemma4", "Unchanged model was lost");

            facade.delete(AGENT, new Uid(name), options);
        } finally {
            deleteQuietly(AGENT, new Uid(name));
        }
    }

    private static void writeOrSkip(Runnable write) {
        try {
            write.run();
        } catch (PermissionDeniedException e) {
            throw new SkipException("The ServiceAccount has no write rights. Apply"
                    + " deploy/connector-access/rbac-write.yaml of agent-management: " + e.getMessage());
        }
    }

    private void deleteQuietly(ObjectClass objectClass, Uid uid) {
        try {
            facade.delete(objectClass, uid, new OperationOptionsBuilder().build());
        } catch (UnknownUidException | PermissionDeniedException expected) {
            // Already deleted by the test, or never created.
        }
    }
}
