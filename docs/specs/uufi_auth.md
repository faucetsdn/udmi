[**UDMI**](../../) / [**Docs**](../) / [**Specs**](./) / [UUFI Authentication](#)

# UUFI Authentication

This document is the external authentication and onboarding guide for clients
connecting to the Unified UDMI Functional Interface (UUFI) over GCP Pub/Sub or
MQTT/MQTTS. For connection URIs, message framing, and channel semantics, see the
[UUFI specification](uufi.md). For UDMI operator configuration and provisioning,
see [UUFI Server](uufi_server.md).

## How UUFI authentication works

Neither GCP Pub/Sub nor a shared MQTT topic tells UDMI which caller published a
message. On GCP Pub/Sub, `roles/pubsub.publisher` on the shared inbound topic
only checks whether a caller may publish at all; it does not forward the
caller's IAM identity to subscribers and cannot constrain `attributes.principal`.
Without cryptographic proof, `principal` is self-asserted and cannot be trusted.

Every UUFI client therefore signs a short-lived `RS256` JWT using its own
asymmetric key, caches the JWT in memory, and attaches it as `authToken` on
every inbound message. UDMI verifies the signature and claims locally against
cached public keys.

In essence, **clients sign their own short-lived tokens, and UDMI never mints
tokens, never holds client private keys, and stores no session state**.

```mermaid
sequenceDiagram
    autonumber
    participant C as UUFI Client
    participant K as Client Signer
    participant S as UDMI System
    participant J as Public JWKS

    Note over C,K: 1. Sign and cache JWT
    C->>K: Sign claims (iss, aud, iat, exp)
    K-->>C: Compact RS256 JWT

    Note over C,J: 2. Send authenticated requests
    C->>S: Request + authToken
    S->>J: Fetch public keys (cache miss)
    J-->>S: Public RSA keys
    Note over S: Verify, strip, authorize
    S-->>C: Reply (no authToken)

    Note over C,K: 3. Proactive refresh (50% TTL + jitter)
    C->>K: Sign fresh JWT
    K-->>C: New JWT (atomic swap)

    Note over C,S: 4. Expired token recovery
    C->>S: Request (expired authToken)
    S-->>C: 500 system.auth.fail
    Note over C: Mint fresh JWT and retry
```

*End-to-end UUFI request-reply authentication flow. UDMI fetches public keys
only on cache expiry or a rate-limited unknown `kid`, never on every request.
Unsolicited system broadcasts (which still travel on the channel, sent without a
`principal` or `authToken` field) are not shown here.*

Authentication is always on across both transports, including local
development. Every inbound message — including the `config/udmi` readiness
query, resource queries, scoped config writes, and scoped deletes — must carry a
valid `authToken` bound to its `principal`. Outbound replies and broadcasts
never contain `authToken`.

## Principal identity and transport slug

Every UUFI `principal` identifies a backend service or infrastructure component,
never a human end user. UDMI enforces a lowercase format of 1 to 128 characters
at UUFI ingress:

* **GCP service account email:** A lowercase email address ending in
  `.gserviceaccount.com` (for example, `app@client-proj.iam.gserviceaccount.com`
  or `telemetry-sync@prod-iot.iam.gserviceaccount.com`). Required on GCP Pub/Sub
  and supported on MQTT.
* **Lowercase `snake_case` identifier:** Lowercase letters, digits, and single
  underscores starting with a letter (for example, `gummi_prod`,
  `building_orchestrator`, or `site_trigger`). Supported on local or offline
  MQTT.

Uppercase letters, `~`, `/`, `+`, `#`, `%`, whitespace, and control characters
are rejected.

Because `@` is not valid in every transport identifier, UDMI replaces `@` with
`~` to form a reversible transport slug (`{slug}`).

| Context | Format | Example |
| :--- | :--- | :--- |
| `envelope.principal` and JWT `iss` | `<principal>` | `app@client-proj.iam.gserviceaccount.com` |
| Pub/Sub subscription filter | `attributes.principal = "<principal>"` | `attributes.principal = "app@client-proj.iam.gserviceaccount.com"` |
| Pub/Sub subscription name | `{prefix}{topic}+{slug}` | `udmi_uufi+app~client-proj.iam.gserviceaccount.com` |
| MQTT broker username | `{slug}` | `app~client-proj.iam.gserviceaccount.com` |
| MQTT private topic prefix | `[/{prefix}]/uufi/p/{slug}/...` | `/uufi/p/app~client-proj.iam.gserviceaccount.com/...` |

For a `snake_case` identifier such as `building_orchestrator`, `{slug}` has no
`@` to replace, so the MQTT username is `building_orchestrator` and the private
topic prefix is `/uufi/p/building_orchestrator/...`.

The shared `schema/envelope.json` permits a broader `principal` syntax for
internal reflector envelopes, but UUFI ingress always enforces the formats
above.

## Client onboarding

Onboarding differs by whether the client authenticates with a GCP service
account (using Google-managed keys) or supplies its own RSA public key.

| Step | GCP service account client | Client supplying a public key |
| :--- | :--- | :--- |
| **What you supply to the UDMI operator** | Your service account email only (never export a private key JSON file or static public key) | Your `principal` **and** your RSA public key (`PEM`, ≥ 2048-bit) |
| **Where the private key lives** | Inside Google-managed Cloud IAM (never leaves Google) | Exclusively on the client (never sent to UDMI) |
| **How UDMI obtains your public key** | Automatically over HTTPS from Google's public `JWKS` endpoint | Registered out of band by the UDMI operator into UDMI's public key store |
| **What the UDMI operator returns to you** | Transport connection details (inbound Pub/Sub topic and reply subscription `{prefix}udmi_uufi+{slug}`, or MQTT broker host, port, TLS/credentials, and topic prefix), canonical `aud`, and `max_ttl` | Same transport connection details, canonical `aud`, and `max_ttl`, plus the registered `kid` for your supplied public key |

### Onboarding a GCP service account client

Signing permissions belong in the **client's** GCP project, never in the UDMI
project.

1. **Enable the IAM Credentials API** (`iamcredentials.googleapis.com`) in the
   client project.
2. **Grant `iam.serviceAccounts.signJwt` on the client service account resource
   itself** to that service account (or to the workload/caller impersonating it).
   Prefer a custom role containing only `iam.serviceAccounts.signJwt` when
   policy allows; `roles/iam.serviceAccountTokenCreator` also grants `signJwt`
   but is broader. Never bind this role at the project level.
3. **Give only the service account email** to the UDMI operator. The UDMI
   operator grants your service account publish access on `{prefix}udmi_uufi`
   and pull access on `{prefix}udmi_uufi+{slug}`, and adds your email to the
   deployment's allowed principals list. No cross-project IAM from UDMI back to
   the client project is needed because Google serves each service account's
   public `JWKS` over HTTPS.

### Onboarding with a supplied public key

Clients that do not sign through Google IAM generate and hold their own RSA key
pair and register the public key with the UDMI operator (currently supported for
`snake_case` principals over MQTT/MQTTS).

1. **Generate an RSA-2048 (or larger) key pair on the client.** RSA-2048 is
   recommended because larger keys reduce headroom under the 1,024-byte
   `authToken` limit:

   ```bash
   openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out my_service.key
   openssl pkey -in my_service.key -pubout -out my_service.pub
   ```

   Clients using this repository can alternatively run
   `python3 -m udmi.common.uufi_auth keygen <key_dir> my_service`, which writes
   `my_service.key` and `my_service.pub` and prints the public `JWK` JSON
   (including its `kid`).

2. **Supply only the public key `PEM` to the UDMI operator.** Deliver
   `my_service.pub` (`-----BEGIN PUBLIC KEY-----`, `SubjectPublicKeyInfo`
   format, RSA ≥ 2048 bits) along with your `principal` over an authenticated
   out-of-band channel. Never transmit `my_service.key`; UDMI rejects private
   key `PEM` files and any `JWK` containing private key fields (`d`, `p`, `q`, `dp`,
   `dq`, `qi`, `oth`).

3. **Match the `kid` header to the registered public key.** UDMI assigns `kid`
   as the first **40 lowercase hex characters** of the SHA-256 hash of the
   canonical RFC 7638 RSA `JWK` JSON (sorted keys, compact ASCII, no spaces):

   ```text
   {"e":"<base64url(e)>","kty":"RSA","n":"<base64url(n)>"}
   ```

   Here `n` (modulus) and `e` (public exponent) are unsigned big-endian byte
   strings encoded with base64url (without `=` padding). You can compute this
   `kid` directly, print it with
   `python3 -m udmi.common.uufi_auth pem-to-jwk my_service.pub`, or confirm the
   registered value from the operator. Your JWT header `kid` must match an
   active `kid` registered for your principal.

4. **Receive transport credentials and audience from the operator.** The
   operator creates your isolated client credentials, scoped ACLs, and public
   key entry, and returns your connection details, canonical `aud`, registered
   `kid`, and `max_ttl`.

### Rotating keys without downtime (supplied public keys)

UDMI stores multiple active public keys per principal keyed by `kid`, so clients
using supplied public keys can rotate keys with zero downtime:

1. Generate a new RSA-2048 key pair (`new.key`, `new.pub`) on the client and
   send `new.pub` to the UDMI operator.
2. Wait for the operator to register `new.pub` alongside the existing key. UDMI
   immediately accepts tokens signed by either active `kid`.
3. Switch the client to sign new JWTs with `new.key` and its new `kid`.
4. After all tokens signed with the old key expire (at least `ttl + 30s`), ask
   the operator to remove the old `kid`.

For GCP service accounts, Google rotates managed signing keys automatically and
UDMI refreshes Google's public `JWKS` on demand.

## Transport connection and wire framing

Because a cached JWT is a bearer token (not bound to one message body), the
transport layer prevents clients from reading another client's inbound
`authToken` or forging system replies. All non-loopback connections must run
over TLS with strict server certificate verification.

| Aspect | GCP Pub/Sub (`pubsub://`) | MQTT / MQTTS (`mqtt://`, `mqtts://`) |
| :--- | :--- | :--- |
| **Connection URI** | `pubsub://[user@]project[/topic]` (`:port` prohibited) | `mqtts://[user[:password]@]host[:port][/prefix]` (or `mqtt://` on loopback) |
| **Allowed principals** | GCP service account emails only | GCP service account emails or `snake_case` IDs |
| **Inbound requests** | Publish to `{prefix}udmi_uufi` (publish-only) | Publish to `[/{prefix}]/uufi/p/{slug}/...` (`retain = false`) |
| **Private replies** | Pull from provisioned subscription `{prefix}udmi_uufi+{slug}` | Subscribe to `[/{prefix}]/uufi/p/{slug}/#` |
| **Shared broadcasts** | Delivered on the same subscription (`principal` absent) | Subscribe to `[/{prefix}]/uufi/r/#` and `[/{prefix}]/uufi/c/#` (read-only) |
| **Where `authToken` goes** | `PubsubMessage.attributes["authToken"]` (body in `data`) | Root JSON wrapper `"authToken"` (body under `"content"`) |
| **Broker/IAM isolation** | Publish-only on `{prefix}udmi_uufi`; pull-only on `{prefix}udmi_uufi+{slug}` | Per-principal role granting publish/subscribe only on own `/p/{slug}/#` and subscribe on `/r/#` and `/c/#` |

Follow four transport rules in your client:

* **Pub/Sub single consumer:** Your operator provisions
  `{prefix}udmi_uufi+{slug}` filtered to your `principal` and shared broadcasts
  (`attributes.principal = "<principal>" OR NOT attributes:principal`). Because
  it is a competing-consumer subscription, run a single consumer pod per Pub/Sub
  principal so replies return to the process awaiting that `transactionId`.
* **MQTT non-retained publishes:** Always publish inbound MQTT messages with
  `retain = false` so the broker never caches a live `authToken`.
* **MQTT self-echo filtering:** Because `[/{prefix}]/uufi/p/{slug}/#` is
  bidirectional, the broker echoes your own inbound publishes back to your
  subscriber. Ignore every frame where `source != "udmis"`.
* **MQTT topic and principal match:** On MQTT, UDMI derives the transport
  principal from the `/uufi/p/{slug}/` topic path and rejects messages published
  to shared broadcast topics or whose `envelope.principal` does not match
  `{slug}`. Never subscribe to a blanket `[/{prefix}]/uufi/#` wildcard.

## Building and signing `authToken`

Every inbound `authToken` is a standard three-segment compact `JWS` (RFC 7515 /
RFC 7519) encoded as printable ASCII and at most **1,024 bytes** (matching
`maxLength: 1024` in `schema/envelope.json` and GCP Pub/Sub's 1,024-byte
attribute value cap).

### JWT header and claims

| Part | Field | Requirement |
| :--- | :--- | :--- |
| Header | `alg` | Must be `"RS256"` (RSA with SHA-256). Any other algorithm (including `none`) is rejected. |
| Header | `typ` | `"JWT"` (set automatically by `signJwt`; if present, must equal `"JWT"`). |
| Header | `kid` | Required 40-character lowercase hex key identifier matching an active public key for the principal (for example, `"2a25291b8e0834599e61b2132453a604fd62d8fd"`). Set automatically by `signJwt` for GCP service accounts; equals the registered SHA-256 RFC 7638 thumbprint for supplied keys. |
| Payload | `iss` | Required canonical `principal`; must equal `envelope.principal`. |
| Payload | `aud` | Required deployment-scoped audience string (see below). |
| Payload | `iat` | Required integer Unix epoch seconds when issued (`iat <= now + 30s`). |
| Payload | `exp` | Required integer Unix epoch seconds when expiring (`0 < exp - iat <= max_ttl`). |

Example decoded header and payload for a 5-minute token:

```json
// Header
{"alg": "RS256", "typ": "JWT", "kid": "2a25291b8e0834599e61b2132453a604fd62d8fd"}

// Payload
{
  "iss": "my_service",
  "aud": "uufi://bridgehead",
  "iat": 1798037000,
  "exp": 1798037300
}
```

Omit `sub` (since `iss` carries the canonical `principal`) and extra custom
claims. With RSA-2048 (342-character signature), a ~103-character header, and
minimal claims (~200–267 characters for up to an 85-byte service account email
and 60-byte `aud`), a token is ~650–715 bytes — leaving 300+ bytes of headroom
under the 1,024-byte ceiling.

### Canonical audience (`aud`)

Each deployment enforces one exact `aud` string so a token signed for one
environment cannot be replayed against another:

* **GCP Pub/Sub:** `uufi://{udmis_project}/{prefix}{topic}`, where
  `{udmis_project}` is the **UDMIS deployment's** GCP project hosting the
  inbound topic, not the client's project (for example,
  `uufi://udmis-prod-proj/udmi_uufi` or
  `uufi://udmis-prod-proj/dev~udmi_uufi`).
