[**UDMI**](../../) / [**Docs**](../) / [**Specs**](./) / [UUFI Server Authentication](#)

# UUFI Server Authentication

This document describes how UDMIS and its messaging layer authenticate inbound
UUFI callers on the server side using cached, client-signed `RS256` JWTs. For the
external, client-facing wire contract, see the [UUFI specification](uufi.md).

## Why UDMIS uses client-signed JWTs

Neither GCP Pub/Sub nor a shared MQTT topic tells UDMIS which caller published a
message. On GCP Pub/Sub, `roles/pubsub.publisher` on the shared inbound topic is
a binary check: it allows publishing to the topic, does not forward the caller's
IAM identity to subscribers, and cannot restrict what a caller writes into
`attributes.principal`. On its own, `principal` is self-asserted and cannot be
trusted.

Each UUFI client therefore signs a compact, short-lived `RS256` JWT with its own
asymmetric key, caches it in memory, and attaches it as `authToken` on every
inbound message. UDMIS verifies the JWT locally against cached public keys.

In essence, **UDMIS never mints tokens, never holds signing keys, and stores no
session state**. In GCP production, private keys stay inside Google's managed
IAM service (no exported key files and no shared secret injected into UDMIS
replicas), so any UDMIS replica can verify any inbound request independently.

## High-level flow

```mermaid
sequenceDiagram
    autonumber
    participant C as UUFI Client
    participant K as Signer
    participant S as UDMIS
    participant J as Public JWKS

    Note over C,K: 1. Mint and cache
    C->>K: signJwt (iss, aud, iat, exp)
    K-->>C: signedJwt

    Note over C,J: 2. Authenticated requests
    C->>S: Request + authToken
    S->>J: Fetch JWKS (cache miss)
    J-->>S: Public RSA keys
    Note over S: Verify, strip, authorize
    S-->>C: Reply (no authToken)

    Note over C,K: 3. Refresh (50% TTL + jitter)
    C->>K: signJwt (fresh iat, exp)
    K-->>C: New signedJwt (swap)

    Note over C,S: 4. Expired token recovery
    C->>S: Request (expired)
    S-->>C: 500 system.auth.fail
    Note over C: Refresh and retry
```

*Server-side authentication flow. Public-key fetches occur only on cache expiry
or a rate-limited unknown `kid`, not per request. Broadcasts (no `principal`)
bypass private channels and are not shown.*

Every inbound UUFI message — including `config/udmi` readiness queries, resource
queries, scoped config writes, and scoped deletes — must carry a valid
`authToken` bound to its `principal`. `schema/config_udmi.json` is unchanged,
and `authToken` is never emitted on outbound messages.

## Canonical principal and transport slug

Every UUFI `principal` identifies a backend service or infrastructure component,
never a human end user. At UUFI ingress, `UufiAuthenticator.isCanonicalPrincipal`
enforces a strict lowercase format of 1 to 128 characters:

* **GCP service account email (required on GCP Pub/Sub; supported on MQTT):**
  Lowercase email ending in `.gserviceaccount.com`, matching
  `^[a-z0-9][a-z0-9._-]*@([a-z0-9]|[a-z0-9][a-z0-9-]*[a-z0-9])(\.([a-z0-9]|[a-z0-9][a-z0-9-]*[a-z0-9]))*\.gserviceaccount\.com$`
  (for example, `app@client-proj.iam.gserviceaccount.com`).
* **Lowercase `snake_case` identifier (local or offline MQTT only):** Matches
  `^[a-z][a-z0-9]*(_[a-z0-9]+)*$` (for example, `gummi_prod`,
  `building_orchestrator`, or `site_trigger`).

Uppercase letters, `~`, `/`, `+`, `#`, `%`, whitespace, and control characters
are rejected in both formats.

Because `@` is not valid in all transport identifiers, UDMIS maps `@` to `~` to
form a reversible, collision-free transport slug (for example,
`app~client-proj.iam.gserviceaccount.com`). `UufiAuthenticator.toSlug` and
`UufiAuthenticator.fromSlug` perform this conversion and reject invalid inputs.

The shared `schema/envelope.json` intentionally keeps a broader `principal`
pattern so the internal reflector (`ReflectProcessor`) can continue using its
existing instance identifiers.

## Transport isolation

Because a cached JWT is a bearer token (not bound to a single message body), the
messaging layer must stop clients from reading another client's inbound
`authToken` and from forging system replies. All non-loopback deployments must
run over TLS.

| Aspect | MQTT (Mosquitto) | GCP Pub/Sub |
| :--- | :--- | :--- |
| Allowed principals | GCP service account emails or `snake_case` IDs | GCP service account emails only |
| Inbound requests | `/uufi/p/{slug}/...` (carries `authToken`) | `{prefix}udmi_uufi` (client publish-only; carries `authToken`) |
| Private replies | `/uufi/p/{slug}/...` (no `authToken`) | `{prefix}udmi_uufi_out` via `{prefix}udmi_uufi+{slug}` (never carries tokens) |
| Shared broadcasts | `/uufi/r/#` and `/uufi/c/#` (read-only) | `{prefix}udmi_uufi_out` (same subscription, no `principal` attribute) |
| Subscription filter | Topic prefix ACL per role `uufi_p_{slug}` | `attributes.principal = "<principal>" OR NOT attributes:principal` |
| Client access control | Dynamic security: publish/subscribe only on own `/p/{slug}/#`, subscribe on `/r/#` and `/c/#` | `roles/pubsub.publisher` on inbound topic; `roles/pubsub.subscriber` on own subscription; no IAM on outbound topic |

Two server-side routing rules enforce this separation:

* **MQTT topic binding (`SimpleMqttPipe`):** On ingress, the pipe reads
  `principal` strictly from the `/uufi/p/{slug}/` topic segment and does not
  copy it from the JSON body. This lets `UufiIngressProcessor` reject messages
  sent to shared broadcast topics or carrying a mismatched envelope `principal`.
  On egress, frames with a `principal` go to `/uufi/p/{slug}/...`; frames
  without one go to the shared broadcast topics. The shared `uufi` role in
  `bin/start_mosquitto` grants only `subscribePattern` on `/uufi/r/#` and
  `/uufi/c/#` (never `/uufi/#`). Clients must publish with `retain = false` and
  ignore self-echoes where `source != "udmis"`.
* **Pub/Sub topic split (`udmis/etc/prod_pod.json`):** UDMIS reads from
  `${UDMI_PREFIX}udmi_uufi-udmis` and publishes both replies
  (`flows.uufi.side_id`) and broadcasts (`flows.uufi_stream.send_id`) to
  `${UDMI_PREFIX}udmi_uufi_out`. Splitting inbound and outbound topics keeps
  clients from reading other clients' inbound `authToken` values and from
  publishing spoofed `source: "udmis"` replies. Because `{prefix}udmi_uufi_out`
  never carries tokens, per-principal filtered subscriptions are **not** in the
  inbound authentication path; they provide reply confidentiality and routing.

### GCP IAM ownership

Signing permissions live in the **client** project, not in the UDMI project:

| Project | Required configuration |
| :--- | :--- |
| Client project | Enable `iamcredentials.googleapis.com`. Grant `iam.serviceAccounts.signJwt` (prefer a custom role with only `signJwt`, or `roles/iam.serviceAccountTokenCreator`) on the client service account resource itself to that service account (or its impersonator). Bind on the single service account, never at the project level. |
| UDMI project | No `signJwt` or `TokenCreator` permissions. Grant only `roles/pubsub.publisher` on `{prefix}udmi_uufi` and `roles/pubsub.subscriber` on `{prefix}udmi_uufi+{slug}`. |
| UDMIS to client project | No cross-project IAM required. Google serves each service account's public `JWKS` publicly over HTTPS. |

### Pub/Sub IAM access restrictions

These restrictions apply only to `{prefix}udmi_uufi` and
`{prefix}udmi_uufi_out`; other Pub/Sub topics in the project are unaffected.
Because subscription filters are immutable after creation, per-subscription IAM
(managed via Terraform) maintains isolation as long as four rules hold:

* **Resource-level bindings only:** Because Cloud IAM is additive, only UDMIS
  administrators (already inside UDMIS's trust boundary) should hold project- or
  folder-level `roles/pubsub.subscriber`, `roles/pubsub.editor`,
  `roles/pubsub.admin`, `roles/editor`, or `roles/owner`. Client service
  accounts and non-admin human users must receive resource-level bindings only
  (or be excluded with IAM Deny policies on the UUFI topics and subscriptions),
  because inherited subscriber access exposes inbound `authToken` values on
  `{prefix}udmi_uufi-udmis` and lets callers read or consume another principal's
  replies.
* **No `attachSubscription` on either topic:** Clients (including cross-project
  clients) must not hold `pubsub.topics.attachSubscription` on
  `{prefix}udmi_uufi` or `{prefix}udmi_uufi_out`, which would allow attaching
  an unfiltered subscription. Grant cross-project clients
  `roles/pubsub.subscriber` only on a filtered subscription provisioned by
  UDMIS-side Terraform.
* **Publish-only inbound topic:** Inbound requests carry live `authToken`
  values, so clients must hold only `roles/pubsub.publisher` on
  `{prefix}udmi_uufi` with no read or attach access to `{prefix}udmi_uufi` or
  `{prefix}udmi_uufi-udmis`.
* **No unfiltered catch-all sinks on inbound:** Any unfiltered monitoring,
  debug, or data lake subscription on `{prefix}udmi_uufi` observes live bearer
  tokens and must be excluded or restricted to the same trust level as UDMIS. On
  `{prefix}udmi_uufi_out`, broadcast-only consumers must filter on
  `NOT attributes:principal` (or consume from a separate broadcast-only topic)
  to avoid reading private unicast replies.

## Token format and signing

Every inbound `authToken` is a standard three-segment compact `JWS` (RFC 7515 /
RFC 7519), encoded as ASCII and at most 1,024 bytes (matching `maxLength: 1024`
in `schema/envelope.json` and GCP Pub/Sub's 1,024-byte attribute value limit).

| Part | Field | Requirement |
| :--- | :--- | :--- |
| Header | `alg` | Must be `"RS256"` (RSA-2048 with SHA-256). Any other algorithm (including `none`) is rejected. |
| Header | `typ` | `"JWT"` (set automatically by `signJwt`). |
| Header | `kid` | Required key identifier matching an active key for the principal. |
| Payload | `iss` | Required canonical `principal`; must equal `envelope.principal`. |
| Payload | `aud` | Required deployment-scoped audience: `uufi://{project}/{prefix}{topic}` (Pub/Sub) or `uufi://{deployment}` (MQTT). |
| Payload | `iat` | Required integer Unix epoch seconds when issued. |
| Payload | `exp` | Required integer Unix epoch seconds when expiring (`0 < exp - iat <= max_ttl`). |

Clients should omit `sub` (since `iss` carries the canonical `principal`) and
extra custom claims. With RSA-2048 (342-character signature), a ~103-character
header, and minimal claims (~200–267 characters for up to an 85-byte service
account email and 60-byte `aud`), a token is roughly 650–715 bytes — well under
the 1,024-byte Pub/Sub attribute limit.

* **GCP service accounts:** Clients sign the claims payload using the standard
  GCP IAM Service Account Credentials API (`signJwt`) with the service account's
  Google-managed key (no exported key files).
* **Local or offline MQTT (`snake_case` principals):** Clients sign the exact
  same JWT format and claims in-process using their own RSA-2048 private key.
  UDMIS verifies against admin-provisioned public keys stored in UDMIS.

### Token lifetime, overlap, and renewal

* **Configurable lifetime (< 1 hour):** Clients configure a token lifetime in
  minutes, strictly under 1 hour (recommended default: 5 minutes / 300 seconds).
* **Server-enforced `max_ttl`:** Because `signJwt` permits `exp` up to 12 hours
  and the client sets `iat` and `exp`, UDMIS enforces a configurable `max_ttl`
  strictly under 3,600 seconds (recommended default: 15 minutes / 900 seconds).
  Tokens with `exp <= iat` or `exp - iat > max_ttl` are rejected as `INVALID`.
* **Clock skew:** UDMIS allows ±30 seconds of skew on `iat` and `exp` (so a
  5-minute token has an effective maximum lifetime of ~5 minutes 30 seconds).
* **Proactive refresh and overlap:** Multiple unexpired JWTs for the same
  `principal` are valid simultaneously. Active clients compute refresh timing
  from `iat` and `exp`, refresh at **50% of the lifetime plus small random
  jitter** (~2.5 minutes for a 5-minute token, avoiding thundering herds after
  restarts), and swap the cached token atomically in memory. Idle clients may
  refresh lazily before publishing once past 50% of the lifetime.
* **Operational trade-offs:** At a 5-minute lifetime and 50% refresh, each
  active client makes ~24 `signJwt` calls per hour (100 principals is ~0.67
  requests per second). An `iamcredentials.googleapis.com` outage longer than
  the remaining lifetime blocks refreshes until recovery, and a UDMIS outage or
  Pub/Sub backlog longer than the lifetime causes queued requests to fail with
  `system.auth.fail` (clients must refresh with backoff and jitter rather than
  treating expiry as fatal).

## Public-key resolution and caching

UDMIS resolves public keys from one of two sources based on the principal format,
and never falls back between them:

* **GCP service account:**
  `https://www.googleapis.com/service_accounts/v1/metadata/jwk/{principal}`,
  fetched over HTTPS. UDMIS must build this URL strictly from the validated,
  allowed `principal` and never from a URL inside the JWT. Registration records
  only the service account email, never a static public-key snapshot, because
  Google rotates system-managed keys automatically.
* **Local or offline MQTT `snake_case` principal:** Admin-provisioned public
  keys stored in UDMIS (no outbound network call), registered or updated by a
  trusted administrator over an authenticated path outside normal client UUFI
  (for example, `bin/uufi_principal`, Terraform/`ConfigMap`, or a shared store
  such as etcd). The backing store is a deployment detail and must be shared
  across replicas in multi-pod deployments. UDMIS accepts public keys only
  (RSA ≥ 2048-bit, rejecting private keys) and should audit-log key additions
  and removals.

Three caching rules prevent abuse and support zero-downtime rotation:

* **Allowed-principal check before fetch:** UDMIS checks that `principal` is in
  its configured allowed-principals set *before* issuing any outbound `JWKS`
  request, so spoofed `principal` values cannot trigger unbounded HTTP fetches.
* **Bounded caching:** Each replica caches each principal's public keys in
  memory, honoring HTTP `Cache-Control` `max-age` (with a bounded default and
  cap) for Google `JWKS`, and using a bounded cache lifetime for
  admin-provisioned keys so revocations propagate promptly across replicas.
* **Multi-`kid` and unknown-`kid` refresh:** Both sources keep multiple active
  keys keyed by `kid` per principal so overlapping rotations succeed with zero
  downtime (for admin-provisioned keys: add the new key, switch the client,
  remove the old key). On an unknown `kid`, UDMIS triggers at most one refresh
  per principal per cool-down interval (for example, 60 seconds) and rejects the
  token as `INVALID` if the `kid` is still absent.

## Ingress enforcement

Authentication is always on across both transports, including local development,
with no unauthenticated bypass mode. `UufiIngressProcessor` evaluates every
inbound message before schema validation, authorization, dispatch, or sending
error replies for malformed bundles or Pub/Sub JSON parse failures:

1. **Drop client control replies:** Silently drop `plane: "control"` frames
   carrying `result` or `status` without `action` to prevent loops.
2. **Check principal format:** Reject missing or non-canonical `principal`
   values (and reject `snake_case` on GCP Pub/Sub).
3. **Check MQTT topic match:** On MQTT, require a `/uufi/p/{slug}/` segment and
   verify that its decoded principal equals the envelope `principal`.
4. **Check allowed-principals set:** Reject principals not in the deployment's
   allowed set before any `JWKS` lookup.
5. **Verify `authToken`:** Call `UufiAuthenticator.verify(token, principal)` to
   check size (≤ 1,024 ASCII bytes), compact three-segment `JWS` syntax,
   `alg == "RS256"`, non-empty `kid`, RSA-SHA256 signature,
   `iss == envelope.principal`, `aud` match, integer `iat` and `exp`,
   `iat <= now + 30s`, `0 < exp - iat <= max_ttl`, and `now <= exp + 30s`.
6. **Strip `authToken`:** Clear `authToken` from the inbound envelope
   immediately.
7. **Authorize and dispatch:** Pass the verified `principal` to
   `UufiAuthorizer`, then validate payload schema and dispatch.

Verification produces one of three outcomes:

| Outcome | When it occurs | Server action |
| :--- | :--- | :--- |
| `VALID` | Signature, claims, lifetime bounds, and timestamps all pass | Strip `authToken`; continue to validation, `UufiAuthorizer`, and dispatch |
| `EXPIRED` | Valid signature and all claims/bounds pass, except `now > exp + 30s` | Log at `INFO`; reply with `control.result: "error"`, category `system.auth.fail`, level 500 |
| `INVALID` | Missing, oversized, malformed, disallowed `alg`, unknown `kid`, bad signature, disallowed/invalid `principal`, MQTT `{slug}` mismatch, wrong `iss`/`aud`, future `iat`, or `exp - iat` outside `(0, max_ttl]` | Log reason at `WARN`; silently drop with no reply |

Invalid tokens are **silently dropped** so unauthenticated callers cannot use
UDMIS to reflect error traffic onto another principal's channel or probe token
validity. Expired tokens receive an error reply because the valid signature
proves the caller held a legitimate token for that principal. (Once Google
retires a rotated signing key, a very old expired token fails key lookup and is
dropped as `INVALID`.)

### Audit logging and attribution

UDMIS should emit a structured audit log entry for every UUFI mutation (write or
delete) and every authentication or authorization rejection, including
`principal`, `source`, `transactionId`, target coordinates (`deviceRegistryId`,
`deviceId`, `subType`, `subFolder`, and `subSetKey` when present), action,
outcome, and `updateFrom` (when applicable). Raw `authToken` values must never
appear in audit entries.

* **Service principal vs. end user:** Verified requests attribute actions only to
  the authenticated service `principal`. End-user attribution belongs in the
  calling client application and is correlated via `transactionId`.
* **Dropped Pub/Sub messages:** Because Pub/Sub does not attach the publisher's
  IAM identity on the shared `{prefix}udmi_uufi` topic, dropped-message logs
  record only the **claimed** `principal` and failure reason. Identifying the
  actual publisher requires enabling GCP Pub/Sub Data Access audit logs
  (`DATA_WRITE`, disabled by default) and correlating `Publish` RPC caller,
  timestamp, and message ID. On MQTT, `/uufi/p/{slug}/#` ACLs and broker logs
  identify the publishing broker username `{slug}`.

## Secret handling

* **Envelope stripping:** UDMIS clears `authToken` from the inbound envelope on
  receipt and removes it in `publishUufiFrame`. Tokens are never forwarded
  internally or echoed in outbound frames.
* **Log redaction:** `SimpleMqttPipe` logs only the byte length of inbound UUFI
  payloads at trace level, and `VerificationOutcome` reasons never contain the
  raw token. Clients must likewise keep cached JWTs strictly in process memory
  and redact `authToken` from logs, traces, and crash dumps.

## Revocation and blast radius

There is no per-token revocation list. Operators revoke access through three
controls:

* **Remove from the allowed-principals set:** Stops UDMIS from accepting any JWT
  for that `principal` (including unexpired tokens) once the updated config
  takes effect.
* **Revoke transport access:** Removing `roles/pubsub.publisher` on
  `{prefix}udmi_uufi` and `roles/pubsub.subscriber` on `{prefix}udmi_uufi+{slug}`
  (or removing the MQTT client and ACL) immediately stops that identity from
  publishing or reading replies.
* **Disable signing:** Revoking `iam.serviceAccounts.signJwt` or disabling the
  service account in the client project stops new JWTs from being minted. On
  GCP, individual Google-managed key versions cannot be disabled on demand; for
  `snake_case` principals, remove the principal's public key from UDMIS.

On Pub/Sub, a leaked token is unusable without `roles/pubsub.publisher` on
`{prefix}udmi_uufi`. Even if leaked to a *different* authorized publisher, it
permits only blind writes and deletes until `exp + 30s` (bounded to minutes by
`max_ttl`), without reply access or the ability to mint new tokens. On MQTT,
`/uufi/p/{slug}/#` ACLs and the `{slug}` match block other principals unless
they also hold the victim's broker credentials or mTLS certificate.

## Principal provisioning and verification

Operators manage UDMI-side principal resources with Terraform or
`bin/uufi_principal` against either `//mqtt/<host>[:<port>][/<prefix>]` or
`//pubsub/<project_id>[/<namespace>]`:

* **Lifecycle commands:** `create`, `get`, `list`, `update`, and `delete` manage
  the Mosquitto client, `uufi_p_{slug}` role, ACLs, and admin-provisioned public
  keys in UDMIS (MQTT), or the filtered subscription and IAM bindings (Pub/Sub).
  Client-project `signJwt` bindings are managed in the client project.
* **Live check:** `verify` confirms direct ACL or IAM isolation and the
  subscription filter, sends an authenticated request with a freshly signed JWT
  and checks that `authToken` is stripped from the reply, and confirms that
  missing, forged, wrong-audience, and mismatched-principal probes are silently
  dropped. Inherited project-level IAM and unrelated subscriptions attached to
  the topics must be audited via Terraform or IAM policy.

## Scope and limits

* **Authentication only:** This mechanism proves who is calling, not what they
  may do. Operation policy stays behind `UufiAuthorizer`, whose default allows
  `config` writes, `config` deletes, and queries, while denying inbound writes
  to `events/*`, `model/*`, and `state/*`.
* **Service accounts only on GCP:** Human user accounts cannot call `signJwt`
  directly without impersonating a service account.
* **Single-pod Pub/Sub client scope:** While UDMIS operates as a stateless,
  multi-pod server, the Pub/Sub request/reply channel targets single-consumer
  (single-pod) service-account clients because `{prefix}udmi_uufi+{slug}` is a
  competing-consumer subscription. Distributed, multi-pod clients and
  user-based authentication are deferred to a future HTTP or gRPC interface.
* **Outbound HTTPS on GCP:** UDMIS replicas must reach `www.googleapis.com` (or
  use Private Google Access) to fetch and refresh service account `JWKS` data.
* **Existing Pub/Sub topics:** `bin/uufi_principal` requires `udmi_uufi` and
  `udmi_uufi_out` to exist already. It does not create or delete the shared
  topics.
* **Key size and post-quantum cryptography:** `signJwt` uses Google-managed
  RSA-2048 keys, which are not post-quantum safe (NIST IR 8547 targets
  deprecating RSA-2048 after 2030 and disallowing it after 2035). Short-lived
  authentication signatures are not vulnerable to "harvest now, decrypt later"
  attacks, because tokens expire in minutes and are stripped on ingress rather
  than archived for long-term non-repudiation. However, if Google moves service
  account keys to RSA-4096 (683-character signature), the 1,024-byte attribute
  budget shrinks to ~175 raw JSON bytes; and post-quantum signatures such as
  `ML-DSA-44` (2,420 raw bytes) or `ML-DSA-65` (3,309 raw bytes) will not fit in
  a single 1,024-byte Pub/Sub attribute, requiring a future move to the message
  body, attribute sharding, or an HTTP/gRPC transport.
