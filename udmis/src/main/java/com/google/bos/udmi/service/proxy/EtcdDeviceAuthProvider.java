package com.google.bos.udmi.service.proxy;

import static com.google.bos.udmi.service.access.ZanzaraIotAccessProvider.AUTH_KEY_PROPERTY;
import static com.google.bos.udmi.service.access.ZanzaraIotAccessProvider.AUTH_PASSWORD_PROPERTY;
import static com.google.bos.udmi.service.access.ZanzaraIotAccessProvider.AUTH_TYPE_PROPERTY;
import static com.google.bos.udmi.service.access.ZanzaraIotAccessProvider.BLOCKED_PROPERTY;
import static com.google.bos.udmi.service.access.ZanzaraIotAccessProvider.RESOURCE_TYPE_PROPERTY;

import com.google.bos.udmi.service.support.EtcdDataProvider;
import com.google.bos.udmi.service.support.IotDataProvider;
import com.google.udmi.util.CertManager;
import java.security.PublicKey;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPublicKey;
import java.util.List;
import java.util.Map;
import udmi.schema.CloudModel.Resource_type;
import udmi.schema.IotAccess;
import udmi.schema.IotAccess.IotProvider;

/**
 * Resolves device JWT credentials, blocked state, and upstream Mosquitto passwords directly from
 * {@code etcd} using the {@code ZanzaraIotAccessProvider} schema.
 */
public final class EtcdDeviceAuthProvider implements DeviceAuthProvider {

  static final long DEFAULT_AUTH_QUERY_TIMEOUT_SEC = 8;
  static final List<String> AUTH_PROPERTIES = List.of(
      AUTH_KEY_PROPERTY,
      AUTH_TYPE_PROPERTY,
      AUTH_PASSWORD_PROPERTY,
      BLOCKED_PROPERTY,
      RESOURCE_TYPE_PROPERTY);

  private static final int P256_ORDER_BITS = 256;
  private static final String GATEWAY_RESOURCE_TYPE = Resource_type.GATEWAY.toString();

  private final IotDataProvider dataProvider;
  private final boolean ownsProvider;

  /**
   * Creates a provider backed by an existing {@link IotDataProvider}.
   */
  public EtcdDeviceAuthProvider(IotDataProvider dataProvider, boolean ownsProvider) {
    this.dataProvider = dataProvider;
    this.ownsProvider = ownsProvider;
  }

  /**
   * Connects a new {@link EtcdDataProvider} targeting {@code etcdTarget} with optional
   * comma-separated {@code etcdOptions}.
   */
  public static EtcdDeviceAuthProvider connect(String etcdTarget, String etcdOptions) {
    IotAccess iotAccess = new IotAccess();
    iotAccess.provider = IotProvider.ETCD;
    iotAccess.project_id = etcdTarget;
    iotAccess.options = buildReadOnlyAuthOptions(etcdOptions);
    EtcdDataProvider provider = new EtcdDataProvider(iotAccess);
    if (!provider.isEnabled()) {
      throw new IllegalArgumentException(
          "etcd auth provider cannot start with enabled=false in --etcd_options");
    }
    if (!provider.isReadOnly()) {
      throw new IllegalArgumentException(
          "etcd auth provider requires read_only=true in --etcd_options");
    }
    provider.activate();
    return new EtcdDeviceAuthProvider(provider, true);
  }

  static String buildReadOnlyAuthOptions(String etcdOptions) {
    if (etcdOptions != null && !etcdOptions.isBlank()) {
      for (String entry : etcdOptions.split(",")) {
        String trimmed = entry.trim();
        if (trimmed.startsWith(EtcdDataProvider.READ_ONLY_KEY + "=")) {
          String value = trimmed.substring((EtcdDataProvider.READ_ONLY_KEY + "=").length()).trim();
          if (!"true".equalsIgnoreCase(value)) {
            throw new IllegalArgumentException(
                "etcd auth provider requires read_only=true in --etcd_options");
          }
        }
      }
    }
    String withTimeout = appendOptionIfMissing(
        etcdOptions,
        EtcdDataProvider.QUERY_TIMEOUT_SEC_KEY,
        Long.toString(DEFAULT_AUTH_QUERY_TIMEOUT_SEC));
    return appendOptionIfMissing(withTimeout, EtcdDataProvider.READ_ONLY_KEY, "true");
  }

