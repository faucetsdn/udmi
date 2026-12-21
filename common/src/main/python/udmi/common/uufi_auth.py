"""Shared UUFI principal validation, JWK export, and cached RS256 JWT signing."""

import argparse
import base64
import hashlib
import json
import os
import random
import re
import sys
import threading
import time
from typing import Any, Callable, Dict, Optional, Union
import urllib.parse

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import padding, rsa

MAX_PRINCIPAL_LENGTH = 128
MAX_TOKEN_LENGTH = 1024
MIN_RSA_KEY_BITS = 2048
DEFAULT_TOKEN_TTL_SEC = 300
MAX_TTL_LIMIT_SEC = 3600
DEFAULT_MQTT_AUDIENCE = "uufi://local"
REFRESH_FRACTION = 0.50
REFRESH_JITTER_MAX_FRACTION = 0.05

AUDIENCE_ENV = "UUFI_AUTH_AUDIENCE"
SIGNING_KEY_ENV = "UUFI_SIGNING_KEY"
TTL_ENV = "UUFI_AUTH_TTL_SEC"

IAM_SIGN_JWT_URL = (
    "https://iamcredentials.googleapis.com/v1/projects/-/serviceAccounts/{account}:signJwt"
)
CLOUD_PLATFORM_SCOPE = "https://www.googleapis.com/auth/cloud-platform"

PRINCIPAL_SNAKE_PATTERN = re.compile(r"[a-z][a-z0-9]*(_[a-z0-9]+)*\Z")
PRINCIPAL_SA_PATTERN = re.compile(
    r"[a-z0-9][a-z0-9._-]*@[a-z0-9]([a-z0-9-]*[a-z0-9])?"
    r"(\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)*\.gserviceaccount\.com\Z"
)

TokenSigner = Callable[[str, str, int, int], str]


def is_service_account_principal(principal: Any) -> bool:
    """Returns True if principal is a canonical lowercase *.gserviceaccount.com email."""
    return (
        isinstance(principal, str)
        and 0 < len(principal) <= MAX_PRINCIPAL_LENGTH
        and PRINCIPAL_SA_PATTERN.fullmatch(principal) is not None
    )


def is_snake_case_principal(principal: Any) -> bool:
    """Returns True if principal is a canonical lowercase snake_case identifier."""
    return (
        isinstance(principal, str)
        and 0 < len(principal) <= MAX_PRINCIPAL_LENGTH
        and PRINCIPAL_SNAKE_PATTERN.fullmatch(principal) is not None
    )


def validate_principal(principal: str, *, pubsub_only: bool = False) -> str:
    """Validates a canonical UUFI principal, optionally restricting to GCP service accounts."""
    if is_service_account_principal(principal):
        return principal
    if not pubsub_only and is_snake_case_principal(principal):
        return principal
    expected = (
        "lowercase *.gserviceaccount.com email"
        if pubsub_only
        else "lowercase *.gserviceaccount.com email or lowercase snake_case"
    )
    raise ValueError(
        f"Invalid canonical UUFI principal {principal!r}; expected {expected} "
        f"(max {MAX_PRINCIPAL_LENGTH} chars)"
    )


def principal_to_slug(principal: str) -> str:
    """Maps a canonical UUFI principal to its path-safe transport slug ('@' -> '~')."""
    return validate_principal(principal).replace("@", "~")


def validate_ttl_sec(ttl_sec: int) -> int:
    """Validates that a UUFI JWT lifetime is an integer strictly within [1, 3600)."""
    if isinstance(ttl_sec, bool) or not isinstance(ttl_sec, int):
        raise ValueError(f"UUFI JWT TTL must be an integer, got {ttl_sec!r}")
    if ttl_sec < 1 or ttl_sec >= MAX_TTL_LIMIT_SEC:
        raise ValueError(
            f"UUFI JWT TTL must be in [1, {MAX_TTL_LIMIT_SEC - 1}] seconds, got {ttl_sec}"
        )
    return ttl_sec


def parse_ttl_env(default: int = DEFAULT_TOKEN_TTL_SEC) -> int:
    """Reads and validates UUFI_AUTH_TTL_SEC from the environment."""
    raw = os.environ.get(TTL_ENV)
    if raw is None or not raw.strip():
        return default
    try:
        value = int(raw.strip())
    except ValueError as exc:
        raise ValueError(
            f"Invalid {TTL_ENV}={raw!r}; expected integer in [1, {MAX_TTL_LIMIT_SEC - 1}]"
        ) from exc
    return validate_ttl_sec(value)


