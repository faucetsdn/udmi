package com.google.bos.udmi.service.core;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.bos.udmi.service.core.UufiAuthenticator.JwksFetcher;
import com.google.bos.udmi.service.core.UufiAuthenticator.JwksResponse;
import com.google.bos.udmi.service.core.UufiAuthenticator.Status;
import com.google.bos.udmi.service.core.UufiAuthenticator.VerificationOutcome;
import com.google.udmi.util.JsonUtil;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for {@link UufiAuthenticator}.
 */
public class UufiAuthenticatorTest {

  private static final String AUDIENCE = "uufi://local";
  private static final String SA_PRINCIPAL = "app@project.iam.gserviceaccount.com";
  private static final String SVC_PRINCIPAL = "building_orchestrator";
  private static final Instant T0 = Instant.parse("2026-12-17T00:00:00Z");
  private static final Base64.Encoder URL_ENCODER = Base64.getUrlEncoder().withoutPadding();
  private static final JwksFetcher FAILING_FETCHER = uri -> {
    throw new AssertionError("Unexpected outbound JWKS fetch: " + uri);
  };

  private static KeyPair keyA;
  private static KeyPair keyB;
  private static KeyPair key1024;

  @BeforeAll
  static void generateKeys() {
    keyA = generateRsaKeyPair(2048);
    keyB = generateRsaKeyPair(2048);
    key1024 = generateRsaKeyPair(1024);
  }

