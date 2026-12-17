package com.google.bos.udmi.service.proxy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.bos.udmi.service.proxy.DeviceAuthProvider.AuthLookupException;
import com.google.bos.udmi.service.proxy.DeviceAuthProvider.DeviceAuthRecord;
import com.google.bos.udmi.service.proxy.TopicRewriter.ClientIdentity;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.PublicKey;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;

/**
 * Verifies UDMI device JWTs (RS256 and ES256) against registered credentials resolved from a
 * {@link DeviceAuthProvider}, enforcing configured project audience, cloud region, and device
 * blocked state.
 */
public final class JwtAuthenticator {

  static final Duration MAX_TOKEN_LIFETIME = Duration.ofHours(24);
  static final Duration CLOCK_SKEW = Duration.ofMinutes(10);
  private static final int P256_ORDER_BITS = 256;
  private static final int ES256_P1363_SIG_BYTES = 64;
  private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

  private final DeviceAuthProvider authProvider;
  private final String expectedProjectId;
  private final String expectedCloudRegion;
  private final Clock clock;

  /**
   * Successful authentication outcome containing token expiration, upstream broker password, and
   * gateway role status.
   */
  public record AuthResult(Instant expiresAt, String brokerPassword, boolean gateway) {}

  /**
   * Creates an authenticator using the system UTC clock.
   */
  public JwtAuthenticator(
      DeviceAuthProvider authProvider, String expectedProjectId, String expectedCloudRegion) {
    this(authProvider, expectedProjectId, expectedCloudRegion, Clock.systemUTC());
  }

  /**
   * Creates an authenticator with an injectable {@link DeviceAuthProvider} and {@link Clock}.
   */
  public JwtAuthenticator(
      DeviceAuthProvider authProvider,
      String expectedProjectId,
      String expectedCloudRegion,
      Clock clock) {
    this.authProvider = authProvider;
    this.expectedProjectId = expectedProjectId;
    this.expectedCloudRegion = expectedCloudRegion;
    this.clock = clock;
  }

  /**
   * Verifies {@code jwtToken} for {@code identity}.
   *
   * <p>The required signature algorithm (RS256 or ES256) is chosen strictly from the device's
   * registered public key, never from the untrusted token header. Both {@code clientId}'s project
   * and location as well as the JWT {@code aud} claim must match the proxy's configured
   * {@code expectedProjectId} and {@code expectedCloudRegion}.
   *
   * @throws AuthenticationException if the token is malformed, expired, has invalid claims, the
   *     device is unregistered or blocked, or cryptographic signature verification fails
   */
  public AuthResult authenticate(String jwtToken, ClientIdentity identity)
      throws AuthenticationException {
    if (jwtToken == null || jwtToken.isEmpty()) {
      throw new AuthenticationException("JWT password is missing");
    }
    if (!expectedProjectId.equals(identity.projectId())) {
      throw new AuthenticationException(
          "Client ID project '" + identity.projectId()
              + "' does not match configured project '" + expectedProjectId + "'");
    }
    if (!expectedCloudRegion.equals(identity.location())) {
      throw new AuthenticationException(
          "Client ID location '" + identity.location()
              + "' does not match configured cloud region '" + expectedCloudRegion + "'");
    }

    String[] segments = splitCompactJws(jwtToken);
    byte[] headerBytes = decodeRawBase64Url(segments[0], "header");
    byte[] payloadBytes = decodeRawBase64Url(segments[1], "payload");
    final byte[] signatureBytes = decodeRawBase64Url(segments[2], "signature");

    JsonNode header = parseJsonObject(headerBytes, "header");
    JsonNode payload = parseJsonObject(payloadBytes, "payload");

    final String tokenAlg = requireTextField(header, "alg", "JWT header missing string 'alg'");
    String audience = requireTextField(payload, "aud", "JWT payload missing string 'aud'");
    if (!expectedProjectId.equals(audience)) {
      throw new AuthenticationException(
          "JWT audience '" + audience + "' does not match configured project '"
              + expectedProjectId + "'");
    }

    Instant issuedAt = requireEpochInstant(payload, "iat");
    Instant expiresAt = requireEpochInstant(payload, "exp");
    validateTimestamps(issuedAt, expiresAt, clock.instant());

    DeviceAuthRecord authRecord;
    try {
      authRecord = authProvider.loadDeviceAuth(identity.registryId(), identity.deviceId());
    } catch (AuthLookupException e) {
      throw new AuthenticationException(
          "Failed to load device auth: " + e.getMessage(), e, e.isTransientError());
    }

    if (authRecord == null) {
      throw new AuthenticationException(
          "No auth record returned for device '" + identity.deviceId() + "'");
    }
    if (authRecord.blocked()) {
      throw new AuthenticationException("Device '" + identity.deviceId() + "' is blocked");
    }
    if (authRecord.brokerPassword() == null || authRecord.brokerPassword().isBlank()) {
      throw new AuthenticationException(
          "Device '" + identity.deviceId() + "' is missing broker password");
    }

    List<PublicKey> keys = authRecord.publicKeys();
    if (keys.isEmpty()) {
      throw new AuthenticationException(
          "No public keys configured for device '" + identity.deviceId() + "'");
    }

    byte[] signingInput = (segments[0] + "." + segments[1]).getBytes(StandardCharsets.US_ASCII);
    boolean verified = false;
    String lastFailure = "signature mismatch";
    for (PublicKey key : keys) {
      String expectedAlg = expectedAlgorithmForKey(key);
      if (!expectedAlg.equals(tokenAlg)) {
        lastFailure = "JWT alg '" + tokenAlg + "' does not match registered key algorithm '"
            + expectedAlg + "'";
        continue;
      }
      if (verifySignature(key, expectedAlg, signingInput, signatureBytes)) {
        verified = true;
        break;
      }
    }

    if (!verified) {
      throw new AuthenticationException("JWT verification failed: " + lastFailure);
    }
    return new AuthResult(expiresAt, authRecord.brokerPassword(), authRecord.gateway());
  }

