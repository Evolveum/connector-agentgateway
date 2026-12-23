/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 */

package com.evolveum.polygon.agent.agentgateway;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;

/**
 * Names and small objects of the kagent API {@code api.kagent.dev/v1alpha3} that the write operations share.
 *
 * <p>In kagent 1.x an agent never holds a key. The agent references an {@code EgressPolicy}, the policy names the
 * Secret, and the gateway of the sandbox replaces the {@code Authorization} header of every request to agentgateway.
 * The policy of an access key has the same name as its Secret, {@code access-key-<key>}.</p>
 */
final class Kagent {

    static final String API_VERSION = "api.kagent.dev/v1alpha3";
    static final String AGENTS_PATH = "/apis/api.kagent.dev/v1alpha3/namespaces/kagent/agents";
    static final String AGENT_PATH = AGENTS_PATH + "/{name}";
    static final String EGRESS_POLICIES_PATH = "/apis/api.kagent.dev/v1alpha3/namespaces/kagent/egresspolicies";

    /** Harness of every agent that the connector creates. kagent installs it. */
    static final String HARNESS = "kagent-default";
    /** Prefix of the Secret and of the EgressPolicy of an access key. */
    static final String KEY_PREFIX = "access-key-";
    /** Address of agentgateway inside the cluster, the same one as in the RemoteMCPServer objects. */
    static final String GATEWAY_ORIGIN = "http://agentgateway-proxy.agentgateway-system.svc.cluster.local";

    private static final String MCP_SERVER_KIND = "RemoteMCPServer";
    private static final String POLICY_KIND = "EgressPolicy";

    private Kagent() {
    }

    static void addMcpTool(ArrayNode tools, String server) {
        tools.addObject().putObject("mcp").putObject("server").put("kind", MCP_SERVER_KIND).put("name", server);
    }

    /** The name of the MCP server of a tool, or null for a tool of another type. The same test as in the searches. */
    static String mcpServerOf(JsonNode tool) {
        var server = tool.path("mcp").path("server");
        return MCP_SERVER_KIND.equals(server.path("kind").stringValue(MCP_SERVER_KIND))
                ? server.path("name").stringValue(null)
                : null;
    }

    /** The access key of a policy reference, or null for a policy that belongs to no key. */
    static String accessKeyOf(JsonNode reference) {
        var name = reference.path("name").stringValue("");
        return POLICY_KIND.equals(reference.path("kind").stringValue(POLICY_KIND)) && name.startsWith(KEY_PREFIX)
                ? name.substring(KEY_PREFIX.length())
                : null;
    }
}
