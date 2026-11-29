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
import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPublicKey;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo;
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo;
import org.bouncycastle.cert.X509CertificateHolder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.openssl.PEMKeyPair;
import org.bouncycastle.openssl.PEMParser;
import org.bouncycastle.openssl.jcajce.JcaPEMKeyConverter;

/**
 * Loads device JWT verification public keys directly from a UDMI site model directory, and parses
 * PEM certificates/keys (PKCS#1, PKCS#8, PKIX, X.509) for TLS configuration.
 */
public final class SiteModelKeyLoader {

  private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
  private static final JcaPEMKeyConverter KEY_CONVERTER = new JcaPEMKeyConverter();
  private static final JcaX509CertificateConverter CERT_CONVERTER =
      new JcaX509CertificateConverter();

  private static final Map<String, List<String>> CANDIDATE_FILES = Map.of(
      "RS256", List.of("rsa_public.pem", "rsa2_public.pem", "rsa3_public.pem"),
      "RS256_X509", List.of("rsa_cert.pem", "rsa_public.pem", "rsa2_public.pem", "rsa3_public.pem"),
      "ES256", List.of("ec_public.pem", "ec2_public.pem", "ec3_public.pem"),
      "ES256_X509", List.of("ec_cert.pem", "ec_public.pem", "ec2_public.pem", "ec3_public.pem"));

  private final Path siteModelPath;
  private final Path devicesRoot;

  /**
   * Creates a loader rooted at {@code siteModelPath}.
   */
  public SiteModelKeyLoader(Path siteModelPath) {
    this.siteModelPath = siteModelPath.toAbsolutePath().normalize();
    this.devicesRoot = this.siteModelPath.resolve("devices").normalize();
  }

  /**
   * Resolves all verification public keys for {@code deviceId} under {@code registryId}.
   *
   * @throws KeyLoadException if the registry does not match {@code cloud_iot_config.json}, the
   *     device metadata or {@code cloud.auth_type} is missing, or no valid key/cert file exists
   */
  public List<PublicKey> loadDevicePublicKeys(String registryId, String deviceId)
      throws KeyLoadException {
    if (!TopicRewriter.isValidId(registryId) || !TopicRewriter.isValidId(deviceId)) {
      throw new KeyLoadException("Invalid registry or device identifier");
    }

    String configuredRegistry = readConfiguredRegistryId();
    if (!configuredRegistry.equals(registryId)) {
      throw new KeyLoadException(
          "Registry mismatch: client asserted '" + registryId
              + "' but site model configures '" + configuredRegistry + "'");
    }

    Path deviceDir = devicesRoot.resolve(deviceId).normalize();
    if (!deviceDir.startsWith(devicesRoot) || !Files.isDirectory(deviceDir)) {
      throw new KeyLoadException("Device directory not found for '" + deviceId + "'");
    }

    String authType = readDeviceAuthType(deviceDir, deviceId);
    List<String> candidateNames = CANDIDATE_FILES.get(authType);
    if (candidateNames == null) {
      throw new KeyLoadException(
          "Unsupported cloud.auth_type '" + authType + "' for device '" + deviceId + "'");
    }

    boolean expectRsa = authType.startsWith("RS");
    List<PublicKey> keys = new ArrayList<>();
    for (String fileName : candidateNames) {
      Path candidate = deviceDir.resolve(fileName);
      if (!Files.isRegularFile(candidate)) {
        continue;
      }
      PublicKey publicKey = loadPublicKey(candidate);
      validateKeyMatchesAuthType(publicKey, expectRsa, authType, candidate);
      keys.add(publicKey);
    }

    if (keys.isEmpty()) {
      throw new KeyLoadException(
          "No verification key/cert file found in '" + deviceDir
              + "' for auth_type '" + authType + "' (checked " + candidateNames + ")");
    }
    return List.copyOf(keys);
  }

  private String readConfiguredRegistryId() throws KeyLoadException {
    Path configPath = siteModelPath.resolve("cloud_iot_config.json");
    if (!Files.isRegularFile(configPath)) {
      throw new KeyLoadException("Site config not found: " + configPath);
    }
    try {
      JsonNode root = OBJECT_MAPPER.readTree(configPath.toFile());
      String registryId = root.path("registry_id").asText("");
      if (registryId.isBlank()) {
        throw new KeyLoadException("registry_id is missing in " + configPath);
      }
      return registryId;
    } catch (IOException e) {
      throw new KeyLoadException("Failed to parse " + configPath + ": " + e.getMessage(), e);
    }
  }

