package com.google.bos.udmi.service.core;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Objects.requireNonNull;

import com.fasterxml.jackson.databind.JsonNode;
import com.google.common.base.Strings;
import com.google.udmi.util.JsonUtil;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.jetbrains.annotations.Nullable;

/**
 * Mints and verifies short-lived opaque UUFI principal authentication tokens and enforces
 * canonical UUFI principal and transport-slug mapping.
 *
 * <p>Internally tokens are compact HS256 JWTs so any UDMIS replica sharing {@link #AUTH_KEY_ENV}
 * can verify them statelessly. On the wire, clients treat the token strictly as an opaque string.
 */
public final class UufiAuthenticator {

  public static final String AUTH_KEY_ENV = "UUFI_AUTH_KEY";
  public static final int MIN_KEY_BYTES = 32;
  public static final int MAX_TOKEN_LENGTH = 1024;
  public static final int MAX_PRINCIPAL_LENGTH = 128;
  public static final Duration TOKEN_TTL = Duration.ofHours(24);
  public static final Duration CLOCK_SKEW = Duration.ofSeconds(30);

  static final String ISSUER = "udmis";
  static final String AUDIENCE = "uufi";
  private static final String ALGORITHM = "HS256";
  private static final String TOKEN_TYPE = "JWT";
  private static final String HMAC_ALGORITHM = "HmacSHA256";

  private static final Pattern SNAKE_CASE_PRINCIPAL =
      Pattern.compile("^[a-z][a-z0-9]*(_[a-z0-9]+)*$");
  private static final Pattern EMAIL_PRINCIPAL = Pattern.compile(
      "^[a-z0-9][a-z0-9._-]*@[a-z0-9]([a-z0-9-]*[a-z0-9])?"
          + "(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+$");

  private static final Base64.Encoder URL_ENCODER = Base64.getUrlEncoder().withoutPadding();
  private static final Base64.Decoder URL_DECODER = Base64.getUrlDecoder();

  private final byte[] signingKey;
  private final String keyId;
  private final Clock clock;

  /**
   * Create an authenticator from raw HS256 key bytes and a clock.
   */
  public UufiAuthenticator(byte[] signingKey, Clock clock) {
    requireNonNull(signingKey, "signingKey must not be null");
    if (signingKey.length < MIN_KEY_BYTES) {
      throw new IllegalArgumentException(
          AUTH_KEY_ENV + " must decode to at least " + MIN_KEY_BYTES + " bytes (got "
              + signingKey.length + ")");
    }
    this.signingKey = signingKey.clone();
    this.keyId = computeKeyId(this.signingKey);
    this.clock = requireNonNull(clock, "clock must not be null");
  }

  /**
   * Load the authenticator from the required {@link #AUTH_KEY_ENV} environment variable.
   *
   * @throws IllegalStateException if the variable is unset, blank, or invalid
   */
  public static UufiAuthenticator fromEnvironment() {
    String encoded = System.getenv(AUTH_KEY_ENV);
    if (Strings.isNullOrEmpty(encoded) || encoded.isBlank()) {
      throw new IllegalStateException(
          AUTH_KEY_ENV + " environment variable is required when UUFI is enabled "
              + "(base64-encoded key, at least " + MIN_KEY_BYTES + " bytes)");
    }
    try {
      return fromBase64(encoded.trim(), Clock.systemUTC());
    } catch (IllegalArgumentException e) {
      throw new IllegalStateException("Invalid " + AUTH_KEY_ENV + ": " + e.getMessage(), e);
    }
  }

  /**
   * Create an authenticator from a standard Base64-encoded signing key.
   */
  public static UufiAuthenticator fromBase64(String encodedKey, Clock clock) {
    requireNonNull(encodedKey, "encodedKey must not be null");
    final byte[] decoded;
    try {
      decoded = Base64.getDecoder().decode(encodedKey);
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException("must be valid standard base64", e);
    }
    return new UufiAuthenticator(decoded, clock);
  }