* **MQTT:** `uufi://{deployment}` (for example, `uufi://local` for local
  development or `uufi://bridgehead`).

### Signing methods

* **GCP service accounts (`signJwt`):** Call the IAM Credentials REST endpoint
  directly:

  ```text
  POST https://iamcredentials.googleapis.com/v1/projects/-/serviceAccounts/{principal}:signJwt
  Body: {"payload": "{\"iss\":\"...\",\"aud\":\"...\",\"iat\":...,\"exp\":...}"}
  ```

  Call `:signJwt` directly rather than helpers that invoke `:signBlob` (such as
  `google.auth.iam.Signer`) so your service account only needs
  `iam.serviceAccounts.signJwt`. The response returns `{"signedJwt": "..."}`
  with `alg: "RS256"`, `typ: "JWT"`, and Google's active `kid` populated.
* **Supplied public keys (local RSA signing):** Encode the header and payload as
  base64url (without `=` padding), sign `<header_b64>.<payload_b64>` using RSA
  `PKCS#1 v1.5` with SHA-256, and append `.<signature_b64>`. Python clients in
  this repository can reuse `CachedUufiJwtProvider` from `udmi.common.uufi_auth`
  (configured with `UUFI_AUTH_AUDIENCE`, `UUFI_SIGNING_KEY`, and
  `UUFI_AUTH_TTL_SEC`), or mint a single token via
  `python3 -m udmi.common.uufi_auth sign --principal <p> --audience <aud> --signing-key <priv.pem> --ttl 300`.

