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
                Set.of("__UID__", "__NAME__", "type", "description", "modelConfig", "systemMessage", "mcpServers",
                        "accessKey", "ready", "created")),
                "Agent attributes: " + attributeNames(agent));
        assertTrue(attribute(agent, "mcpServers").isMultiValued());
    }

    @Test
    public void writableClassesHaveNoUpdatableAttribute() {
        // The connector can create and delete access keys and agents, but it has no update operation.
        // When __UID__ and __NAME__ are the same attribute, the framework derives __NAME__ from __UID__ and copies
        // only the JSON path, not the flags. That __NAME__ stays updatable, and a rename fails in the connector.
        for (var name : Set.of("AccessKey", "Agent")) {
            for (var attribute : objectClass(name).getAttributeInfo()) {
                if (name.equals("Agent") && attribute.getName().equals("__NAME__")) {
                    continue;
                }
                assertFalse(attribute.isUpdateable(), name + "." + attribute.getName() + " is updatable");
            }
        }
        var accessKey = objectClass("AccessKey");
        assertTrue(attribute(accessKey, "owner").isCreateable());
        assertFalse(attribute(accessKey, "keyHash").isCreateable(), "keyHash is computed by the connector");
        assertFalse(attribute(objectClass("Agent"), "ready").isCreateable());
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
