package com.google.udmi.util;

import static com.google.common.base.Preconditions.checkState;
import static com.google.udmi.util.GeneralUtils.sha256;
import static java.lang.String.format;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileReader;
import java.io.InputStream;
import java.io.Reader;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Security;
import java.security.Signature;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import javax.net.SocketFactory;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManagerFactory;
import org.bouncycastle.asn1.ASN1Encodable;
import org.bouncycastle.asn1.ASN1ObjectIdentifier;
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers;
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo;
import org.bouncycastle.asn1.x509.AlgorithmIdentifier;
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo;
import org.bouncycastle.asn1.x9.X9ECParameters;
import org.bouncycastle.asn1.x9.X9ObjectIdentifiers;
import org.bouncycastle.cert.X509CertificateHolder;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.openssl.PEMDecryptorProvider;
import org.bouncycastle.openssl.PEMEncryptedKeyPair;
import org.bouncycastle.openssl.PEMKeyPair;
import org.bouncycastle.openssl.PEMParser;
import org.bouncycastle.openssl.jcajce.JcaPEMKeyConverter;
import org.bouncycastle.openssl.jcajce.JcePEMDecryptorProviderBuilder;
import udmi.schema.EndpointConfiguration.Transport;

/**
 * Manager class for CA-signed SSL certificates.
 */
public class CertManager {

  public static final String TLS_1_2_PROTOCOL = "TLSv1.2";
  public static final String CA_CERT_FILE = "ca.crt";
  private static final String BOUNCY_CASTLE_PROVIDER = "BC";
  private static final String X509_FACTORY = "X.509";
  private static final String X509_ALGORITHM = "X509";
  private static final byte[] KEY_PAIR_PROBE =
      "udmi-cert-key-pair-check".getBytes(StandardCharsets.UTF_8);
  private static final JcaPEMKeyConverter converter;
  private static final JcaPEMKeyConverter jcaKeyConverter = new JcaPEMKeyConverter();

  static {
    if (Security.getProvider(BOUNCY_CASTLE_PROVIDER) == null) {
      Security.addProvider(new BouncyCastleProvider());
    }
    converter = new JcaPEMKeyConverter().setProvider(BOUNCY_CASTLE_PROVIDER);
  }

  private static final String CA_CERT_ALIAS = "ca-certificate";
  private static final String CLIENT_CERT_ALIAS = "certificate";
  private static final String PRIVATE_KEY_ALIAS = "private-key";
  private final File caCrtFile;
  private final File keyFile;
  private final File crtFile;
  private final char[] password;
  private final Transport transport;
  private final String caCertificate;
  private final String clientCertificate;
  private final String clientPrivateKey;

  /**
   * Create a new cert manager for the given site model and configuration.
   */
  public CertManager(File caCrtFile, File clientDir, Transport transport,
      String passString, Consumer<String> logging) {
    this.caCrtFile = caCrtFile;
    this.transport = transport;
    this.caCertificate = null;
    this.clientCertificate = null;
    this.clientPrivateKey = null;

    if (Transport.SSL.equals(transport)) {
      String prefix = keyPrefix(clientDir);
      crtFile = new File(clientDir, prefix + "_private.crt");
      keyFile = new File(clientDir, prefix + "_private.pem");
      this.password = passString.toCharArray();
      logging.accept("CA cert file: " + caCrtFile);
      logging.accept("Device cert file: " + crtFile);
      logging.accept("Private key file: " + keyFile);
      logging.accept("Password sha256 " + sha256(passString).substring(0, 8));
    } else {
      crtFile = null;
      keyFile = null;
      password = null;
    }
  }