### Lifetime, caching, and proactive refresh

* **Client lifetime (< 1 hour):** Configure a token lifetime strictly under 3,600
  seconds (recommended default: **300 seconds / 5 minutes**).
* **Server-enforced `max_ttl`:** Because `signJwt` permits lifetimes up to 12
  hours and the client sets `iat` and `exp`, UDMI enforces a configurable
  `max_ttl` strictly under 3,600 seconds (default: **900 seconds / 15 minutes**).
  Tokens with `exp <= iat` or `exp - iat > max_ttl` are rejected as `INVALID`.
* **Clock skew:** Keep client and server clocks within **±30 seconds** (UDMI
  accepts `iat <= now + 30s` and `now <= exp + 30s`).
* **Refresh at 50% lifetime + jitter:** Compute refresh timing from the cached
  token's `iat` and `exp` rather than a fixed timer. Active clients should
  refresh at **50% of the lifetime plus 0–5% random jitter** (~2.5 minutes for a
  5-minute token, avoiding synchronized bursts after restarts) and swap the
  cached token atomically in memory. Idle clients may refresh lazily before
  publishing once past 50% of the lifetime.
* **Concurrent overlap:** Multiple unexpired JWTs for the same `principal` are
  valid simultaneously, so in-flight requests continue smoothly across refreshes.
