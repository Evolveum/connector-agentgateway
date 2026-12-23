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
 * Creates an agent in kagent, namespace {@code kagent}, with the harness {@value Kagent#HARNESS}.
 *
 * <p>Every MCP server in {@code mcpServers} becomes a tool. When {@code accessKey} is set, the agent references the
 * EgressPolicy {@code access-key-<accessKey>}, the same way as the sample agents. The policy sends the key to the MCP
 * servers behind agentgateway. The key and its policy are created by the AccessKey object class. {@code accessKey}
 * without {@code mcpServers} is rejected, because nothing would use the key.</p>
 *
 * <p>kagent does not check the model, the MCP servers or the policy when the agent is created. A wrong model or server
 * shows up later in the attribute {@code ready}.</p>
 *
 * <p>Java is used because the YAML create endpoint builds the body only from the attributes. The Kubernetes object
 * needs {@code apiVersion}, {@code kind}, the harness and the tools written as objects.</p>
 */
final class KagentAgentCreate implements ObjectCreateOperation {

    static final String OBJECT_CLASS = "Agent";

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
            // The key works only for the MCP servers. Without a server the value would have no effect.
            if (mcpServers.isEmpty()) {
                throw new InvalidAttributeValueException("Attribute accessKey needs at least one value in mcpServers,"
                        + " because the agent uses the key only for its MCP servers");
            }
        }

        var agent = Requests.JSON.createObjectNode();
        agent.put("apiVersion", Kagent.API_VERSION);
        agent.put("kind", "Agent");
        agent.putObject("metadata").put("name", name).put("namespace", "kagent");
        var spec = agent.putObject("spec");
        spec.putObject("harnessRef").put("name", Kagent.HARNESS);
        if (accessKey != null) {
            spec.putArray("egressPolicyRefs").addObject().put("name", Kagent.KEY_PREFIX + accessKey);
        }
        var template = spec.putObject("template").putObject("inline");
        var description = values.optional("description");
        if (description != null) {
            template.put("description", description);
        }
        var modelConfig = values.optional("modelConfig");
        if (modelConfig != null) {
            template.putObject("modelConfig").put("name", modelConfig);
        }
        var systemMessage = values.optional("systemMessage");
        if (systemMessage != null) {
            template.put("systemPrompt", systemMessage);
        }
        if (!mcpServers.isEmpty()) {
            var tools = template.putArray("tools");
            for (var server : mcpServers) {
                Kagent.addMcpTool(tools, Requests.requireName(server, "mcpServers"));
            }
        }

        var response = Requests.send(context, HttpMethod.POST, Kagent.AGENTS_PATH, Map.of(), Map.of(),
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
