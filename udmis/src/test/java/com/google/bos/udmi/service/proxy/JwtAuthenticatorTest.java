package com.google.bos.udmi.service.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.bos.udmi.service.proxy.DeviceAuthProvider.AuthLookupException;
import com.google.bos.udmi.service.proxy.DeviceAuthProvider.DeviceAuthRecord;
import com.google.bos.udmi.service.proxy.JwtAuthenticator.AuthResult;
import com.google.bos.udmi.service.proxy.JwtAuthenticator.AuthenticationException;
import com.google.bos.udmi.service.proxy.TopicRewriter.ClientIdentity;
import java.io.StringWriter;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.cert.X509v3CertificateBuilder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.openssl.jcajce.JcaPEMWriter;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link JwtAuthenticator}.
 */
class JwtAuthenticatorTest {

  private static final String PROJECT = "test-project";
  private static final String REGION = "us-central1";
  private static final String REGISTRY = "ZZ-TRI-FECTA";
  private static final Instant FIXED_NOW = Instant.parse("2026-06-01T12:00:00Z");

  private Map<String, DeviceAuthRecord> records;
  private JwtAuthenticator authenticator;

  @BeforeEach
  void setUp() {
    records = new ConcurrentHashMap<>();
    DeviceAuthProvider provider = (reg, dev) -> {
      DeviceAuthRecord record = records.get(reg + "/" + dev);
      if (record == null) {
        throw new AuthLookupException("Device not found: " + reg + "/" + dev);
      }
      return record;
    };
    authenticator = new JwtAuthenticator(
        provider, PROJECT, REGION, Clock.fixed(FIXED_NOW, ZoneOffset.UTC));
  }

  @Test
  void verifiesRs256AndEs256KeysAndRotatedSecondKey() throws Exception {
    KeyPair rsa1 = generateRsaKeyPair();
    KeyPair rsa2 = generateRsaKeyPair();
    KeyPair ec1 = generateEcKeyPair();

    records.put(REGISTRY + "/AHU-1",
        new DeviceAuthRecord(List.of(rsa1.getPublic(), rsa2.getPublic()), false, "pass-1"));
    records.put(REGISTRY + "/GAT-123",
        new DeviceAuthRecord(List.of(ec1.getPublic()), false, "pass-2"));

    Instant exp = FIXED_NOW.plusSeconds(3600);
    String jwtRsa1 = signJwt("RS256", rsa1.getPrivate(), PROJECT, FIXED_NOW, exp);
    AuthResult r1 = authenticator.authenticate(
        jwtRsa1, identity(PROJECT, REGION, REGISTRY, "AHU-1"));
    assertEquals(exp, r1.expiresAt());
    assertEquals("pass-1", r1.brokerPassword());

    String jwtRsa2 = signJwt("RS256", rsa2.getPrivate(), PROJECT, FIXED_NOW, exp);
    AuthResult r2 = authenticator.authenticate(
        jwtRsa2, identity(PROJECT, REGION, REGISTRY, "AHU-1"));
    assertEquals(exp, r2.expiresAt());

    String jwtEc = signJwt("ES256", ec1.getPrivate(), PROJECT, FIXED_NOW, exp);
    AuthResult r3 = authenticator.authenticate(
        jwtEc, identity(PROJECT, REGION, REGISTRY, "GAT-123"));
    assertEquals(exp, r3.expiresAt());
    assertEquals("pass-2", r3.brokerPassword());
  }

  @Test
  void rejectsSelfAttestedOtherProjectWrongRegionWrongAudienceAndBlockedDevice() throws Exception {
    KeyPair rsaKp = generateRsaKeyPair();
    records.put(REGISTRY + "/AHU-1",
        new DeviceAuthRecord(List.of(rsaKp.getPublic()), false, "pass-1"));
    records.put(REGISTRY + "/BLOCKED-1",
        new DeviceAuthRecord(List.of(rsaKp.getPublic()), true, "pass-2"));

    Instant exp = FIXED_NOW.plusSeconds(3600);

    // Self-attested other project in clientId matching JWT aud must still be rejected.
    String prodReplayJwt = signJwt(
        "RS256", rsaKp.getPrivate(), "other-prod-project", FIXED_NOW, exp);
    assertThrows(AuthenticationException.class, () -> authenticator.authenticate(
        prodReplayJwt, identity("other-prod-project", REGION, REGISTRY, "AHU-1")));

    // Wrong cloud region in clientId must be rejected.
    String validJwt = signJwt("RS256", rsaKp.getPrivate(), PROJECT, FIXED_NOW, exp);
    assertThrows(AuthenticationException.class, () -> authenticator.authenticate(
        validJwt, identity(PROJECT, "europe-west1", REGISTRY, "AHU-1")));

    // Wrong JWT aud for valid clientId must be rejected.
    String wrongAud = signJwt("RS256", rsaKp.getPrivate(), "wrong-aud", FIXED_NOW, exp);
    assertThrows(AuthenticationException.class, () -> authenticator.authenticate(
        wrongAud, identity(PROJECT, REGION, REGISTRY, "AHU-1")));

    // Blocked device must be rejected.
    assertThrows(AuthenticationException.class, () -> authenticator.authenticate(
        validJwt, identity(PROJECT, REGION, REGISTRY, "BLOCKED-1")));

    // Unregistered device must be rejected.
    assertThrows(AuthenticationException.class, () -> authenticator.authenticate(
        validJwt, identity(PROJECT, REGION, REGISTRY, "UNREGISTERED-1")));
  }