* **Operational trade-offs:** At a 5-minute lifetime and 50% refresh, each active
  client makes ~24 `signJwt` calls per hour (100 principals is ~0.67 requests
  per second). An `iamcredentials.googleapis.com` outage longer than the
  remaining lifetime blocks refreshes until recovery, and a UDMI outage or
  Pub/Sub backlog longer than the lifetime causes queued requests to fail with
  `system.auth.fail`.

## Verification outcomes and client error handling

UDMI checks authentication on every inbound UUFI message before schema
validation, authorization, or dispatch, and strips `authToken` immediately upon
receipt. Verification yields one of three outcomes:

| Outcome | When it occurs | UDMI response | Client action |
| :--- | :--- | :--- | :--- |
| `VALID` | Signature, claims, lifetime bounds, and timestamps all pass | Strips `authToken`, authorizes, and processes the request | Process normal reply |
| `EXPIRED` | Valid signature and all claims/bounds pass, except `now > exp + 30s` | Replies with `plane: "control"`, `control.result: "error"`, category `system.auth.fail`, level `500` | Fail that `transactionId`, invalidate cached token, mint a fresh JWT (with backoff + jitter), and retry if appropriate |
| `INVALID` | Any other auth failure (see table below) | **Silently dropped** (no reply) | Check service health and client configuration; do not assume network loss alone |

