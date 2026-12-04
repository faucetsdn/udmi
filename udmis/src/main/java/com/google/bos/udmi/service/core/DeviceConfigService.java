package com.google.bos.udmi.service.core;

import static com.google.bos.udmi.service.access.IotAccessBase.MAX_CONFIG_LENGTH;
import static com.google.bos.udmi.service.pod.UdmiServicePod.UDMI_VERSION;
import static com.google.common.base.Preconditions.checkState;
import static com.google.udmi.util.Common.TIMESTAMP_KEY;
import static com.google.udmi.util.Common.VERSION_KEY;
import static com.google.udmi.util.GeneralUtils.compressJsonString;
import static com.google.udmi.util.GeneralUtils.getSubMapDefault;
import static com.google.udmi.util.GeneralUtils.getSubMapNull;
import static com.google.udmi.util.GeneralUtils.ifNotNullGet;
import static com.google.udmi.util.GeneralUtils.ifNotNullThen;
import static com.google.udmi.util.GeneralUtils.isNotEmpty;
import static com.google.udmi.util.JsonUtil.asMap;
import static com.google.udmi.util.JsonUtil.getDate;
import static com.google.udmi.util.JsonUtil.isoConvert;
import static com.google.udmi.util.JsonUtil.mapCast;
import static com.google.udmi.util.JsonUtil.stringify;
import static java.lang.String.format;
import static udmi.schema.Envelope.SubFolder.INVALID;
import static udmi.schema.Envelope.SubFolder.UPDATE;

import com.google.bos.udmi.service.access.IotAccessBase;
import com.google.bos.udmi.service.access.IotAccessBase.ConfigConflictException;
import com.google.bos.udmi.service.core.ProcessorBase.PreviousParseException;
import com.google.udmi.util.MessageValidator;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import org.jetbrains.annotations.Nullable;
import udmi.schema.Envelope;
import udmi.schema.Envelope.SubFolder;

/**
 * Collaborator owning device configuration schema validation, whole-block and partial subSetKey
 * merging/deletion, and optimistic concurrency (configVersion) checks.
 */
final class DeviceConfigService {

  static final Pattern SUBSET_KEY_ENVELOPE_PATTERN =
      Pattern.compile("^_?[a-z][a-z0-9]*(_[a-z0-9]+)*$");
  static final Pattern SUBSET_KEY_STRICT_PATTERN =
      Pattern.compile("^[a-z][a-z0-9]*(_[a-z0-9]+)*$");
  static final Pattern CONFIG_VERSION_PATTERN = Pattern.compile("^[0-9]+$");

  private static final Map<SubFolder, SubSetConfigSpec> SUBSET_CONFIG_SPECS = Map.of(
      SubFolder.POINTSET,
      new SubSetConfigSpec("points", SUBSET_KEY_STRICT_PATTERN, "config_pointset_point"),
      SubFolder.DISCOVERY,
      new SubSetConfigSpec("scans", SUBSET_KEY_STRICT_PATTERN, "config_discovery_family"),
      SubFolder.BLOBSET,
      new SubSetConfigSpec("blobs", SUBSET_KEY_ENVELOPE_PATTERN, "config_blobset_blob")
  );

  private static final Map<SubFolder, String> CONFIG_BLOCK_SCHEMAS = Map.of(
      SubFolder.SYSTEM, "config_system",
      SubFolder.GATEWAY, "config_gateway",
      SubFolder.DISCOVERY, "config_discovery",
      SubFolder.LOCALNET, "config_localnet",
      SubFolder.BLOBSET, "config_blobset",
      SubFolder.POINTSET, "config_pointset"
  );

  private static final Set<SubFolder> STATE_QUERY_FOLDERS = Set.of(
      SubFolder.SYSTEM,
      SubFolder.GATEWAY,
      SubFolder.DISCOVERY,
      SubFolder.LOCALNET,
      SubFolder.BLOBSET,
      SubFolder.POINTSET,
      SubFolder.UPDATE
  );

