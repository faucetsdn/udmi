package com.google.bos.udmi.service.proxy;

import java.io.IOException;
import java.io.Reader;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPublicKey;
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo;
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo;
import org.bouncycastle.cert.X509CertificateHolder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.openssl.PEMKeyPair;
import org.bouncycastle.openssl.PEMParser;
import org.bouncycastle.openssl.jcajce.JcaPEMKeyConverter;

/**
 * Parses PEM-encoded device credentials and TLS certificates/keys with strict UDMI auth_type
 * enforcement matching {@code LocalDevice}.
 */
public final class PemKeyParser {

  private static final int P256_ORDER_BITS = 256;
  private static final JcaPEMKeyConverter KEY_CONVERTER = new JcaPEMKeyConverter();
  private static final JcaX509CertificateConverter CERT_CONVERTER =
      new JcaX509CertificateConverter();

  private PemKeyParser() {}

  /**
   * Parses a PEM public key or X.509 certificate strictly matching the registered UDMI
   * {@code authType} ({@code RS256}, {@code RS256_X509}, {@code ES256}, {@code ES256_X509}).
   *
   * <p>For {@code *_X509} auth types, an X.509 {@code CERTIFICATE} PEM block is strictly required;
   * raw {@code PUBLIC KEY} blocks are rejected. For non-X.509 auth types, a {@code PUBLIC KEY}
   * PEM block is strictly required.
   */
  public static PublicKey parsePublicKeyForAuthType(String pemText, String authType)
      throws PemParseException {
    if (pemText == null || pemText.isBlank()) {
      throw new PemParseException("Credential PEM content is empty");
    }
    if (authType == null || authType.isBlank()) {
      throw new PemParseException("Credential auth_type is missing");
    }

    boolean expectCert;
    boolean expectRsa;
    switch (authType) {
      case "RS256":
        expectCert = false;
        expectRsa = true;
        break;
      case "RS256_X509":
        expectCert = true;
        expectRsa = true;
        break;
      case "ES256":
        expectCert = false;
        expectRsa = false;
        break;
      case "ES256_X509":
        expectCert = true;
        expectRsa = false;
        break;
      default:
        throw new PemParseException("Unsupported auth_type: " + authType);
    }

    Object parsed = parseSinglePemObject(new StringReader(pemText), authType);
    PublicKey key;
    if (expectCert) {
      if (!(parsed instanceof X509CertificateHolder holder)) {
        throw new PemParseException(
            "Expected X.509 CERTIFICATE PEM block for " + authType + " but found "
                + parsed.getClass().getSimpleName());
      }
      try {
        key = CERT_CONVERTER.getCertificate(holder).getPublicKey();
      } catch (CertificateException e) {
        throw new PemParseException("Failed to convert X.509 certificate: " + e.getMessage(), e);
      }
    } else {
      if (!(parsed instanceof SubjectPublicKeyInfo spki)) {
        throw new PemParseException(
            "Expected PUBLIC KEY PEM block for " + authType + " but found "
                + parsed.getClass().getSimpleName());
      }
      try {
        key = KEY_CONVERTER.getPublicKey(spki);
      } catch (IOException e) {
        throw new PemParseException("Failed to convert public key: " + e.getMessage(), e);
      }
    }

    validateKeyType(key, expectRsa, authType);
    return key;
  }

  /**
   * Parses a PEM-encoded X.509 certificate file.
   */
  public static X509Certificate loadCertificate(Path certPath) throws PemParseException {
    try (Reader reader = Files.newBufferedReader(certPath, StandardCharsets.UTF_8)) {
      Object parsed = parseSinglePemObject(reader, certPath.toString());
      if (parsed instanceof X509CertificateHolder holder) {
        return CERT_CONVERTER.getCertificate(holder);
      }
      throw new PemParseException("No X.509 CERTIFICATE block found in " + certPath);
    } catch (IOException | CertificateException e) {
      throw new PemParseException(
          "Failed to load certificate from " + certPath + ": " + e.getMessage(), e);
    }
  }

  /**
   * Parses a PEM-encoded private key in either PKCS#1 ({@code RSA/EC PRIVATE KEY}) or PKCS#8
   * ({@code PRIVATE KEY}) format.
   */
  public static PrivateKey loadPrivateKey(Path keyPath) throws PemParseException {
    try (Reader reader = Files.newBufferedReader(keyPath, StandardCharsets.UTF_8)) {
      Object parsed = parseSinglePemObject(reader, keyPath.toString());
      if (parsed instanceof PEMKeyPair keyPair) {
        return KEY_CONVERTER.getKeyPair(keyPair).getPrivate();
      }
      if (parsed instanceof PrivateKeyInfo keyInfo) {
        return KEY_CONVERTER.getPrivateKey(keyInfo);
      }
      throw new PemParseException("No supported PRIVATE KEY block found in " + keyPath);
    } catch (IOException e) {
      throw new PemParseException(
          "Failed to load private key from " + keyPath + ": " + e.getMessage(), e);
    }
  }

  private static Object parseSinglePemObject(Reader reader, String label) throws PemParseException {
    try (PEMParser parser = new PEMParser(reader)) {
      Object parsed = parser.readObject();
      if (parsed == null) {
        throw new PemParseException("No PEM block found for " + label);
      }
      return parsed;
    } catch (IOException e) {
      throw new PemParseException("Failed to parse PEM for " + label + ": " + e.getMessage(), e);
    }
  }

  private static void validateKeyType(PublicKey key, boolean expectRsa, String authType)
      throws PemParseException {
    if (expectRsa) {
      if (!(key instanceof RSAPublicKey)) {
        throw new PemParseException(
            "Expected RSA public key for " + authType + " but found " + key.getAlgorithm());
      }
      return;
    }
    if (!(key instanceof ECPublicKey ecKey)) {
      throw new PemParseException(
          "Expected EC public key for " + authType + " but found " + key.getAlgorithm());
    }
    int orderBits = ecKey.getParams().getOrder().bitLength();
    if (orderBits != P256_ORDER_BITS) {
      throw new PemParseException(
          "Unsupported EC curve order " + orderBits + " bits for " + authType
              + " (expected P-256)");
    }
  }

  /**
   * Checked exception indicating invalid or mismatched PEM credential data.
   */
  public static final class PemParseException extends Exception {
    public PemParseException(String message) {
      super(message);
    }

    public PemParseException(String message, Throwable cause) {
      super(message, cause);
    }
  }
}