  private String readDeviceAuthType(Path deviceDir, String deviceId) throws KeyLoadException {
    Path metadataPath = deviceDir.resolve("metadata.json");
    if (!Files.isRegularFile(metadataPath)) {
      throw new KeyLoadException("metadata.json not found for device '" + deviceId + "'");
    }
    try {
      JsonNode root = OBJECT_MAPPER.readTree(metadataPath.toFile());
      String authType = root.path("cloud").path("auth_type").asText("");
      if (authType.isBlank()) {
        throw new KeyLoadException(
            "cloud.auth_type is missing in " + metadataPath + " for device '" + deviceId + "'");
      }
      return authType;
    } catch (IOException e) {
      throw new KeyLoadException("Failed to parse " + metadataPath + ": " + e.getMessage(), e);
    }
  }

  private static void validateKeyMatchesAuthType(
      PublicKey key, boolean expectRsa, String authType, Path source) throws KeyLoadException {
    if (expectRsa && !(key instanceof RSAPublicKey)) {
      throw new KeyLoadException(
          "Expected RSA public key for " + authType + " in " + source
              + " but found " + key.getAlgorithm());
    }
    if (!expectRsa && !(key instanceof ECPublicKey)) {
      throw new KeyLoadException(
          "Expected EC public key for " + authType + " in " + source
              + " but found " + key.getAlgorithm());
    }
  }

  /**
   * Parses a PEM-encoded public key ({@code PUBLIC KEY} / {@code RSA PUBLIC KEY}) or X.509
   * certificate ({@code CERTIFICATE}) into a JCA {@link PublicKey}.
   */
  public static PublicKey loadPublicKey(Path pemPath) throws KeyLoadException {
    try (Reader reader = Files.newBufferedReader(pemPath, StandardCharsets.UTF_8);
         PEMParser parser = new PEMParser(reader)) {
      Object parsed = parser.readObject();
      if (parsed == null) {
        throw new KeyLoadException("No PEM block found in " + pemPath);
      }
      if (parsed instanceof X509CertificateHolder holder) {
        return CERT_CONVERTER.getCertificate(holder).getPublicKey();
      }
      if (parsed instanceof SubjectPublicKeyInfo spki) {
        return KEY_CONVERTER.getPublicKey(spki);
      }
      throw new KeyLoadException(
          "Unsupported PEM object type " + parsed.getClass().getSimpleName() + " in " + pemPath);
    } catch (IOException | CertificateException e) {
      throw new KeyLoadException(
          "Failed to load public key from " + pemPath + ": " + e.getMessage(), e);
    }
  }

  /**
   * Parses a PEM-encoded X.509 certificate file.
   */
  public static X509Certificate loadCertificate(Path certPath) throws KeyLoadException {
    try (Reader reader = Files.newBufferedReader(certPath, StandardCharsets.UTF_8);
         PEMParser parser = new PEMParser(reader)) {
      Object parsed = parser.readObject();
      if (parsed instanceof X509CertificateHolder holder) {
        return CERT_CONVERTER.getCertificate(holder);
      }
      throw new KeyLoadException("No X.509 CERTIFICATE block found in " + certPath);
    } catch (IOException | CertificateException e) {
      throw new KeyLoadException(
          "Failed to load certificate from " + certPath + ": " + e.getMessage(), e);
    }
  }

  /**
   * Parses a PEM-encoded private key in either PKCS#1 ({@code RSA/EC PRIVATE KEY}) or PKCS#8
   * ({@code PRIVATE KEY}) format.
   */
  public static PrivateKey loadPrivateKey(Path keyPath) throws KeyLoadException {
    try (Reader reader = Files.newBufferedReader(keyPath, StandardCharsets.UTF_8);
         PEMParser parser = new PEMParser(reader)) {
      Object parsed = parser.readObject();
      if (parsed instanceof PEMKeyPair keyPair) {
        return KEY_CONVERTER.getKeyPair(keyPair).getPrivate();
      }
      if (parsed instanceof PrivateKeyInfo keyInfo) {
        return KEY_CONVERTER.getPrivateKey(keyInfo);
      }
      throw new KeyLoadException("No supported PRIVATE KEY block found in " + keyPath);
    } catch (IOException e) {
      throw new KeyLoadException(
          "Failed to load private key from " + keyPath + ": " + e.getMessage(), e);
    }
  }

  /**
   * Checked exception indicating a site model key/cert loading failure.
   */
  public static final class KeyLoadException extends Exception {
    public KeyLoadException(String message) {
      super(message);
    }

    public KeyLoadException(String message, Throwable cause) {
      super(message, cause);
    }
  }
}
