/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 */

package com.evolveum.polygon.agent.agentgateway;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.identityconnectors.framework.common.exceptions.InvalidAttributeValueException;
import org.identityconnectors.framework.common.objects.Attribute;
import org.identityconnectors.framework.common.objects.Name;

/**
 * Attribute values of a create request. midPoint sends the naming attribute as {@code __NAME__}, so it is read as
 * {@code name}. An attribute that the object class cannot create is rejected instead of being ignored.
 */
final class CreateAttributes {

    private final Map<String, List<Object>> values = new HashMap<>();

    CreateAttributes(Set<Attribute> attributes, Set<String> creatable) {
        for (var attribute : attributes) {
            var name = Name.NAME.equals(attribute.getName()) ? "name" : attribute.getName();
            if (!creatable.contains(name)) {
                throw new InvalidAttributeValueException("Attribute " + attribute.getName() + " cannot be set on create");
            }
            values.put(name, attribute.getValue() == null ? List.of() : attribute.getValue());
        }
    }

    String required(String name) {
        var value = optional(name);
        if (value == null || value.isBlank()) {
            throw new InvalidAttributeValueException("Attribute " + name + " is required on create");
        }
        return value;
    }

    String optional(String name) {
        var found = values.getOrDefault(name, List.of());
        if (found.size() > 1) {
            throw new InvalidAttributeValueException("Attribute " + name + " takes one value, got " + found.size());
        }
        return found.isEmpty() || found.getFirst() == null ? null : found.getFirst().toString();
    }

    List<String> multi(String name) {
        return values.getOrDefault(name, List.of()).stream()
                .filter(value -> value != null)
                .map(Object::toString)
                .toList();
    }
}
