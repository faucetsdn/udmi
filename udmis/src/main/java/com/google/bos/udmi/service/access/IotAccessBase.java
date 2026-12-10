package com.google.bos.udmi.service.access;

import static com.google.udmi.util.GeneralUtils.CSV_JOINER;
import static com.google.udmi.util.GeneralUtils.friendlyStackTrace;
import static com.google.udmi.util.GeneralUtils.ifNotNullGet;
import static com.google.udmi.util.GeneralUtils.ifNotNullThen;
import static com.google.udmi.util.JsonUtil.isoConvert;
import static com.google.udmi.util.JsonUtil.safeSleep;
import static com.google.udmi.util.JsonUtil.toMap;
import static java.lang.String.format;
import static java.util.Objects.requireNonNull;
import static java.util.Optional.ofNullable;

import com.google.bos.udmi.service.core.DistributorPipe;
import com.google.bos.udmi.service.core.ProcessorBase.PreviousParseException;
import com.google.bos.udmi.service.pod.ContainerBase;
import com.google.bos.udmi.service.pod.SimpleHandler;
import com.google.bos.udmi.service.pod.UdmiServicePod;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.MapMaker;
import com.google.udmi.util.Common;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import udmi.schema.Envelope;
import udmi.schema.Envelope.SubFolder;
import udmi.schema.IotAccess;
import udmi.schema.IotAccess.IotProvider;
import udmi.schema.UdmiState;

/**
 * Generic interface for accessing iot device management.
 */
