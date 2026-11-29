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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.bos.udmi.bridgehead.proxy.JwtAuthenticator.AuthResult;
import com.google.bos.udmi.bridgehead.proxy.JwtAuthenticator.AuthenticationException;
import java.io.IOException;
import java.io.StringWriter;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Date;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.cert.X509CertificateHolder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.openssl.jcajce.JcaPEMWriter;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for {@link SiteModelKeyLoader} and {@link JwtAuthenticator}.
 */
class JwtAuthenticatorTest {

  private static final Instant FIXED_NOW = Instant.parse("2026-11-27T12:00:00Z");
  private static final Clock FIXED_CLOCK = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);
  private static final String PROJECT = "test-project";
  private static final String REGISTRY = "ZZ-TRI-FECTA";

  @TempDir
  Path siteDir;

  private JwtAuthenticator authenticator;

  @BeforeEach
  void setUp() throws IOException {
    Files.writeString(
        siteDir.resolve("cloud_iot_config.json"),
        "{\"registry_id\": \"" + REGISTRY + "\", \"cloud_region\": \"us-central1\"}");
    authenticator = new JwtAuthenticator(
        new SiteModelKeyLoader(siteDir)::loadDevicePublicKeys, FIXED_CLOCK);
  }

  @Test
  void verifiesRs256PublicKey() throws Exception {
    KeyPair kp = generateRsaKeyPair();
    writeDevice(siteDir, "DDC-RSA", "RS256", "rsa_public.pem", toPem(kp.getPublic()));

    Instant exp = FIXED_NOW.plusSeconds(3600);
    String jwt = signJwt("RS256", kp.getPrivate(), PROJECT, FIXED_NOW, exp);

    AuthResult result = authenticator.authenticate(jwt, PROJECT, REGISTRY, "DDC-RSA");
    assertEquals(exp, result.expiresAt());
  }

  @Test
  void verifiesRs256X509CertAndPublicKeyFallback() throws Exception {
    KeyPair certKp = generateRsaKeyPair();
    X509Certificate cert = selfSignCert(certKp, "SHA256withRSA", "CN=DDC-CERT");
    writeDevice(siteDir, "DDC-CERT", "RS256_X509", "rsa_cert.pem", toPem(cert));

    String jwt = signJwt("RS256", certKp.getPrivate(), PROJECT,
        FIXED_NOW, FIXED_NOW.plusSeconds(1800));
    authenticator.authenticate(jwt, PROJECT, REGISTRY, "DDC-CERT");

    // Matches lab models (e.g. DISTECH-APEX) declaring RS256_X509 with rsa_public.pem on disk.
    KeyPair pubKp = generateRsaKeyPair();
    writeDevice(siteDir, "DDC-PUB-FALLBACK", "RS256_X509", "rsa_public.pem",
        toPem(pubKp.getPublic()));
    String jwt2 = signJwt("RS256", pubKp.getPrivate(), PROJECT,
        FIXED_NOW, FIXED_NOW.plusSeconds(1800));
    authenticator.authenticate(jwt2, PROJECT, REGISTRY, "DDC-PUB-FALLBACK");
  }

  @Test
  void verifiesEs256PublicKeyAndX509Cert() throws Exception {
    KeyPair ecKp = generateEcKeyPair();
    writeDevice(siteDir, "GAT-EC", "ES256", "ec_public.pem", toPem(ecKp.getPublic()));

    String jwt = signJwt("ES256", ecKp.getPrivate(), PROJECT,
        FIXED_NOW, FIXED_NOW.plusSeconds(3600));
    authenticator.authenticate(jwt, PROJECT, REGISTRY, "GAT-EC");

    KeyPair ecCertKp = generateEcKeyPair();
    X509Certificate ecCert = selfSignCert(ecCertKp, "SHA256withECDSA", "CN=GAT-EC-CERT");
    writeDevice(siteDir, "GAT-EC-CERT", "ES256_X509", "ec_cert.pem", toPem(ecCert));

    String jwtCert = signJwt("ES256", ecCertKp.getPrivate(), PROJECT,
        FIXED_NOW, FIXED_NOW.plusSeconds(3600));
    authenticator.authenticate(jwtCert, PROJECT, REGISTRY, "GAT-EC-CERT");
  }

  @Test
  void verifiesRotatedSecondKey() throws Exception {
    KeyPair oldKp = generateRsaKeyPair();
    KeyPair newKp = generateRsaKeyPair();
    Path devDir = writeDevice(siteDir, "DDC-ROT", "RS256", "rsa_public.pem",
        toPem(oldKp.getPublic()));
    Files.writeString(devDir.resolve("rsa2_public.pem"), toPem(newKp.getPublic()));

    String jwt = signJwt("RS256", newKp.getPrivate(), PROJECT,
        FIXED_NOW, FIXED_NOW.plusSeconds(3600));
    authenticator.authenticate(jwt, PROJECT, REGISTRY, "DDC-ROT");
  }

  @Test
  void rejectsWrongAudienceExpiredFutureAndExcessiveLifetime() throws Exception {
    KeyPair kp = generateRsaKeyPair();
    writeDevice(siteDir, "DDC-1", "RS256", "rsa_public.pem", toPem(kp.getPublic()));

    String badAud = signJwt("RS256", kp.getPrivate(), "other-project",
        FIXED_NOW, FIXED_NOW.plusSeconds(3600));
    assertThrows(AuthenticationException.class,
        () -> authenticator.authenticate(badAud, PROJECT, REGISTRY, "DDC-1"));

    String expired = signJwt("RS256", kp.getPrivate(), PROJECT,
        FIXED_NOW.minusSeconds(3600), FIXED_NOW.minusSeconds(700));
    assertThrows(AuthenticationException.class,
        () -> authenticator.authenticate(expired, PROJECT, REGISTRY, "DDC-1"));

    String futureIat = signJwt("RS256", kp.getPrivate(), PROJECT,
        FIXED_NOW.plusSeconds(700), FIXED_NOW.plusSeconds(1200));
    assertThrows(AuthenticationException.class,
        () -> authenticator.authenticate(futureIat, PROJECT, REGISTRY, "DDC-1"));

    String tooLong = signJwt("RS256", kp.getPrivate(), PROJECT,
        FIXED_NOW, FIXED_NOW.plusSeconds(86401));
    assertThrows(AuthenticationException.class,
        () -> authenticator.authenticate(tooLong, PROJECT, REGISTRY, "DDC-1"));
  }

  @Test
  void rejectsWrongKeyAlgorithmConfusionAndRegistryMismatch() throws Exception {
    KeyPair registeredKp = generateRsaKeyPair();
    KeyPair attackerKp = generateRsaKeyPair();
    writeDevice(siteDir, "DDC-SEC", "RS256", "rsa_public.pem", toPem(registeredKp.getPublic()));

    String wrongKeyJwt = signJwt("RS256", attackerKp.getPrivate(), PROJECT,
        FIXED_NOW, FIXED_NOW.plusSeconds(3600));
    assertThrows(AuthenticationException.class,
        () -> authenticator.authenticate(wrongKeyJwt, PROJECT, REGISTRY, "DDC-SEC"));

    String noneAlgJwt = base64Url("{\"alg\":\"none\"}") + "."
        + base64Url("{\"aud\":\"" + PROJECT + "\",\"iat\":" + FIXED_NOW.getEpochSecond()
            + ",\"exp\":" + FIXED_NOW.plusSeconds(600).getEpochSecond() + "}")
        + "." + base64Url("fake");
    AuthenticationException algEx = assertThrows(AuthenticationException.class,
        () -> authenticator.authenticate(noneAlgJwt, PROJECT, REGISTRY, "DDC-SEC"));
    assertTrue(algEx.getMessage().contains("alg"));

    String validJwt = signJwt("RS256", registeredKp.getPrivate(), PROJECT,
        FIXED_NOW, FIXED_NOW.plusSeconds(3600));
    assertThrows(AuthenticationException.class,
        () -> authenticator.authenticate(validJwt, PROJECT, "WRONG-REGISTRY", "DDC-SEC"));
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

  static X509Certificate selfSignCert(KeyPair kp, String sigAlg, String subjectDn)
      throws Exception {
    Instant now = Instant.now();
    X500Name name = new X500Name(subjectDn);
    JcaX509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(
        name,
        BigInteger.valueOf(now.toEpochMilli()),
        Date.from(now.minusSeconds(60)),
        Date.from(now.plusSeconds(86400)),
        name,
        kp.getPublic());
    ContentSigner signer = new JcaContentSignerBuilder(sigAlg).build(kp.getPrivate());
    X509CertificateHolder holder = builder.build(signer);
    return new JcaX509CertificateConverter().getCertificate(holder);
  }

  static String toPem(Object obj) throws IOException {
    StringWriter sw = new StringWriter();
    try (JcaPEMWriter writer = new JcaPEMWriter(sw)) {
      writer.writeObject(obj);
    }
    return sw.toString();
  }

  static Path writeDevice(
      Path siteDir, String deviceId, String authType, String keyFileName, String pemContent)
      throws IOException {
    Path devDir = siteDir.resolve("devices").resolve(deviceId);
    Files.createDirectories(devDir);
    Files.writeString(
        devDir.resolve("metadata.json"),
        "{\"cloud\": {\"auth_type\": \"" + authType + "\"}}");
    Files.writeString(devDir.resolve(keyFileName), pemContent);
    return devDir;
  }

  static String signJwt(
      String alg, PrivateKey privateKey, String audience, Instant iat, Instant exp)
      throws Exception {
    String header = base64Url("{\"alg\":\"" + alg + "\"}");
    String payload = base64Url(
        "{\"aud\":\"" + audience + "\",\"iat\":" + iat.getEpochSecond()
            + ",\"exp\":" + exp.getEpochSecond() + "}");
    String signingInput = header + "." + payload;

    String jcaAlg = "RS256".equals(alg) ? "SHA256withRSA" : "SHA256withECDSAinP1363Format";
    Signature sig = Signature.getInstance(jcaAlg);
    sig.initSign(privateKey);
    sig.update(signingInput.getBytes(StandardCharsets.US_ASCII));
    return signingInput + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(sig.sign());
  }

  private static String base64Url(String text) {
    return Base64.getUrlEncoder().withoutPadding()
        .encodeToString(text.getBytes(StandardCharsets.UTF_8));
  }
}
