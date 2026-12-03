package com.google.bos.udmi.service.proxy;

import static com.google.bos.udmi.service.access.ZanzaraIotAccessProvider.AUTH_KEY_PROPERTY;
import static com.google.bos.udmi.service.access.ZanzaraIotAccessProvider.AUTH_PASSWORD_PROPERTY;
import static com.google.bos.udmi.service.access.ZanzaraIotAccessProvider.AUTH_TYPE_PROPERTY;
import static com.google.bos.udmi.service.access.ZanzaraIotAccessProvider.BLOCKED_PROPERTY;
import static com.google.bos.udmi.service.access.ZanzaraIotAccessProvider.RESOURCE_TYPE_PROPERTY;

import com.google.bos.udmi.service.proxy.PemKeyParser.PemParseException;
import com.google.bos.udmi.service.support.EtcdDataProvider;
import com.google.bos.udmi.service.support.IotDataProvider;
import java.security.PublicKey;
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
    iotAccess.options = appendDefaultQueryTimeout(etcdOptions);
    EtcdDataProvider provider = new EtcdDataProvider(iotAccess);
    if (!provider.isEnabled()) {
      throw new IllegalArgumentException(
          "etcd auth provider cannot start with enabled=false in --etcd_options");
    }
    provider.activate();
    return new EtcdDeviceAuthProvider(provider, true);
  }

  static String appendDefaultQueryTimeout(String etcdOptions) {
    String timeoutOpt =
        EtcdDataProvider.QUERY_TIMEOUT_SEC_KEY + "=" + DEFAULT_AUTH_QUERY_TIMEOUT_SEC;
    if (etcdOptions == null || etcdOptions.isBlank()) {
      return timeoutOpt;
    }
    for (String entry : etcdOptions.split(",")) {
      String trimmed = entry.trim();
      if (trimmed.startsWith(EtcdDataProvider.QUERY_TIMEOUT_SEC_KEY + "=")) {
        return etcdOptions;
      }
    }
    return etcdOptions + "," + timeoutOpt;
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

    PublicKey publicKey;
    try {
      publicKey = PemKeyParser.parsePublicKeyForAuthType(authKey, authType);
    } catch (PemParseException e) {
      throw new AuthLookupException(
          "Invalid credential for " + registryId + "/" + deviceId + ": " + e.getMessage(), e);
    }

    boolean gateway = GATEWAY_RESOURCE_TYPE.equals(properties.get(RESOURCE_TYPE_PROPERTY));
    return new DeviceAuthRecord(List.of(publicKey), false, authPass, gateway);
  }

  @Override
  public void close() {
    if (ownsProvider && dataProvider != null) {
      dataProvider.shutdown();
    }
  }
}
