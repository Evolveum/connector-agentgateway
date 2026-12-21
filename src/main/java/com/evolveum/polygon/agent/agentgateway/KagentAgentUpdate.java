/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 */

package com.evolveum.polygon.agent.agentgateway;

import java.util.ArrayList;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import com.evolveum.polygon.conndev.spi.ObjectUpdateOperation;
import com.evolveum.polygon.scimrest.groovy.api.HttpMethod;
import com.evolveum.polygon.scimrest.groovy.connector.RestConnectorContext;
import com.evolveum.polygon.scimrest.impl.rest.HttpStatusMapper.OperationKind;
import org.identityconnectors.framework.common.exceptions.ConnectorException;
import org.identityconnectors.framework.common.exceptions.InvalidAttributeValueException;
import org.identityconnectors.framework.common.exceptions.UnknownUidException;
import org.identityconnectors.framework.common.objects.AttributeDelta;
import org.identityconnectors.framework.common.objects.OperationOptions;
import org.identityconnectors.framework.common.objects.Uid;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Changes an agent in kagent, namespace {@code kagent}.
 *
 * <p>The connector reads the agent, changes {@code spec} and writes the whole object back with {@code PUT}. The
 * object carries the {@code resourceVersion} that was read, so Kubernetes rejects the write with HTTP 409 when another
 * client changed the agent in the meantime. A JSON Patch is not used, because the tools are a list, and a patch
 * would need the index of each tool.</p>
 *
 * <p>The kagent controller writes the status of an agent several times after a create or a change, and every write
 * gives the agent a new {@code resourceVersion}. A change shortly after a create therefore often gets HTTP 409
 * (seen in the live test on 2026-12-21). The connector then reads the agent again and applies the deltas to the new
 * state, up to {@value #ATTEMPTS} times. Nothing is overwritten blindly, because every attempt starts from a fresh
 * read.</p>
 *
 * <p>Only the tools that the attributes describe are changed. A tool of another type stays as it is. A tool of an MCP
 * server that stays in {@code mcpServers} is kept with all its fields, for example a list of allowed tool names. A
 * removed server loses its tool, and a new server gets a tool in the same form as on create. A change of
 * {@code accessKey} rewrites the key header of every MCP tool and keeps the other headers. {@code accessKey} without
 * an MCP tool is rejected, as on create.</p>
 *
 * <p>{@code modelConfig}, {@code systemMessage}, {@code mcpServers} and {@code accessKey} belong to declarative
 * agents. They cannot be changed on an agent of another type.</p>
 */
final class KagentAgentUpdate implements ObjectUpdateOperation {

    private static final String AGENT_PATH = "/apis/kagent.dev/v1alpha2/namespaces/kagent/agents/{name}";
    private static final String KEY_SECRET_PREFIX = "access-key-";
    private static final int ATTEMPTS = 3;
    private static final Set<String> UPDATABLE =
            Set.of("description", "modelConfig", "systemMessage", "mcpServers", "accessKey");
    private static final Set<String> DECLARATIVE = Set.of("modelConfig", "systemMessage", "mcpServers", "accessKey");

    private final RestConnectorContext context;

    KagentAgentUpdate(RestConnectorContext context) {
        this.context = context;
    }

    @Override
    public Set<AttributeDelta> updateDelta(Uid uid, Set<AttributeDelta> modifications, OperationOptions options) {
        var name = uid.getUidValue();
        var deltas = new UpdateDeltas(modifications, UPDATABLE, name);
        if (deltas.isEmpty()) {
            return Set.of();
        }
        if (!Requests.isName(name)) {
            throw new UnknownUidException("Agent " + name + " not found");
        }

        for (var attempt = 1; ; attempt++) {
            var response = write(name, deltas);
            if (response.status() == 409 && attempt < ATTEMPTS) {
                continue;
            }
            if (response.status() == 409) {
                throw new ConnectorException("Agent " + name + " was changed by another client " + ATTEMPTS
                        + " times while midPoint changed it. Try again.");
            }
            if (response.status() == 404) {
                throw new UnknownUidException("Agent " + name + " not found in namespace kagent");
            }
            if (!response.ok()) {
                throw Requests.failure(response, OperationKind.UPDATE, name);
            }
            return Set.of();
        }
    }

    /** Reads the agent, applies the deltas and writes it back. Returns the answer of the write. */
    private Requests.Response write(String name, UpdateDeltas deltas) {
        var current = Requests.send(context, HttpMethod.GET, AGENT_PATH, Map.of("name", name), Map.of(), null, null);
        if (current.status() == 404) {
            throw new UnknownUidException("Agent " + name + " not found in namespace kagent");
        }
        if (!current.ok()) {
            throw Requests.failure(current, OperationKind.GET, name);
        }
        var agent = (ObjectNode) current.json();
        var spec = object(agent, "spec");
        if (DECLARATIVE.stream().anyMatch(deltas::changes)
                && !"Declarative".equals(spec.path("type").stringValue(null))) {
            throw new InvalidAttributeValueException("Agent " + name + " is not a declarative agent, so "
                    + DECLARATIVE + " cannot be changed");
        }

        setText(spec, "description", deltas);
        var declarative = object(spec, "declarative");
        setText(declarative, "modelConfig", deltas);
        setText(declarative, "systemMessage", deltas);
        if (deltas.changes("mcpServers") || deltas.changes("accessKey")) {
            declarative.set("tools", tools(declarative.path("tools"), deltas));
        }

        return Requests.send(context, HttpMethod.PUT, AGENT_PATH, Map.of("name", name), Map.of(),
                Requests.APPLICATION_JSON, Requests.JSON.writeValueAsBytes(agent));
    }

    /** The new list of tools. The rules are in the class comment. */
    private static ArrayNode tools(JsonNode current, UpdateDeltas deltas) {
        var currentServers = new ArrayList<String>();
        String currentKey = null;
        for (var tool : current) {
            if (isMcpTool(tool)) {
                currentServers.add(tool.path("mcpServer").path("name").stringValue(""));
                if (currentKey == null) {
                    currentKey = keyOf(tool);
                }
            }
        }
        var servers = deltas.multi("mcpServers", currentServers);
        var key = deltas.single("accessKey", currentKey);
        servers.forEach(server -> Requests.requireName(server, "mcpServers"));
        if (key != null) {
            Requests.requireName(key, "accessKey");
            if (servers.isEmpty()) {
                throw new InvalidAttributeValueException("Attribute accessKey needs at least one value in mcpServers,"
                        + " because the MCP tools of the agent send the key");
            }
        }
        var rewriteKey = deltas.changes("accessKey");

        var tools = Requests.JSON.createArrayNode();
        var kept = new ArrayList<String>();
        for (var tool : current) {
            if (!isMcpTool(tool)) {
                tools.add(tool.deepCopy());
                continue;
            }
            var server = tool.path("mcpServer").path("name").stringValue("");
            if (servers.contains(server) && !kept.contains(server)) {
                var copy = (ObjectNode) tool.deepCopy();
                if (rewriteKey) {
                    setKey(copy, key);
                }
                tools.add(copy);
                kept.add(server);
            }
        }
        for (var server : servers) {
            if (!kept.contains(server)) {
                var tool = tools.addObject();
                tool.put("type", "McpServer");
                tool.putObject("mcpServer")
                        .put("apiGroup", "kagent.dev")
                        .put("kind", "RemoteMCPServer")
                        .put("name", server);
                setKey(tool, key);
            }
        }
        return tools;
    }

    /** A tool of type McpServer, the same test as in the search scripts. */
    private static boolean isMcpTool(JsonNode tool) {
        return "McpServer".equals(tool.path("type").stringValue(null));
    }

    /** The key that a tool sends from a Secret {@code access-key-<key>}, or null. */
    private static String keyOf(JsonNode tool) {
        for (var header : tool.path("headersFrom")) {
            if (isKeyHeader(header)) {
                return header.path("valueFrom").path("name").stringValue("").substring(KEY_SECRET_PREFIX.length());
            }
        }
        return null;
    }

    /** Replaces the key header of a tool. Other headers stay. A null key only removes the header. */
    private static void setKey(ObjectNode tool, String key) {
        var headers = Requests.JSON.createArrayNode();
        for (var header : tool.path("headersFrom")) {
            if (!isKeyHeader(header)) {
                headers.add(header.deepCopy());
            }
        }
        if (key != null) {
            headers.addObject()
                    .put("name", "Authorization")
                    .putObject("valueFrom")
                    .put("type", "Secret")
                    .put("name", KEY_SECRET_PREFIX + key)
                    .put("key", "authorization");
        }
        if (headers.isEmpty()) {
            tool.remove("headersFrom");
        } else {
            tool.set("headersFrom", headers);
        }
    }

    private static boolean isKeyHeader(JsonNode header) {
        var source = header.path("valueFrom");
        return "Authorization".equals(header.path("name").stringValue(null))
                && "Secret".equals(source.path("type").stringValue(null))
                && source.path("name").stringValue("").startsWith(KEY_SECRET_PREFIX);
    }

    private static void setText(ObjectNode target, String field, UpdateDeltas deltas) {
        if (!deltas.changes(field)) {
            return;
        }
        var current = target.path(field).stringValue(null);
        var value = deltas.single(field, current);
        if (value == null) {
            target.remove(field);
        } else if (!Objects.equals(current, value)) {
            target.put(field, value);
        }
    }

    private static ObjectNode object(ObjectNode parent, String field) {
        var node = parent.path(field);
        return node.isObject() ? (ObjectNode) node : parent.putObject(field);
    }
}
