# agentgateway Connector

Low-code connector for [agentgateway](https://agentgateway.dev) in Kubernetes mode, built on the SCIMREST framework.
In Kubernetes mode agentgateway is configured only by Kubernetes objects, so the connector works with the Kubernetes
API and the token of a ServiceAccount. It never talks to agentgateway itself. It also reads the agents of kagent,
which call the MCP servers through agentgateway. It can create, change and revoke access keys and create, change and
delete agents.

The connector works with kagent 1.x and its API `api.kagent.dev/v1alpha3`. It was tested with kagent 1.1.1. The API
`kagent.dev/v1alpha2` of kagent 0.x is not supported.

## Object classes

| Object class | Source in Kubernetes | One object is | `__UID__` | `__NAME__` |
|---|---|---|---|---|
| `AccessKey` | ConfigMaps with the label `agentgateway.dev/apikey=true` | one entry of such a ConfigMap | `<ConfigMap>/<entry>` | `metadata.name` of the entry |
| `McpServer` | `AgentgatewayBackend` objects | one backend | backend name | backend name |
| `Agent` | kagent `Agent` objects in `kagent` | one agent | agent name | agent name |
| `EgressPolicy` | kagent `EgressPolicy` objects in `kagent` | one policy, a list of addresses that an agent may reach | policy name | policy name |
| `Harness` | kagent `Harness` objects in `kagent` | one runtime configuration, shared by many agents | harness name | harness name |

| Object class | Attributes |
|---|---|
| `AccessKey` | `keyHash`, `agent`, `owner`, `configMap`, `namespace` |
| `McpServer` | `namespace`, `targetName`, `service`, `port`, `mcpPath`, `protocol`, `created` |
| `Agent` | `harness`, `template`, `description`, `modelConfig`, `systemMessage`, `mcpServers` (multivalued), `accessKey`, `egressPolicies` (multivalued), `shell`, `skills` (multivalued), `allowedDomains` (multivalued), `ready`, `created` |
| `EgressPolicy` | `origins` (multivalued), `created` |
| `Harness` | `type`, `created` |

The cluster stores only the SHA-256 hash of an access key, so the connector never sees a plain key. The identifier of
an `AccessKey` does not contain the hash. A rotated key therefore stays the same object with a new `keyHash`.

An entry of a labelled ConfigMap without `keyHash` is not an access key and is skipped. An entry that is not valid JSON
stops the search with an error that names the ConfigMap and the entry.

Every object is found by `__UID__` or by `__NAME__`. midPoint searches by `__NAME__` when a create ends with
`AlreadyExistsException`, to find the object that is in the way. The Kubernetes API has no request for one entry of a
ConfigMap, so both searches of an `AccessKey` read the whole list. A key made by hand is found only by the name in its
metadata, which can differ from the name of its entry. Keys created by the connector have the same value in both.

Kubernetes returns every list in one response. The SCIMREST framework takes a response with 25 objects for one page of
many and asks again, without an end. The list files therefore set a `pageSize` that no list reaches.

### How an agent gets its access key

An agent in kagent 1.x runs in a sandbox and never holds a key. Three objects work together:

| Object | Content |
|---|---|
| Secret `access-key-<key>` | The key. Only the gateway of the sandbox reads it. |
| EgressPolicy `access-key-<key>` | "Requests to agentgateway get the header `Authorization` from this Secret." |
| Agent | The name of the policy in `spec.egressPolicyRefs`. |

`accessKey` of an `Agent` is therefore the name of its first policy `access-key-<key>` without the prefix. An agent
without such a policy has no `accessKey`.

The gateway only replaces a header, it does not add one. Every `RemoteMCPServer` behind agentgateway needs the header
`Authorization` with the text `kagent-credential-injected`, see `deploy/kagent/agents.yaml` in `agent-management`.
Without this header, the agent sends no key and agentgateway answers with HTTP 401.

### Sandbox of an agent

These attributes of an `Agent` are read-only. They say what the agent can do outside its MCP servers.

| Attribute | Value |
|---|---|
| `harness` | Name of the `Harness` that runs the agent. |
| `template` | Name of the `AgentTemplate`, when the agent takes its definition from one. Then `description`, `modelConfig`, `systemMessage`, `mcpServers` and `skills` have no value, because the template holds them. |
| `shell` | `true` for a harness of the type `kagent`, `codex` or `claude`, because these runtimes have a shell. No value for the type `byo`, because its image is not known. The Helm value `config.runtimeDefaults.builtinTools.disableBash` turns the shell off for all agents of the type `kagent`. The connector does not see this setting. |
| `skills` | Names of the skills from `skills` of the agent. Skills selected through `plugins` are not listed. |
| `egressPolicies` | Names of the `EgressPolicy` objects, with the policy of the access key. |
| `allowedDomains` | Hosts from the policies, without the scheme. A port and a wildcard stay, for example `*.example.com`. The address of agentgateway in the policy of a key is left out. kagent always allows more addresses, and they are not listed: the model, the MCP servers, the Git or S3 source of a skill or plugin, the kagent control plane and the telemetry endpoint. |

`shell` and `allowedDomains` are not stored in the `Agent` object. For each agent the connector reads its harness and
each of its policies, so a list of agents needs more requests.

## Write operations

| Object class | Create | Delete | Update |
|---|---|---|---|
| `AccessKey` | Java, `AccessKeyWrite` | Java, `AccessKeyWrite` | Java, `AccessKeyWrite`: `agent`, `owner` |
| `Agent` | Java, `KagentAgentCreate` | YAML, `DELETE` of the `Agent` object | Java, `KagentAgentUpdate`: `description`, `modelConfig`, `systemMessage`, `mcpServers`, `accessKey` |
| `McpServer` | no | no | no |

Java is used where the YAML endpoints of SCIMREST are not enough. They build the request body only from the
attributes and do not accept a custom body. A Kubernetes object needs `apiVersion`, `kind` and nested objects, and a
ConfigMap entry is changed with a JSON Patch.

**Create an access key.** Create takes `__NAME__` and optionally `agent` and `owner`. Other attributes are read-only.

1. The connector reads the ConfigMap `gateway-access-keys`. An existing entry with the same name ends with
   `AlreadyExistsException`.
2. It generates a key `ak-` plus 48 hex characters, the same format as the setup guide of the test environment.
3. It creates the Secret `access-key-<name>` in `kagent` with `authorization: Bearer <key>` and the label
   `agentgateway.dev/access-key=<name>`.
4. It creates the EgressPolicy `access-key-<name>` with the same label. The policy holds only the name of the Secret.
   An agent references it to use the key.
5. It adds the entry `{"keyHash": "sha256:...", "metadata": {...}}` to the ConfigMap with a JSON Patch. A `test` of
   the `resourceVersion` makes the patch fail when another client changed the ConfigMap in the meantime. Then the new
   policy and the new Secret are deleted again.

midPoint never gets the key. The connector never reads a Secret. The Secret requests always run with development mode
off, because in development mode the REST client records request and response bodies.

**Change an access key.** Update changes only `agent` and `owner` in the metadata of the entry. The connector reads
the ConfigMap, checks the label as for revoke, rebuilds the entry with the same hash and replaces it with a JSON
Patch. A `test` of the `resourceVersion` makes the patch fail when another client changed the ConfigMap in the
meantime. The Secret and the policy stay. The name cannot change, because it is in the UID and in the name of the
Secret. A new key (rotation) is not an update.

**Revoke an access key.** Delete reads the ConfigMap from the UID first and changes it only when it has the label
`agentgateway.dev/apikey=true`. Other ConfigMaps hold no access keys, and their UIDs end with `UnknownUidException`.
Then delete removes the policies and the Secrets with the label of the key, and the entry from the ConfigMap last. A
failed delete can therefore be repeated. The proxy rejects the key in less than a second after the entry is gone. A
Secret and a policy created by hand have no label and stay, with a key that no longer works.

**Create an agent.** Create takes `__NAME__` and optionally `description`, `modelConfig`, `systemMessage`,
`mcpServers` and `accessKey`. The agent uses the harness `kagent-default`, which kagent installs. Every MCP server
becomes a tool of kind `RemoteMCPServer`. With `accessKey`, the agent references the policy `access-key-<accessKey>`.
`accessKey` without `mcpServers` is rejected, because nothing would use the key. kagent does not check the references
when the agent is created. A wrong model or MCP server shows up later in `ready`. A missing
policy does not: the agent stays ready, `accessKey` keeps the name, and the proxy answers its requests with 401.

**Change an agent.** Update reads the agent, changes `spec` and writes the whole object back with `PUT`. The object
carries the `resourceVersion` that was read, so Kubernetes rejects the write with HTTP 409 when another client
changed the agent in the meantime. The kagent controller writes the status of an agent several times after a create
or a change, and each write gives the agent a new `resourceVersion`. The connector therefore reads the agent again
after HTTP 409 and applies the change to the new state, up to 3 times. A JSON Patch is not used, because the tools and
the policies are lists, and a patch would need the index of each item. The lists are changed by these rules:

| Case | Result |
|---|---|
| Tool of another type, for example another agent | Stays as it is |
| MCP server that stays in `mcpServers` | All its tools stay with all fields, for example a list of allowed tool names |
| MCP server removed from `mcpServers` | Its tools are removed |
| MCP server added to `mcpServers` | New tool as on create |
| `accessKey` changed | The policy of the old key is replaced by the policy of the new key, other policies stay |
| `accessKey` without an MCP server | Rejected, as on create |

`description`, `modelConfig`, `systemMessage` and `mcpServers` cannot be changed on an agent that uses an
`AgentTemplate`, because other agents can share the template. Its `accessKey` can be changed.

The name of an agent or a key cannot change. midPoint can still send `__NAME__` with the current value, because the
framework marks the derived `__NAME__` of `Agent` as updatable. Such a delta is ignored, another value is rejected.

## Configuration

| Property | Value |
|---|---|
| `baseAddress` | Base address of the Kubernetes API server, for example `https://localhost:16443` |
| `restTokenValue` | Token of the ServiceAccount |
| `trustAllCertificates` | `false` by default. `true` only for a cluster with its own CA, such as minikube. |

The SCIMREST framework trusts every certificate by default. The connector sends the token of the ServiceAccount, so
it turns the check on in `AgentgatewayConfiguration`, and a resource has to turn it off on purpose.

All other settings are hidden in `configurationOverride.properties`. ConnId uses that file only to hide properties
marked `ignore`. Other values in it are not applied, so the test endpoint is set in `AgentgatewayConfiguration`.
The test operation reads the `AgentgatewayBackend` list, so it checks the address, the token and the right to read
these objects. It does not check the rights to `ConfigMap` objects and to the objects of kagent.

For reading, the ServiceAccount needs `get` and `list` on `configmaps` and `agentgatewaybackends.agentgateway.dev` in
the namespace of agentgateway, and on `agents`, `egresspolicies` and `harnesses` of `api.kagent.dev` in `kagent`. It
needs no access to Secrets.

The write operations need more rights. Without them they end with `PermissionDeniedException` (HTTP 403).

| Namespace | Resources | Verbs | Used by |
|---|---|---|---|
| `agent-demo` | `configmaps`, only `gateway-access-keys` | `patch` | create, change and revoke of access keys |
| `kagent` | `secrets` | `create`, `deletecollection` | create and revoke of access keys |
| `kagent` | `egresspolicies.api.kagent.dev` | `create`, `deletecollection` | create and revoke of access keys |
| `kagent` | `agents.api.kagent.dev` | `create`, `update`, `delete` | create, change and delete of agents |

In the test environment these rules are in `deploy/connector-access/rbac-write.yaml` of the repository
`agent-management`. Kubernetes cannot limit `create` to a name prefix, or `deletecollection` to a label. The account
can therefore create and delete any Secret and any EgressPolicy in `kagent`. The connector itself deletes only
objects with the label `agentgateway.dev/access-key`.

## Building

Requirements: Java 21, Maven 3.9 and access to `nexus.evolveum.com`, or the SCIMREST framework installed in the local
Maven repository. The connector is built against SCIMREST `0.4.0-SNAPSHOT` and ConnId `1.7.2.0`, the ConnId
version of midPoint 4.12.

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
| `ConfigurationTest` | Defaults of the configuration: certificates are checked, the test endpoint is set. |
| `SchemaSmokeTest` | All object classes and their attributes are in the schema. The updatable attributes of `AccessKey` and `Agent` are the ones the Java operations change, computed attributes are not creatable, no attribute of `McpServer`, `EgressPolicy` and `Harness` is writable, except the derived `__NAME__`. |
| `MockSmokeTest` | Search, lookup by UID and search by name for all object classes against WireMock, keys without owner, shell and domains from the harness and the policies, the test operation, the bearer token on every request. |
| `LongListTest` | Lists around and above 25 objects are read with one request, and every object is returned once. |
| `WriteMockTest` | Create, change and revoke of access keys (Secret, policy, hash, JSON Patch, cleanup after a failed create, only labelled ConfigMaps, concurrent change) and create, change and delete of agents (kept tools and policies, shared template, concurrent change, no rename) against WireMock. |
| `LiveSmokeIT` | The same reads against a real cluster, and create, change and delete of a test key and a test agent, in the `live-tests` profile. |

The WireMock responses in `src/test/resources/fixtures/` were recorded from the local test environment
(repository `agent-management`). The key hashes are replaced by fake values and the managed fields are removed. The
Kubernetes error responses were recorded with server-side dry runs.

### Live tests

The live tests use the Kubernetes API with the token of the ServiceAccount and skip themselves when the variables are
not set. `accessKeyIsCreatedChangedAndRevoked` and `agentIsCreatedChangedAndDeleted` write to the cluster. They use
the name `connector-live-test` and delete their objects at the end, also when they fail. They skip themselves when
the account has no write rights.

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
| No rename | The name is the UID of `Agent` and part of the UID of `AccessKey`. For `Agent`, `McpServer`, `EgressPolicy` and `Harness` the framework derives `__NAME__` from `__UID__` and does not copy the flags, so `__NAME__` stays marked as creatable and updatable in the schema, but a rename fails. |
| No key rotation | A new key for an existing entry is not an update. Rotation is done by hand. |
| `McpServer` is read-only | A new MCP server needs a backend, a route and a change of the policy `access-keys`, three objects without a transaction. |
| New keys only in `gateway-access-keys` | Revoke works for every labelled ConfigMap the account may patch. It deletes a Secret and a policy only for keys of `gateway-access-keys`. |
| Namespaces fixed | `agent-demo` for agentgateway and `kagent` for agents and key Secrets, the namespaces of the local test environment. They become configuration properties later. |
| Address of agentgateway fixed | The policy of a new key opens `agentgateway-proxy.agentgateway-system`, the address inside the local cluster. It becomes a configuration property later. |
| New agents only with the harness `kagent-default` | The harness of an agent cannot be changed after create, and the sample environment has one harness. |
| Definition in an `AgentTemplate` is not read | The sample agents have their own definition. The attribute `template` shows which agents are affected. |
| Only the first MCP target of a backend | The sample backends have one target each. |

## Connector layout

```
src/main/java/.../agentgateway/
  AgentgatewayConnector.java       adds the Java operations to the AccessKey and Agent handlers
  AccessKeyWrite.java              create, change and revoke of access keys
  KagentAgentCreate.java           create of a kagent agent
  KagentAgentUpdate.java           change of a kagent agent
  Kagent.java                      names and small objects of the kagent API, shared by the write operations
  CreateAttributes.java            reads the attributes of a create request
  UpdateDeltas.java                applies the attribute deltas of an update to the values that were read
  WritableHandler.java             object class handler with extra create, update and delete operations
  Requests.java                    HTTP calls and error mapping of the Java operations
src/main/resources/
  connector.manifest.yaml          registers the schema, search and delete files
  configurationOverride.properties hides unused settings and the test endpoint
  Messages.properties              labels and help texts of the configuration
  objects/AccessKey/
    schema.yaml                    attributes and identifier bindings
    search.all.yaml                lists the labelled ConfigMaps and unrolls their entries
    search.custom.groovy           lookup by UID and by name
  objects/McpServer/
    schema.yaml                    attributes mapped from the backend with JSONPath
    search.all.yaml                lists the backends
    search.id.yaml                 reads one backend by name
  objects/Agent/
    schema.yaml                    attributes of a kagent agent
    search.all.yaml                lists the agents, adds the names of servers, skills and policies and the key
    search.id.yaml                 reads one agent by name, adds the same fields
    resolvers.yaml                 shell from the harness, allowed domains from the policies
    delete.yaml                    deletes an agent
  objects/EgressPolicy/
    schema.yaml                    attributes of a policy
    search.all.yaml                lists the policies
    search.id.yaml                 reads one policy by name
  objects/Harness/
    schema.yaml                    attributes of a harness
    search.all.yaml                lists the harnesses
    search.id.yaml                 reads one harness by name
```
