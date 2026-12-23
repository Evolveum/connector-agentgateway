/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 */

package com.evolveum.polygon.agent.agentgateway;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import com.evolveum.polygon.conndev.spi.ObjectCreateOperation;
import com.evolveum.polygon.conndev.spi.ObjectDeleteOperation;
import com.evolveum.polygon.conndev.spi.ObjectUpdateOperation;
import com.evolveum.polygon.scimrest.groovy.api.HttpMethod;
import com.evolveum.polygon.scimrest.groovy.connector.RestConnectorContext;
import com.evolveum.polygon.scimrest.impl.rest.HttpStatusMapper.OperationKind;
import org.identityconnectors.framework.common.exceptions.AlreadyExistsException;
import org.identityconnectors.framework.common.exceptions.ConfigurationException;
import org.identityconnectors.framework.common.exceptions.ConnectorException;
import org.identityconnectors.framework.common.exceptions.UnknownUidException;
import org.identityconnectors.framework.common.objects.Attribute;
import org.identityconnectors.framework.common.objects.AttributeDelta;
import org.identityconnectors.framework.common.objects.ConnectorObject;
import org.identityconnectors.framework.common.objects.ConnectorObjectBuilder;
import org.identityconnectors.framework.common.objects.ObjectClass;
import org.identityconnectors.framework.common.objects.OperationOptions;
import org.identityconnectors.framework.common.objects.Uid;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Creates, changes and revokes access keys.
 *
 * <p>Create generates the key in the connector. The key goes only into the Secret {@code access-key-<name>} in the
 * namespace {@code kagent}. The EgressPolicy with the same name lets an agent use it: an agent that references the
 * policy sends the key to agentgateway, but it never sees the key. The ConfigMap {@code gateway-access-keys} gets only
 * the SHA-256 hash of the key with the metadata, the same format as in the setup guide. midPoint never sees the key,
 * and the connector never reads a Secret.</p>
 *
 * <p>Update changes only {@code agent} and {@code owner} in the metadata of the entry. The hash, the other fields of
 * the entry, the Secret and the policy stay. The name is in the UID and in the name of the Secret, so it cannot change.
 * A new key (rotation) is not an update.</p>
 *
 * <p>Update and delete change only a ConfigMap with the label {@code agentgateway.dev/apikey=true}. Delete removes
 * the policy and the Secret first and the ConfigMap entry last, so a failed delete can be repeated. The proxy rejects
 * the key in less than a second after the entry is gone. The policy and the Secret are selected by the label
 * {@code agentgateway.dev/access-key}, so only objects that the connector created can be deleted. A Secret created
 * by hand stays and holds a key that no longer works.</p>
 *
 * <p>Java is used because every operation needs a JSON Patch of one ConfigMap entry, and create needs the generated
 * key. The YAML endpoints build the body only from the attributes.</p>
 */
final class AccessKeyWrite implements ObjectCreateOperation, ObjectUpdateOperation, ObjectDeleteOperation {

    static final String OBJECT_CLASS = "AccessKey";
    static final String CONFIG_MAP = "gateway-access-keys";
    static final String KEY_LABEL = "agentgateway.dev/access-key";
    /** Label of the ConfigMaps that agentgateway reads access keys from. */
    static final String KEYS_LABEL = "agentgateway.dev/apikey";

    private static final String CONFIG_MAP_PATH = "/api/v1/namespaces/agent-demo/configmaps/{configMap}";
    private static final String SECRETS_PATH = "/api/v1/namespaces/kagent/secrets";
    private static final Set<String> CREATABLE = Set.of("name", "agent", "owner");
    private static final Set<String> UPDATABLE = Set.of("agent", "owner");
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final HexFormat HEX = HexFormat.of();

    private final RestConnectorContext context;

    AccessKeyWrite(RestConnectorContext context) {
        this.context = context;
    }

