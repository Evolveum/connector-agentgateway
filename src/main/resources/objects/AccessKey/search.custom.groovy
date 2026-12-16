/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 *
 * AccessKey lookup by identifier. The Kubernetes API has no endpoint for one entry of a ConfigMap, so the
 * lookup reads the full listing (search.all.yaml) and keeps the entry with the requested identifier.
 */

import org.identityconnectors.framework.common.objects.filter.EqualsFilter

objectClass("AccessKey") {
    search {
        custom {
            supportedFilter(attribute("id").eq().anySingleValue())
            implementation {
                def requested = filter()
                if (!(requested instanceof EqualsFilter)) {
                    throw new IllegalArgumentException("AccessKey lookup supports only an equality filter on id")
                }
                def uid = requested.attribute.value[0] as String
                for (def object : objectClass("AccessKey").search()) {
                    if (object.uid.uidValue == uid) {
                        resultHandler.handle(object)
                    }
                }
            }
        }
    }
}
