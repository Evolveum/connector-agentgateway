/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 */

package com.evolveum.polygon.agent.agentgateway;

import com.github.tomakehurst.wiremock.WireMockServer;
import org.identityconnectors.framework.api.ConnectorFacade;
import org.identityconnectors.framework.common.objects.ObjectClass;
import org.identityconnectors.framework.common.objects.OperationOptionsBuilder;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.function.IntFunction;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static com.evolveum.polygon.agent.agentgateway.ConnectorTestSupport.ACCESS_KEY;
import static com.evolveum.polygon.agent.agentgateway.ConnectorTestSupport.AGENT;
import static com.evolveum.polygon.agent.agentgateway.ConnectorTestSupport.EGRESS_POLICY;
import static com.evolveum.polygon.agent.agentgateway.ConnectorTestSupport.HARNESS;
import static com.evolveum.polygon.agent.agentgateway.ConnectorTestSupport.MCP_SERVER;
import static com.evolveum.polygon.agent.agentgateway.ConnectorTestSupport.get;
import static com.evolveum.polygon.agent.agentgateway.ConnectorTestSupport.value;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNotNull;

/**
 * Lists that are longer than the default page of the framework (25 objects) against WireMock. The responses are
 * generated, because the local test environment has only a few objects of each class.
 */
public class LongListTest {

    private static final String CONFIGMAPS = "/api/v1/namespaces/agent-demo/configmaps";
    private static final String BACKENDS = "/apis/agentgateway.dev/v1alpha1/namespaces/agent-demo/agentgatewaybackends";
    private static final String KAGENT = "/apis/api.kagent.dev/v1alpha3/namespaces/kagent/";

    /** Stops a search that repeats the same page. */
    private static final int HANDLER_LIMIT = 2000;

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
        facade = ConnectorTestSupport.newFacade("http://localhost:" + server.port(), "test-token", false);
    }

    @DataProvider
    public Object[][] lists() {
        return new Object[][]{{ACCESS_KEY, CONFIGMAPS}, {MCP_SERVER, BACKENDS}, {AGENT, KAGENT + "agents"},
                {EGRESS_POLICY, KAGENT + "egresspolicies"}, {HARNESS, KAGENT + "harnesses"}};
    }

    @Test(dataProvider = "lists")
    public void everyObjectIsReturnedOnce(ObjectClass objectClass, String path) {
        // 25 is the default page size of the framework.
        for (var count : List.of(0, 24, 25, 26, 60, 600)) {
            server.resetAll();
            stubList(objectClass, path, count);
            var uids = new ArrayList<String>();

            facade.search(objectClass, null, object -> {
                uids.add(object.getUid().getUidValue());
                return uids.size() < HANDLER_LIMIT;
            }, new OperationOptionsBuilder().build());

            assertEquals(uids.size(), count, "Returned objects of " + count);
            assertEquals(new HashSet<>(uids).size(), count, "Different objects of " + count);
            server.verify(1, getRequestedFor(urlPathEqualTo(path)));
        }
    }

    /** The lookup reads the list inside the search script, so only a timeout can stop a repeated page. */
    @Test(timeOut = 20000)
    public void accessKeyIsFoundByUidInALongList() {
        stubList(ACCESS_KEY, CONFIGMAPS, 60);

        var key = get(facade, ACCESS_KEY, "gateway-access-keys/entry-59");

        assertNotNull(key);
        assertEquals(value(key, "keyHash"), "sha256:59");
        server.verify(1, getRequestedFor(urlPathEqualTo(CONFIGMAPS)));
    }

    private static void stubList(ObjectClass objectClass, String path, int count) {
        if (objectClass.equals(ACCESS_KEY)) {
            var entries = join(count, i -> """
                    "entry-%d": "{\\"keyHash\\": \\"sha256:%d\\"}\"""".formatted(i, i));
            stub(path, "{\"metadata\": {\"name\": \"gateway-access-keys\", \"namespace\": \"agent-demo\"}, \"data\": {"
                    + entries + "}}");
        } else {
            stub(path, join(count, i -> "{\"metadata\": {\"name\": \"entry-%d\"}, \"spec\": {}}".formatted(i)));
        }
    }

    private static String join(int count, IntFunction<String> item) {
        return IntStream.range(0, count).mapToObj(item).collect(Collectors.joining(","));
    }

    private static void stub(String path, String items) {
        server.stubFor(get(urlPathEqualTo(path)).willReturn(okJson("{\"items\": [" + items + "]}")));
    }
}