    @Override
    public ConnectorObject create(Set<Attribute> attributes, OperationOptions options) {
        var values = new CreateAttributes(attributes, CREATABLE);
        var name = Requests.requireName(values.required("name"), "name");

        var current = Requests.send(context, HttpMethod.GET, CONFIG_MAP_PATH, Map.of("configMap", CONFIG_MAP), Map.of(),
                null, null);
        if (current.status() == 404) {
            throw new ConfigurationException("ConfigMap " + CONFIG_MAP + " does not exist in namespace agent-demo");
        }
        if (!current.ok()) {
            throw Requests.failure(current, OperationKind.GET, null);
        }
        var configMap = current.json();
        var data = configMap.path("data");
        if (data.has(name)) {
            throw new AlreadyExistsException("Access key " + name + " already exists in ConfigMap " + CONFIG_MAP);
        }

        var keyBytes = new byte[24];
        RANDOM.nextBytes(keyBytes);
        var key = "ak-" + HEX.formatHex(keyBytes);
        createSecret(name, key);
        try {
            createPolicy(name);
        } catch (AlreadyExistsException e) {
            // The policy belongs to somebody else and stays.
            cleanUp(e, () -> deleteLabelled(SECRETS_PATH, name));
            throw e;
        } catch (RuntimeException e) {
            // The policy can exist although the answer was lost.
            cleanUp(e, () -> deleteLabelled(Kagent.EGRESS_POLICIES_PATH, name));
            cleanUp(e, () -> deleteLabelled(SECRETS_PATH, name));
            throw e;
        }

        var entry = Requests.JSON.createObjectNode();
        entry.put("keyHash", "sha256:" + HEX.formatHex(sha256(key)));
        var metadata = entry.putObject("metadata");
        metadata.put("name", name);
        for (var field : new String[] {"agent", "owner"}) {
            var value = values.optional(field);
            if (value != null) {
                metadata.put(field, value);
            }
        }

        // The test operation makes the patch fail when another client changed the ConfigMap after it was read.
        var patch = Requests.JSON.createArrayNode();
        patch.addObject().put("op", "test").put("path", "/metadata/resourceVersion")
                .put("value", configMap.path("metadata").path("resourceVersion").stringValue(""));
        if (data.isObject()) {
            patch.addObject().put("op", "add").put("path", "/data/" + pointer(name))
                    .put("value", Requests.JSON.writeValueAsString(entry));
        } else {
            var newData = patch.addObject().put("op", "add").put("path", "/data").putObject("value");
            newData.put(name, Requests.JSON.writeValueAsString(entry));
        }
        try {
            var response = Requests.send(context, HttpMethod.PATCH, CONFIG_MAP_PATH, Map.of("configMap", CONFIG_MAP),
                    Map.of(), Requests.JSON_PATCH, Requests.JSON.writeValueAsBytes(patch));
            if (response.status() == 422) {
                throw new ConnectorException("ConfigMap " + CONFIG_MAP + " was changed by another client while access key "
                        + name + " was created. Try again.");
            }
            if (!response.ok()) {
                throw Requests.failure(response, OperationKind.UPDATE, null);
            }
        } catch (RuntimeException e) {
            cleanUp(e, () -> deleteLabelled(Kagent.EGRESS_POLICIES_PATH, name));
            cleanUp(e, () -> deleteLabelled(SECRETS_PATH, name));
            throw e;
        }
        return new ConnectorObjectBuilder()
                .setObjectClass(new ObjectClass(OBJECT_CLASS))
                .setUid(CONFIG_MAP + "/" + name)
                .setName(name)
                .build();
    }