def _b64url_encode(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


def _int_to_b64url(value: int) -> str:
    byte_len = max(1, (value.bit_length() + 7) // 8)
    return _b64url_encode(value.to_bytes(byte_len, "big"))


def _require_rsa_public_key(key: Any) -> rsa.RSAPublicKey:
    if not isinstance(key, rsa.RSAPublicKey):
        raise ValueError(f"Expected RSA public key, got {type(key).__name__}")
    if key.key_size < MIN_RSA_KEY_BITS:
        raise ValueError(
            f"RSA key must be at least {MIN_RSA_KEY_BITS} bits (got {key.key_size})"
        )
    return key


def compute_rsa_kid(public_key: rsa.RSAPublicKey) -> str:
    """Computes the deterministic 40-hex-char SHA-256 RFC 7638 JWK thumbprint kid."""
    pub = _require_rsa_public_key(public_key)
    numbers = pub.public_numbers()
    canonical = json.dumps(
        {
            "e": _int_to_b64url(numbers.e),
            "kty": "RSA",
            "n": _int_to_b64url(numbers.n),
        },
        separators=(",", ":"),
        sort_keys=True,
    ).encode("ascii")
    return hashlib.sha256(canonical).hexdigest()[:40]


def public_key_pem_to_jwk(pem_data: bytes) -> Dict[str, str]:
    """Converts a PEM-encoded RSA public key (>= 2048 bits) to a public JWK dict.

    Rejects private keys, non-RSA keys, and keys smaller than 2048 bits.
    """
    if not isinstance(pem_data, (bytes, bytearray)):
        raise TypeError("pem_data must be bytes")
    if b"PRIVATE KEY" in pem_data:
        raise ValueError("Refusing private key PEM; provide an RSA public key PEM")
    try:
        loaded = serialization.load_pem_public_key(bytes(pem_data))
    except Exception as exc:
        raise ValueError(f"Invalid PEM public key: {exc}") from exc
    pub = _require_rsa_public_key(loaded)
    numbers = pub.public_numbers()
    return {
        "kty": "RSA",
        "use": "sig",
        "alg": "RS256",
        "kid": compute_rsa_kid(pub),
        "n": _int_to_b64url(numbers.n),
        "e": _int_to_b64url(numbers.e),
    }


def load_rsa_private_key(key_path: str) -> rsa.RSAPrivateKey:
    """Loads and validates a PEM-encoded RSA private key (>= 2048 bits)."""
    if not key_path or not isinstance(key_path, str):
        raise ValueError("RSA private key path must be a non-empty string")
    if not os.path.isfile(key_path):
        raise FileNotFoundError(f"UUFI signing key not found: {key_path}")
    with open(key_path, "rb") as fh:
        data = fh.read()
    try:
        loaded = serialization.load_pem_private_key(data, password=None)
    except Exception as exc:
        raise ValueError(f"Failed to load RSA private key from {key_path}: {exc}") from exc
    if not isinstance(loaded, rsa.RSAPrivateKey):
        raise ValueError(f"Expected RSA private key in {key_path}, got {type(loaded).__name__}")
    if loaded.key_size < MIN_RSA_KEY_BITS:
        raise ValueError(
            f"RSA private key in {key_path} must be at least {MIN_RSA_KEY_BITS} bits "
            f"(got {loaded.key_size})"
        )
    return loaded


def build_claims(
    principal: str,
    audience: str,
    ttl_sec: int = DEFAULT_TOKEN_TTL_SEC,
    now: Optional[int] = None,
) -> Dict[str, Any]:
    """Builds minimal UUFI JWT claims (iss, aud, iat, exp)."""
    validate_principal(principal)
    if not isinstance(audience, str) or not audience.strip():
        raise ValueError("UUFI JWT audience must be a non-empty string")
    ttl = validate_ttl_sec(ttl_sec)
    iat = int(time.time()) if now is None else int(now)
    return {
        "iss": principal,
        "aud": audience.strip(),
        "iat": iat,
        "exp": iat + ttl,
    }


def sign_jwt_local(
    principal: str,
    audience: str,
    private_key: Union[str, rsa.RSAPrivateKey],
    ttl_sec: int = DEFAULT_TOKEN_TTL_SEC,
    now: Optional[int] = None,
) -> str:
    """Signs a compact RS256 UUFI JWT using a local RSA private key."""
    claims = build_claims(principal, audience, ttl_sec=ttl_sec, now=now)
    key = load_rsa_private_key(private_key) if isinstance(private_key, str) else private_key
    if not isinstance(key, rsa.RSAPrivateKey) or key.key_size < MIN_RSA_KEY_BITS:
        raise ValueError(f"Expected RSA private key of at least {MIN_RSA_KEY_BITS} bits")
    header = {
        "alg": "RS256",
        "typ": "JWT",
        "kid": compute_rsa_kid(key.public_key()),
    }
    header_b64 = _b64url_encode(json.dumps(header, separators=(",", ":")).encode("utf-8"))
    payload_b64 = _b64url_encode(json.dumps(claims, separators=(",", ":")).encode("utf-8"))
    signing_input = f"{header_b64}.{payload_b64}".encode("ascii")
    signature = key.sign(signing_input, padding.PKCS1v15(), hashes.SHA256())
    token = f"{header_b64}.{payload_b64}.{_b64url_encode(signature)}"
    if len(token) > MAX_TOKEN_LENGTH:
        raise ValueError(
            f"Signed UUFI JWT is {len(token)} bytes, exceeding {MAX_TOKEN_LENGTH}-byte limit"
        )
    return token


def sign_jwt_gcp_iam(
    principal: str,
    audience: str,
    ttl_sec: int = DEFAULT_TOKEN_TTL_SEC,
    now: Optional[int] = None,
    session: Optional[Any] = None,
    timeout: float = 10.0,
) -> str:
    """Signs a compact RS256 UUFI JWT via GCP IAM Credentials API signJwt.

    Calls the REST :signJwt endpoint directly (rather than google.auth.iam.Signer,
    which calls :signBlob) so callers only need iam.serviceAccounts.signJwt.
    """
    validate_principal(principal, pubsub_only=True)
    claims = build_claims(principal, audience, ttl_sec=ttl_sec, now=now)
    if session is None:
        import google.auth  # pylint: disable=import-outside-toplevel
        from google.auth.transport.requests import AuthorizedSession  # pylint: disable=import-outside-toplevel

        credentials, _ = google.auth.default(scopes=[CLOUD_PLATFORM_SCOPE])
        session = AuthorizedSession(credentials)

    url = IAM_SIGN_JWT_URL.format(account=urllib.parse.quote(principal, safe="@"))
    body = {"payload": json.dumps(claims, separators=(",", ":"))}
    response = session.post(url, json=body, timeout=timeout)
    if response.status_code != 200:
        raise RuntimeError(
            f"IAM signJwt failed for {principal} (HTTP {response.status_code}): {response.text}"
        )
    data = response.json()
    token = data.get("signedJwt") if isinstance(data, dict) else None
    if not isinstance(token, str) or not token:
        raise RuntimeError(f"IAM signJwt response for {principal} missing signedJwt")
    if len(token) > MAX_TOKEN_LENGTH:
        raise ValueError(
            f"Signed UUFI JWT is {len(token)} bytes, exceeding {MAX_TOKEN_LENGTH}-byte limit"
        )
    return token


class CachedUufiJwtProvider:
    """Thread-safe in-memory cache for client-signed UUFI RS256 JWTs.

    Refreshes proactively once 50% of the token lifetime plus small random jitter
    (0-5% of lifetime) has elapsed.
    """

    def __init__(
        self,
        principal: str,
        audience: str,
        *,
        signing_key: Optional[Union[str, rsa.RSAPrivateKey]] = None,
        ttl_sec: int = DEFAULT_TOKEN_TTL_SEC,
        signer: Optional[TokenSigner] = None,
        clock: Callable[[], float] = time.time,
        jitter_fn: Optional[Callable[[], float]] = None,
    ):
        self.principal = validate_principal(principal)
        if not isinstance(audience, str) or not audience.strip():
            raise ValueError("UUFI JWT audience must be a non-empty string")
        self.audience = audience.strip()
        self.ttl_sec = validate_ttl_sec(ttl_sec)
        self._clock = clock
        self._jitter_fn = jitter_fn or (lambda: random.uniform(0.0, REFRESH_JITTER_MAX_FRACTION))
        self._lock = threading.Lock()
        self._token: Optional[str] = None
        self._issued_at: Optional[int] = None
        self._expires_at: Optional[int] = None
        self._refresh_at: Optional[float] = None

        if signer is not None:
            self._signer = signer
        elif is_service_account_principal(self.principal):
            if signing_key is not None:
                raise ValueError(
                    "signing_key must not be provided for GCP service account principals; "
                    "they sign via IAM Credentials signJwt"
                )
            self._signer = lambda p, a, ttl, iat: sign_jwt_gcp_iam(p, a, ttl_sec=ttl, now=iat)
        else:
            if not signing_key:
                raise ValueError(
                    f"UUFI signing key is required for snake_case principal {self.principal!r} "
                    f"(set {SIGNING_KEY_ENV})"
                )
            loaded_key = (
                load_rsa_private_key(signing_key)
                if isinstance(signing_key, str)
                else signing_key
            )
            self._signer = lambda p, a, ttl, iat: sign_jwt_local(
                p, a, loaded_key, ttl_sec=ttl, now=iat
            )

    def needs_refresh(self, now: Optional[float] = None) -> bool:
        """Returns True if no token is cached or the refresh threshold has passed."""
        current = self._clock() if now is None else now
        with self._lock:
            return self._token is None or self._refresh_at is None or current >= self._refresh_at

    def invalidate(self) -> None:
        """Clears the cached token so the next get_token() call mints a fresh JWT."""
        with self._lock:
            self._token = None
            self._issued_at = None
            self._expires_at = None
            self._refresh_at = None

    def get_token(self, force_refresh: bool = False) -> str:
        """Returns a cached valid JWT, minting a new one when past the refresh threshold."""
        with self._lock:
            now = self._clock()
            if (
                not force_refresh
                and self._token is not None
                and self._refresh_at is not None
                and now < self._refresh_at
            ):
                return self._token
            iat = int(now)
            token = self._signer(self.principal, self.audience, self.ttl_sec, iat)
            if not isinstance(token, str) or not token or len(token) > MAX_TOKEN_LENGTH:
                raise ValueError("UUFI JWT signer returned an empty or oversized token")
            jitter = max(0.0, min(REFRESH_JITTER_MAX_FRACTION, float(self._jitter_fn())))
            self._token = token
            self._issued_at = iat
            self._expires_at = iat + self.ttl_sec
            self._refresh_at = iat + self.ttl_sec * (REFRESH_FRACTION + jitter)
            return token


def main(argv: Optional[list] = None) -> int:
    """CLI entrypoint for PEM-to-JWK conversion and local RS256 JWT signing."""
    parser = argparse.ArgumentParser(description="UUFI RS256 JWT and JWK utility")
    sub = parser.add_subparsers(dest="command", required=True)

    p_jwk = sub.add_parser("pem-to-jwk", help="Convert an RSA public key PEM to a JWK JSON object")
    p_jwk.add_argument("public_key_pem", help="Path to PEM-encoded RSA public key")

    p_sign = sub.add_parser("sign", help="Sign a compact RS256 UUFI JWT with a local RSA key")
    p_sign.add_argument("--principal", required=True, help="Canonical UUFI principal")
    p_sign.add_argument("--audience", required=True, help="Deployment-scoped UUFI audience")
    p_sign.add_argument("--signing-key", required=True, help="Path to PEM-encoded RSA private key")
    p_sign.add_argument(
        "--ttl",
        type=int,
        default=DEFAULT_TOKEN_TTL_SEC,
        help=f"Token lifetime in seconds (1..{MAX_TTL_LIMIT_SEC - 1}, default {DEFAULT_TOKEN_TTL_SEC})",
    )

    args = parser.parse_args(argv)
    try:
        if args.command == "pem-to-jwk":
            with open(args.public_key_pem, "rb") as fh:
                jwk = public_key_pem_to_jwk(fh.read())
            print(json.dumps(jwk, separators=(",", ":")))
            return 0
        if args.command == "sign":
            token = sign_jwt_local(
                args.principal,
                args.audience,
                args.signing_key,
                ttl_sec=args.ttl,
            )
            print(token)
            return 0
    except (OSError, ValueError, TypeError, RuntimeError) as exc:
        print(f"Error: {exc}", file=sys.stderr)
        return 1
    return 1


if __name__ == "__main__":
    sys.exit(main())
