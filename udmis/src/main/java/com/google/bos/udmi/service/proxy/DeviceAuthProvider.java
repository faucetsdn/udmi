package com.google.bos.udmi.service.proxy;

import java.security.PublicKey;
import java.util.List;

/**
 * Resolves device authentication credentials and authorization metadata for
 * {@link JwtAuthenticator}.
 */
@FunctionalInterface
public interface DeviceAuthProvider extends AutoCloseable {

  /**
   * Loads authentication credentials, blocked status, and upstream broker password for
   * {@code (registryId, deviceId)}.
   */
  DeviceAuthRecord loadDeviceAuth(String registryId, String deviceId) throws AuthLookupException;

  @Override
  default void close() {}

  /**
   * Immutable device authentication record resolved from the registry backing store.
   *
   * <p>{@code publicKeys} is modeled as a list so multi-key rotation can be enabled without
   * changing the authenticator contract.
   */
  record DeviceAuthRecord(
      List<PublicKey> publicKeys,
      boolean blocked,
      String brokerPassword,
      boolean gateway) {

    /**
     * Convenience constructor for non-gateway devices.
     */
    public DeviceAuthRecord(List<PublicKey> publicKeys, boolean blocked, String brokerPassword) {
      this(publicKeys, blocked, brokerPassword, false);
    }

    /**
     * Copies {@code publicKeys} into an immutable list.
     */
    public DeviceAuthRecord {
      publicKeys = publicKeys == null ? List.of() : List.copyOf(publicKeys);
    }
  }

  /**
   * Checked exception indicating a device credential lookup failure.
   */
  final class AuthLookupException extends Exception {
    private final boolean transientError;

    public AuthLookupException(String message) {
      this(message, null, false);
    }

    public AuthLookupException(String message, Throwable cause) {
      this(message, cause, false);
    }

    public AuthLookupException(String message, Throwable cause, boolean transientError) {
      super(message, cause);
      this.transientError = transientError;
    }

    public boolean isTransientError() {
      return transientError;
    }
  }
}