  @Test
  void rejectsExpiredFutureExcessiveLifetimeAndAlgorithmConfusion() throws Exception {
    final KeyPair rsaKp = generateRsaKeyPair();
    final KeyPair wrongRsaKp = generateRsaKeyPair();
    final KeyPair ecKp = generateEcKeyPair();
    records.put(REGISTRY + "/AHU-1",
        new DeviceAuthRecord(List.of(rsaKp.getPublic()), false, "pass-1"));

    ClientIdentity ahuId = identity(PROJECT, REGION, REGISTRY, "AHU-1");

    // Expired beyond 10-minute skew
    String expired = signJwt("RS256", rsaKp.getPrivate(), PROJECT,
        FIXED_NOW.minusSeconds(7200), FIXED_NOW.minusSeconds(601));
    assertThrows(AuthenticationException.class, () -> authenticator.authenticate(expired, ahuId));

    // Future iat beyond 10-minute skew
    String future = signJwt("RS256", rsaKp.getPrivate(), PROJECT,
        FIXED_NOW.plusSeconds(601), FIXED_NOW.plusSeconds(3600));
    assertThrows(AuthenticationException.class, () -> authenticator.authenticate(future, ahuId));

    // Lifetime > 24 hours
    String tooLong = signJwt("RS256", rsaKp.getPrivate(), PROJECT,
        FIXED_NOW, FIXED_NOW.plusSeconds(86401));
    assertThrows(AuthenticationException.class, () -> authenticator.authenticate(tooLong, ahuId));

    // Wrong signing key
    String wrongKey = signJwt("RS256", wrongRsaKp.getPrivate(), PROJECT,
        FIXED_NOW, FIXED_NOW.plusSeconds(3600));
    assertThrows(AuthenticationException.class, () -> authenticator.authenticate(wrongKey, ahuId));

    // alg: none attack
    String algNone = encodeSegment("{\"alg\":\"none\",\"typ\":\"JWT\"}") + "."
        + encodeSegment("{\"aud\":\"" + PROJECT + "\",\"iat\":" + FIXED_NOW.getEpochSecond()
            + ",\"exp\":" + FIXED_NOW.plusSeconds(3600).getEpochSecond() + "}")
        + ".ZmFrZQ";
    assertThrows(AuthenticationException.class, () -> authenticator.authenticate(algNone, ahuId));

    // ES256 token presented for RSA-registered device
    String wrongAlg = signJwt("ES256", ecKp.getPrivate(), PROJECT,
        FIXED_NOW, FIXED_NOW.plusSeconds(3600));
    assertThrows(AuthenticationException.class, () -> authenticator.authenticate(wrongAlg, ahuId));
  }

  @Test
  void rejectsOutOfRangeEpochClaimsAsNonTransientAuthFailure() throws Exception {
    KeyPair rsaKp = generateRsaKeyPair();
    records.put(REGISTRY + "/AHU-1",
        new DeviceAuthRecord(List.of(rsaKp.getPublic()), false, "pass-1"));
    ClientIdentity ahuId = identity(PROJECT, REGION, REGISTRY, "AHU-1");

    long nowSec = FIXED_NOW.getEpochSecond();
    List<String> outOfRangePayloads = List.of(
        "{\"aud\":\"" + PROJECT + "\",\"iat\":1e30,\"exp\":" + (nowSec + 3600) + "}",
        "{\"aud\":\"" + PROJECT + "\",\"iat\":-1e30,\"exp\":" + (nowSec + 3600) + "}",
        "{\"aud\":\"" + PROJECT + "\",\"iat\":" + nowSec + ",\"exp\":1e30}",
        "{\"aud\":\"" + PROJECT + "\",\"iat\":" + Long.MAX_VALUE
            + ",\"exp\":" + (nowSec + 3600) + "}",
        "{\"aud\":\"" + PROJECT + "\",\"iat\":" + nowSec
            + ",\"exp\":" + Long.MAX_VALUE + "}",
        "{\"aud\":\"" + PROJECT + "\",\"iat\":" + Long.MIN_VALUE
            + ",\"exp\":" + (nowSec + 3600) + "}",
        "{\"aud\":\"" + PROJECT + "\",\"iat\":999999999999999999999999999999,\"exp\":"
            + (nowSec + 3600) + "}");

    for (String payloadJson : outOfRangePayloads) {
      String jwt = signRawJwt("RS256", rsaKp.getPrivate(), payloadJson);
      AuthenticationException ex = assertThrows(
          AuthenticationException.class,
          () -> authenticator.authenticate(jwt, ahuId),
          "Expected AuthenticationException for payload: " + payloadJson);
      assertFalse(ex.isTransientError(),
          "Out-of-range timestamp must be non-transient (0x04) for payload: " + payloadJson);
    }
  }

