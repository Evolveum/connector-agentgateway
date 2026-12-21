/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 */

package com.evolveum.polygon.agent.agentgateway;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.identityconnectors.framework.common.exceptions.InvalidAttributeValueException;
import org.identityconnectors.framework.common.objects.AttributeDelta;
import org.identityconnectors.framework.common.objects.Name;

/**
 * The attribute deltas of one update, applied to the values that the connector has just read.
 *
 * <p>The connector reads the object, computes the new values and writes the object back. REPLACE sets the values,
 * and an empty REPLACE removes the value. ADD and REMOVE change a multivalued attribute. On a single-valued
 * attribute ADD sets the value and REMOVE removes the current value.</p>
 *
 * <p>The name is part of the UID and cannot change. midPoint can still send the name together with other changes. For
 * {@code Agent} the framework derives {@code __NAME__} from the UID and marks it as updatable. A delta with the current
 * name is therefore accepted and ignored. Another name is rejected.</p>
 */
final class UpdateDeltas {

    private final Map<String, AttributeDelta> deltas = new LinkedHashMap<>();

    UpdateDeltas(Set<AttributeDelta> modifications, Set<String> updatable, String currentName) {
        for (var delta : modifications) {
            var name = Name.NAME.equals(delta.getName()) ? "name" : delta.getName();
            if (name.equals("name")) {
                checkName(delta, currentName);
            } else if (!updatable.contains(name)) {
                throw new InvalidAttributeValueException("Attribute " + delta.getName() + " cannot be changed");
            } else {
                deltas.put(name, delta);
            }
        }
    }

    boolean isEmpty() {
        return deltas.isEmpty();
    }

    boolean changes(String attribute) {
        return deltas.containsKey(attribute);
    }

    /** The new value of a single-valued attribute, null when it is removed. */
    String single(String attribute, String current) {
        var delta = deltas.get(attribute);
        if (delta == null) {
            return current;
        }
        if (delta.getValuesToReplace() != null) {
            return one(attribute, strings(delta.getValuesToReplace()));
        }
        var result = current;
        if (strings(delta.getValuesToRemove()).contains(result)) {
            result = null;
        }
        var added = one(attribute, strings(delta.getValuesToAdd()));
        return added == null ? result : added;
    }

    /** The new values of a multivalued attribute. Values that stay keep their order, added values come last. */
    List<String> multi(String attribute, List<String> current) {
        var delta = deltas.get(attribute);
        if (delta == null) {
            return current;
        }
        var result = new ArrayList<String>();
        if (delta.getValuesToReplace() != null) {
            addNew(result, strings(delta.getValuesToReplace()));
            return result;
        }
        addNew(result, current);
        result.removeAll(strings(delta.getValuesToRemove()));
        addNew(result, strings(delta.getValuesToAdd()));
        return result;
    }

    private static void checkName(AttributeDelta delta, String currentName) {
        var values = delta.getValuesToReplace() != null ? delta.getValuesToReplace() : delta.getValuesToAdd();
        var removed = delta.getValuesToRemove();
        if (values == null || values.size() != 1 || !Objects.equals(currentName, String.valueOf(values.getFirst()))
                || (removed != null && !removed.isEmpty())) {
            throw new InvalidAttributeValueException("Attribute " + delta.getName() + " cannot be changed, the name is"
                    + " part of the identifier " + currentName);
        }
    }

    private static String one(String attribute, List<String> values) {
        if (values.size() > 1) {
            throw new InvalidAttributeValueException("Attribute " + attribute + " takes one value, got "
                    + values.size());
        }
        return values.isEmpty() ? null : values.getFirst();
    }

    /** The values as strings. Null and blank values are left out, because an empty field means no value. */
    private static List<String> strings(List<Object> values) {
        if (values == null) {
            return List.of();
        }
        return values.stream()
                .filter(Objects::nonNull)
                .map(Object::toString)
                .filter(value -> !value.isBlank())
                .toList();
    }

    private static void addNew(List<String> target, List<String> values) {
        for (var value : values) {
            if (!target.contains(value)) {
                target.add(value);
            }
        }
    }
}