Invalid tokens are **silently dropped** so unauthenticated callers cannot use
UDMI to reflect error traffic onto another principal's channel or probe token
validity. Expired tokens receive a `system.auth.fail` error because the valid
signature proves the caller held an authentic token for that principal (once a
rotated signing key is retired, an old expired token fails key lookup and is
dropped as `INVALID`).

### Troubleshooting silent drops

If a client's `config/udmi` readiness query or resource request times out with
no reply, verify service health and each check UDMI runs before responding:

| Common cause | What to check |
| :--- | :--- |
| UDMIS is not operational | Confirm the UDMIS service is running, healthy, and connected to the target transport and namespace before debugging token fields. |
| Missing or oversized `authToken` | Confirm `authToken` is attached (in Pub/Sub attributes or MQTT root JSON wrapper), printable ASCII only, and ≤ 1,024 bytes. |
| Principal not allowed | Confirm the operator registered your exact lowercase `principal` (and remember `snake_case` principals are rejected on Pub/Sub). |
| Unknown `kid` or key mismatch | For supplied keys, confirm your public key `PEM` is registered in UDMI and your JWT header `kid` matches the registered 40-char SHA-256 RFC 7638 thumbprint. |
| `aud` mismatch | Confirm your JWT `aud` exactly matches the deployment's canonical audience from the operator (including `{udmis_project}` on Pub/Sub, with no trailing slash). |
| `iss` or MQTT `{slug}` mismatch | Confirm JWT `iss` equals `envelope.principal`, and on MQTT confirm the topic path `/uufi/p/{slug}/...` matches `principal` with `@` replaced by `~`. |
| Lifetime or clock skew violation | Confirm `0 < exp - iat <= max_ttl` and your host clock is within ±30 seconds of UTC. |
| Unsupported `alg` or `typ` | Confirm header `alg` is `"RS256"` and `typ` (if present) is `"JWT"`. |
| Wrong MQTT topic | Confirm requests go to `/uufi/p/{slug}/...` (never `/uufi/r/...` or `/uufi/c/...`). |