    @Override
    public Set<AttributeDelta> updateDelta(Uid uid, Set<AttributeDelta> modifications, OperationOptions options) {
        var key = locate(uid);
        var raw = key.configMap().path("data").path(key.entry());
        if (!raw.isString()) {
            throw new UnknownUidException("Access key " + key.uid() + " not found");
        }
        JsonNode parsed;
        try {
            parsed = Requests.JSON.readTree(raw.stringValue());
        } catch (JacksonException e) {
            throw new ConnectorException("Access key " + key.uid() + " is not a JSON object, so it cannot be changed");
        }
        if (!parsed.isObject()) {
            throw new ConnectorException("Access key " + key.uid() + " is not a JSON object, so it cannot be changed");
        }
        var entry = (ObjectNode) parsed;
        var metadata = entry.path("metadata").isObject()
                ? (ObjectNode) entry.path("metadata")
                : entry.putObject("metadata");
        var deltas = new UpdateDeltas(modifications, UPDATABLE, metadata.path("name").stringValue(key.entry()));

        var changed = false;
        for (var field : UPDATABLE) {
            var current = metadata.path(field).stringValue(null);
            var value = deltas.single(field, current);
            if (!Objects.equals(current, value)) {
                if (value == null) {
                    metadata.remove(field);
                } else {
                    metadata.put(field, value);
                }
                changed = true;
            }
        }
        if (!changed) {
            return Set.of();
        }

        // The test operation makes the patch fail when another client changed the ConfigMap after it was read.
        var patch = Requests.JSON.createArrayNode();
        patch.addObject().put("op", "test").put("path", "/metadata/resourceVersion")
                .put("value", key.configMap().path("metadata").path("resourceVersion").stringValue(""));
        patch.addObject().put("op", "replace").put("path", "/data/" + pointer(key.entry()))
                .put("value", Requests.JSON.writeValueAsString(entry));
        var response = Requests.send(context, HttpMethod.PATCH, CONFIG_MAP_PATH, Map.of("configMap", key.name()),
                Map.of(), Requests.JSON_PATCH, Requests.JSON.writeValueAsBytes(patch));
        if (response.status() == 422) {
            throw new ConnectorException("ConfigMap " + key.name() + " was changed by another client while access key "
                    + key.uid() + " was changed. Try again.");
        }
        if (response.status() == 404) {
            throw new UnknownUidException("Access key " + key.uid() + " not found");
        }
        if (!response.ok()) {
            throw Requests.failure(response, OperationKind.UPDATE, key.uid());
        }
        return Set.of();
    }

    @Override
    public void delete(Uid uid, OperationOptions options) {
        var key = locate(uid);
        // Create writes only to this ConfigMap. The same entry name in another one is another key.
        if (CONFIG_MAP.equals(key.name()) && Requests.isName(key.entry())) {
            deleteLabelled(Kagent.EGRESS_POLICIES_PATH, key.entry());
            deleteLabelled(SECRETS_PATH, key.entry());
        }

        var patch = Requests.JSON.createArrayNode();
        patch.addObject().put("op", "remove").put("path", "/data/" + pointer(key.entry()));
        var response = Requests.send(context, HttpMethod.PATCH, CONFIG_MAP_PATH, Map.of("configMap", key.name()),
                Map.of(), Requests.JSON_PATCH, Requests.JSON.writeValueAsBytes(patch));
        if (response.status() == 422 || response.status() == 404) {
            // 422: the entry is not in the ConfigMap. 404: the ConfigMap does not exist.
            throw new UnknownUidException("Access key " + key.uid() + " not found");
        }
        if (!response.ok()) {
            throw Requests.failure(response, OperationKind.DELETE, key.uid());
        }
    }

    /**
     * The ConfigMap and the entry of an access key, read for update or delete.
     *
     * @param uid the UID, {@code <ConfigMap>/<entry>}
     * @param name the name of the ConfigMap
     * @param entry the key of the entry in the ConfigMap
     * @param configMap the ConfigMap as read
     */
    private record KeyLocation(String uid, String name, String entry, JsonNode configMap) {
    }

