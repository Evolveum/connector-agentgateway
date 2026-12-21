/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 */

package com.evolveum.polygon.agent.agentgateway;

import com.evolveum.polygon.conndev.spi.ObjectClassHandler;
import com.evolveum.polygon.scimrest.groovy.impl.ManifestBasedConnector;
import org.identityconnectors.framework.common.objects.ObjectClass;
import org.identityconnectors.framework.spi.ConnectorClass;

/**
 * Low-code connector described by {@code connector.manifest.yaml}. Schema, search and the delete of agents live in the
 * YAML and Groovy files under {@code objects/}. The write operations that YAML cannot express are written in Java:
 * {@link AccessKeyWrite}, {@link KagentAgentCreate} and {@link KagentAgentUpdate}.
 */
@ConnectorClass(
        displayNameKey = "manifest.connector.display",
        configurationClass = AgentgatewayConfiguration.class,
        messageCatalogPaths = "Messages")
public class AgentgatewayConnector extends ManifestBasedConnector {

    @Override
    public ObjectClassHandler handlerFor(ObjectClass objectClass) {
        var handler = super.handlerFor(objectClass);
        return switch (objectClass.getObjectClassValue()) {
            case AccessKeyWrite.OBJECT_CLASS -> {
                var write = new AccessKeyWrite(context());
                yield new WritableHandler(handler, write, write, write);
            }
            case KagentAgentCreate.OBJECT_CLASS -> new WritableHandler(handler, new KagentAgentCreate(context()),
                    new KagentAgentUpdate(context()), null);
            default -> handler;
        };
    }
}
