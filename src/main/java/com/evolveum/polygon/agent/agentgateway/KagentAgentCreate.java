/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 */

package com.evolveum.polygon.agent.agentgateway;

import java.util.Map;
import java.util.Set;

import com.evolveum.polygon.conndev.spi.ObjectCreateOperation;
import com.evolveum.polygon.scimrest.groovy.api.HttpMethod;
import com.evolveum.polygon.scimrest.groovy.connector.RestConnectorContext;
import com.evolveum.polygon.scimrest.impl.rest.HttpStatusMapper.OperationKind;
import org.identityconnectors.framework.common.exceptions.InvalidAttributeValueException;
import org.identityconnectors.framework.common.objects.Attribute;
import org.identityconnectors.framework.common.objects.ConnectorObject;
import org.identityconnectors.framework.common.objects.ConnectorObjectBuilder;
import org.identityconnectors.framework.common.objects.ObjectClass;
import org.identityconnectors.framework.common.objects.OperationOptions;

/**
 * Creates a declarative agent in kagent, namespace {@code kagent}.
 *
 * <p>Every MCP server in {@code mcpServers} becomes a tool. When {@code accessKey} is set, each tool sends the key
 * from the Secret {@code access-key-<accessKey>} in the {@code Authorization} header, the same way as the sample
 * agents. The key itself is created by the AccessKey object class. {@code accessKey} without {@code mcpServers} is
 * rejected, because no tool would send the key.</p>
 *
 * <p>kagent does not check the model or the system message when the agent is created. A wrong value shows up later
 * in the attribute {@code ready}.</p>
 *
 * <p>Java is used because the YAML create endpoint builds the body only from the attributes. The Kubernetes object
 * needs {@code apiVersion}, {@code kind}, {@code spec.type} and the tools written as objects.</p>
 */
final class KagentAgentCreate implements ObjectCreateOperation {

    static final String OBJECT_CLASS = "Agent";

    private static final String AGENTS_PATH = "/apis/kagent.dev/v1alpha2/namespaces/kagent/agents";
    private static final Set<String> CREATABLE =
            Set.of("name", "description", "modelConfig", "systemMessage", "mcpServers", "accessKey");

    private final RestConnectorContext context;

    KagentAgentCreate(RestConnectorContext context) {
        this.context = context;
    }

    @Override
    public ConnectorObject create(Set<Attribute> attributes, OperationOptions options) {
        var values = new CreateAttributes(attributes, CREATABLE);
        var name = Requests.requireName(values.required("name"), "name");
        var accessKey = values.optional("accessKey");
        var mcpServers = values.multi("mcpServers");
        if (accessKey != null) {
            Requests.requireName(accessKey, "accessKey");
            // The key is sent by the MCP tools. Without a tool the value would be lost without a trace.
            if (mcpServers.isEmpty()) {
                throw new InvalidAttributeValueException("Attribute accessKey needs at least one value in mcpServers,"
                        + " because the MCP tools of the agent send the key");
            }
        }

        var agent = Requests.JSON.createObjectNode();
        agent.put("apiVersion", "kagent.dev/v1alpha2");
        agent.put("kind", "Agent");
        agent.putObject("metadata").put("name", name).put("namespace", "kagent");
        var spec = agent.putObject("spec");
        spec.put("type", "Declarative");
        var description = values.optional("description");
        if (description != null) {
            spec.put("description", description);
        }
        var declarative = spec.putObject("declarative");
        for (var field : new String[] {"modelConfig", "systemMessage"}) {
            var value = values.optional(field);
            if (value != null) {
                declarative.put(field, value);
            }
        }
        if (!mcpServers.isEmpty()) {
            var tools = declarative.putArray("tools");
            for (var server : mcpServers) {
                var tool = tools.addObject();
                tool.put("type", "McpServer");
                tool.putObject("mcpServer")
                        .put("apiGroup", "kagent.dev")
                        .put("kind", "RemoteMCPServer")
                        .put("name", Requests.requireName(server, "mcpServers"));
                if (accessKey != null) {
                    tool.putArray("headersFrom").addObject()
                            .put("name", "Authorization")
                            .putObject("valueFrom")
                            .put("type", "Secret")
                            .put("name", "access-key-" + accessKey)
                            .put("key", "authorization");
                }
            }
        }

        var response = Requests.send(context, HttpMethod.POST, AGENTS_PATH, Map.of(), Map.of(),
                Requests.APPLICATION_JSON, Requests.JSON.writeValueAsBytes(agent));
        if (!response.ok()) {
            throw Requests.failure(response, OperationKind.CREATE, null);
        }
        return new ConnectorObjectBuilder()
                .setObjectClass(new ObjectClass(OBJECT_CLASS))
                .setUid(name)
                .setName(name)
                .build();
    }
}