public abstract class IotAccessBase extends ContainerBase implements IotAccessProvider,
    SimpleHandler {

  public static final int MAX_CONFIG_LENGTH = 262144;
  protected static final String EMPTY_JSON = "{}";
  private static final long REGISTRY_COMMAND_BACKOFF_SEC = 60;
  private static final Map<Entry<String, String>, Instant> BACKOFF_MAP = new ConcurrentHashMap<>();
  private static final long CONFIG_UPDATE_BACKOFF_MS = 1000;
  private static final int CONFIG_UPDATE_MAX_RETRIES = 10;
  private static final Duration REGISTRY_REFRESH = Duration.ofMinutes(10);
  private static final Duration REGISTRY_BACKOFF = Duration.ofMinutes(1);
  final Map<String, String> options;
  private final IotProvider provider;
  final Map<Entry<String, String>, Object> configLocks = new MapMaker().weakValues().makeMap();
  long configUpdateBackoffMs = CONFIG_UPDATE_BACKOFF_MS;
  private final AtomicReference<Instant> lastRegistryFetch =
      new AtomicReference<>(Instant.ofEpochSecond(0));
  private CompletableFuture<Map<String, String>> registryRegions;
  private DistributorPipe distributor;

  /**
   * Create a base IoT access provider instance from configuration.
   */
  public IotAccessBase(IotAccess iotAccess) {
    super(iotAccess.name, 0, null);
    options = parseOptions(iotAccess);
    provider = iotAccess.provider;
  }

  @Override
  public String getProviderId(String registryId) {
    return provider != null ? provider.value() : null;
  }

  private static Instant getBackoff(String registryId, String deviceId) {
    return BACKOFF_MAP.get(getBackoffKey(registryId, deviceId));
  }

  private static Entry<String, String> getBackoffKey(String registryId, String deviceId) {
    return Map.entry(registryId, deviceId);
  }

  protected Map<String, String> fetchRegistryRegions() {
    Set<String> cloudRegions = getRegistriesForRegion(null);
    if (cloudRegions == null) {
      return null;
    }
    info("Fetching registries for: " + CSV_JOINER.join(cloudRegions));
    Map<String, String> regionMap = cloudRegions.stream().flatMap(
        region -> getRegistriesForRegionLog(region).stream()
            .collect(Collectors.toMap(x -> x, x -> region)).entrySet()
            .stream()).collect(Collectors.toMap(Entry::getKey, Entry::getValue));
    debug(format("Fetched %s registry regions", regionMap.size()));
    return regionMap;
  }

  @Nullable
  protected String getProjectId(IotAccess iotAccess) {
    try {
      return variableSubstitution(iotAccess.project_id, "project id not specified");
    } catch (IllegalArgumentException e) {
      warn("Missing variable in substitution, disabling provider: " + friendlyStackTrace(e));
      return null;
    }
  }

  protected String getRefreshedRegistryRegion(String registryId) {
    populateRegistryRegions(registryId);
    try {
      return registryRegions.get().get(registryId);
    } catch (Exception e) {
      throw new RuntimeException("While getting region for registry " + registryId, e);
    }
  }

  @NotNull
  protected String getRegistryRegion(String registryId) {
    return requireNonNull(getRefreshedRegistryRegion(registryId),
        "unknown region for registry " + registryId);
  }

  protected synchronized void populateRegistryRegions() {
    populateRegistryRegions(null);
  }

  protected synchronized void populateRegistryRegions(String checkRegistryId) {
    Instant now = Instant.now();
    Instant last = lastRegistryFetch.get();
    boolean stale = last.plus(REGISTRY_REFRESH).isBefore(now);
    boolean backoff = last.plus(REGISTRY_BACKOFF).isAfter(now);
    boolean target = ifNotNullGet(checkRegistryId,
        id -> registryRegions.getNow(ImmutableMap.of()).containsKey(id), true);
    boolean update = stale || !(target || backoff);
    if (update) {
      lastRegistryFetch.set(now);
      Map<String, String> previousRegions =
          ifNotNullGet(registryRegions, regions -> regions.getNow(ImmutableMap.of()));
      registryRegions = new CompletableFuture<>();
      registryRegions.complete(fetchRegistryRegions());
      Map<String, String> currentRegions = registryRegions.getNow(ImmutableMap.of());
      ifNotNullThen(previousRegions,
          () -> disseminateDifference(previousRegions, currentRegions));
    }
  }

  private ConfigUpdateResult checkedUpdate(Envelope envelope, Long version, String updated) {
    int configLength = updated.length();
    if (configLength > MAX_CONFIG_LENGTH) {
      throw new AbortLoopException(
          format("Config length %d exceeds maximum %d", configLength, MAX_CONFIG_LENGTH));
    }
    return updateConfig(envelope, updated, version);
  }

  private static boolean hasConcurrentModificationCause(Throwable error) {
    Throwable current = error;
    while (current != null) {
      if (current instanceof java.util.ConcurrentModificationException) {
        return true;
      }
      current = current.getCause();
    }
    return false;
  }

  private void disseminateDifference(Map<String, String> previousRegions,
      Map<String, String> currentRegions) {
    UdmiState udmiState = new UdmiState();
    udmiState.regions = currentRegions.entrySet().stream()
        .filter(entry -> !previousRegions.containsKey(entry.getKey())).collect(
            Collectors.toMap(Entry::getKey, Entry::getValue));
    Envelope envelope = new Envelope();
    ifNotNullThen(distributor, derp -> derp.publish(envelope, udmiState, containerId));
  }

  private Set<String> getRegistriesForRegionLog(String region) {
    debug("Fetching region registries for " + region);
    return getRegistriesForRegion(region);
  }

  private boolean registryBackoffCheck(String registryId, String deviceId) {
    return ifNotNullGet(getBackoff(registryId, deviceId), end -> Instant.now().isAfter(end),
        true);
  }

  private void registryBackoffClear(String registryId, String deviceId) {
    Entry<String, String> backoffKey = getBackoffKey(registryId, deviceId);
    Instant inThePast = Instant.now().minusSeconds(1);
    Instant previous = BACKOFF_MAP.put(backoffKey, inThePast);
    debug("Cleared registry backoff for " + backoffKey + " was " + isoConvert(previous));
  }

  private Instant registryBackoffInhibit(String registryId, String deviceId) {
    if (!reflectRegistry.equals(registryId)) {
      return null;
    }
    Instant until = Instant.now().plus(REGISTRY_COMMAND_BACKOFF_SEC, ChronoUnit.SECONDS);
    BACKOFF_MAP.put(getBackoffKey(registryId, deviceId), until);
    return until;
  }

  private String safeMunge(Function<Entry<Long, String>, String> munger,
      Entry<Long, String> configPair) {
    try {
      return munger.apply(configPair);
    } catch (PreviousParseException e) {
      error("Exception parsing previous config: " + friendlyStackTrace(e));
      throw e;
    } catch (AbortLoopException e) {
      error("Aborting config munge: " + friendlyStackTrace(e));
      throw e;
    } catch (Exception e) {
      error("Exception munging config: " + friendlyStackTrace(e));
      throw new AbortLoopException("While munging config: " + Common.getExceptionMessage(e), e);
    }
  }

  @Override
  public void activate() {
    super.activate();
    if (isEnabled()) {
      distributor = UdmiServicePod.maybeGetComponent(DistributorPipe.class);
      populateRegistryRegions();
    }
  }

  public Set<Entry<String, String>> getActiveConnections() {
    return BACKOFF_MAP.keySet();
  }

  /**
   * Return a list of all the registries.
   */
  public Set<String> getRegistries() {
    try {
      populateRegistryRegions();
      return registryRegions.get().keySet();
    } catch (Exception e) {
      throw new RuntimeException("While getting list of all registries", e);
    }
  }

  public Set<String> getRegistriesForRegion(String region) {
    throw new RuntimeException("Not implemented");
  }

  /**
   * Modify a device configuration. Return the full/complete update that was actually written.
   */
  @Override
  public String modifyConfig(Envelope envelope, Function<Entry<Long, String>, String> munger) {
    ConfigUpdateResult result = modifyConfigWithVersion(envelope, null, munger);
    return result != null ? result.configJson() : null;
  }

  /**
   * Modify a device configuration and return both the written JSON and authoritative committed
   * version. When {@code expectedVersion} is non-null, a concurrent CAS modification fails fast
   * with {@link ConfigConflictException} carrying the current version (without backoff sleep).
   */
  @Override
  public ConfigUpdateResult modifyConfigWithVersion(Envelope envelope,
      @org.jetbrains.annotations.Nullable Long expectedVersion,
      Function<Entry<Long, String>, String> munger) {
    int retryCount = CONFIG_UPDATE_MAX_RETRIES;
    String registryId = envelope.deviceRegistryId;
    String deviceId = envelope.deviceId;
    Object configLock = configLocks.computeIfAbsent(
        Map.entry(ofNullable(registryId).orElse(""), ofNullable(deviceId).orElse("")),
        key -> new Object());
    synchronized (configLock) {
      try {
        while (true) {
          try {
            Entry<Long, String> currentConfig = fetchConfig(registryId, deviceId);
            Long version = ifNotNullGet(currentConfig, Entry::getKey);
            debug("Retrieved config %s/%s #%d", registryId, deviceId, version);
            String munged = safeMunge(munger, currentConfig);
            ConfigUpdateResult result = munged != null
                ? checkedUpdate(envelope, version, munged) : null;
            // Preventing a spurious "applied config" message when no changes occurred.
            if (result != null && result.configJson() != null) {
              debug("Applied config %s/%s #%d -> #%s", registryId, deviceId, version,
                  result.version());
            }
            return result;
          } catch (AbortLoopException e) {
            throw e;
          } catch (Exception e) {
            if (expectedVersion != null && hasConcurrentModificationCause(e)) {
              Entry<Long, String> latest = fetchConfig(registryId, deviceId);
              long actualVersion = (latest != null && latest.getKey() != null)
                  ? latest.getKey() : 0L;
              throw new ConfigConflictException(format(
                  "Config updateFrom conflict for %s/%s: expected %d, actual %d",
                  registryId, deviceId, expectedVersion, actualVersion), actualVersion);
            }
            if (retryCount <= 0) {
              error("Failed modifying config for %s/%s: %s", registryId, deviceId,
                  friendlyStackTrace(e));
              throw e;
            }
            warn("Error modifying config for %s/%s, remaining retries %d: %s", registryId,
                deviceId, --retryCount, friendlyStackTrace(e));
            safeSleep(configUpdateBackoffMs);
          }
        }
      } catch (AbortLoopException e) {
        throw e;
      } catch (Exception e) {
        throw new RuntimeException(
            format("Maximum config retry count exceeded for %s/%s, giving up.", registryId,
                deviceId), e);
      }
    }
  }

  @Override
  public void processMessage(Envelope envelope, Object message) {
    debug("Handing distributed update " + message.getClass().getSimpleName());
    if (message instanceof UdmiState udmiState) {
      updateRegistryRegions(udmiState.regions);
    }
  }

  /**
   * Saves state update message for later retrieval. Should be overridden by implementations
   * that don't implicitly save state when it's received.
   */
  public void saveState(String registryId, String deviceId, String stateBlob) {
  }

  /**
   * Send a command to a device.
   */
  public final void sendCommand(Envelope envelope, SubFolder folder, String message) {
    String registryId = envelope.deviceRegistryId;
    String deviceId = envelope.deviceId;
    Entry<String, String> backoffKey = getBackoffKey(registryId, deviceId);
    if (registryBackoffCheck(registryId, deviceId)) {
      try {
        Map<String, Object> messageMap = toMap(message);
        Object payloadSubType = messageMap.get("subType");
        Object payloadSubFolder = messageMap.get("subFolder");
        Object transactionId = messageMap.get("transactionId");
        debug("Sending command containing %s/%s to %s/%s/%s %s", payloadSubType, payloadSubFolder,
            registryId, deviceId, folder, transactionId);
        requireNonNull(registryId, "registry not defined");
        requireNonNull(deviceId, "device not defined");
        sendCommandBase(envelope, folder, message);
      } catch (Exception e) {
        error("Exception sending command to %s: %s", backoffKey, friendlyStackTrace(e));
        ifNotNullThen(registryBackoffInhibit(registryId, deviceId),
            until -> debug("Setting registry backoff for %s until %s",
                backoffKey, isoConvert(until)));
      }
    } else {
      debug("Dropping message because registry backoff for %s active", backoffKey);
    }
  }

  public void setProviderAffinity(String registryId, String deviceId, String providerId) {
    registryBackoffClear(registryId, deviceId);
  }

  /**
   * Update the cached registry regions with any incremental updates.
   */
  @Override
  public void updateRegistryRegions(Map<String, String> regions) {
    try {
      registryRegions.get().putAll(requireNonNull(regions, "additional regions is null"));
    } catch (Exception e) {
      throw new RuntimeException("Getting completed registry regions", e);
    }
  }

  /**
   * Exception signaling a non-retryable config modification failure (e.g., oversize or conflict).
   */
  public static class AbortLoopException extends RuntimeException {

    public AbortLoopException(String message) {
      super(message);
    }

    public AbortLoopException(String message, Throwable cause) {
      super(message, cause);
    }
  }

  /**
   * Exception signaling an optimistic concurrency conflict on the {@code updateFrom} precondition,
   * carrying the authoritative current config version.
   */
  public static class ConfigConflictException extends AbortLoopException {

    private final long actualVersion;

    public ConfigConflictException(String message, long actualVersion) {
      super(message);
      this.actualVersion = actualVersion;
    }

    public long getActualVersion() {
      return actualVersion;
    }
  }

}
