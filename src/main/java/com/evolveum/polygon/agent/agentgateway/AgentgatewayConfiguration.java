/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 */

package com.evolveum.polygon.agent.agentgateway;

import com.evolveum.polygon.scimrest.groovy.impl.ReadOnlyConfiguration;

/**
 * Configuration of the agentgateway connector. The connector works with the Kubernetes API, so only the base address,
 * the bearer token of a ServiceAccount and the TLS settings are used. The base class has this name in the SCIMREST
 * framework. It does not make the connector read-only.
 */
public class AgentgatewayConfiguration extends ReadOnlyConfiguration {

    static final String TEST_ENDPOINT = "/apis/agentgateway.dev/v1alpha1/namespaces/agent-demo/agentgatewaybackends";

    public AgentgatewayConfiguration() {
        // ConnId reads configurationOverride.properties only to hide the properties marked "ignore". Other values in
        // that file are not applied, so the test endpoint is set here. It is hidden in midPoint by the override file.
        setRestTestEndpoint(TEST_ENDPOINT);
        // The framework trusts every certificate by default. The connector sends the token of the ServiceAccount, so
        // the certificate of the API server is checked unless the resource turns the check off.
        setTrustAllCertificates(false);
    }
}
