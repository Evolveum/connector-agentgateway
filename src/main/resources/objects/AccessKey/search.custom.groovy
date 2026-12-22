/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 *
 * AccessKey lookup by identifier or by name. The Kubernetes API has no endpoint for one entry of a ConfigMap, so the
 * lookup reads the full listing (search.all.yaml) and keeps the entries with the requested value. midPoint searches
 * by name when a create ends with "already exists", to find the key that is in the way. This works when the name
 * in the metadata is the name of the entry, as in every key created by the connector.
 */

import org.identityconnectors.framework.common.objects.Name
import org.identityconnectors.framework.common.objects.filter.EqualsFilter

objectClass("AccessKey") {
    search {
        custom {
            supportedFilter(attribute("id").eq().anySingleValue())
            supportedFilter(attribute("name").eq().anySingleValue())
            implementation {
                def requested = filter()
                if (!(requested instanceof EqualsFilter)) {
                    throw new IllegalArgumentException("AccessKey lookup supports only an equality filter on id or name")
                }
                def value = requested.attribute.value[0] as String
                def byName = requested.attribute.is(Name.NAME)
                for (def object : objectClass("AccessKey").search()) {
                    if ((byName ? object.name.nameValue : object.uid.uidValue) == value) {
                        resultHandler.handle(object)
                    }
                }
            }
        }
    }
}