  /**
   * Return whether {@code principal} matches the canonical UUFI principal format (lowercase
   * service-account email or lowercase {@code snake_case} identifier, at most 128 characters).
   */
  public static boolean isCanonicalPrincipal(@Nullable String principal) {
    if (Strings.isNullOrEmpty(principal) || principal.length() > MAX_PRINCIPAL_LENGTH) {
      return false;
    }
    return SNAKE_CASE_PRINCIPAL.matcher(principal).matches()
        || EMAIL_PRINCIPAL.matcher(principal).matches();
  }

  /**
   * Convert a canonical UUFI {@code principal} into its path-safe transport slug ({@code @} mapped
   * to {@code ~}).
   */
  public static String toSlug(String principal) {
    if (!isCanonicalPrincipal(principal)) {
      throw new IllegalArgumentException("Invalid canonical UUFI principal: " + principal);
    }
    return principal.replace('@', '~');
  }

  /**
   * Convert a transport slug back into its canonical UUFI {@code principal} ({@code ~} mapped to
   * {@code @}), rejecting invalid slugs.
   */
  public static String fromSlug(@Nullable String slug) {
    if (Strings.isNullOrEmpty(slug) || slug.indexOf('@') >= 0) {
      throw new IllegalArgumentException("Invalid UUFI principal slug: " + slug);
    }
    String principal = slug.replace('~', '@');
    if (!isCanonicalPrincipal(principal)) {
      throw new IllegalArgumentException("Invalid UUFI principal slug: " + slug);
    }
    return principal;
  }

  /**
   * Mint a fresh 24-hour opaque bearer token bound to {@code principal}.
   */
  public IssuedToken mint(String principal) {
    if (!isCanonicalPrincipal(principal)) {
      throw new IllegalArgumentException("Invalid canonical UUFI principal: " + principal);
    }
    final long iat = clock.instant().getEpochSecond();
    final long exp = iat + TOKEN_TTL.getSeconds();

    Map<String, Object> header = new LinkedHashMap<>();
    header.put("alg", ALGORITHM);
    header.put("typ", TOKEN_TYPE);
    header.put("kid", keyId);

    Map<String, Object> claims = new LinkedHashMap<>();
    claims.put("iss", ISSUER);
    claims.put("aud", AUDIENCE);
    claims.put("sub", principal);
    claims.put("iat", iat);
    claims.put("exp", exp);

    final String headerPart;
    final String payloadPart;
    try {
      headerPart = URL_ENCODER.encodeToString(JsonUtil.OBJECT_MAPPER.writeValueAsBytes(header));
      payloadPart = URL_ENCODER.encodeToString(JsonUtil.OBJECT_MAPPER.writeValueAsBytes(claims));
    } catch (Exception e) {
      throw new IllegalStateException("Failed to serialize UUFI auth token", e);
    }
    String signingInput = headerPart + "." + payloadPart;
    String sigPart = URL_ENCODER.encodeToString(hmacSha256(signingInput.getBytes(UTF_8)));
    String token = signingInput + "." + sigPart;
    if (token.length() > MAX_TOKEN_LENGTH) {
      throw new IllegalStateException("Minted UUFI auth token exceeds " + MAX_TOKEN_LENGTH
          + " bytes");
    }
    return new IssuedToken(token, Date.from(Instant.ofEpochSecond(exp)));
  }