    /**
     * Reads the ConfigMap of a UID. Only a ConfigMap with the label of access keys is accepted. Without this check
     * the RBAC rule of the ServiceAccount would be the only protection of other ConfigMaps in the namespace.
     */
    private KeyLocation locate(Uid uid) {
        var value = uid.getUidValue();
        var slash = value.indexOf('/');
        if (slash <= 0 || slash == value.length() - 1 || value.indexOf('/', slash + 1) >= 0) {
            throw new UnknownUidException("Not an access key UID (<ConfigMap>/<entry>): " + value);
        }
        var configMap = value.substring(0, slash);
        var entry = value.substring(slash + 1);
        if (!Requests.isName(configMap)) {
            throw new UnknownUidException("Not an access key UID (<ConfigMap>/<entry>): " + value);
        }
        var current = Requests.send(context, HttpMethod.GET, CONFIG_MAP_PATH, Map.of("configMap", configMap), Map.of(),
                null, null);
        if (current.status() == 404) {
            throw new UnknownUidException("Access key " + value + " not found, ConfigMap " + configMap
                    + " does not exist");
        }
        if (!current.ok()) {
            throw Requests.failure(current, OperationKind.GET, value);
        }
        var json = current.json();
        if (!"true".equals(json.path("metadata").path("labels").path(KEYS_LABEL).stringValue(null))) {
            throw new UnknownUidException("Access key " + value + " not found, ConfigMap " + configMap
                    + " has no label " + KEYS_LABEL + "=true");
        }
        return new KeyLocation(value, configMap, entry, json);
    }

    private void createSecret(String name, String key) {
        var secret = Requests.JSON.createObjectNode();
        secret.put("apiVersion", "v1");
        secret.put("kind", "Secret");
        var metadata = secret.putObject("metadata");
        describe(metadata, name);
        secret.put("type", "Opaque");
        secret.putObject("stringData").put("authorization", "Bearer " + key);
        var response = Requests.sendSecret(context, HttpMethod.POST, SECRETS_PATH, Map.of(),
                Requests.JSON.writeValueAsBytes(secret));
        if (response.status() == 409) {
            throw new AlreadyExistsException(
                    "Secret " + Kagent.KEY_PREFIX + name + " already exists in namespace kagent");
        }
        if (!response.ok()) {
            throw Requests.failure(response, OperationKind.CREATE, null);
        }
    }

    /** The policy that puts the key into the requests to agentgateway. It holds only the name of the Secret. */
    private void createPolicy(String name) {
        var policy = Requests.JSON.createObjectNode();
        policy.put("apiVersion", Kagent.API_VERSION);
        policy.put("kind", "EgressPolicy");
        describe(policy.putObject("metadata"), name);
        var destination = policy.putObject("spec").putArray("destinations").addObject();
        destination.put("origin", Kagent.GATEWAY_ORIGIN);
        destination.putArray("rules").addObject()
                .put("header", "Authorization")
                .putObject("secretKeyRef")
                .put("name", Kagent.KEY_PREFIX + name)
                .put("key", "authorization");
        var response = Requests.send(context, HttpMethod.POST, Kagent.EGRESS_POLICIES_PATH, Map.of(), Map.of(),
                Requests.APPLICATION_JSON, Requests.JSON.writeValueAsBytes(policy));
        if (response.status() == 409) {
            throw new AlreadyExistsException("EgressPolicy " + Kagent.KEY_PREFIX + name
                    + " already exists in namespace kagent");
        }
        if (!response.ok()) {
            throw Requests.failure(response, OperationKind.CREATE, null);
        }
    }

    /** Name, namespace and labels of the Secret and of the policy of a key. */
    private static void describe(ObjectNode metadata, String name) {
        metadata.put("name", Kagent.KEY_PREFIX + name);
        metadata.put("namespace", "kagent");
        metadata.putObject("labels").put(KEY_LABEL, name).put("app.kubernetes.io/managed-by", "midpoint");
    }

    /** Deletes the Secrets or the policies of the key by label. No match is not an error, a delete can be repeated. */
    private void deleteLabelled(String path, String name) {
        var response = Requests.sendSecret(context, HttpMethod.DELETE, path,
                Map.of("labelSelector", KEY_LABEL + "=" + name), null);
        if (!response.ok()) {
            throw Requests.failure(response, OperationKind.DELETE, null);
        }
    }

    /** Runs a cleanup after a failed create. A failed cleanup is added to the original error and does not hide it. */
    private static void cleanUp(RuntimeException original, Runnable cleanup) {
        try {
            cleanup.run();
        } catch (RuntimeException e) {
            original.addSuppressed(e);
        }
    }

    /** Escapes a ConfigMap key for a JSON Pointer (RFC 6901). */
    private static String pointer(String key) {
        return key.replace("~", "~0").replace("/", "~1");
    }

    private static byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }
}
