/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 */

package com.evolveum.polygon.agent.agentgateway;

import java.util.ArrayList;
import java.util.List;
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
 * client changed the agent in the meantime. A JSON Patch is not used, because the tools and the policies are lists, and
 * a patch would need the index of each item.</p>
 *
 * <p>The kagent controller writes the status of an agent several times after a create or a change, and every write
 * gives the agent a new {@code resourceVersion}. A change shortly after a create therefore can get HTTP 409. The
 * connector then reads the agent again and applies the deltas to the new state, up to {@value #ATTEMPTS} times.
 * Nothing is overwritten blindly, because every attempt starts from a fresh read.</p>
 *
 * <p>Only what the attributes describe is changed. A tool of another type stays as it is. A tool of an MCP server that
 * stays in {@code mcpServers} is kept with all its fields, for example a list of allowed tool names, also when the
 * agent has more tools of the same server. A removed server loses its tools, and a new server gets a tool in the same
 * form as on create. A change of {@code accessKey} replaces
 * the reference to the policy of the key and keeps the other policies, which allow more domains. {@code accessKey}
 * without an MCP server is rejected, as on create.</p>
 *
 * <p>An agent can take its definition from an {@code AgentTemplate}, which other agents may share. Only the access key
 * of such an agent can be changed.</p>
 */
final class KagentAgentUpdate implements ObjectUpdateOperation {

    private static final int ATTEMPTS = 3;
    private static final Set<String> UPDATABLE =
            Set.of("description", "modelConfig", "systemMessage", "mcpServers", "accessKey");
    private static final Set<String> IN_TEMPLATE = Set.of("description", "modelConfig", "systemMessage", "mcpServers");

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
        var current = Requests.send(context, HttpMethod.GET, Kagent.AGENT_PATH, Map.of("name", name), Map.of(), null,
                null);
        if (current.status() == 404) {
            throw new UnknownUidException("Agent " + name + " not found in namespace kagent");
        }
        if (!current.ok()) {
            throw Requests.failure(current, OperationKind.GET, name);
        }
        var agent = (ObjectNode) current.json();
        var spec = object(agent, "spec");
        var source = object(spec, "template");
        var shared = source.path("ref").path("name").stringValue(null);
        if (shared != null && IN_TEMPLATE.stream().anyMatch(deltas::changes)) {
            throw new InvalidAttributeValueException("Agent " + name + " uses the AgentTemplate " + shared + ", so "
                    + IN_TEMPLATE + " cannot be changed on the agent");
        }

        if (shared == null) {
            var template = object(source, "inline");
            setText(template, "description", "description", deltas);
            setText(template, "systemPrompt", "systemMessage", deltas);
            if (deltas.changes("modelConfig")) {
                var model = deltas.single("modelConfig", template.path("modelConfig").path("name").stringValue(null));
                if (model == null) {
                    template.remove("modelConfig");
                } else if (!model.equals(template.path("modelConfig").path("name").stringValue(null))) {
                    // A new object, because the old reference can also name the namespace of the old model.
                    template.putObject("modelConfig").put("name", model);
                }
            }
            if (deltas.changes("mcpServers") || deltas.changes("accessKey")) {
                setServersAndKey(spec, template, deltas);
            }
        } else if (deltas.changes("accessKey")) {
            setPolicies(spec, deltas.single("accessKey", currentKey(spec)));
        }

        return Requests.send(context, HttpMethod.PUT, Kagent.AGENT_PATH, Map.of("name", name), Map.of(),
                Requests.APPLICATION_JSON, Requests.JSON.writeValueAsBytes(agent));
    }

    /** Changes the tools and the policy of the access key. The rules are in the class comment. */
    private static void setServersAndKey(ObjectNode spec, ObjectNode template, UpdateDeltas deltas) {
        var current = template.path("tools");
        var currentServers = new ArrayList<String>();
        for (var tool : current) {
            var server = Kagent.mcpServerOf(tool);
            if (server != null) {
                currentServers.add(server);
            }
        }
        var servers = deltas.multi("mcpServers", currentServers);
        servers.forEach(server -> Requests.requireName(server, "mcpServers"));
        var key = deltas.single("accessKey", currentKey(spec));
        if (key != null && servers.isEmpty()) {
            throw new InvalidAttributeValueException("Attribute accessKey needs at least one value in mcpServers,"
                    + " because the agent uses the key only for its MCP servers");
        }
        if (deltas.changes("mcpServers")) {
            template.set("tools", tools(current, servers));
        }
        if (deltas.changes("accessKey")) {
            setPolicies(spec, key);
        }
    }

    private static ArrayNode tools(JsonNode current, List<String> servers) {
        var tools = Requests.JSON.createArrayNode();
        var kept = new ArrayList<String>();
        for (var tool : current) {
            var server = Kagent.mcpServerOf(tool);
            if (server == null) {
                tools.add(tool.deepCopy());
            } else if (servers.contains(server)) {
                tools.add(tool.deepCopy());
                kept.add(server);
            }
        }
        for (var server : servers) {
            if (!kept.contains(server)) {
                Kagent.addMcpTool(tools, server);
            }
        }
        return tools;
    }

    /** The key of the first policy {@code access-key-<key>} of the agent, or null. */
    private static String currentKey(ObjectNode spec) {
        for (var reference : spec.path("egressPolicyRefs")) {
            var key = Kagent.accessKeyOf(reference);
            if (key != null) {
                return key;
            }
        }
        return null;
    }

    /** Replaces the policy of the access key. Other policies stay. A null key only removes the policy. */
    private static void setPolicies(ObjectNode spec, String key) {
        var references = Requests.JSON.createArrayNode();
        for (var reference : spec.path("egressPolicyRefs")) {
            if (Kagent.accessKeyOf(reference) == null) {
                references.add(reference.deepCopy());
            }
        }
        if (key != null) {
            references.addObject().put("name", Kagent.KEY_PREFIX + Requests.requireName(key, "accessKey"));
        }
        if (references.isEmpty()) {
            spec.remove("egressPolicyRefs");
        } else {
            spec.set("egressPolicyRefs", references);
        }
    }

    private static void setText(ObjectNode target, String field, String attribute, UpdateDeltas deltas) {
        if (!deltas.changes(attribute)) {
            return;
        }
        var current = target.path(field).stringValue(null);
        var value = deltas.single(attribute, current);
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
