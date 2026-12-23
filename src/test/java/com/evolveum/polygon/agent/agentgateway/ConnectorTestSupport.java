/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 */

package com.evolveum.polygon.agent.agentgateway;

import org.identityconnectors.common.security.GuardedString;
import org.identityconnectors.framework.api.ConnectorFacade;
import org.identityconnectors.framework.api.ConnectorFacadeFactory;
import org.identityconnectors.framework.common.objects.AttributeUtil;
import org.identityconnectors.framework.common.objects.ConnectorObject;
import org.identityconnectors.framework.common.objects.ObjectClass;
import org.identityconnectors.framework.common.objects.OperationOptionsBuilder;
import org.identityconnectors.framework.common.objects.Uid;
import org.identityconnectors.test.common.TestHelpers;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Shared setup of the connector facade and small helpers for reading connector objects in tests.
 */
final class ConnectorTestSupport {

    static final ObjectClass ACCESS_KEY = new ObjectClass("AccessKey");
    static final ObjectClass MCP_SERVER = new ObjectClass("McpServer");
    static final ObjectClass AGENT = new ObjectClass("Agent");
    static final ObjectClass EGRESS_POLICY = new ObjectClass("EgressPolicy");
    static final ObjectClass HARNESS = new ObjectClass("Harness");

    private ConnectorTestSupport() {
    }

    static ConnectorFacade newFacade(String baseAddress, String token, boolean trustAllCertificates) {
        var configuration = new AgentgatewayConfiguration();
        configuration.setBaseAddress(baseAddress);
        configuration.setRestTokenValue(new GuardedString(token.toCharArray()));
        configuration.setTrustAllCertificates(trustAllCertificates);

        var apiConfiguration = TestHelpers.createTestConfiguration(AgentgatewayConnector.class, configuration);
        // The handlers are turned off so that the tests see exactly what the connector returns.
        var handlers = apiConfiguration.getResultsHandlerConfiguration();
        handlers.setEnableAttributesToGetSearchResultsHandler(false);
        handlers.setEnableCaseInsensitiveFilter(false);
        handlers.setEnableFilteredResultsHandler(false);
        handlers.setEnableNormalizingResultsHandler(false);
        handlers.setFilteredResultsHandlerInValidationMode(false);
        return ConnectorFacadeFactory.getInstance().newInstance(apiConfiguration);
    }

    static List<ConnectorObject> searchAll(ConnectorFacade facade, ObjectClass objectClass) {
        var results = new ArrayList<ConnectorObject>();
        facade.search(objectClass, null, results::add, new OperationOptionsBuilder().build());
        return results;
    }

    static ConnectorObject get(ConnectorFacade facade, ObjectClass objectClass, String uid) {
        return facade.getObject(objectClass, new Uid(uid), new OperationOptionsBuilder().build());
    }

    static ConnectorObject byUid(List<ConnectorObject> objects, String uid) {
        return objects.stream()
                .filter(o -> uid.equals(o.getUid().getUidValue()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("No object with UID " + uid));
    }

    static Object value(ConnectorObject object, String attribute) {
        var found = object.getAttributeByName(attribute);
        return found == null ? null : AttributeUtil.getSingleValue(found);
    }

    static List<String> uids(List<ConnectorObject> objects) {
        return objects.stream().map(o -> o.getUid().getUidValue()).sorted().toList();
    }

    static List<Object> values(ConnectorObject object, String attribute) {
        var found = object.getAttributeByName(attribute);
        return found == null || found.getValue() == null ? List.of() : found.getValue();
    }

    static String fixture(String name) {
        try (var stream = ConnectorTestSupport.class.getResourceAsStream("/fixtures/" + name)) {
            if (stream == null) {
                throw new IllegalStateException("Missing fixture " + name);
            }
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