## Secret handling and revocation

* **Client secret hygiene:** Keep private signing keys exclusively on the client
  and keep cached JWTs strictly in process memory. Redact `authToken` from
  client logs, traces, and crash dumps, and never publish retained MQTT
  messages.
* **Server secret hygiene:** UDMI strips `authToken` from inbound envelopes on
  receipt and outbound frames before publish, and never embeds raw tokens in
  error messages or audit entries.
* **Revocation controls:** There is no per-token revocation list. Access is
  revoked by removing the principal or its public key in UDMI, revoking
  transport access, or disabling the signing key or service account.
* **Bounded blast radius:** On Pub/Sub, a leaked token is unusable without
  publish access on `{prefix}udmi_uufi`; even if obtained by another authorized
  publisher, it allows only blind writes/deletes until `exp + 30s` with no reply
  access or renewal capability. On MQTT, broker ACLs on `/uufi/p/{slug}/#` and
  topic-slug matching block other principals unless they also hold the victim's
  broker credentials or mTLS certificate.

## Scope and limits

* **Authentication only:** Authentication proves who is calling, not what they
  may do. Operation permissions are enforced separately (by default, clients may
  perform `config` writes, `config` deletes, and supported queries, while
  inbound writes to `events/*`, `model/*`, and `state/*` are denied).
* **Service accounts only on GCP:** Human user accounts cannot call `signJwt`
  directly without impersonating a service account.
* **Single-pod Pub/Sub clients:** `{prefix}udmi_uufi+{slug}` is a
  competing-consumer subscription, so Pub/Sub request/reply clients are scoped
  to single-consumer pods. Multi-pod clients and end-user auth are deferred to a
  future HTTP or gRPC interface.
* **Key size and post-quantum cryptography:** Google-managed `signJwt` keys use
  RSA-2048. Short-lived authentication signatures are not vulnerable to "harvest
  now, decrypt later" attacks because tokens expire in minutes and are stripped
  on ingress. Moving to RSA-4096 shrinks the 1,024-byte attribute payload budget
  significantly, and post-quantum signatures (such as `ML-DSA-44` or
  `ML-DSA-65`) exceed a single 1,024-byte Pub/Sub attribute, requiring a future
  wire format or HTTP/gRPC transport.

For UDMI operator configuration, public-key provisioning, IAM isolation, and
live verification tooling, see [UUFI Server](uufi_server.md).
