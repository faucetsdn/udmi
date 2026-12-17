package com.google.bos.udmi.service.core;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.bos.udmi.service.core.UufiAuthenticator.IssuedToken;
import com.google.bos.udmi.service.core.UufiAuthenticator.Status;
import com.google.bos.udmi.service.core.UufiAuthenticator.VerificationOutcome;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link UufiAuthenticator}.
 */
public class UufiAuthenticatorTest {

  private static final byte[] KEY_A =
      "0123456789abcdef0123456789abcdef".getBytes(UTF_8);
  private static final byte[] KEY_B =
      "fedcba9876543210fedcba9876543210".getBytes(UTF_8);
  private static final Instant T0 = Instant.parse("2026-12-17T00:00:00Z");

  @Test
  public void canonicalPrincipalAndSlugRoundTrip() {
    assertTrue(UufiAuthenticator.isCanonicalPrincipal("building_orchestrator"));
    assertTrue(UufiAuthenticator.isCanonicalPrincipal("gummi_prod_2"));
    assertTrue(UufiAuthenticator.isCanonicalPrincipal("app@project.iam.gserviceaccount.com"));
    assertTrue(UufiAuthenticator.isCanonicalPrincipal("my-svc_1.a@sub.example.com"));

    assertFalse(UufiAuthenticator.isCanonicalPrincipal(null));
    assertFalse(UufiAuthenticator.isCanonicalPrincipal(""));
    assertFalse(UufiAuthenticator.isCanonicalPrincipal("Upper_Case"));
    assertFalse(UufiAuthenticator.isCanonicalPrincipal("1leading_digit"));
    assertFalse(UufiAuthenticator.isCanonicalPrincipal("double__underscore"));
    assertFalse(UufiAuthenticator.isCanonicalPrincipal("trailing_"));
    assertFalse(UufiAuthenticator.isCanonicalPrincipal("kebab-case"));
    assertFalse(UufiAuthenticator.isCanonicalPrincipal("user@"));
    assertFalse(UufiAuthenticator.isCanonicalPrincipal("user@nodot"));
    assertFalse(UufiAuthenticator.isCanonicalPrincipal("App@example.com"));
    assertFalse(UufiAuthenticator.isCanonicalPrincipal("app+tag@example.com"));
    assertFalse(UufiAuthenticator.isCanonicalPrincipal("/org/reg/client"));
    assertFalse(UufiAuthenticator.isCanonicalPrincipal("app~example.com"));
    assertFalse(UufiAuthenticator.isCanonicalPrincipal("a".repeat(129)));

    assertEquals("building_orchestrator", UufiAuthenticator.toSlug("building_orchestrator"));
    assertEquals("app~project.iam.gserviceaccount.com",
        UufiAuthenticator.toSlug("app@project.iam.gserviceaccount.com"));
    assertEquals("building_orchestrator", UufiAuthenticator.fromSlug("building_orchestrator"));
    assertEquals("app@project.iam.gserviceaccount.com",
        UufiAuthenticator.fromSlug("app~project.iam.gserviceaccount.com"));

    assertThrows(IllegalArgumentException.class,
        () -> UufiAuthenticator.fromSlug("app@example.com"));
    assertThrows(IllegalArgumentException.class,
        () -> UufiAuthenticator.fromSlug("a~b~example.com"));
    assertThrows(IllegalArgumentException.class,
        () -> UufiAuthenticator.fromSlug("Bad_Slug"));
    assertThrows(IllegalArgumentException.class,
        () -> UufiAuthenticator.toSlug("bad-principal"));
  }

  @Test
  public void keyValidationFailsFast() {
    Clock clock = Clock.fixed(T0, ZoneOffset.UTC);
    assertThrows(IllegalArgumentException.class,
        () -> new UufiAuthenticator(new byte[31], clock));
    assertThrows(IllegalArgumentException.class,
        () -> UufiAuthenticator.fromBase64("not!valid!base64", clock));
    String shortB64 = Base64.getEncoder().encodeToString(new byte[16]);
    assertThrows(IllegalArgumentException.class,
        () -> UufiAuthenticator.fromBase64(shortB64, clock));
    String validB64 = Base64.getEncoder().encodeToString(KEY_A);
    UufiAuthenticator auth = UufiAuthenticator.fromBase64(validB64, clock);
    assertEquals(Status.VALID,
        auth.verify(auth.mint("registrar").token(), "registrar").status());
  }

