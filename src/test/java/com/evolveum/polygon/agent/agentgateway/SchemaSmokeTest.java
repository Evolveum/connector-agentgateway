/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 */

package com.evolveum.polygon.agent.agentgateway;

import org.identityconnectors.framework.common.objects.AttributeInfo;
import org.identityconnectors.framework.common.objects.ObjectClassInfo;
import org.identityconnectors.framework.common.objects.Schema;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertTrue;

/**
 * Checks the schema built from the manifest. The schema needs no connection, so no server is started.
 */
public class SchemaSmokeTest {

    private Schema schema;

    @BeforeClass
    public void loadSchema() {
        schema = ConnectorTestSupport.newFacade("http://localhost:1", "unused", false).schema();
    }

    @Test
    public void accessKeyAttributes() {
        var accessKey = objectClass("AccessKey");

        assertTrue(attributeNames(accessKey).containsAll(
                Set.of("__UID__", "__NAME__", "keyHash", "agent", "owner", "configMap", "namespace")),
                "AccessKey attributes: " + attributeNames(accessKey));
    }

    @Test
    public void mcpServerAttributes() {
        var mcpServer = objectClass("McpServer");

        assertTrue(attributeNames(mcpServer).containsAll(
                Set.of("__UID__", "__NAME__", "namespace", "targetName", "service", "port", "mcpPath", "protocol",
                        "created")),
                "McpServer attributes: " + attributeNames(mcpServer));
        assertEquals(attribute(mcpServer, "port").getType(), Integer.class);
    }

    @Test
    public void agentAttributes() {
        var agent = objectClass("Agent");

        assertTrue(attributeNames(agent).containsAll(
                Set.of("__UID__", "__NAME__", "harness", "template", "description", "modelConfig", "systemMessage",
                        "mcpServers", "accessKey", "egressPolicies", "shell", "skills", "allowedDomains", "ready",
                        "created")),
                "Agent attributes: " + attributeNames(agent));
        assertTrue(attribute(agent, "mcpServers").isMultiValued());
        assertEquals(attribute(agent, "shell").getType(), Boolean.class);
        assertTrue(attribute(agent, "skills").isMultiValued());
        assertTrue(attribute(agent, "egressPolicies").isMultiValued());
        assertTrue(attribute(agent, "allowedDomains").isMultiValued());
    }

    @Test
    public void attributesOfTheClassesThatDescribeTheSandbox() {
        assertEquals(attributeNames(objectClass("Harness")), Set.of("__UID__", "__NAME__", "type", "created"));
        assertEquals(attributeNames(objectClass("EgressPolicy")), Set.of("__UID__", "__NAME__", "origins", "created"));
        assertTrue(attribute(objectClass("EgressPolicy"), "origins").isMultiValued());
    }

    @Test
    public void updatableAttributesMatchTheJavaOperations() {
        // AccessKeyWrite changes agent and owner, KagentAgentUpdate the attributes below. midPoint offers an outbound
        // mapping only for an updatable attribute, so the flags and the Java operations must agree.
        // When __UID__ and __NAME__ are the same attribute, the framework derives __NAME__ from __UID__ and copies
        // only the JSON path, not the flags. That __NAME__ of Agent stays updatable, and the connector accepts only
        // the current name.
        assertEquals(updatable("AccessKey"), Set.of("agent", "owner"));
        assertEquals(updatable("Agent"),
                Set.of("description", "modelConfig", "systemMessage", "mcpServers", "accessKey"));
        var accessKey = objectClass("AccessKey");
        assertTrue(attribute(accessKey, "owner").isCreateable());
        assertFalse(attribute(accessKey, "keyHash").isCreateable(), "keyHash is computed by the connector");
        for (var computed : List.of("harness", "template", "egressPolicies", "ready", "shell", "skills",
                "allowedDomains")) {
            assertFalse(attribute(objectClass("Agent"), computed).isCreateable(), computed + " is read-only");
        }
    }

    @Test
    public void readOnlyClassesHaveNoWritableAttribute() {
        // These classes have no write operation. Without the flags in the schema midPoint would offer outbound mappings.
        // __NAME__ is derived from __UID__ and keeps the default flags of the framework, see above.
        for (var name : List.of("McpServer", "EgressPolicy", "Harness")) {
            for (var attribute : objectClass(name).getAttributeInfo()) {
                if (attribute.getName().equals("__NAME__")) {
                    continue;
                }
                assertFalse(attribute.isCreateable(), name + "." + attribute.getName() + " is creatable");
                assertFalse(attribute.isUpdateable(), name + "." + attribute.getName() + " is updatable");
            }
        }
    }

    private Set<String> updatable(String name) {
        return objectClass(name).getAttributeInfo().stream()
                .filter(AttributeInfo::isUpdateable)
                .map(AttributeInfo::getName)
                .filter(attribute -> !(name.equals("Agent") && attribute.equals("__NAME__")))
                .collect(Collectors.toSet());
    }

    private ObjectClassInfo objectClass(String name) {
        var found = schema.findObjectClassInfo(name);
        assertNotNull(found, "Object class " + name + " is missing from the schema");
        return found;
    }

    private static Set<String> attributeNames(ObjectClassInfo objectClass) {
        return objectClass.getAttributeInfo().stream().map(AttributeInfo::getName).collect(Collectors.toSet());
    }

    private static AttributeInfo attribute(ObjectClassInfo objectClass, String name) {
        return objectClass.getAttributeInfo().stream()
                .filter(a -> a.getName().equals(name))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Attribute " + name + " is missing"));
    }
}
