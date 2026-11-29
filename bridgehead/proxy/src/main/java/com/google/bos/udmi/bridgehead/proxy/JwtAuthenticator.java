/*
 * Copyright 2026 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.bos.udmi.bridgehead.proxy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.bos.udmi.bridgehead.proxy.SiteModelKeyLoader.KeyLoadException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.PublicKey;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;

/**
 * Verifies Cloud IoT Core / UDMI device JWTs (RS256 and ES256) against device public keys loaded
 * from a UDMI site model.
 */
public final class JwtAuthenticator {

  static final Duration MAX_TOKEN_LIFETIME = Duration.ofHours(24);
  static final Duration CLOCK_SKEW = Duration.ofMinutes(10);
  private static final int P256_ORDER_BITS = 256;
  private static final int ES256_P1363_SIG_BYTES = 64;
  private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

  private final KeyProvider keyProvider;
  private final Clock clock;

  /**
   * Resolves verification public keys for a given registry and device.
   */
  @FunctionalInterface
  public interface KeyProvider {
    /**
     * Loads one or more candidate public keys for {@code deviceId} in {@code registryId}.
     */
    List<PublicKey> loadDevicePublicKeys(String registryId, String deviceId)
        throws KeyLoadException;
  }

  /**
   * Successful authentication outcome containing the verified token expiration instant.
   */
  public record AuthResult(Instant expiresAt) {}

  /**
   * Creates an authenticator backed by {@code keyLoader} using the system UTC clock.
   */
  public JwtAuthenticator(SiteModelKeyLoader keyLoader) {
    this(keyLoader::loadDevicePublicKeys, Clock.systemUTC());
  }

  /**
   * Creates an authenticator with an injectable {@link KeyProvider} and {@link Clock}.
   */
  public JwtAuthenticator(KeyProvider keyProvider, Clock clock) {
    this.keyProvider = keyProvider;
    this.clock = clock;
  }

  /**
   * Verifies {@code jwtToken} for {@code (projectId, registryId, deviceId)}.
   *
   * <p>The required signature algorithm (RS256 or ES256) is chosen strictly from the device's
   * registered public key, never from the untrusted token header.
   *
   * @throws AuthenticationException if the token is malformed, expired, has invalid claims, or
   *     fails cryptographic signature verification
   */
  public AuthResult authenticate(
      String jwtToken, String projectId, String registryId, String deviceId)
      throws AuthenticationException {
    if (jwtToken == null || jwtToken.isEmpty()) {
      throw new AuthenticationException("JWT password is missing");
    }

    String[] segments = splitCompactJws(jwtToken);
    byte[] headerBytes = decodeRawBase64Url(segments[0], "header");
    byte[] payloadBytes = decodeRawBase64Url(segments[1], "payload");
    final byte[] signatureBytes = decodeRawBase64Url(segments[2], "signature");

    JsonNode header = parseJsonObject(headerBytes, "header");
    JsonNode payload = parseJsonObject(payloadBytes, "payload");

    final String tokenAlg = requireTextField(header, "alg", "JWT header missing string 'alg'");
    String audience = requireTextField(payload, "aud", "JWT payload missing string 'aud'");
    if (!projectId.equals(audience)) {
      throw new AuthenticationException(
          "JWT audience '" + audience + "' does not match project '" + projectId + "'");
    }

    Instant issuedAt = Instant.ofEpochSecond(requireEpochSeconds(payload, "iat"));
    Instant expiresAt = Instant.ofEpochSecond(requireEpochSeconds(payload, "exp"));
    validateTimestamps(issuedAt, expiresAt, clock.instant());

    List<PublicKey> keys;
    try {
      keys = keyProvider.loadDevicePublicKeys(registryId, deviceId);
    } catch (KeyLoadException e) {
      throw new AuthenticationException("Failed to load device key: " + e.getMessage(), e);
    }
    if (keys == null || keys.isEmpty()) {
      throw new AuthenticationException("No public keys configured for device '" + deviceId + "'");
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
    return new AuthResult(expiresAt);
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

  private static long requireEpochSeconds(JsonNode node, String field)
      throws AuthenticationException {
    JsonNode value = node.get(field);
    if (value == null || !value.isNumber()) {
      throw new AuthenticationException("JWT payload missing numeric '" + field + "'");
    }
    return value.longValue();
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
    public AuthenticationException(String message) {
      super(message);
    }

    public AuthenticationException(String message, Throwable cause) {
      super(message, cause);
    }
  }
}
