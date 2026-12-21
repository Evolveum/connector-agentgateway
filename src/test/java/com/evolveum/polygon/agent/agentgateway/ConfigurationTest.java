/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 */

package com.evolveum.polygon.agent.agentgateway;

import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;

/**
 * Checks the defaults of the configuration. A resource in midPoint gets these values when the fields stay empty.
 */
public class ConfigurationTest {

    @Test
    public void certificatesAreCheckedByDefault() {
        // The framework default is true. The token of the ServiceAccount must not go to an unchecked server.
        assertFalse(new AgentgatewayConfiguration().getTrustAllCertificates());
    }

    @Test
    public void testEndpointReadsTheBackendList() {
        assertEquals(new AgentgatewayConfiguration().getRestTestEndpoint(), AgentgatewayConfiguration.TEST_ENDPOINT);
    }
}
