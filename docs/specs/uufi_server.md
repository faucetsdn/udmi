[**UDMI**](../../) / [**Docs**](../) / [**Specs**](./) / [UUFI Server](#)

# UUFI Server

This document is the operator guide for configuring UDMIS authentication,
isolating transport channels, provisioning client principals, and auditing UUFI
traffic. For client-side JWT signing, onboarding steps, and wire framing, see
[UUFI Authentication](uufi_auth.md) and the [UUFI specification](uufi.md).

## Server configuration

When UUFI is enabled, UDMIS fails fast on startup if authentication settings are
missing or invalid.

| Environment variable | Required | Purpose |
| :--- | :--- | :--- |
| `UUFI_AUTH_AUDIENCE` | Always | Exact expected JWT `aud` string (for example, `uufi://local`, `uufi://bridgehead`, or `uufi://{udmis_project}/{prefix}udmi_uufi`). |
| `UUFI_ALLOWED_PRINCIPALS` | Always on Pub/Sub; optional on MQTT | Comma-separated canonical `*.gserviceaccount.com` emails allowed to authenticate via Google `JWKS`. |
| `UUFI_JWKS_DIR` | Optional (MQTT only; at least one of `UUFI_ALLOWED_PRINCIPALS` or `UUFI_JWKS_DIR` required) | Existing directory containing admin-provisioned `<principal>.jwks.json` public key files for `snake_case` MQTT principals. |
| `UUFI_AUTH_MAX_TTL_SEC` | Optional (default `900`) | Server ceiling on `exp - iat` in seconds, strictly within `1..3599`. |

## Public-key resolution and caching

UDMIS resolves public keys strictly from one source based on principal format
with **no fallback** between them:

* **GCP service accounts:** UDMIS first confirms `principal` is in
  `UUFI_ALLOWED_PRINCIPALS`, then fetches
  `https://www.googleapis.com/service_accounts/v1/metadata/jwk/{principal}` over
  HTTPS (no redirects, 5-second timeout). Keys are cached in memory honoring
  HTTP `Cache-Control` `max-age` clamped to `30s..3600s` (default `300s`), with
  a 60-second cool-down on unknown-`kid` refresh attempts.
* **Non-GCP MQTT `snake_case` principals:** UDMIS loads
  `<principal>.jwks.json` from `UUFI_JWKS_DIR` (or an equivalent shared store in
  multi-pod deployments), validating `kty == "RSA"`, modulus ≥ 2048 bits, and
  absence of private key fields (`d`, `p`, `q`, `dp`, `dq`, `qi`, `oth`). Keys
  are cached per principal for 5 seconds with file `mtime` tracking so
  additions, rotations, and removals take effect promptly without restarting
  UDMIS.

## Pub/Sub topic topology and IAM isolation

UDMIS separates inbound client publishes (`{prefix}udmi_uufi`) from internal
outbound broadcasts and replies (`{prefix}udmi_uufi_out`, which is internal to
UDMIS and never exposed to clients). Each client pulls from an
operator-provisioned subscription `{prefix}udmi_uufi+{slug}` attached to
`{prefix}udmi_uufi_out` with filter
`attributes.principal = "<principal>" OR NOT attributes:principal`.

These IAM rules apply to `{prefix}udmi_uufi` and `{prefix}udmi_uufi_out` (other
Pub/Sub topics in the project are unaffected):

* **Resource-level bindings only:** Only UDMIS administrators should hold
  project- or folder-level `roles/pubsub.subscriber`, `roles/pubsub.editor`,
  `roles/pubsub.admin`, `roles/editor`, or `roles/owner`. Client service
  accounts and non-admin users must receive resource-level bindings only (or IAM
  Deny exclusions) so they cannot read `{prefix}udmi_uufi-udmis` or another
  client's subscription.
* **No `attachSubscription` on either topic:** Clients (including cross-project
  clients) must not hold `pubsub.topics.attachSubscription` on
  `{prefix}udmi_uufi` or `{prefix}udmi_uufi_out`. Grant cross-project clients
  `roles/pubsub.subscriber` only on an operator-provisioned filtered
  subscription.
* **Publish-only inbound topic:** Clients must hold only
  `roles/pubsub.publisher` on `{prefix}udmi_uufi` and no direct IAM bindings on
  `{prefix}udmi_uufi_out`.
* **No unfiltered catch-all sinks on inbound:** Any unfiltered monitoring or
  data lake subscription on `{prefix}udmi_uufi` observes live bearer tokens and
  must remain inside UDMIS's trust boundary. Broadcast-only consumers on
  `{prefix}udmi_uufi_out` must filter on `NOT attributes:principal`.

## Provisioning and live verification CLI

Operators manage principals with `bin/uufi_principal` against either
`//mqtt/<host>[:<port>][/<prefix>]` or `//pubsub/<project_id>[/<namespace>]`
(or manage equivalent resources declaratively in Terraform):

```bash
# Non-GCP MQTT principal: create with client's public key, rotate, and verify
bin/uufi_principal //mqtt/localhost:8883 create my_service \
  --password "<pw>" --public-key my_service.pub
bin/uufi_principal //mqtt/localhost:8883 update my_service --public-key new.pub
bin/uufi_principal //mqtt/localhost:8883 update my_service --remove-kid "<old_kid>"
bin/uufi_principal //mqtt/localhost:8883 verify my_service \
  --password "<pw>" --signing-key my_service.key

# GCP Pub/Sub principal: create filtered subscription + IAM, and verify live
bin/uufi_principal //pubsub/udmis-prod-proj/dev create app@client-proj.iam.gserviceaccount.com
bin/uufi_principal //pubsub/udmis-prod-proj/dev verify app@client-proj.iam.gserviceaccount.com
```

* **Lifecycle commands (`create`, `get`, `list`, `update`, `delete`):** Manage
  Mosquitto dynamic-security clients, `uufi_p_{slug}` roles and ACLs, and public
  `JWKS` entries on MQTT, or the filtered reply subscription and direct
  `serviceAccount:<principal>` IAM bindings on Pub/Sub.
* **Live verification (`verify`):** Confirms ACL/IAM isolation and subscription
  filters, runs an authenticated `config/udmi` query and `config/pointset`
  request checking that `authToken` is stripped from replies, and confirms that
  missing, forged, wrong-audience, and mismatched-principal probes are silently
  dropped. Inherited project-level IAM and unrelated subscriptions must still be
  audited via Terraform or Cloud IAM policy.
* **Live GCP end-to-end helper:** `misc/bin/test_uufi_pubsub` automates setup,
  deployment, `bin/uufi_principal verify`, and cleanup for live GCP Pub/Sub
  testing.

## Secret handling, revocation, and audit logging

* **Server secret hygiene:** UDMIS strips `authToken` from inbound envelopes on
  receipt and outbound frames before publish, logs only inbound payload byte
  lengths at trace level, and never embeds raw tokens in error messages or audit
  entries.
* **Revocation controls:** There is no per-token revocation list. Operators
  revoke access by (1) removing the principal from `UUFI_ALLOWED_PRINCIPALS` or
  deleting its `JWKS` file in `UUFI_JWKS_DIR`, (2) revoking Pub/Sub IAM bindings
  or deleting the MQTT client and role, and (3) having the client owner revoke
  `iam.serviceAccounts.signJwt` or disable the service account.
* **Structured audit logs:** UDMIS emits structured logs for UUFI mutations and
  authentication or authorization rejections (`principal`, `source`,
  `transactionId`, target coordinates, action, outcome, and `updateFrom` when
  present) without recording raw `authToken` values.
* **Service principal vs. end user:** Verified requests attribute actions to the
  authenticated service `principal`. End-user attribution belongs in the calling
  client application, correlated via `transactionId`.
* **Dropped Pub/Sub publishes:** Because Pub/Sub does not attach the publisher's
  IAM identity to messages on `{prefix}udmi_uufi`, dropped-message logs record
  only the claimed `principal` and failure reason. Identifying the true
  publisher requires GCP Pub/Sub Data Access audit logs (`DATA_WRITE`, disabled
  by default) correlated by timestamp and message ID. On MQTT, broker logs and
  `/uufi/p/{slug}/#` ACLs identify the publishing broker username `{slug}`.

## Operational scope and limits

* **Authorization boundary:** `UufiAuthenticator` proves caller identity only.
  Operation permissions remain in `UufiAuthorizer` (default allows `config`
  writes, `config` deletes, and queries; denies inbound writes to `events/*`,
  `model/*`, and `state/*`).
* **Stateless multi-pod UDMIS:** UDMIS replicas verify JWTs locally with no
  shared session state. Multi-pod deployments using `UUFI_JWKS_DIR` must mount
  or sync the same public key directory across pods.
* **Outbound HTTPS on GCP:** UDMIS replicas must reach `www.googleapis.com` (or
  use Private Google Access) to fetch and refresh Google `JWKS` endpoints.
* **Existing Pub/Sub topics:** `bin/uufi_principal` expects `{prefix}udmi_uufi`
  and `{prefix}udmi_uufi_out` to exist already; it does not create or delete the
  shared topics.
* **Key size and post-quantum headroom:** Google-managed `signJwt` keys use
  RSA-2048, which NIST IR 8547 targets deprecating after 2030 and disallowing
  after 2035. Moving to RSA-4096 (683-character signature) shrinks the
  1,024-byte attribute payload budget to ~175 raw JSON bytes, and post-quantum
  signatures such as `ML-DSA-44` (2,420 raw bytes) or `ML-DSA-65` (3,309 raw
  bytes) will not fit in a single 1,024-byte Pub/Sub attribute, requiring a
  future move to the message body, attribute sharding, or an HTTP/gRPC
  transport.
