[**UDMI**](../../) / [**Docs**](../) / [**Specs**](./) / [UUFI Server Authentication](#)

# UUFI Server Authentication

This document describes how UDMIS and its messaging layer authenticate inbound
UUFI callers on the server side. For the external, client-facing wire contract,
see the [UUFI specification](uufi.md).

## Why UDMIS uses proof-of-read tokens

Neither GCP Pub/Sub nor a shared MQTT topic tells UDMIS which caller published a
message. On its own, the `principal` field in an inbound envelope is
self-asserted and cannot be trusted.

Both transports can, however, restrict who is allowed to read a principal's
private reply channel. Pub/Sub enforces this with Cloud IAM on per-principal
subscriptions, and Mosquitto enforces it with dynamic security ACLs on
per-principal topic prefixes.

In essence, UDMIS turns **transport-enforced read isolation into caller
authentication**. It sends a signed, short-lived token only to the claimed
principal's private reply channel, then requires that token on every subsequent
request. A caller who cannot read that channel cannot obtain the token.

## High-level flow

```mermaid
sequenceDiagram
    participant Client
    participant Transport as Transport (IAM / ACL)
    participant UDMIS

    Client->>Transport: query config/udmi (principal = P)
    Transport->>UDMIS: inbound, no token
    Note right of UDMIS: mint token(P)
    UDMIS->>Transport: reply (auth.token, expires_at)
    Transport-->>Client: private channel(P), only P reads

    Client->>Transport: UUFI request (P, authToken)
    Transport->>UDMIS: inbound, with authToken
    Note right of UDMIS: verify, strip, authorize
    UDMIS->>Transport: reply (no authToken)
    Transport-->>Client: private channel(P)
```

*Server-side authentication flow. Broadcasts (no `principal`) bypass private
channels and are not shown.*

The server splits inbound traffic into two cases:

* **Session handshake:** A `control` plane `query` on `config/udmi`. It does not
  require a token and returns a freshly minted token in `auth.token` and
  `auth.expires_at`.
* **Protected requests:** Every other inbound UUFI message (queries, config
  writes, and deletes). Each must carry a valid `authToken` bound to its
  `principal`.

## Canonical principal and transport slug

At UUFI ingress, `UufiAuthenticator.isCanonicalPrincipal` enforces a strict
identity format of 1 to 128 characters:

* **Lowercase `snake_case`:** For example, `gummi_prod` or `site_trigger`.
* **Lowercase email:** `<local>@<domain>`, for example
  `app@proj.iam.gserviceaccount.com`.

Because `@` is not valid in all transport identifiers, UDMIS maps `@` to `~` to
form a reversible transport slug (for example,
`app~proj.iam.gserviceaccount.com`). `UufiAuthenticator.toSlug` and
`UufiAuthenticator.fromSlug` perform this conversion and reject invalid inputs.

The shared `schema/envelope.json` intentionally keeps a broader `principal`
pattern so the internal reflector (`ReflectProcessor`) can continue using its
existing instance identifiers.

## Transport isolation

The broker or cloud messaging layer must isolate each principal's private reply
channel from other clients and prevent clients from forging system replies.

| Aspect | MQTT (Mosquitto) | GCP Pub/Sub |
| :--- | :--- | :--- |
| Inbound requests | `/uufi/p/{slug}/...` | `{prefix}udmi_uufi` (client publish-only) |
| Private replies | `/uufi/p/{slug}/...` | `{prefix}udmi_uufi_out` via subscription `{prefix}udmi_uufi+{slug}` |
| Shared broadcasts | `/uufi/r/#` and `/uufi/c/#` (read-only) | `{prefix}udmi_uufi_out` (same subscription, no `principal` attribute) |
| Subscription filter | Topic prefix ACL per role `uufi_p_{slug}` | `attributes.principal = "<principal>" OR NOT attributes:principal` |
| Client access control | Dynamic security: publish/subscribe only on own `/p/{slug}/#`, subscribe on `/r/#` and `/c/#` | `roles/pubsub.publisher` on inbound topic; `roles/pubsub.subscriber` on own subscription; no IAM on outbound topic |

Two server-side routing rules enforce this separation:

* **MQTT topic binding (`SimpleMqttPipe`):** When a message arrives, the pipe
  reads `principal` strictly from the `/uufi/p/{slug}/` topic segment and does
  not copy it from the JSON body. This lets `UufiIngressProcessor` reject
  messages sent to shared broadcast topics or carrying a mismatched envelope
  `principal`. On egress, frames with a `principal` go to `/uufi/p/{slug}/...`;
  frames without one go to the shared broadcast topics. The shared `uufi` role
  in `bin/start_mosquitto` grants only `subscribePattern` on `/uufi/r/#` and
  `/uufi/c/#`.
* **Pub/Sub topic split (`udmis/etc/prod_pod.json`):** UDMIS reads from
  `${UDMI_PREFIX}udmi_uufi-udmis` and publishes both replies
  (`flows.uufi.side_id`) and broadcasts (`flows.uufi_stream.send_id`) to
  `${UDMI_PREFIX}udmi_uufi_out`. Splitting inbound and outbound topics stops
  clients from publishing spoofed `source: "udmis"` replies onto the reply
  stream.

## Signing key and token format

Clients treat `authToken` as an opaque string (up to 1024 characters).
Internally, `UufiAuthenticator` issues compact `HS256` JWTs so any UDMIS replica
sharing the signing key can verify tokens without shared session state.

### Signing key (`UUFI_AUTH_KEY`)

* **Required at startup:** When UUFI is enabled, `UufiAuthenticator.fromEnvironment`
  reads `UUFI_AUTH_KEY` as standard Base64 decoding to at least 32 bytes. If the
  variable is missing, blank, or invalid, UDMIS fails fast at startup.
* **Production deployments:** Operators must inject the same `UUFI_AUTH_KEY`
  into every UDMIS replica serving a given UUFI deployment.
* **Local runs:** When `UUFI_AUTH_KEY` is unset, `bin/start_udmis` generates and
  reuses a 32-byte random key at `${UDMI_RUN_DIR:-$UDMI_ROOT/var}/uufi_auth.key`
  with mode `0600`.

### Internal token structure

| Part | Fields | Notes |
| :--- | :--- | :--- |
| Header | `alg: "HS256"`, `typ: "JWT"`, `kid` | `kid` is the first 4 bytes (hex) of the key's `SHA-256` digest |
| Claims | `iss: "udmis"`, `aud: "uufi"`, `sub`, `iat`, `exp` | `sub` is the canonical `principal`; timestamps are epoch seconds |
| Signature | `HmacSHA256` over `<header>.<payload>` | Checked in constant time with `MessageDigest.isEqual` |
| Lifetime | 24 hours, ±30-second clock skew | Tokens with `iat > now + 30s` are rejected as invalid |

## Ingress enforcement

`UufiIngressProcessor` authenticates every inbound message before schema
validation, authorization, or dispatch:

1. **Check principal format:** Reject non-canonical or missing `principal`
   values.
2. **Check MQTT topic match:** On MQTT, require a `/uufi/p/{slug}/` segment and
   verify that its decoded principal equals the envelope `principal`.
3. **Drop client control replies:** Silently drop `control` frames that carry a
   system response (`result` or `status` without `action`) to prevent loops.
4. **Allow session handshakes:** If the frame is `config/udmi` with
   `plane: "control"` and `control.action: "query"`, mint a token and return it
   in the `config/udmi` reply.
5. **Verify `authToken`:** For all other frames, call
   `UufiAuthenticator.verify(token, principal)`. This check also runs before
   sending error replies for malformed bundles or Pub/Sub JSON parse failures.

Verification produces one of three outcomes:

| Outcome | When it occurs | Server action |
| :--- | :--- | :--- |
| `VALID` | Signature, claims, `sub`, and timestamps all pass | Continue to validation, `UufiAuthorizer`, and dispatch |
| `EXPIRED` | Valid signature and claims for `sub`, but `now > exp + 30s` | Log at `INFO`; reply with `control.result: "error"`, category `system.auth.fail`, level 500 |
| `INVALID` | Missing, oversized, malformed, bad signature, wrong `iss`/`aud`/`sub`, or future `iat` | Log reason at `WARN`; silently drop with no reply |

Invalid tokens are **silently dropped** so unauthenticated callers cannot use
UDMIS to reflect error traffic onto another principal's channel or probe token
validity. Expired tokens get an error reply because the valid signature proves
the caller previously held a legitimate token for that principal.

## Secret handling

* **Envelope stripping:** UDMIS clears `authToken` from the inbound envelope on
  receipt and removes it in `publishUufiFrame`. Tokens are never forwarded
  internally or echoed in outbound frames.
* **Log redaction:** `udmis/bin/run` replaces `UUFI_AUTH_KEY` with `<redacted>`
  when printing environment variables. `SimpleMqttPipe` logs only the byte
  length of inbound UUFI payloads at trace level, and `VerificationOutcome`
  reasons never contain the raw token.

## Principal provisioning and verification

Operators manage principals with `bin/uufi_principal` against either
`//mqtt/<host>[:<port>][/<prefix>]` or `//pubsub/<project_id>[/<namespace>]`:

* **Lifecycle commands:** `create`, `get`, `list`, `update`, and `delete` manage
  the Mosquitto client, `uufi_p_{slug}` role, and ACLs (MQTT), or the filtered
  subscription and IAM bindings (Pub/Sub).
* **Live check:** `verify` confirms the principal's ACL or IAM isolation, runs a
  session handshake to obtain a token, checks that an authenticated request
  succeeds with `authToken` stripped from the reply, and confirms that missing,
  forged, and mismatched-principal probes are silently dropped.

## Scope and current limits

* **Authentication only:** This mechanism proves who is calling, not what they
  may do. Operation policy stays behind `UufiAuthorizer`, whose default allows
  `config` writes, `config` deletes, and queries, while denying inbound writes
  to `events/*`, `model/*`, and `state/*`.
* **Single active signing key:** `UufiAuthenticator` verifies against one
  `UUFI_AUTH_KEY` at a time. There is no dual-key overlap for zero-downtime
  rotation; changing the key invalidates active tokens until clients re-run the
  session handshake.
* **No token revocation list:** Tokens are stateless and stay valid until their
  24-hour expiration. Deleting a principal removes its broker or IAM access
  immediately, which stops further publishes, replies, and new handshakes.
* **Existing Pub/Sub topics:** `bin/uufi_principal` requires `udmi_uufi` and
  `udmi_uufi_out` to exist already. It does not create or delete the shared
  topics.
