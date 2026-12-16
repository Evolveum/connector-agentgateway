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
import java.util.Set;

import com.evolveum.polygon.conndev.spi.ObjectCreateOperation;
import com.evolveum.polygon.conndev.spi.ObjectDeleteOperation;
import com.evolveum.polygon.scimrest.groovy.api.HttpMethod;
import com.evolveum.polygon.scimrest.groovy.connector.RestConnectorContext;
import com.evolveum.polygon.scimrest.impl.rest.HttpStatusMapper.OperationKind;
import org.identityconnectors.framework.common.exceptions.AlreadyExistsException;
import org.identityconnectors.framework.common.exceptions.ConfigurationException;
import org.identityconnectors.framework.common.exceptions.ConnectorException;
import org.identityconnectors.framework.common.exceptions.UnknownUidException;
import org.identityconnectors.framework.common.objects.Attribute;
import org.identityconnectors.framework.common.objects.ConnectorObject;
import org.identityconnectors.framework.common.objects.ConnectorObjectBuilder;
import org.identityconnectors.framework.common.objects.ObjectClass;
import org.identityconnectors.framework.common.objects.OperationOptions;
import org.identityconnectors.framework.common.objects.Uid;

/**
 * Creates and revokes access keys.
 *
 * <p>Create generates the key in the connector. The key goes only into the Secret {@code access-key-<name>} in the
 * namespace {@code kagent}, where an agent can reference it with {@code headersFrom}. The ConfigMap
 * {@code gateway-access-keys} gets only its SHA-256 hash with the metadata, the same format as in the setup guide.
 * midPoint never sees the key, and the connector never reads a Secret.</p>
 *
 * <p>Delete removes the Secret first and the ConfigMap entry second, so a failed delete can be repeated. The proxy
 * rejects the key in less than a second after the entry is gone. The Secret is selected by the label
 * {@code agentgateway.dev/access-key}, so only Secrets that the connector created can be deleted. A Secret created
 * by hand stays and holds a key that no longer works.</p>
 *
 * <p>Java is used because both operations need a JSON Patch of one ConfigMap entry, and create needs the generated
 * key. The YAML endpoints build the body only from the attributes.</p>
 */
final class AccessKeyWrite implements ObjectCreateOperation, ObjectDeleteOperation {

    static final String OBJECT_CLASS = "AccessKey";
    static final String CONFIG_MAP = "gateway-access-keys";
    static final String KEY_LABEL = "agentgateway.dev/access-key";

    private static final String CONFIG_MAP_PATH = "/api/v1/namespaces/agent-demo/configmaps/{configMap}";
    private static final String SECRETS_PATH = "/api/v1/namespaces/kagent/secrets";
    private static final Set<String> CREATABLE = Set.of("name", "agent", "owner");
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
            try {
                deleteSecrets(name);
            } catch (RuntimeException cleanup) {
                e.addSuppressed(cleanup);
            }
            throw e;
        }
        return new ConnectorObjectBuilder()
                .setObjectClass(new ObjectClass(OBJECT_CLASS))
                .setUid(CONFIG_MAP + "/" + name)
                .setName(name)
                .build();
    }

    @Override
    public void delete(Uid uid, OperationOptions options) {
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
        if (Requests.isName(entry)) {
            deleteSecrets(entry);
        }

        var patch = Requests.JSON.createArrayNode();
        patch.addObject().put("op", "remove").put("path", "/data/" + pointer(entry));
        var response = Requests.send(context, HttpMethod.PATCH, CONFIG_MAP_PATH, Map.of("configMap", configMap),
                Map.of(), Requests.JSON_PATCH, Requests.JSON.writeValueAsBytes(patch));
        if (response.status() == 422 || response.status() == 404) {
            // 422: the entry is not in the ConfigMap. 404: the ConfigMap does not exist.
            throw new UnknownUidException("Access key " + value + " not found");
        }
        if (!response.ok()) {
            throw Requests.failure(response, OperationKind.DELETE, value);
        }
    }

    private void createSecret(String name, String key) {
        var secret = Requests.JSON.createObjectNode();
        secret.put("apiVersion", "v1");
        secret.put("kind", "Secret");
        var metadata = secret.putObject("metadata");
        metadata.put("name", "access-key-" + name);
        metadata.put("namespace", "kagent");
        metadata.putObject("labels").put(KEY_LABEL, name).put("app.kubernetes.io/managed-by", "midpoint");
        secret.put("type", "Opaque");
        secret.putObject("stringData").put("authorization", "Bearer " + key);
        var response = Requests.sendSecret(context, HttpMethod.POST, SECRETS_PATH, Map.of(),
                Requests.JSON.writeValueAsBytes(secret));
        if (response.status() == 409) {
            throw new AlreadyExistsException("Secret access-key-" + name + " already exists in namespace kagent");
        }
        if (!response.ok()) {
            throw Requests.failure(response, OperationKind.CREATE, null);
        }
    }

    /** Deletes the Secrets of the key by label. No match is not an error, so a repeated delete works. */
    private void deleteSecrets(String name) {
        var response = Requests.sendSecret(context, HttpMethod.DELETE, SECRETS_PATH,
                Map.of("labelSelector", KEY_LABEL + "=" + name), null);
        if (!response.ok()) {
            throw Requests.failure(response, OperationKind.DELETE, null);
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