  private static final String EMPTY_JSON = "{}";
  private static final String CONTROL_KEY = "control";
  private static final String RESET_CONFIG_VALUE = "reset_config";
  private static final String BREAK_CONFIG_VALUE = "break_json";
  private static final String EXTRA_FIELD_KEY = "extra_field";
  private static final String BROKEN_CONFIG_JSON =
      format("{ broken by %s == %s", EXTRA_FIELD_KEY, BREAK_CONFIG_VALUE);

  private static final MessageValidator SCHEMA_VALIDATOR =
      MessageValidator.fromClasspath("schema");

  private DeviceConfigService() {
  }

  record SubSetConfigSpec(String containerField, Pattern keyPattern, String entrySchemaName) {
  }

  record ConfigMutationResult(@Nullable String configJson, @Nullable Long configVersion) {
  }

  static SubSetConfigSpec validateSubSetConfigRequest(SubFolder subFolder, String subSetKey) {
    SubSetConfigSpec spec = subFolder == null ? null : SUBSET_CONFIG_SPECS.get(subFolder);
    if (spec == null) {
      throw new IllegalArgumentException(
          "Partial subSetKey config updates are not supported for subFolder: " + subFolder);
    }
    if (!isNotEmpty(subSetKey) || !spec.keyPattern().matcher(subSetKey).matches()) {
      throw new IllegalArgumentException(
          "Invalid subSetKey '" + subSetKey + "' for config/" + subFolder);
    }
    return spec;
  }

  static void validateConfigQuerySubFolder(SubFolder subFolder) {
    if (subFolder == null
        || (subFolder != SubFolder.UPDATE && !CONFIG_BLOCK_SCHEMAS.containsKey(subFolder))) {
      throw new IllegalArgumentException("Unsupported config query subFolder: " + subFolder);
    }
  }

  static void validateStateQuerySubFolder(SubFolder subFolder) {
    if (subFolder == null || !STATE_QUERY_FOLDERS.contains(subFolder)) {
      throw new IllegalArgumentException("Unsupported state query subFolder: " + subFolder);
    }
  }

  static @Nullable Long parseExpectedConfigVersion(@Nullable String configVersion) {
    if (!isNotEmpty(configVersion)) {
      return null;
    }
    if (!CONFIG_VERSION_PATTERN.matcher(configVersion).matches()) {
      throw new IllegalArgumentException("Invalid configVersion: " + configVersion);
    }
    try {
      return Long.parseLong(configVersion);
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("Invalid configVersion: " + configVersion, e);
    }
  }

  static void validateSubSetEntryPayload(Object rawPayload, SubSetConfigSpec spec,
      boolean strictSchema) {
    if (!(rawPayload instanceof Map<?, ?> payloadMap)) {
      throw new IllegalArgumentException(
          "Partial config update payload must be a JSON object");
    }
    if (payloadMap.containsKey(CONTROL_KEY)) {
      throw new IllegalArgumentException(
          "Control payloads are not valid partial config entry values");
    }
    if (strictSchema) {
      validateAgainstSchema(spec.entrySchemaName(), payloadMap);
    }
  }

  static void validateUufiWholeBlockConfigWrite(SubFolder subFolder, Object rawPayload) {
    String schemaName = subFolder == null ? null : CONFIG_BLOCK_SCHEMAS.get(subFolder);
    if (schemaName == null) {
      throw new IllegalArgumentException(
          "UUFI config writes are not supported for subFolder: " + subFolder);
    }
    if (!(rawPayload instanceof Map<?, ?> payloadMap)) {
      throw new IllegalArgumentException("UUFI config payload must be a JSON object");
    }
    if (payloadMap.containsKey(EXTRA_FIELD_KEY)) {
      throw new IllegalArgumentException(
          "Internal field '" + EXTRA_FIELD_KEY + "' is not permitted on UUFI config writes");
    }
    if (!(payloadMap.get(VERSION_KEY) instanceof String ver) || ver.isEmpty()
        || !(payloadMap.get(TIMESTAMP_KEY) instanceof String ts) || ts.isEmpty()) {
      throw new IllegalArgumentException(
          "UUFI whole-block config write requires string version and RFC 3339 timestamp");
    }
    validateAgainstSchema(schemaName, payloadMap);
  }