  public CertManager(File caCrtFile, File crtFile, File keyFile, Transport transport,
      String passString, Consumer<String> logging) {
    this.caCrtFile = caCrtFile;
    this.crtFile = crtFile;
    this.keyFile = keyFile;
    this.transport = transport;
    this.caCertificate = null;
    this.clientCertificate = null;
    this.clientPrivateKey = null;

    if (Transport.SSL.equals(transport)) {
      this.password = passString == null ? new char[0] : passString.toCharArray();
      logging.accept("CA cert file: " + caCrtFile);
      logging.accept("Device cert file: " + crtFile);
      logging.accept("Private key file: " + keyFile);
    } else {
      this.password = null;
    }
  }

  public CertManager(String caCertificate, String clientCertificate, String clientPrivateKey,
      Transport transport, String passString) {
    caCrtFile = null;
    crtFile = null;
    keyFile = null;
    this.transport = transport;
    this.password = passString.toCharArray();
    this.caCertificate = caCertificate;
    this.clientCertificate = clientCertificate;
    this.clientPrivateKey = clientPrivateKey;
  }

  private String keyPrefix(File clientDir) {
    File rsaCrtFile = new File(clientDir, "rsa_private.crt");
    File ecCrtFile = new File(clientDir, "ec_private.crt");
    checkState(rsaCrtFile.exists() || ecCrtFile.exists(),
        "no .crt found for device in " + clientDir.getAbsolutePath());
    return rsaCrtFile.exists() ? "rsa" : "ec";
  }

  /**
   * Load an X.509 certificate from a PEM/DER file.
   */
  public static X509Certificate loadCertificate(File certFile) throws Exception {
    try (InputStream stream = new FileInputStream(certFile)) {
      return loadCertificate(stream);
    }
  }

  /**
   * Load a PEM-encoded X.509 certificate chain (leaf first, followed by any intermediates).
   *
   * <p>Fails fast if the file contains zero certificates or any non-certificate PEM block.
   */
  public static X509Certificate[] loadCertificateChain(File certFile) throws Exception {
    CertificateFactory certFactory = CertificateFactory.getInstance(X509_FACTORY);
    List<X509Certificate> chain = new ArrayList<>();
    try (Reader reader = new FileReader(certFile, StandardCharsets.UTF_8);
        PEMParser pemParser = new PEMParser(reader)) {
      Object parsed;
      while ((parsed = pemParser.readObject()) != null) {
        if (!(parsed instanceof X509CertificateHolder holder)) {
          throw new CertificateException(
              "Expected only X.509 CERTIFICATE PEM blocks in " + certFile.getAbsolutePath()
                  + " but found " + parsed.getClass().getSimpleName());
        }
        try (InputStream der = new ByteArrayInputStream(holder.getEncoded())) {
          chain.add((X509Certificate) certFactory.generateCertificate(der));
        }
      }
    }
    if (chain.isEmpty()) {
      throw new CertificateException(
          "No X.509 CERTIFICATE block found in " + certFile.getAbsolutePath());
    }
    return chain.toArray(new X509Certificate[0]);
  }

  /**
   * Verifies that {@code privateKey} cryptographically matches {@code leafCert}'s public key.
   */
  public static void validateLeafMatchesPrivateKey(
      X509Certificate leafCert, PrivateKey privateKey, String certLabel, String keyLabel)
      throws Exception {
    PublicKey publicKey = leafCert.getPublicKey();
    String sigAlg;
    if (publicKey instanceof RSAPublicKey) {
      sigAlg = "SHA256withRSA";
    } else if (publicKey instanceof ECPublicKey) {
      sigAlg = "SHA256withECDSA";
    } else {
      throw new IllegalArgumentException(
          "Unsupported TLS leaf certificate key algorithm " + publicKey.getAlgorithm()
              + " in " + certLabel);
    }
    try {
      Signature signer = Signature.getInstance(sigAlg);
      signer.initSign(privateKey);
      signer.update(KEY_PAIR_PROBE);
      byte[] signature = signer.sign();

      Signature verifier = Signature.getInstance(sigAlg);
      verifier.initVerify(publicKey);
      verifier.update(KEY_PAIR_PROBE);
      if (!verifier.verify(signature)) {
        throw new IllegalArgumentException(
            "Private key " + keyLabel + " does not match leaf certificate in " + certLabel
                + " (ensure fullchain.pem puts the leaf certificate first)");
      }
    } catch (GeneralSecurityException e) {
      throw new IllegalArgumentException(
          "Private key " + keyLabel + " does not match leaf certificate in " + certLabel
              + ": " + e.getMessage(), e);
    }
  }

