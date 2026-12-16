/*
 * Copyright (c) 2026 Evolveum and contributors
 *
 * This work is licensed under European Union Public License v1.2. See LICENSE file for details.
 */

package com.evolveum.polygon.agent.agentgateway;

import java.io.IOException;
import java.net.http.HttpResponse;
import java.util.Map;
import java.util.regex.Pattern;

import com.evolveum.polygon.conndev.concepts.DevelopmentMode;
import com.evolveum.polygon.scimrest.groovy.api.HttpMethod;
import com.evolveum.polygon.scimrest.groovy.connector.RestConnectorContext;
import com.evolveum.polygon.scimrest.impl.rest.ErrorDetail;
import com.evolveum.polygon.scimrest.impl.rest.HttpExceptionMapper;
import com.evolveum.polygon.scimrest.impl.rest.HttpStatusMapper;
import org.identityconnectors.framework.common.exceptions.InvalidAttributeValueException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Kubernetes API calls of the write operations that the YAML DSL cannot express. The calls go through the REST
 * client of the connector, so they use the same base address, token and TLS settings as the searches.
 */
final class Requests {

    static final JsonMapper JSON = JsonMapper.shared();
    static final String APPLICATION_JSON = "application/json";
    static final String JSON_PATCH = "application/json-patch+json";

    /**
     * DNS-1123 label, at most 63 characters. Kubernetes needs it for the names of agents, and the key name is also a
     * label value. The check also keeps a name from changing the request path.
     */
    private static final Pattern DNS_LABEL = Pattern.compile("[a-z0-9]([-a-z0-9]{0,61}[a-z0-9])?");

    private Requests() {
    }

    record Response(int status, String uri, byte[] body) {

        boolean ok() {
            return status >= 200 && status < 300;
        }

        JsonNode json() {
            return JSON.readTree(body);
        }
    }

    static Response send(RestConnectorContext context, HttpMethod method, String path, Map<String, String> pathParameters,
            Map<String, String> queryParameters, String contentType, byte[] body) {
        var rest = context.rest();
        var request = rest.newRequest().apiEndpoint(path).httpMethod(method);
        pathParameters.forEach(request::pathParameter);
        queryParameters.forEach(request::queryParameter);
        if (body != null) {
            request.header("Content-Type", contentType);
            request.body(body);
        }
        try {
            var response = rest.executeRequest(request, HttpResponse.BodyHandlers.ofByteArray());
            return new Response(response.statusCode(), String.valueOf(response.request().uri()),
                    (byte[]) response.body());
        } catch (InterruptedException e) {
            throw HttpExceptionMapper.map(e, request.getBaseUri() + path);
        } catch (IOException e) {
            var icf = HttpExceptionMapper.unwrapIcf(e);
            if (icf != null) {
                throw icf;
            }
            throw HttpExceptionMapper.map(e, request.getBaseUri() + path);
        }
    }

    /**
     * The same call with development mode turned off. In development mode the REST client records request and
     * response bodies for the connector development tools. A Secret with an access key must never get there.
     */
    static Response sendSecret(RestConnectorContext context, HttpMethod method, String path,
            Map<String, String> queryParameters, byte[] body) {
        return DevelopmentMode.run(false,
                () -> send(context, method, path, Map.of(), queryParameters, APPLICATION_JSON, body));
    }

    /** The same exception types as the YAML operations: 404 becomes UnknownUid, 409 on create becomes AlreadyExists. */
    static RuntimeException failure(Response response, HttpStatusMapper.OperationKind kind, String uid) {
        var detail = ErrorDetail.extract(response.body());
        if (response.status() == 400 || response.status() == 422) {
            return new InvalidAttributeValueException("Request was rejected: HTTP " + response.status() + " at "
                    + response.uri() + (detail == null ? "" : ": " + detail));
        }
        return HttpStatusMapper.map(response.status(), kind, response.uri(), uid, detail);
    }

    static String requireName(String value, String attribute) {
        if (!DNS_LABEL.matcher(value).matches()) {
            throw new InvalidAttributeValueException("Attribute " + attribute + " must be a DNS-1123 label"
                    + " (lowercase letters, digits and '-', at most 63 characters): " + value);
        }
        return value;
    }

    static boolean isName(String value) {
        return DNS_LABEL.matcher(value).matches();
    }
}
