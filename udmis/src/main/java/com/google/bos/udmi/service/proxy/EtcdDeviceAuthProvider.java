package com.google.bos.udmi.service.proxy;

import com.google.bos.udmi.service.proxy.PemKeyParser.PemParseException;
import com.google.bos.udmi.service.support.EtcdDataProvider;
import com.google.bos.udmi.service.support.IotDataProvider;
import java.security.PublicKey;
import java.util.List;
import java.util.Map;
import udmi.schema.IotAccess;
import udmi.schema.IotAccess.IotProvider;

/**
 * Resolves device JWT credentials, blocked state, and upstream Mosquitto passwords directly from
 * {@code etcd} using the {@code ZanzaraIotAccessProvider} schema.
 */
public final class EtcdDeviceAuthProvider implements DeviceAuthProvider {

  static final String AUTH_KEY_PROPERTY = "auth_key";
  static final String AUTH_TYPE_PROPERTY = "auth_type";
  static final String AUTH_PASSWORD_PROPERTY = "auth_pass";
  static final String BLOCKED_PROPERTY = "blocked";
  static final String RESOURCE_TYPE_PROPERTY = "resource_type";
  static final String GATEWAY_RESOURCE_TYPE = "GATEWAY";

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
    iotAccess.options = etcdOptions;
    EtcdDataProvider provider = new EtcdDataProvider(iotAccess);
    return new EtcdDeviceAuthProvider(provider, true);
  }

  @Override
  public DeviceAuthRecord loadDeviceAuth(String registryId, String deviceId)
      throws AuthLookupException {
    if (!TopicRewriter.isValidRegistryId(registryId) || !TopicRewriter.isValidDeviceId(deviceId)) {
      throw new AuthLookupException("Invalid registry or device identifier");
    }

    Map<String, String> properties;
    try {
      properties = dataProvider.ref().registry(registryId).device(deviceId).entries();
    } catch (RuntimeException e) {
      throw new AuthLookupException(
          "Failed to query etcd for device " + registryId + "/" + deviceId + ": "
              + e.getMessage(), e);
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