  /**
   * Load an X.509 certificate from PEM text.
   */
  public static X509Certificate loadCertificate(String pemText) throws Exception {
    if (pemText == null || pemText.isBlank()) {
      throw new CertificateException("Certificate PEM content is empty");
    }
    try (InputStream stream = new ByteArrayInputStream(pemText.getBytes(StandardCharsets.UTF_8))) {
      return loadCertificate(stream);
    }
  }

  private static X509Certificate loadCertificate(InputStream certStream) throws Exception {
    CertificateFactory certFactory = CertificateFactory.getInstance(X509_FACTORY);
    try (BufferedInputStream bis = new BufferedInputStream(certStream)) {
      X509Certificate cert = (X509Certificate) certFactory.generateCertificate(bis);
      if (cert == null) {
        throw new CertificateException("No X.509 certificate block found");
      }
      return cert;
    }
  }

  /**
   * Load an unencrypted PEM private key (PKCS#1 or PKCS#8) from a file.
   */
  public static PrivateKey loadPrivateKey(File keyFile) throws Exception {
    return loadPrivateKey(keyFile, null);
  }

  /**
   * Load a PEM private key (PKCS#1, PKCS#8, or encrypted PKCS#1) from a file.
   */
  public static PrivateKey loadPrivateKey(File keyFile, char[] password) throws Exception {
    try (Reader keyReader = new FileReader(keyFile, StandardCharsets.UTF_8)) {
      return loadPrivateKey(keyReader, password, keyFile.getAbsolutePath());
    }
  }

  private static PrivateKey loadPrivateKey(Reader keyReader, char[] password, String sourceLabel)
      throws Exception {
    try (PEMParser pemParser = new PEMParser(keyReader)) {
      ASN1Encodable ecParams = null;
      Object pemObject;
      while ((pemObject = pemParser.readObject()) != null) {
        if (pemObject instanceof ASN1ObjectIdentifier oid) {
          ecParams = oid;
          continue;
        }
        if (pemObject instanceof X9ECParameters params) {
          ecParams = params;
          continue;
        }
        PrivateKeyInfo keyInfo;
        if (pemObject instanceof PEMEncryptedKeyPair keyPair) {
          if (password == null) {
            throw new IllegalArgumentException(
                "Encrypted private key requires password: " + sourceLabel);
          }
          PEMDecryptorProvider decProv = new JcePEMDecryptorProviderBuilder().build(password);
          keyInfo = keyPair.decryptKeyPair(decProv).getPrivateKeyInfo();
        } else if (pemObject instanceof PEMKeyPair keyPair) {
          keyInfo = keyPair.getPrivateKeyInfo();
        } else if (pemObject instanceof PrivateKeyInfo info) {
          keyInfo = info;
        } else {
          throw new RuntimeException(format("Unknown pem file type %s from %s",
              pemObject.getClass().getSimpleName(), sourceLabel));
        }
        if (ecParams != null
            && X9ObjectIdentifiers.id_ecPublicKey.equals(
                keyInfo.getPrivateKeyAlgorithm().getAlgorithm())
            && keyInfo.getPrivateKeyAlgorithm().getParameters() == null) {
          keyInfo = new PrivateKeyInfo(
              new AlgorithmIdentifier(X9ObjectIdentifiers.id_ecPublicKey, ecParams),
              keyInfo.parsePrivateKey());
        }
        return converter.getPrivateKey(keyInfo);
      }
      throw new IllegalArgumentException("No PEM key block found in " + sourceLabel);
    }
  }