  @Test
  public void mintVerifySkewExpiryAndTampering() throws Exception {
    String principal = "app@project.iam.gserviceaccount.com";
    UufiAuthenticator minter = new UufiAuthenticator(KEY_A, Clock.fixed(T0, ZoneOffset.UTC));
    IssuedToken issued = minter.mint(principal);
    assertTrue(issued.token().length() <= UufiAuthenticator.MAX_TOKEN_LENGTH);
    assertEquals(T0.plus(Duration.ofHours(24)), issued.expiresAt().toInstant());

    // Valid at issuance and right at exp + 30s skew boundary
    assertEquals(Status.VALID, minter.verify(issued.token(), principal).status());
    UufiAuthenticator atSkewEdge = new UufiAuthenticator(
        KEY_A, Clock.fixed(T0.plus(Duration.ofHours(24)).plusSeconds(30), ZoneOffset.UTC));
    assertEquals(Status.VALID, atSkewEdge.verify(issued.token(), principal).status());

    // Expired at exp + 31s (only when authentic and bound to principal)
    UufiAuthenticator pastExpiry = new UufiAuthenticator(
        KEY_A, Clock.fixed(T0.plus(Duration.ofHours(24)).plusSeconds(31), ZoneOffset.UTC));
    assertEquals(Status.EXPIRED, pastExpiry.verify(issued.token(), principal).status());
    assertEquals(Status.INVALID, pastExpiry.verify(issued.token(), "other_svc").status());

    // Issued in the future beyond 30s skew -> INVALID
    UufiAuthenticator tooEarly = new UufiAuthenticator(
        KEY_A, Clock.fixed(T0.minusSeconds(31), ZoneOffset.UTC));
    assertEquals(Status.INVALID, tooEarly.verify(issued.token(), principal).status());

    // Wrong key, wrong principal, missing, malformed, and oversized -> INVALID (never leaks token)
    UufiAuthenticator otherKey = new UufiAuthenticator(KEY_B, Clock.fixed(T0, ZoneOffset.UTC));
    VerificationOutcome badSig = otherKey.verify(issued.token(), principal);
    assertEquals(Status.INVALID, badSig.status());
    assertFalse(badSig.reason().contains(issued.token()));
    assertEquals(Status.INVALID, minter.verify(issued.token(), "other_svc").status());
    assertEquals(Status.INVALID, minter.verify(null, principal).status());
    assertEquals(Status.INVALID, minter.verify("", principal).status());
    assertEquals(Status.INVALID, minter.verify("not-a-jwt", principal).status());
    assertEquals(Status.INVALID, minter.verify("a".repeat(1025), principal).status());

    // Validly signed token with wrong iss/aud or wrong alg -> INVALID
    long iat = T0.getEpochSecond();
    long exp = iat + 3600;
    String wrongAud = signRaw(KEY_A,
        "{\"alg\":\"HS256\",\"typ\":\"JWT\"}",
        "{\"iss\":\"udmis\",\"aud\":\"other\",\"sub\":\"" + principal
            + "\",\"iat\":" + iat + ",\"exp\":" + exp + "}");
    assertEquals(Status.INVALID, minter.verify(wrongAud, principal).status());

    String wrongAlg = signRaw(KEY_A,
        "{\"alg\":\"none\",\"typ\":\"JWT\"}",
        "{\"iss\":\"udmis\",\"aud\":\"uufi\",\"sub\":\"" + principal
            + "\",\"iat\":" + iat + ",\"exp\":" + exp + "}");
    assertEquals(Status.INVALID, minter.verify(wrongAlg, principal).status());
  }

  private static String signRaw(byte[] key, String headerJson, String payloadJson)
      throws Exception {
    Base64.Encoder enc = Base64.getUrlEncoder().withoutPadding();
    String input = enc.encodeToString(headerJson.getBytes(UTF_8))
        + "." + enc.encodeToString(payloadJson.getBytes(UTF_8));
    Mac mac = Mac.getInstance("HmacSHA256");
    mac.init(new SecretKeySpec(key, "HmacSHA256"));
    return input + "." + enc.encodeToString(mac.doFinal(input.getBytes(UTF_8)));
  }
}