  /**
   * Verify an inbound token against {@code expectedPrincipal}. Returned reasons never include the
   * raw token value.
   */
  public VerificationOutcome verify(@Nullable String token, String expectedPrincipal) {
    if (!isCanonicalPrincipal(expectedPrincipal)) {
      return VerificationOutcome.invalid("invalid expected principal");
    }
    if (Strings.isNullOrEmpty(token)) {
      return VerificationOutcome.invalid("missing authToken");
    }
    if (token.length() > MAX_TOKEN_LENGTH) {
      return VerificationOutcome.invalid("authToken exceeds max length");
    }
    String[] parts = token.split("\\.", -1);
    if (parts.length != 3 || parts[0].isEmpty() || parts[1].isEmpty() || parts[2].isEmpty()) {
      return VerificationOutcome.invalid("malformed authToken");
    }

    final byte[] headerBytes;
    final byte[] payloadBytes;
    final byte[] providedSig;
    try {
      headerBytes = URL_DECODER.decode(parts[0]);
      payloadBytes = URL_DECODER.decode(parts[1]);
      providedSig = URL_DECODER.decode(parts[2]);
    } catch (IllegalArgumentException e) {
      return VerificationOutcome.invalid("malformed authToken encoding");
    }

    byte[] expectedSig = hmacSha256((parts[0] + "." + parts[1]).getBytes(UTF_8));
    if (!MessageDigest.isEqual(expectedSig, providedSig)) {
      return VerificationOutcome.invalid("invalid authToken signature");
    }

    final JsonNode header;
    final JsonNode claims;
    try {
      header = JsonUtil.OBJECT_MAPPER.readTree(headerBytes);
      claims = JsonUtil.OBJECT_MAPPER.readTree(payloadBytes);
    } catch (Exception e) {
      return VerificationOutcome.invalid("malformed authToken claims");
    }
    if (header == null || !header.isObject() || claims == null || !claims.isObject()) {
      return VerificationOutcome.invalid("malformed authToken structure");
    }
    if (!ALGORITHM.equals(textClaim(header, "alg"))
        || !TOKEN_TYPE.equals(textClaim(header, "typ"))) {
      return VerificationOutcome.invalid("unsupported authToken header");
    }
    if (!ISSUER.equals(textClaim(claims, "iss")) || !AUDIENCE.equals(textClaim(claims, "aud"))) {
      return VerificationOutcome.invalid("mismatched authToken issuer or audience");
    }
    if (!expectedPrincipal.equals(textClaim(claims, "sub"))) {
      return VerificationOutcome.invalid("authToken principal mismatch");
    }
    Long iat = longClaim(claims, "iat");
    Long exp = longClaim(claims, "exp");
    if (iat == null || exp == null || exp <= iat) {
      return VerificationOutcome.invalid("invalid authToken timestamps");
    }

    long now = clock.instant().getEpochSecond();
    long skew = CLOCK_SKEW.getSeconds();
    if (iat > now + skew) {
      return VerificationOutcome.invalid("authToken issued in the future");
    }
    if (now > exp + skew) {
      return new VerificationOutcome(Status.EXPIRED, "authToken expired");
    }
    return new VerificationOutcome(Status.VALID, "ok");
  }

  private static @Nullable String textClaim(JsonNode node, String field) {
    JsonNode value = node.get(field);
    return (value != null && value.isTextual()) ? value.asText() : null;
  }

  private static @Nullable Long longClaim(JsonNode node, String field) {
    JsonNode value = node.get(field);
    return (value != null && value.isIntegralNumber() && value.canConvertToLong())
        ? value.longValue() : null;
  }

  private byte[] hmacSha256(byte[] input) {
    try {
      Mac mac = Mac.getInstance(HMAC_ALGORITHM);
      mac.init(new SecretKeySpec(signingKey, HMAC_ALGORITHM));
      return mac.doFinal(input);
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("HMAC-SHA256 unavailable", e);
    }
  }

  private static String computeKeyId(byte[] key) {
    try {
      byte[] digest = MessageDigest.getInstance("SHA-256").digest(key);
      return String.format("%02x%02x%02x%02x", digest[0], digest[1], digest[2], digest[3]);
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }

  /**
   * Minted opaque token and its UTC expiration timestamp.
   */
  public record IssuedToken(String token, Date expiresAt) {
  }

  /**
   * Outcome status of verifying an inbound UUFI auth token.
   */
  public enum Status {
    VALID,
    EXPIRED,
    INVALID
  }

  /**
   * Verification status and non-sensitive diagnostic reason.
   */
  public record VerificationOutcome(Status status, String reason) {

    static VerificationOutcome invalid(String reason) {
      return new VerificationOutcome(Status.INVALID, reason);
    }
  }
}