  /**
   * Load a raw PEM public key ({@code PUBLIC KEY} / SubjectPublicKeyInfo block) as a JCA
   * {@link PublicKey}.
   */
  public static PublicKey loadPublicKey(String pemText) throws Exception {
    if (pemText == null || pemText.isBlank()) {
      throw new IllegalArgumentException("Public key PEM content is empty");
    }
    try (PEMParser pemParser = new PEMParser(new StringReader(pemText))) {
      Object pemObject = pemParser.readObject();
      if (!(pemObject instanceof SubjectPublicKeyInfo spki)) {
        String found = pemObject == null ? "none" : pemObject.getClass().getSimpleName();
        throw new IllegalArgumentException(
            "Expected PUBLIC KEY PEM block but found " + found);
      }
      X509EncodedKeySpec keySpec = new X509EncodedKeySpec(spki.getEncoded());
      String oid = spki.getAlgorithm().getAlgorithm().getId();
      if (X9ObjectIdentifiers.id_ecPublicKey.getId().equals(oid)) {
        return KeyFactory.getInstance("EC").generatePublic(keySpec);
      }
      if (PKCSObjectIdentifiers.rsaEncryption.getId().equals(oid)) {
        return KeyFactory.getInstance("RSA").generatePublic(keySpec);
      }
      return jcaKeyConverter.getPublicKey(spki);
    }
  }

  /**
   * Get a certificate-backed socket factory.
   */
  public SSLSocketFactory getCertSocketFactory() throws Exception {
    final X509Certificate caCert = caCrtFile != null
        ? loadCertificate(caCrtFile)
        : loadCertificate(caCertificate);
    final X509Certificate clientCert = crtFile != null
        ? loadCertificate(crtFile)
        : loadCertificate(clientCertificate);
    final PrivateKey privateKey;
    if (keyFile != null) {
      privateKey = loadPrivateKey(keyFile, password);
    } else {
      try (Reader keyReader = new StringReader(clientPrivateKey)) {
        privateKey = loadPrivateKey(keyReader, password, "");
      }
    }

    KeyStore caKeyStore = KeyStore.getInstance(KeyStore.getDefaultType());
    caKeyStore.load(null, null);
    caKeyStore.setCertificateEntry(CA_CERT_ALIAS, caCert);
    TrustManagerFactory trustManagerFactory = TrustManagerFactory.getInstance(X509_ALGORITHM);
    trustManagerFactory.init(caKeyStore);

    KeyStore clientKeyStore = KeyStore.getInstance(KeyStore.getDefaultType());
    clientKeyStore.load(null, null);
    clientKeyStore.setCertificateEntry(CLIENT_CERT_ALIAS, clientCert);
    clientKeyStore.setKeyEntry(PRIVATE_KEY_ALIAS, privateKey, password,
        new java.security.cert.Certificate[]{clientCert});
    KeyManagerFactory keyManagerFactory = KeyManagerFactory.getInstance(
        KeyManagerFactory.getDefaultAlgorithm());
    keyManagerFactory.init(clientKeyStore, password);

    SSLContext context = SSLContext.getInstance(TLS_1_2_PROTOCOL);
    context.init(keyManagerFactory.getKeyManagers(), trustManagerFactory.getTrustManagers(), null);

    return context.getSocketFactory();
  }

  /**
   * Get a socket factory appropriate for the configuration.
   */
  public SocketFactory getSocketFactory() {
    try {
      if (!Transport.SSL.equals(transport)) {
        if (Transport.TCP.equals(transport)) {
          return SocketFactory.getDefault();
        }
        return SSLSocketFactory.getDefault();
      }
      return getCertSocketFactory();
    } catch (Exception e) {
      throw new RuntimeException("While creating SSL socket factory", e);
    }
  }
}