  private static String appendOptionIfMissing(String existingOptions, String key, String value) {
    String option = key + "=" + value;
    if (existingOptions == null || existingOptions.isBlank()) {
      return option;
    }
    for (String entry : existingOptions.split(",")) {
      if (entry.trim().startsWith(key + "=")) {
        return existingOptions;
      }
    }
    return existingOptions + "," + option;
  }

  @Override
  public DeviceAuthRecord loadDeviceAuth(String registryId, String deviceId)
      throws AuthLookupException {
    if (!TopicRewriter.isValidRegistryId(registryId) || !TopicRewriter.isValidDeviceId(deviceId)) {
      throw new AuthLookupException("Invalid registry or device identifier");
    }

    Map<String, String> properties;
    try {
      properties = dataProvider.ref().registry(registryId).device(deviceId)
          .getEntries(AUTH_PROPERTIES);
    } catch (RuntimeException e) {
      throw new AuthLookupException(
          "Failed to query etcd for device " + registryId + "/" + deviceId + ": "
              + e.getMessage(), e, true);
    }

    if (properties == null || properties.isEmpty()) {
      throw new AuthLookupException(
          "Device '" + deviceId + "' is not registered in registry '" + registryId + "'");
    }

    boolean blocked = "true".equalsIgnoreCase(properties.get(BLOCKED_PROPERTY));
    if (blocked) {
      return new DeviceAuthRecord(List.of(), true, null);
    }

    String authType = properties.get(AUTH_TYPE_PROPERTY);
    if (authType == null || authType.isBlank()) {
      throw new AuthLookupException(
          "Device " + registryId + "/" + deviceId + " is missing '" + AUTH_TYPE_PROPERTY
              + "' in etcd");
    }

    String authKey = properties.get(AUTH_KEY_PROPERTY);
    if (authKey == null || authKey.isBlank()) {
      throw new AuthLookupException(
          "Device " + registryId + "/" + deviceId + " is missing '" + AUTH_KEY_PROPERTY
              + "' in etcd");
    }

    String authPass = properties.get(AUTH_PASSWORD_PROPERTY);
    if (authPass == null || authPass.isBlank()) {
      throw new AuthLookupException(
          "Device " + registryId + "/" + deviceId + " is missing '" + AUTH_PASSWORD_PROPERTY
              + "' in etcd (ensure UDMIS use_password is configured)");
    }

    PublicKey publicKey = parsePublicKeyForAuthType(authKey, authType, registryId, deviceId);

    boolean gateway = GATEWAY_RESOURCE_TYPE.equals(properties.get(RESOURCE_TYPE_PROPERTY));
    return new DeviceAuthRecord(List.of(publicKey), false, authPass, gateway);
  }

  private static PublicKey parsePublicKeyForAuthType(
      String pemText, String authType, String registryId, String deviceId)
      throws AuthLookupException {
    final boolean expectCert;
    final boolean expectRsa;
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
        throw new AuthLookupException(
            "Invalid credential for " + registryId + "/" + deviceId
                + ": Unsupported auth_type: " + authType);
    }

    PublicKey key;
    try {
      key = expectCert
          ? CertManager.loadCertificate(pemText).getPublicKey()
          : CertManager.loadPublicKey(pemText);
    } catch (Exception e) {
      throw new AuthLookupException(
          "Invalid credential for " + registryId + "/" + deviceId + ": " + e.getMessage(), e);
    }

    if (expectRsa) {
      if (!(key instanceof RSAPublicKey)) {
        throw new AuthLookupException(
            "Invalid credential for " + registryId + "/" + deviceId
                + ": Expected RSA public key for " + authType + " but found " + key.getAlgorithm());
      }
      return key;
    }
    if (!(key instanceof ECPublicKey ecKey)) {
      throw new AuthLookupException(
          "Invalid credential for " + registryId + "/" + deviceId
              + ": Expected EC public key for " + authType + " but found " + key.getAlgorithm());
    }
    int orderBits = ecKey.getParams().getOrder().bitLength();
    if (orderBits != P256_ORDER_BITS) {
      throw new AuthLookupException(
          "Invalid credential for " + registryId + "/" + deviceId
              + ": Unsupported EC curve order " + orderBits + " bits for " + authType
              + " (expected P-256)");
    }
    return key;
  }

  @Override
  public void close() {
    if (ownsProvider && dataProvider != null) {
      dataProvider.shutdown();
    }
  }
}