  private static String[] splitCompactJws(String token) throws AuthenticationException {
    int firstDot = token.indexOf('.');
    if (firstDot <= 0) {
      throw new AuthenticationException("Token is not in compact JWS format");
    }
    int secondDot = token.indexOf('.', firstDot + 1);
    if (secondDot <= firstDot + 1 || secondDot >= token.length() - 1) {
      throw new AuthenticationException("Token is not in compact JWS format");
    }
    if (token.indexOf('.', secondDot + 1) >= 0) {
      throw new AuthenticationException("Token is not in compact JWS format");
    }
    return new String[] {
        token.substring(0, firstDot),
        token.substring(firstDot + 1, secondDot),
        token.substring(secondDot + 1)
    };
  }

  private static byte[] decodeRawBase64Url(String segment, String label)
      throws AuthenticationException {
    for (int i = 0; i < segment.length(); i++) {
      char ch = segment.charAt(i);
      boolean valid = (ch >= 'a' && ch <= 'z')
          || (ch >= 'A' && ch <= 'Z')
          || (ch >= '0' && ch <= '9')
          || ch == '-'
          || ch == '_';
      if (!valid) {
        throw new AuthenticationException("Invalid base64url character in JWS " + label);
      }
    }
    try {
      byte[] decoded = Base64.getUrlDecoder().decode(segment);
      if (decoded.length == 0) {
        throw new AuthenticationException("Empty JWS " + label);
      }
      return decoded;
    } catch (IllegalArgumentException e) {
      throw new AuthenticationException("Malformed base64url JWS " + label, e);
    }
  }

  private static JsonNode parseJsonObject(byte[] bytes, String label)
      throws AuthenticationException {
    try {
      JsonNode node = OBJECT_MAPPER.readTree(bytes);
      if (node == null || !node.isObject()) {
        throw new AuthenticationException("JWS " + label + " is not a JSON object");
      }
      return node;
    } catch (IOException e) {
      throw new AuthenticationException("Invalid JSON in JWS " + label, e);
    }
  }