  static ClientIdentity identity(String project, String region, String registry, String device) {
    String raw = "projects/" + project + "/locations/" + region
        + "/registries/" + registry + "/devices/" + device;
    return TopicRewriter.parseClientId(raw);
  }

  static KeyPair generateRsaKeyPair() throws Exception {
    KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
    gen.initialize(2048);
    return gen.generateKeyPair();
  }

  static KeyPair generateEcKeyPair() throws Exception {
    KeyPairGenerator gen = KeyPairGenerator.getInstance("EC");
    gen.initialize(new ECGenParameterSpec("secp256r1"));
    return gen.generateKeyPair();
  }

  static X509Certificate selfSignCert(KeyPair kp, String sigAlg, String dn) throws Exception {
    return selfSignCert(kp, sigAlg, dn, new GeneralName[0]);
  }

  static X509Certificate selfSignCert(
      KeyPair kp, String sigAlg, String dn, GeneralName... sans) throws Exception {
    Instant now = Instant.now();
    return signCert(dn, kp.getPublic(), dn, kp.getPrivate(), sigAlg,
        now.minusSeconds(60), now.plusSeconds(86400), false, sans);
  }

  static X509Certificate signCert(
      String subjectDn,
      PublicKey subjectKey,
      String issuerDn,
      PrivateKey issuerKey,
      String sigAlg,
      Instant notBefore,
      Instant notAfter,
      boolean isCa) throws Exception {
    return signCert(subjectDn, subjectKey, issuerDn, issuerKey, sigAlg, notBefore, notAfter,
        isCa, new GeneralName[0]);
  }

  static X509Certificate signCert(
      String subjectDn,
      PublicKey subjectKey,
      String issuerDn,
      PrivateKey issuerKey,
      String sigAlg,
      Instant notBefore,
      Instant notAfter,
      boolean isCa,
      GeneralName... sans) throws Exception {
    X509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(
        new X500Name(issuerDn),
        BigInteger.valueOf(System.nanoTime()),
        Date.from(notBefore),
        Date.from(notAfter),
        new X500Name(subjectDn),
        subjectKey);
    builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(isCa));
    if (sans != null && sans.length > 0) {
      builder.addExtension(Extension.subjectAlternativeName, false, new GeneralNames(sans));
    }
    ContentSigner signer = new JcaContentSignerBuilder(sigAlg).build(issuerKey);
    return new JcaX509CertificateConverter().getCertificate(builder.build(signer));
  }

  static String toPem(Object obj) throws Exception {
    StringWriter sw = new StringWriter();
    try (JcaPEMWriter writer = new JcaPEMWriter(sw)) {
      writer.writeObject(obj);
    }
    return sw.toString();
  }

  static String signJwt(
      String alg, PrivateKey key, String audience, Instant iat, Instant exp) throws Exception {
    String payloadJson = "{\"aud\":\"" + audience + "\",\"iat\":" + iat.getEpochSecond()
        + ",\"exp\":" + exp.getEpochSecond() + "}";
    return signRawJwt(alg, key, payloadJson);
  }

  static String signRawJwt(String alg, PrivateKey key, String payloadJson) throws Exception {
    String header = encodeSegment("{\"alg\":\"" + alg + "\",\"typ\":\"JWT\"}");
    String payload = encodeSegment(payloadJson);
    String signingInput = header + "." + payload;
    String jcaAlg = "RS256".equals(alg) ? "SHA256withRSA" : "SHA256withECDSAinP1363Format";
    Signature sig = Signature.getInstance(jcaAlg);
    sig.initSign(key);
    sig.update(signingInput.getBytes(StandardCharsets.US_ASCII));
    String encodedSig = Base64.getUrlEncoder().withoutPadding().encodeToString(sig.sign());
    return signingInput + "." + encodedSig;
  }

  private static String encodeSegment(String json) {
    return Base64.getUrlEncoder().withoutPadding()
        .encodeToString(json.getBytes(StandardCharsets.UTF_8));
  }
}