  static KeyPair generateRsaKeyPair(int bits) {
    try {
      KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
      gen.initialize(bits);
      return gen.generateKeyPair();
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  static String toJwksJson(List<Map<String, Object>> keys) {
    try {
      return JsonUtil.OBJECT_MAPPER.writeValueAsString(Map.of("keys", keys));
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  static Map<String, Object> toPublicJwk(String kid, RSAPublicKey pub) {
    Map<String, Object> jwk = new LinkedHashMap<>();
    jwk.put("kty", "RSA");
    jwk.put("use", "sig");
    jwk.put("alg", "RS256");
    jwk.put("kid", kid);
    jwk.put("n", toBase64UrlUnsigned(pub.getModulus()));
    jwk.put("e", toBase64UrlUnsigned(pub.getPublicExponent()));
    return jwk;
  }

  private static String toBase64UrlUnsigned(BigInteger value) {
    byte[] bytes = value.toByteArray();
    if (bytes.length > 1 && bytes[0] == 0) {
      bytes = Arrays.copyOfRange(bytes, 1, bytes.length);
    }
    return URL_ENCODER.encodeToString(bytes);
  }

  static String signJwt(PrivateKey privateKey, String kid, String iss, String aud,
      long iat, long exp) {
    String header = "{\"alg\":\"RS256\",\"typ\":\"JWT\",\"kid\":\"" + kid + "\"}";
    String payload = "{\"iss\":\"" + iss + "\",\"aud\":\"" + aud
        + "\",\"iat\":" + iat + ",\"exp\":" + exp + "}";
    return signRaw(privateKey, header, payload);
  }

  private static String signRaw(PrivateKey privateKey, String headerJson, String payloadJson) {
    try {
      String input = URL_ENCODER.encodeToString(headerJson.getBytes(UTF_8))
          + "." + URL_ENCODER.encodeToString(payloadJson.getBytes(UTF_8));
      Signature signer = Signature.getInstance("SHA256withRSA");
      signer.initSign(privateKey);
      signer.update(input.getBytes(US_ASCII));
      return input + "." + URL_ENCODER.encodeToString(signer.sign());
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  @Test
  public void canonicalPrincipalAndSlugRoundTrip() {
    assertTrue(UufiAuthenticator.isSnakeCasePrincipal("building_orchestrator"));
    assertTrue(UufiAuthenticator.isSnakeCasePrincipal("gummi_prod_2"));
    assertFalse(UufiAuthenticator.isSnakeCasePrincipal(SA_PRINCIPAL));

    assertTrue(UufiAuthenticator.isServiceAccountPrincipal(SA_PRINCIPAL));
    assertTrue(UufiAuthenticator.isServiceAccountPrincipal(
        "12345-compute@developer.gserviceaccount.com"));
    assertTrue(UufiAuthenticator.isServiceAccountPrincipal(
        "my-svc_1.a@sub.proj.iam.gserviceaccount.com"));
    assertFalse(UufiAuthenticator.isServiceAccountPrincipal("my-svc@sub.example.com"));
    assertFalse(UufiAuthenticator.isServiceAccountPrincipal("app@gserviceaccount.com"));
    assertFalse(UufiAuthenticator.isServiceAccountPrincipal("app@evilgserviceaccount.com"));
    assertFalse(UufiAuthenticator.isServiceAccountPrincipal("App@proj.iam.gserviceaccount.com"));

    assertTrue(UufiAuthenticator.isCanonicalPrincipal("building_orchestrator"));
    assertTrue(UufiAuthenticator.isCanonicalPrincipal(SA_PRINCIPAL));
    assertFalse(UufiAuthenticator.isCanonicalPrincipal(null));
    assertFalse(UufiAuthenticator.isCanonicalPrincipal(""));
    assertFalse(UufiAuthenticator.isCanonicalPrincipal("Upper_Case"));
    assertFalse(UufiAuthenticator.isCanonicalPrincipal("1leading_digit"));
    assertFalse(UufiAuthenticator.isCanonicalPrincipal("double__underscore"));
    assertFalse(UufiAuthenticator.isCanonicalPrincipal("trailing_"));
    assertFalse(UufiAuthenticator.isCanonicalPrincipal("kebab-case"));
    assertFalse(UufiAuthenticator.isCanonicalPrincipal("user@"));
    assertFalse(UufiAuthenticator.isCanonicalPrincipal("user@example.com"));
    assertFalse(UufiAuthenticator.isCanonicalPrincipal("app+tag@proj.iam.gserviceaccount.com"));
    assertFalse(UufiAuthenticator.isCanonicalPrincipal("/org/reg/client"));
    assertFalse(UufiAuthenticator.isCanonicalPrincipal("app~project.iam.gserviceaccount.com"));
    assertFalse(UufiAuthenticator.isCanonicalPrincipal("a".repeat(129)));

    assertEquals("building_orchestrator", UufiAuthenticator.toSlug("building_orchestrator"));
    assertEquals("app~project.iam.gserviceaccount.com", UufiAuthenticator.toSlug(SA_PRINCIPAL));
    assertEquals("building_orchestrator", UufiAuthenticator.fromSlug("building_orchestrator"));
    assertEquals(SA_PRINCIPAL,
        UufiAuthenticator.fromSlug("app~project.iam.gserviceaccount.com"));

    assertThrows(IllegalArgumentException.class,
        () -> UufiAuthenticator.fromSlug(SA_PRINCIPAL));
    assertThrows(IllegalArgumentException.class,
        () -> UufiAuthenticator.fromSlug("a~b~project.iam.gserviceaccount.com"));
    assertThrows(IllegalArgumentException.class,
        () -> UufiAuthenticator.fromSlug("app~example.com"));
    assertThrows(IllegalArgumentException.class,
        () -> UufiAuthenticator.fromSlug("Bad_Slug"));
    assertThrows(IllegalArgumentException.class,
        () -> UufiAuthenticator.toSlug("bad-principal"));
  }

  @Test
  public void fromConfigFailsFastOnInvalidInputs(@TempDir Path tempDir) {
    Clock clock = Clock.fixed(T0, ZoneOffset.UTC);

    // Missing audience
    assertThrows(IllegalStateException.class, () -> UufiAuthenticator.fromConfig(
        Map.of(UufiAuthenticator.JWKS_DIR_ENV, tempDir.toString()),
        false, clock, FAILING_FETCHER));

    // Neither allowlist nor JWKS dir
    assertThrows(IllegalStateException.class, () -> UufiAuthenticator.fromConfig(
        Map.of(UufiAuthenticator.AUDIENCE_ENV, AUDIENCE),
        false, clock, FAILING_FETCHER));

    // Pub/Sub requires ALLOWED_PRINCIPALS even if JWKS_DIR is set
    assertThrows(IllegalStateException.class, () -> UufiAuthenticator.fromConfig(
        Map.of(
            UufiAuthenticator.AUDIENCE_ENV, AUDIENCE,
            UufiAuthenticator.JWKS_DIR_ENV, tempDir.toString()),
        true, clock, FAILING_FETCHER));

    // Non-existent JWKS dir
    assertThrows(IllegalStateException.class, () -> UufiAuthenticator.fromConfig(
        Map.of(
            UufiAuthenticator.AUDIENCE_ENV, AUDIENCE,
            UufiAuthenticator.JWKS_DIR_ENV, tempDir.resolve("missing").toString()),
        false, clock, FAILING_FETCHER));

    // Non-SA entry in ALLOWED_PRINCIPALS
    for (String bad : List.of("snake_svc", "user@example.com", SA_PRINCIPAL + ",")) {
      assertThrows(IllegalStateException.class, () -> UufiAuthenticator.fromConfig(
          Map.of(
              UufiAuthenticator.AUDIENCE_ENV, AUDIENCE,
              UufiAuthenticator.ALLOWED_PRINCIPALS_ENV, bad),
          false, clock, FAILING_FETCHER));
    }

    // Invalid MAX_TTL (must be integer in [1, 3599])
    for (String badTtl : List.of("0", "-5", "3600", "7200", "abc")) {
      assertThrows(IllegalStateException.class, () -> UufiAuthenticator.fromConfig(
          Map.of(
              UufiAuthenticator.AUDIENCE_ENV, AUDIENCE,
              UufiAuthenticator.JWKS_DIR_ENV, tempDir.toString(),
              UufiAuthenticator.MAX_TTL_ENV, badTtl),
          false, clock, FAILING_FETCHER));
    }
  }

  @Test
  public void localJwksVerifyRotationDeletionAndValidation(@TempDir Path tempDir)
      throws Exception {
    MutableClock clock = new MutableClock(T0);
    Path jwksFile = tempDir.resolve(SVC_PRINCIPAL + ".jwks.json");
    Files.writeString(jwksFile, toJwksJson(List.of(
        toPublicJwk("kid-a", (RSAPublicKey) keyA.getPublic()))));

    UufiAuthenticator auth = UufiAuthenticator.fromConfig(
        Map.of(
            UufiAuthenticator.AUDIENCE_ENV, AUDIENCE,
            UufiAuthenticator.JWKS_DIR_ENV, tempDir.toString()),
        false, clock, FAILING_FETCHER);

    long iat = T0.getEpochSecond();
    String tokA = signJwt(keyA.getPrivate(), "kid-a", SVC_PRINCIPAL, AUDIENCE, iat, iat + 300);
    String tokB = signJwt(keyB.getPrivate(), "kid-b", SVC_PRINCIPAL, AUDIENCE, iat, iat + 300);
    assertTrue(tokA.length() <= UufiAuthenticator.MAX_TOKEN_LENGTH);

    assertEquals(Status.VALID, auth.verify(tokA, SVC_PRINCIPAL).status());
    assertEquals(Status.INVALID, auth.verify(tokB, SVC_PRINCIPAL).status());
    assertEquals(Status.INVALID, auth.verify(tokA, "unregistered_svc").status());

    // Add kid-b for zero-downtime overlap rotation (bump mtime to ensure immediate reload)
    Files.writeString(jwksFile, toJwksJson(List.of(
        toPublicJwk("kid-a", (RSAPublicKey) keyA.getPublic()),
        toPublicJwk("kid-b", (RSAPublicKey) keyB.getPublic()))));
    Files.setLastModifiedTime(jwksFile, FileTime.from(T0.plusSeconds(10)));
    assertEquals(Status.VALID, auth.verify(tokA, SVC_PRINCIPAL).status());
    assertEquals(Status.VALID, auth.verify(tokB, SVC_PRINCIPAL).status());

    // Remove kid-a
    Files.writeString(jwksFile, toJwksJson(List.of(
        toPublicJwk("kid-b", (RSAPublicKey) keyB.getPublic()))));
    Files.setLastModifiedTime(jwksFile, FileTime.from(T0.plusSeconds(20)));
    assertEquals(Status.INVALID, auth.verify(tokA, SVC_PRINCIPAL).status());
    assertEquals(Status.VALID, auth.verify(tokB, SVC_PRINCIPAL).status());

    // Delete file -> immediately rejected
    Files.delete(jwksFile);
    assertEquals(Status.INVALID, auth.verify(tokB, SVC_PRINCIPAL).status());

    // Reject private key field, 1024-bit RSA, and non-RSA kty
    Map<String, Object> withPrivate = toPublicJwk("kid-a", (RSAPublicKey) keyA.getPublic());
    withPrivate.put("d", "AAAA");
    assertThrows(IllegalArgumentException.class,
        () -> UufiAuthenticator.parseJwks(toJwksJson(List.of(withPrivate))));
    assertThrows(IllegalArgumentException.class,
        () -> UufiAuthenticator.parseJwks(toJwksJson(List.of(
            toPublicJwk("kid-small", (RSAPublicKey) key1024.getPublic())))));
    assertThrows(IllegalArgumentException.class,
        () -> UufiAuthenticator.parseJwks(
            "{\"keys\":[{\"kty\":\"EC\",\"kid\":\"k1\",\"n\":\"AA\",\"e\":\"AQAB\"}]}"));
  }

  @Test
  public void googleJwksAllowlistCachingCooldownAndNoFallback(@TempDir Path tempDir)
      throws Exception {
    MutableClock clock = new MutableClock(T0);
    // Even if a file matching the SA exists in JWKS_DIR, UDMIS must NEVER consult it.
    Files.writeString(tempDir.resolve(SA_PRINCIPAL + ".jwks.json"),
        toJwksJson(List.of(toPublicJwk("kid-a", (RSAPublicKey) keyA.getPublic()))));

    AtomicInteger fetchCount = new AtomicInteger();
    AtomicReference<String> servedJwks = new AtomicReference<>(
        toJwksJson(List.of(toPublicJwk("kid-a", (RSAPublicKey) keyA.getPublic()))));
    AtomicReference<String> servedCacheControl = new AtomicReference<>("public, max-age=600");

    JwksFetcher fetcher = uri -> {
      assertEquals(UufiAuthenticator.GOOGLE_JWKS_URL_PREFIX + SA_PRINCIPAL, uri.toString());
      fetchCount.incrementAndGet();
      String body = servedJwks.get();
      if (body == null) {
        throw new IOException("simulated outage");
      }
      return new JwksResponse(body, servedCacheControl.get());
    };

    UufiAuthenticator auth = UufiAuthenticator.fromConfig(
        Map.of(
            UufiAuthenticator.AUDIENCE_ENV, AUDIENCE,
            UufiAuthenticator.ALLOWED_PRINCIPALS_ENV, SA_PRINCIPAL,
            UufiAuthenticator.JWKS_DIR_ENV, tempDir.toString()),
        true, clock, fetcher);

    long iat = T0.getEpochSecond();
    // Unallowlisted SA rejected with ZERO outbound fetches
    String otherSa = "evil@other.iam.gserviceaccount.com";
    String evilTok = signJwt(keyA.getPrivate(), "kid-a", otherSa, AUDIENCE, iat, iat + 300);
    assertEquals(Status.INVALID, auth.verify(evilTok, otherSa).status());
    assertEquals(0, fetchCount.get());

    // snake_case rejected on Pub/Sub with ZERO outbound fetches
    String svcTok = signJwt(keyA.getPrivate(), "kid-a", SVC_PRINCIPAL, AUDIENCE, iat, iat + 300);
    assertEquals(Status.INVALID, auth.verify(svcTok, SVC_PRINCIPAL).status());
    assertEquals(0, fetchCount.get());

    // Allowlisted SA fetches once and caches for max-age=600s
    String tokA = signJwt(keyA.getPrivate(), "kid-a", SA_PRINCIPAL, AUDIENCE, iat, iat + 900);
    assertEquals(Status.VALID, auth.verify(tokA, SA_PRINCIPAL).status());
    assertEquals(1, fetchCount.get());
    clock.advance(Duration.ofSeconds(30));
    assertEquals(Status.VALID, auth.verify(tokA, SA_PRINCIPAL).status());
    assertEquals(1, fetchCount.get());

    // Unknown kid within 60s cooldown does NOT trigger a refresh
    servedJwks.set(toJwksJson(List.of(
        toPublicJwk("kid-a", (RSAPublicKey) keyA.getPublic()),
        toPublicJwk("kid-b", (RSAPublicKey) keyB.getPublic()))));
    String tokB = signJwt(keyB.getPrivate(), "kid-b", SA_PRINCIPAL, AUDIENCE, iat, iat + 900);
    assertEquals(Status.INVALID, auth.verify(tokB, SA_PRINCIPAL).status());
    assertEquals(1, fetchCount.get());

    // After 60s cooldown, unknown kid triggers exactly one refresh and succeeds
    clock.advance(Duration.ofSeconds(31));
    assertEquals(Status.VALID, auth.verify(tokB, SA_PRINCIPAL).status());
    assertEquals(2, fetchCount.get());

    // Cache-Control clamping
    assertEquals(Duration.ofSeconds(30), UufiAuthenticator.parseCacheControlMaxAge("max-age=5"));
    assertEquals(Duration.ofSeconds(3600),
        UufiAuthenticator.parseCacheControlMaxAge("public, max-age=99999"));
    assertEquals(Duration.ofSeconds(300), UufiAuthenticator.parseCacheControlMaxAge(null));

    // After cache expiry and fetch failure, SA must NOT fall back to local JWKS_DIR
    clock.advance(Duration.ofSeconds(601));
    servedJwks.set(null);
    long iat2 = clock.instant().getEpochSecond();
    String tokA2 = signJwt(keyA.getPrivate(), "kid-a", SA_PRINCIPAL, AUDIENCE, iat2, iat2 + 300);
    assertEquals(Status.INVALID, auth.verify(tokA2, SA_PRINCIPAL).status());
  }

  @Test
  public void claimsSkewMaxTtlExpiryAndTampering(@TempDir Path tempDir) throws Exception {
    MutableClock clock = new MutableClock(T0);
    Files.writeString(tempDir.resolve(SVC_PRINCIPAL + ".jwks.json"),
        toJwksJson(List.of(toPublicJwk("kid-a", (RSAPublicKey) keyA.getPublic()))));
    UufiAuthenticator auth = UufiAuthenticator.fromConfig(
        Map.of(
            UufiAuthenticator.AUDIENCE_ENV, AUDIENCE,
            UufiAuthenticator.JWKS_DIR_ENV, tempDir.toString(),
            UufiAuthenticator.MAX_TTL_ENV, "600"),
        false, clock, FAILING_FETCHER);

    long iat = T0.getEpochSecond();
    String valid = signJwt(keyA.getPrivate(), "kid-a", SVC_PRINCIPAL, AUDIENCE, iat, iat + 300);

    // Valid at issuance and at exp + 30s
    assertEquals(Status.VALID, auth.verify(valid, SVC_PRINCIPAL).status());
    clock.set(T0.plusSeconds(330));
    assertEquals(Status.VALID, auth.verify(valid, SVC_PRINCIPAL).status());

    // EXPIRED at exp + 31s (only when authentic and matching principal)
    clock.set(T0.plusSeconds(331));
    assertEquals(Status.EXPIRED, auth.verify(valid, SVC_PRINCIPAL).status());
    assertEquals(Status.INVALID, auth.verify(valid, "other_svc").status());

    // Future iat within 30s ok; beyond 30s -> INVALID
    clock.set(T0.minusSeconds(30));
    assertEquals(Status.VALID, auth.verify(valid, SVC_PRINCIPAL).status());
    clock.set(T0.minusSeconds(31));
    assertEquals(Status.INVALID, auth.verify(valid, SVC_PRINCIPAL).status());

    clock.set(T0);
    // Exceeds max_ttl (601 > 600) or exp <= iat -> INVALID (even if expired)
    String tooLong = signJwt(keyA.getPrivate(), "kid-a", SVC_PRINCIPAL, AUDIENCE, iat, iat + 601);
    assertEquals(Status.INVALID, auth.verify(tooLong, SVC_PRINCIPAL).status());
    String zeroTtl = signJwt(keyA.getPrivate(), "kid-a", SVC_PRINCIPAL, AUDIENCE, iat, iat);
    assertEquals(Status.INVALID, auth.verify(zeroTtl, SVC_PRINCIPAL).status());

    // Wrong key, wrong aud, wrong iss, wrong alg, wrong typ, missing kid, oversized, non-ASCII
    String wrongKey = signJwt(keyB.getPrivate(), "kid-a", SVC_PRINCIPAL, AUDIENCE, iat, iat + 300);
    VerificationOutcome badSig = auth.verify(wrongKey, SVC_PRINCIPAL);
    assertEquals(Status.INVALID, badSig.status());
    assertFalse(badSig.reason().contains(wrongKey));

    String wrongAud = signJwt(keyA.getPrivate(), "kid-a", SVC_PRINCIPAL, "uufi://other",
        iat, iat + 300);
    assertEquals(Status.INVALID, auth.verify(wrongAud, SVC_PRINCIPAL).status());

    String wrongIss = signJwt(keyA.getPrivate(), "kid-a", "other_svc", AUDIENCE, iat, iat + 300);
    assertEquals(Status.INVALID, auth.verify(wrongIss, SVC_PRINCIPAL).status());

    String payload = "{\"iss\":\"" + SVC_PRINCIPAL + "\",\"aud\":\"" + AUDIENCE
        + "\",\"iat\":" + iat + ",\"exp\":" + (iat + 300) + "}";
    assertEquals(Status.INVALID, auth.verify(
        signRaw(keyA.getPrivate(), "{\"alg\":\"none\",\"typ\":\"JWT\",\"kid\":\"kid-a\"}",
            payload), SVC_PRINCIPAL).status());
    assertEquals(Status.INVALID, auth.verify(
        signRaw(keyA.getPrivate(), "{\"alg\":\"HS256\",\"typ\":\"JWT\",\"kid\":\"kid-a\"}",
            payload), SVC_PRINCIPAL).status());
    assertEquals(Status.INVALID, auth.verify(
        signRaw(keyA.getPrivate(), "{\"alg\":\"RS256\",\"typ\":\"JWS\",\"kid\":\"kid-a\"}",
            payload), SVC_PRINCIPAL).status());
    assertEquals(Status.INVALID, auth.verify(
        signRaw(keyA.getPrivate(), "{\"alg\":\"RS256\",\"typ\":\"JWT\"}",
            payload), SVC_PRINCIPAL).status());
    // Optional typ omitted is allowed
    assertEquals(Status.VALID, auth.verify(
        signRaw(keyA.getPrivate(), "{\"alg\":\"RS256\",\"kid\":\"kid-a\"}",
            payload), SVC_PRINCIPAL).status());

    assertEquals(Status.INVALID, auth.verify(null, SVC_PRINCIPAL).status());
    assertEquals(Status.INVALID, auth.verify("", SVC_PRINCIPAL).status());
    assertEquals(Status.INVALID, auth.verify("not-a-jwt", SVC_PRINCIPAL).status());
    assertEquals(Status.INVALID, auth.verify("a".repeat(1025), SVC_PRINCIPAL).status());
    assertEquals(Status.INVALID, auth.verify("a.b.c" + (char) 0x00e9, SVC_PRINCIPAL).status());
  }

  private static final class MutableClock extends Clock {
    private Instant current;

    MutableClock(Instant initial) {
      this.current = initial;
    }

    void set(Instant instant) {
      this.current = instant;
    }

    void advance(Duration delta) {
      this.current = this.current.plus(delta);
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return current;
    }
  }
}
