package com.google.bos.udmi.service.access;

import static com.google.common.base.Preconditions.checkState;
import static java.lang.String.format;

import com.google.bos.udmi.service.pod.UdmiComponent;
import com.google.common.collect.ImmutableMap;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import org.jetbrains.annotations.Nullable;
import udmi.schema.CloudModel;
import udmi.schema.Envelope;
import udmi.schema.Envelope.SubFolder;
import udmi.schema.IotAccess;
import udmi.schema.IotAccess.IotProvider;

/**
 * Interface for things that provide for iot-access controls for connecting to devices.
 */
public interface IotAccessProvider extends UdmiComponent {

  Map<IotProvider, Class<? extends IotAccessBase>> PROVIDERS =
      ImmutableMap.<IotProvider, Class<? extends IotAccessBase>>builder()
          .put(IotProvider.DYNAMIC, DynamicIotAccessProvider.class)
          .put(IotProvider.CLEARBLADE, ClearBladeIotAccessProvider.class)
          .put(IotProvider.PUBSUB, PubSubIotAccessProvider.class)
          .put(IotProvider.ZANZARA, ZanzaraIotAccessProvider.class)
          .put(IotProvider.IMPLICIT, ZanzaraIotAccessProvider.class)
          .put(IotProvider.LOCAL, LocalIotAccessProvider.class)
          .build();

  /**
   * Factory constructor for new instances.
   */
  static IotAccessProvider from(IotAccess iotAccess) {
    try {
      checkState(PROVIDERS.containsKey(iotAccess.provider),
          "Unknown access provider " + iotAccess.provider);
      return PROVIDERS.get(iotAccess.provider).getDeclaredConstructor(IotAccess.class)
          .newInstance(iotAccess);
    } catch (Exception e) {
      throw new RuntimeException(
          format("While instantiating access provider type %s", iotAccess.provider), e);
    }
  }

  Entry<Long, String> fetchConfig(String registryId, String deviceId);

  CloudModel fetchDevice(String registryId, String deviceId);

  String fetchRegistryMetadata(String registryId, String metadataKey);

  String fetchState(String registryId, String deviceId);

  /**
   * Get the provider identifier backing the given registry.
   */
  String getProviderId(String registryId);

  /**
   * Get all registries associated with this provider.
   */
  Set<String> getRegistries();

  boolean isEnabled();

  CloudModel listDevices(String registryId, Consumer<String> progress);

  CloudModel modelDevice(String registryId, String deviceId,
      CloudModel cloudModel, Consumer<String> progress);

  CloudModel modelRegistry(String registryId, String deviceId, CloudModel cloudModel);

  /**
   * Authoritative result of persisting a device configuration, carrying the committed JSON and the
   * backend-assigned monotonic version (or {@code null} for non-sticky providers).
   */
  record ConfigUpdateResult(String configJson, @Nullable Long version) {
  }

  String modifyConfig(Envelope envelope, Function<Entry<Long, String>, String> munger);

  ConfigUpdateResult modifyConfigWithVersion(Envelope envelope, @Nullable Long expectedVersion,
      Function<Entry<Long, String>, String> munger);

  void saveState(String registryId, String deviceId, String stateBlob);

  void sendCommandBase(Envelope envelope, SubFolder folder, String message);

  /**
   * Returns true if this provider supports registry and device management operations.
   */
  default boolean supportsRegistryOperations() {
    return true;
  }

  /**
   * Returns true if this provider persists sticky device configs (required for read-modify-write
   * UUFI config reads, writes, deletes, and optimistic concurrency).
   */
  default boolean supportsStickyConfig() {
    return true;
  }

  /**
   * Returns true if the resolved provider for the given envelope supports sticky device configs.
   */
  default boolean supportsStickyConfig(Envelope envelope) {
    return supportsStickyConfig();
  }

  default void syncRegistries() {
  }

  ConfigUpdateResult updateConfig(Envelope envelope, String config, Long version);

  void updateRegistryRegions(Map<String, String> regions);
}