  private static void validateAgainstSchema(String schemaName, Map<?, ?> payloadMap) {
    List<String> errors = SCHEMA_VALIDATOR.validateObject(schemaName, payloadMap);
    if (!errors.isEmpty()) {
      throw new IllegalArgumentException(
          format("Schema validation failed for %s: %s", schemaName, String.join("; ", errors)));
    }
  }

  static void requireConfigDeviceId(Envelope envelope) {
    checkState(envelope != null && isNotEmpty(envelope.deviceId),
        "Config change requires deviceId (subFolder=%s, subSetKey=%s)",
        envelope != null ? envelope.subFolder : null,
        envelope != null ? envelope.subSetKey : null);
  }

  static void requireStickyConfigSupport(IotAccessBase iotAccess, Envelope envelope) {
    if (iotAccess != null && !iotAccess.supportsStickyConfig(envelope)) {
      throw new IllegalArgumentException(
          "Partial subSetKey config updates are not supported by non-sticky provider");
    }
  }

  static ConfigMutationResult applySubSetConfigChange(IotAccessBase iotAccess, Envelope envelope,
      @Nullable Map<String, Object> entryMap, SubSetConfigSpec spec,
      Consumer<String> debugLogger) {
    requireConfigDeviceId(envelope);
    requireStickyConfigSupport(iotAccess, envelope);
    Long expectedVersion = parseExpectedConfigVersion(envelope.configVersion);
    AtomicReference<Long> committedVersion = new AtomicReference<>();

    debugLogger.accept(format("Modifying device config %s/%s/%s %s", envelope.deviceRegistryId,
        envelope.deviceId, envelope.subFolder, envelope.transactionId));
    String configUpdate = iotAccess.modifyConfig(envelope, previous -> {
      String updated = updateSubSetConfig(previous, envelope, entryMap, spec, expectedVersion,
          debugLogger);
      if (updated != null) {
        long baseVersion = (previous != null && previous.getKey() != null) ? previous.getKey() : 0L;
        committedVersion.set(baseVersion + 1L);
      }
      return updated;
    });
    return new ConfigMutationResult(configUpdate,
        configUpdate != null ? committedVersion.get() : null);
  }

  static ConfigMutationResult applyWholeBlockConfigChange(IotAccessBase iotAccess,
      Envelope envelope, Object payload, @Nullable Date newLastStart,
      boolean allowTestBackdoors, boolean strictSchema,
      Consumer<String> debugLogger, Consumer<String> warnLogger) {
    requireConfigDeviceId(envelope);
    if (strictSchema) {
      validateUufiWholeBlockConfigWrite(envelope.subFolder, payload);
    }
    Long expectedVersion = parseExpectedConfigVersion(envelope.configVersion);
    AtomicReference<Long> committedVersion = new AtomicReference<>();

    debugLogger.accept(format("Modifying device config %s/%s/%s %s", envelope.deviceRegistryId,
        envelope.deviceId, envelope.subFolder, envelope.transactionId));
    String configUpdate = iotAccess.modifyConfig(envelope, previous -> {
      String updated = updateWholeBlockConfig(previous, envelope, payload, newLastStart,
          allowTestBackdoors, expectedVersion, debugLogger, warnLogger);
      if (updated != null) {
        long baseVersion = (previous != null && previous.getKey() != null) ? previous.getKey() : 0L;
        committedVersion.set(baseVersion + 1L);
      }
      return updated;
    });
    return new ConfigMutationResult(configUpdate,
        configUpdate != null ? committedVersion.get() : null);
  }