  private static String requireTextField(JsonNode node, String field, String errorMessage)
      throws AuthenticationException {
    JsonNode value = node.get(field);
    if (value == null || !value.isTextual() || value.asText().isEmpty()) {
      throw new AuthenticationException(errorMessage);
    }
    return value.asText();
  }

  private static Instant requireEpochInstant(JsonNode node, String field)
      throws AuthenticationException {
    JsonNode value = node.get(field);
    if (value == null || !value.isNumber()) {
      throw new AuthenticationException("JWT payload missing numeric '" + field + "'");
    }
    if (!value.canConvertToLong()) {
      throw new AuthenticationException("JWT '" + field + "' value is out of range");
    }
    long epochSeconds = value.longValue();
    if (epochSeconds < Instant.MIN.getEpochSecond()
        || epochSeconds > Instant.MAX.getEpochSecond()) {
      throw new AuthenticationException("JWT '" + field + "' value is out of range");
    }
    try {
      return Instant.ofEpochSecond(epochSeconds);
    } catch (DateTimeException e) {
      throw new AuthenticationException("Invalid JWT '" + field + "' timestamp", e);
    }
  }

  private static void validateTimestamps(Instant issuedAt, Instant expiresAt, Instant now)
      throws AuthenticationException {
    if (!expiresAt.isAfter(issuedAt)) {
      throw new AuthenticationException("JWT 'exp' must be after 'iat'");
    }
    Duration lifetime = Duration.between(issuedAt, expiresAt);
    if (lifetime.compareTo(MAX_TOKEN_LIFETIME) > 0) {
      throw new AuthenticationException(
          "JWT lifetime " + lifetime + " exceeds maximum of " + MAX_TOKEN_LIFETIME);
    }
    if (issuedAt.isAfter(now.plus(CLOCK_SKEW))) {
      throw new AuthenticationException("JWT 'iat' is in the future");
    }
    if (!expiresAt.isAfter(now.minus(CLOCK_SKEW))) {
      throw new AuthenticationException("JWT is expired");
    }
  }

  private static String expectedAlgorithmForKey(PublicKey key) throws AuthenticationException {
    if (key instanceof RSAPublicKey) {
      return "RS256";
    }
    if (key instanceof ECPublicKey ecKey) {
      int orderBits = ecKey.getParams().getOrder().bitLength();
      if (orderBits != P256_ORDER_BITS) {
        throw new AuthenticationException(
            "Unsupported EC curve order " + orderBits + " bits (expected P-256)");
      }
      return "ES256";
    }
    throw new AuthenticationException("Unsupported public key type: " + key.getAlgorithm());
  }

  private static boolean verifySignature(
      PublicKey key, String alg, byte[] signingInput, byte[] signatureBytes)
      throws AuthenticationException {
    try {
      String jcaAlg;
      if ("RS256".equals(alg)) {
        jcaAlg = "SHA256withRSA";
      } else if ("ES256".equals(alg)) {
        if (signatureBytes.length != ES256_P1363_SIG_BYTES) {
          return false;
        }
        jcaAlg = "SHA256withECDSAinP1363Format";
      } else {
        throw new AuthenticationException("Unsupported JWT algorithm: " + alg);
      }
      Signature verifier = Signature.getInstance(jcaAlg);
      verifier.initVerify(key);
      verifier.update(signingInput);
      return verifier.verify(signatureBytes);
    } catch (GeneralSecurityException e) {
      throw new AuthenticationException("Signature verification error: " + e.getMessage(), e);
    }
  }

  /**
   * Checked exception indicating JWT authentication failure.
   */
  public static final class AuthenticationException extends Exception {
    private final boolean transientError;

    public AuthenticationException(String message) {
      this(message, null, false);
    }

    public AuthenticationException(String message, Throwable cause) {
      this(message, cause, false);
    }

    public AuthenticationException(String message, Throwable cause, boolean transientError) {
      super(message, cause);
      this.transientError = transientError;
    }

    public boolean isTransientError() {
      return transientError;
    }
  }
}
