# agentgateway Connector

Low-code connector for [agentgateway](https://agentgateway.dev) in Kubernetes mode, built on the SCIMREST framework.
In Kubernetes mode agentgateway is configured only by Kubernetes objects, so the connector works with the Kubernetes
API and the token of a ServiceAccount. It never talks to agentgateway itself. It also reads the agents of kagent,
which call the MCP servers through agentgateway. It can create and revoke access keys and create and delete agents.

## Object classes

| Object class | Source in Kubernetes | One object is | `__UID__` | `__NAME__` |
|---|---|---|---|---|
| `AccessKey` | ConfigMaps with the label `agentgateway.dev/apikey=true` | one entry of such a ConfigMap | `<ConfigMap>/<entry>` | `metadata.name` of the entry |
| `McpServer` | `AgentgatewayBackend` objects | one backend | backend name | backend name |
| `Agent` | kagent `Agent` objects in `kagent` | one agent | agent name | agent name |

| Object class | Attributes |
|---|---|
| `AccessKey` | `keyHash`, `agent`, `owner`, `configMap`, `namespace` |
| `McpServer` | `namespace`, `targetName`, `service`, `port`, `mcpPath`, `protocol`, `created` |
| `Agent` | `type`, `description`, `modelConfig`, `systemMessage`, `mcpServers` (multivalued), `accessKey`, `ready`, `created` |

The cluster stores only the SHA-256 hash of an access key, so the connector never sees a plain key. The identifier of
an `AccessKey` does not contain the hash. A rotated key therefore stays the same object with a new `keyHash`.

An entry of a labelled ConfigMap without `keyHash` is not an access key and is skipped. An entry that is not valid JSON
stops the search with an error that names the ConfigMap and the entry.

`mcpServers` and `accessKey` of an `Agent` are not part of the API response. The search scripts take them from the
tools of the agent: the names of the MCP servers, and the key from the first Secret `access-key-<key>` that a tool
sends in the `Authorization` header. The sample agents use one key for all their tools. An agent without such a
Secret has no `accessKey`.

## Write operations

| Object class | Create | Delete | Update |
|---|---|---|---|
| `AccessKey` | Java, `AccessKeyWrite` | Java, `AccessKeyWrite` | no |
| `Agent` | Java, `KagentAgentCreate` | YAML, `DELETE` of the `Agent` object | no |
| `McpServer` | no | no | no |

Java is used where the YAML endpoints of SCIMREST are not enough. They build the request body only from the
attributes and do not accept a custom body. A Kubernetes object needs `apiVersion`, `kind` and nested objects, and a
ConfigMap entry is changed with a JSON Patch.

**Create an access key.** Create takes `__NAME__` and optionally `agent` and `owner`. Other attributes are read-only.

1. The connector reads the ConfigMap `gateway-access-keys`. An existing entry with the same name ends with
   `AlreadyExistsException`.
2. It generates a key `ak-` plus 48 hex characters, the same format as the setup guide of the test environment.
3. It creates the Secret `access-key-<name>` in `kagent` with `authorization: Bearer <key>` and the label
   `agentgateway.dev/access-key=<name>`. An agent references this Secret with `headersFrom`.
4. It adds the entry `{"keyHash": "sha256:...", "metadata": {...}}` to the ConfigMap with a JSON Patch. A `test` of
   the `resourceVersion` makes the patch fail when another client changed the ConfigMap in the meantime. Then the new
   Secret is deleted again.

midPoint never gets the key. The connector never reads a Secret. The Secret requests always run with development mode
off, because in development mode the REST client records request and response bodies.

**Revoke an access key.** Delete first removes the Secrets with the label of the key, then the entry from the
ConfigMap. A failed delete can therefore be repeated. The proxy rejects the key in less than a second after the entry
is gone. A Secret created by hand has no label and stays, with a key that no longer works.

**Create an agent.** Create takes `__NAME__` and optionally `description`, `modelConfig`, `systemMessage`,
`mcpServers` and `accessKey`. Every MCP server becomes a tool of kind `RemoteMCPServer`. With `accessKey`, every tool
sends the key from the Secret `access-key-<accessKey>`. kagent does not check the model or the system message when the
agent is created. A wrong value shows up later in `ready`.

## Configuration

| Property | Value |
|---|---|
| `baseAddress` | Base address of the Kubernetes API server, for example `https://localhost:16443` |
| `restTokenValue` | Token of the ServiceAccount |
| `trustAllCertificates` | `true` only for a cluster with its own CA, such as minikube |

All other settings are hidden in `configurationOverride.properties`. ConnId uses that file only to hide properties
marked `ignore`. Other values in it are not applied, so the test endpoint is set in `AgentgatewayConfiguration`.
The test operation reads the `AgentgatewayBackend` list, so it checks the address, the token and the read rights
together.

For reading, the ServiceAccount needs `get` and `list` on `configmaps` and `agentgatewaybackends.agentgateway.dev` in
the namespace of agentgateway, and on `agents.kagent.dev` in `kagent`. It needs no access to Secrets.

The write operations need more rights. Without them they end with `PermissionDeniedException` (HTTP 403).

| Namespace | Resources | Verbs | Used by |
|---|---|---|---|
| `agent-demo` | `configmaps`, only `gateway-access-keys` | `patch` | create and revoke of access keys |
| `kagent` | `secrets` | `create`, `deletecollection` | create and revoke of access keys |
| `kagent` | `agents.kagent.dev` | `create`, `delete` | create and delete of agents |

In the test environment these rules are in `deploy/connector-access/rbac-write.yaml` of the repository
`agent-management`. Kubernetes cannot limit `create` of Secrets to a name prefix, or `deletecollection` to a label.
The account can therefore create and delete any Secret in `kagent`. The connector itself deletes only Secrets with
the label `agentgateway.dev/access-key`.

## Building

Requirements: Java 21, Maven 3.9 and access to `nexus.evolveum.com`, or the SCIMREST framework installed in the local
Maven repository.

```sh
mvn clean package
```

The bundle for midPoint is `target/connector-agentgateway-<version>.jar`.

## Testing

```sh
mvn test
```

| Test | Checks |
|---|---|
| `SchemaSmokeTest` | All object classes and their attributes are in the schema. No attribute of `AccessKey` and `Agent` is updatable, computed attributes are not creatable. |
| `MockSmokeTest` | Search and lookup by UID for all object classes against WireMock, keys without owner, the test operation, the bearer token on every request. |
| `WriteMockTest` | Create and revoke of access keys (Secret, hash, JSON Patch, cleanup after a failed patch) and create and delete of agents against WireMock. |
| `LiveSmokeIT` | The same reads against a real cluster, and create and delete of a test key and a test agent, in the `live-tests` profile. |

The WireMock responses in `src/test/resources/fixtures/` were recorded from the local test environment
(repository `agent-management`). The key hashes are replaced by fake values and the managed fields are removed. The
Kubernetes error responses were recorded with server-side dry runs.

### Live tests

The live tests use the Kubernetes API with the token of the ServiceAccount and skip themselves when the variables are
not set. `accessKeyIsCreatedAndRevoked` and `agentIsCreatedAndDeleted` write to the cluster. They use the name
`connector-live-test` and delete their objects at the end, also when they fail. They skip themselves when the
account has no write rights.

| Variable | Value |
|---|---|
| `AGENTGATEWAY_BASE_URL` | Base address of the Kubernetes API, for example `https://localhost:16443` |
| `AGENTGATEWAY_TOKEN_FILE` | File with the token of the ServiceAccount |
| `AGENTGATEWAY_TRUST_ALL_CERTIFICATES` | `true` for a cluster with its own CA, such as minikube |

```sh
AGENTGATEWAY_BASE_URL=https://localhost:16443 \
AGENTGATEWAY_TOKEN_FILE=/path/to/connector-token \
AGENTGATEWAY_TRUST_ALL_CERTIFICATES=true \
  mvn -P live-tests verify
```

On macOS a process started from an IDE cannot reach the address of a minikube VM (Local Network privacy). An SSH
tunnel started in Terminal.app makes the API server available on `localhost`. The certificate of the API server is
valid for `localhost` and `127.0.0.1`.

```sh
ssh -i ~/.minikube/machines/minikube/id_rsa -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null \
  -N -L 16443:127.0.0.1:8443 docker@$(minikube ip)
```

## Limitations

| Limitation | Reason |
|---|---|
| No update, no rename | The connector has no update operation. For `Agent` the framework derives `__NAME__` from `__UID__`, so `__NAME__` stays marked as updatable in the schema, but a rename fails. |
| `McpServer` is read-only | A new MCP server needs a backend, a route and a change of the policy `access-keys`, three objects without a transaction. |
| New keys only in `gateway-access-keys` | Revoke works for every labelled ConfigMap the account may patch. |
| Namespaces fixed | `agent-demo` for agentgateway and `kagent` for agents and key Secrets, the namespaces of the local test environment. They become configuration properties later. |
| Only the first MCP target of a backend | The sample backends have one target each. |

## Connector layout

```
src/main/java/.../agentgateway/
  AgentgatewayConnector.java       adds the Java operations to the AccessKey and Agent handlers
  AccessKeyWrite.java              create and revoke of access keys
  KagentAgentCreate.java           create of a kagent agent
  CreateAttributes.java            reads the attributes of a create request
  WritableHandler.java             object class handler with extra create and delete operations
  Requests.java                    HTTP calls and error mapping of the Java operations
src/main/resources/
  connector.manifest.yaml          registers the schema, search and delete files
  configurationOverride.properties hides unused settings and the test endpoint
  Messages.properties              labels and help texts of the configuration
  objects/AccessKey/
    schema.yaml                    attributes and identifier bindings
    search.all.yaml                lists the labelled ConfigMaps and unrolls their entries
    search.custom.groovy           lookup by UID
  objects/McpServer/
    schema.yaml                    attributes mapped from the backend with JSONPath
    search.all.yaml                lists the backends
    search.id.yaml                 reads one backend by name
  objects/Agent/
    schema.yaml                    attributes of a kagent agent
    search.all.yaml                lists the agents, adds mcpServerNames and accessKeyName
    search.id.yaml                 reads one agent by name, adds the same fields
    delete.yaml                    deletes an agent
```