  private static void checkExpectedVersion(@Nullable Entry<Long, String> previous,
      Envelope envelope, @Nullable Long expectedVersion) {
    if (expectedVersion == null) {
      return;
    }
    long actualVersion = (previous != null && previous.getKey() != null) ? previous.getKey() : 0L;
    if (actualVersion != expectedVersion) {
      throw new ConfigConflictException(format(
          "Config version conflict for %s/%s: expected %d, actual %d",
          envelope.deviceRegistryId, envelope.deviceId, expectedVersion, actualVersion));
    }
  }

  private static String updateSubSetConfig(Entry<Long, String> previous, Envelope attributes,
      @Nullable Map<String, Object> entryMap, SubSetConfigSpec spec,
      @Nullable Long expectedVersion, Consumer<String> debugLogger) {
    checkExpectedVersion(previous, attributes, expectedVersion);
    final Map<String, Object> fullConfig;
    try {
      String prevVal = previous != null ? previous.getValue() : null;
      fullConfig = asMap(isNotEmpty(prevVal) ? prevVal : EMPTY_JSON);
    } catch (Exception e) {
      throw new PreviousParseException("parsing previous config", e);
    }

    String subFolderKey = attributes.subFolder.value();
    String subSetKey = attributes.subSetKey;
    final String reason;
    if (entryMap == null) {
      Map<String, Object> subFolderMap = getSubMapNull(fullConfig, subFolderKey);
      Map<String, Object> entriesMap = getSubMapNull(subFolderMap, spec.containerField());
      if (entriesMap == null || entriesMap.get(subSetKey) == null) {
        return null;
      }
      entriesMap.remove(subSetKey);
      reason = subFolderKey + "/" + subSetKey + ":delete";
    } else {
      Map<String, Object> entryCopy = new HashMap<>(entryMap);
      Map<String, Object> subFolderMap = getSubMapDefault(fullConfig, subFolderKey);
      Map<String, Object> entriesMap = getSubMapDefault(subFolderMap, spec.containerField());
      entriesMap.put(subSetKey, entryCopy);
      reason = subFolderKey + "/" + subSetKey;
    }

    String updateTimestamp = isoConvert();
    fullConfig.put(TIMESTAMP_KEY, updateTimestamp);
    fullConfig.put(VERSION_KEY, UDMI_VERSION);

    Long prevVersion = previous != null ? previous.getKey() : null;
    augmentPayload(fullConfig, attributes.transactionId, prevVersion, debugLogger);
    debugLogger.accept(format("Munge config %s, %s/%s last_config %s %s", reason,
        attributes.deviceRegistryId, attributes.deviceId, updateTimestamp,
        attributes.transactionId));
    return compressJsonString(fullConfig, MAX_CONFIG_LENGTH);
  }

