/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 */

package com.evolveum.polygon.agent.agentgateway;

import com.evolveum.polygon.conndev.spi.ObjectClassHandler;
import com.evolveum.polygon.conndev.spi.ObjectClassOperation;
import com.evolveum.polygon.conndev.spi.ObjectCreateOperation;
import com.evolveum.polygon.conndev.spi.ObjectDeleteOperation;
import com.evolveum.polygon.conndev.spi.ObjectUpdateOperation;
import org.identityconnectors.framework.common.objects.ObjectClass;

/**
 * Adds write operations written in Java to the handler that the manifest built. A {@code null} operation keeps the
 * operation of the manifest, for example the YAML delete of agents. The connector base class still wraps the calls,
 * so tracing and the exception handling are the same as for YAML operations.
 */
record WritableHandler(ObjectClassHandler base, ObjectCreateOperation create, ObjectUpdateOperation update,
        ObjectDeleteOperation delete)
        implements ObjectClassHandler {

    @Override
    public <T extends ObjectClassOperation> T checkSupported(Class<T> operationType) {
        if (operationType == ObjectCreateOperation.class && create != null) {
            return operationType.cast(create);
        }
        if (operationType == ObjectUpdateOperation.class && update != null) {
            return operationType.cast(update);
        }
        if (operationType == ObjectDeleteOperation.class && delete != null) {
            return operationType.cast(delete);
        }
        return base.checkSupported(operationType);
    }

    @Override
    public ObjectClass objectClass() {
        return base.objectClass();
    }
}