  private static String updateWholeBlockConfig(Entry<Long, String> previous, Envelope attributes,
      Object rawPayload, @Nullable Date newLastStart, boolean allowTestBackdoors,
      @Nullable Long expectedVersion, Consumer<String> debugLogger, Consumer<String> warnLogger) {
    checkExpectedVersion(previous, attributes, expectedVersion);
    if (rawPayload instanceof String stringPayload) {
      if (!allowTestBackdoors) {
        throw new IllegalArgumentException("Raw string config payload is not supported over UUFI");
      }
      return stringPayload;
    }
    Map<String, Object> updatePayload = rawPayload == null
        ? null : new HashMap<>(mapCast(rawPayload));
    Object extraField = allowTestBackdoors
        ? ifNotNullGet(updatePayload, p -> p.remove(EXTRA_FIELD_KEY)) : null;
    boolean resetConfig = allowTestBackdoors && RESET_CONFIG_VALUE.equals(extraField);
    boolean breakConfig = allowTestBackdoors && BREAK_CONFIG_VALUE.equals(extraField);
    final Map<String, Object> payload;
    final String reason;

    if (resetConfig) {
      reason = Objects.toString(extraField);
      payload = new HashMap<>();
    } else if (breakConfig) {
      debugLogger.accept(format("Munge config %s, %s/%s last_config undefined %s", extraField,
          attributes.deviceRegistryId, attributes.deviceId, attributes.transactionId));
      return BROKEN_CONFIG_JSON;
    } else if (newLastStart != null) {
      String prevVal = previous != null ? previous.getValue() : null;
      payload = asMap(isNotEmpty(prevVal) ? prevVal : EMPTY_JSON);
      augmentPayload(payload, attributes.transactionId, previous.getKey(), warnLogger);
      String update = updateWithLastStart(payload, newLastStart, debugLogger);
      ifNotNullThen(update, () -> debugLogger.accept(format(
          "Munge config last_start, %s/%s last_config %s %s",
          attributes.deviceRegistryId, attributes.deviceId, payload.get(TIMESTAMP_KEY),
          attributes.transactionId)));
      return update;
    } else if (attributes.subFolder == UPDATE) {
      reason = "update";
      payload = new HashMap<>(updatePayload);
    } else {
      ifNotNullThen(extraField,
          field -> warnLogger.accept(
              format("Ignoring unknown %s value %s", EXTRA_FIELD_KEY, field)));
      try {
        String prevVal = previous != null ? previous.getValue() : null;
        payload = asMap(isNotEmpty(prevVal) ? prevVal : EMPTY_JSON);
        reason = ifNotNullGet(attributes.subFolder, SubFolder::value, null);
      } catch (Exception e) {
        throw new PreviousParseException("parsing previous config", e);
      }
    }

    ifNotNullThen(updatePayload, p -> updatePayload.remove(TIMESTAMP_KEY));
    ifNotNullThen(updatePayload, p -> updatePayload.remove(VERSION_KEY));

    if (attributes.subFolder != null && attributes.subFolder != UPDATE
        && attributes.subFolder != INVALID) {
      payload.put(attributes.subFolder.value(), updatePayload);
    }

    String updateTimestamp = isoConvert();
    payload.put(TIMESTAMP_KEY, updateTimestamp);
    payload.put(VERSION_KEY, UDMI_VERSION);

    Long prevVersion = previous != null ? previous.getKey() : null;
    augmentPayload(payload, attributes.transactionId, prevVersion, warnLogger);
    debugLogger.accept(format("Munge config %s, %s/%s last_config %s %s", reason,
        attributes.deviceRegistryId, attributes.deviceId, updateTimestamp,
        attributes.transactionId));
    return compressJsonString(payload, MAX_CONFIG_LENGTH);
  }

  private static void augmentPayload(Map<String, Object> payload, String transactionId,
      Long version, Consumer<String> warnLogger) {
    try {
      Map<String, Object> asMap = getSubMapNull(getSubMapNull(payload, "system"), "testing");
      ifNotNullThen(asMap, map -> map.put("transaction_id", transactionId));
      ifNotNullThen(asMap, map -> map.put("config_base", version));
    } catch (Exception e) {
      warnLogger.accept(format("Could not augment config with transactionId %s", transactionId));
    }
  }

  private static String updateWithLastStart(Map<String, Object> oldPayload, Date newLastStart,
      Consumer<String> debugLogger) {
    Map<String, Object> oldSystem = getSubMapNull(oldPayload, "system");
    Map<String, Object> oldOperation = getSubMapNull(oldSystem, "operation");
    if (oldOperation == null) {
      return null;
    }

    Date oldLastStart = getDate((String) oldOperation.get("last_start"));
    boolean shouldUpdate = oldLastStart == null || oldLastStart.before(newLastStart);
    debugLogger.accept(format("Last start was %s, now %s, updating %s", isoConvert(oldLastStart),
        isoConvert(newLastStart), shouldUpdate));
    if (!shouldUpdate) {
      return null;
    }

    Map<String, Object> newSystem = getSubMapDefault(oldPayload, "system");
    Map<String, Object> newOperation = getSubMapDefault(newSystem, "operation");
    newOperation.put("last_start", newLastStart);
    return stringify(oldPayload);
  }
}
