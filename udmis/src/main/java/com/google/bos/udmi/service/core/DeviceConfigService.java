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
import static com.google.udmi.util.JsonUtil.stripNullObjectFields;
import static com.google.udmi.util.JsonUtil.toMap;
import static java.lang.String.format;
import static udmi.schema.Envelope.SubFolder.INVALID;
import static udmi.schema.Envelope.SubFolder.UPDATE;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.bos.udmi.service.access.IotAccessBase;
import com.google.bos.udmi.service.access.IotAccessBase.ConfigConflictException;
import com.google.bos.udmi.service.access.IotAccessProvider.ConfigUpdateResult;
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
 * Collaborator owning device configuration schema validation, scoped full-replacement updates and
 * deletions (full config, sub-block, and {@code subSetKey} entry scopes), scoped state lookup
 * specs, and bidirectional opaque {@code updateFrom} optimistic concurrency checks.
 */
final class DeviceConfigService {

  static final Pattern SUBSET_KEY_ENVELOPE_PATTERN =
      Pattern.compile("^_?[a-z][a-z0-9]*(_[a-z0-9]+)*$");
  static final Pattern SUBSET_KEY_STRICT_PATTERN =
      Pattern.compile("^[a-z][a-z0-9]*(_[a-z0-9]+)*$");
  static final Pattern REGISTRY_ID_PATTERN =
      Pattern.compile("^[a-zA-Z][-a-zA-Z0-9._+~%]*[a-zA-Z0-9]$");
  static final Pattern DEVICE_ID_PATTERN =
      Pattern.compile("^[A-Z]{2,6}-[1-9][0-9]*$");
  static final Pattern PRINCIPAL_PATTERN =
      Pattern.compile("^/?[a-zA-Z0-9][a-zA-Z0-9._/@:~-]{0,127}$");

  private static final Map<SubFolder, ScopedEntrySpec> SCOPED_CONFIG_SPECS = Map.of(
      SubFolder.POINTSET,
      new ScopedEntrySpec("points", SUBSET_KEY_STRICT_PATTERN, "config_pointset_point"),
      SubFolder.DISCOVERY,
      new ScopedEntrySpec("scans", SUBSET_KEY_STRICT_PATTERN, "config_discovery_family"),
      SubFolder.BLOBSET,
      new ScopedEntrySpec("blobs", SUBSET_KEY_ENVELOPE_PATTERN, "config_blobset_blob")
  );

  private static final Map<SubFolder, ScopedEntrySpec> SCOPED_STATE_SPECS = Map.of(
      SubFolder.POINTSET,
      new ScopedEntrySpec("points", SUBSET_KEY_STRICT_PATTERN, "state_pointset_point"),
      SubFolder.DISCOVERY,
      new ScopedEntrySpec("scans", SUBSET_KEY_STRICT_PATTERN, "state_discovery_family"),
      SubFolder.BLOBSET,
      new ScopedEntrySpec("blobs", SUBSET_KEY_ENVELOPE_PATTERN, "state_blobset_blob")
  );

  private static final Map<SubFolder, String> CONFIG_BLOCK_SCHEMAS = Map.of(
      SubFolder.SYSTEM, "config_system",
      SubFolder.GATEWAY, "config_gateway",
      SubFolder.DISCOVERY, "config_discovery",
      SubFolder.LOCALNET, "config_localnet",
      SubFolder.BLOBSET, "config_blobset",
      SubFolder.POINTSET, "config_pointset"
  );

  private static final Map<SubFolder, String> CONFIG_WRITE_SCHEMAS = Map.of(
      SubFolder.UPDATE, "config",
      SubFolder.SYSTEM, "config_system",
      SubFolder.GATEWAY, "config_gateway",
      SubFolder.DISCOVERY, "config_discovery",
      SubFolder.LOCALNET, "config_localnet",
      SubFolder.BLOBSET, "config_blobset",
      SubFolder.POINTSET, "config_pointset"
  );

  private static final Map<SubFolder, String> EVENT_WRITE_SCHEMAS = Map.of(
      SubFolder.DISCOVERY, "events_discovery",
      SubFolder.POINTSET, "events_pointset",
      SubFolder.STREAMS, "events_streams",
      SubFolder.SYSTEM, "events_system",
      SubFolder.VALIDATION, "events_validation"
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
  private static final String RESET_CONFIG_VALUE = "reset_config";
  private static final String BREAK_CONFIG_VALUE = "break_json";
  private static final String EXTRA_FIELD_KEY = "extra_field";
  private static final String BROKEN_CONFIG_JSON =
      format("{ broken by %s == %s", EXTRA_FIELD_KEY, BREAK_CONFIG_VALUE);

  private static final MessageValidator STRICT_SCHEMA_VALIDATOR =
      MessageValidator.strictFromClasspath("schema");

  private DeviceConfigService() {
  }

  record ScopedEntrySpec(String containerField, Pattern keyPattern, String entrySchemaName) {
  }

  record ConfigMutationResult(@Nullable String configJson, @Nullable Long configVersion) {
  }

  static class InvalidRequestException extends IllegalArgumentException {

    InvalidRequestException(String message) {
      super(message);
    }

    InvalidRequestException(String message, Throwable cause) {
      super(message, cause);
    }
  }

  static class SchemaValidationException extends IllegalArgumentException {

    SchemaValidationException(String message) {
      super(message);
    }
  }

  static ScopedEntrySpec validateScopedConfigRequest(SubFolder subFolder, String subSetKey) {
    ScopedEntrySpec spec = subFolder == null ? null : SCOPED_CONFIG_SPECS.get(subFolder);
    if (spec == null) {
      throw new InvalidRequestException(
          "Scoped subSetKey config operations are not supported for subFolder: " + subFolder);
    }
    if (!isNotEmpty(subSetKey) || !spec.keyPattern().matcher(subSetKey).matches()) {
      throw new InvalidRequestException(
          "Invalid subSetKey '" + subSetKey + "' for config/" + subFolder);
    }
    return spec;
  }

  static ScopedEntrySpec validateScopedStateRequest(SubFolder subFolder, String subSetKey) {
    ScopedEntrySpec spec = subFolder == null ? null : SCOPED_STATE_SPECS.get(subFolder);
    if (spec == null) {
      throw new InvalidRequestException(
          "Scoped subSetKey state queries are not supported for subFolder: " + subFolder);
    }
    if (!isNotEmpty(subSetKey) || !spec.keyPattern().matcher(subSetKey).matches()) {
      throw new InvalidRequestException(
          "Invalid subSetKey '" + subSetKey + "' for state/" + subFolder);
    }
    return spec;
  }

  static void validateSubBlockDeleteFolder(SubFolder subFolder) {
    if (subFolder == null || !CONFIG_BLOCK_SCHEMAS.containsKey(subFolder)) {
      throw new InvalidRequestException(
          "Scoped config delete is not supported for subFolder: " + subFolder);
    }
  }

  static void validateConfigQuerySubFolder(SubFolder subFolder) {
    if (subFolder == null || !CONFIG_WRITE_SCHEMAS.containsKey(subFolder)) {
      throw new InvalidRequestException("Unsupported config query subFolder: " + subFolder);
    }
  }

  static void validateStateQuerySubFolder(SubFolder subFolder) {
    if (subFolder == null || !STATE_QUERY_FOLDERS.contains(subFolder)) {
      throw new InvalidRequestException("Unsupported state query subFolder: " + subFolder);
    }
  }

  static void validateStrictSchema(String schemaName, JsonNode node) {
    List<String> errors = STRICT_SCHEMA_VALIDATOR.validateJsonNode(schemaName, node);
    if (!errors.isEmpty()) {
      throw new SchemaValidationException(
          format("Schema validation failed for %s: %s", schemaName, String.join("; ", errors)));
    }
  }

  static Map<String, Object> validateAndNormalizeScopedConfigNode(
      JsonNode rawNode, ScopedEntrySpec spec) {
    if (!(rawNode instanceof ObjectNode)) {
      throw new InvalidRequestException("Scoped config payload must be a JSON object");
    }
    JsonNode cleaned = stripNullObjectFields(rawNode);
    validateStrictSchema(spec.entrySchemaName(), cleaned);
    return toMap(cleaned);
  }

  static Map<String, Object> validateAndNormalizeWholeBlockConfigNode(
      SubFolder subFolder, JsonNode rawNode) {
    String schemaName = subFolder == null ? null : CONFIG_WRITE_SCHEMAS.get(subFolder);
    if (schemaName == null) {
      throw new InvalidRequestException(
          "UUFI config writes are not supported for subFolder: " + subFolder);
    }
    if (!(rawNode instanceof ObjectNode)) {
      throw new InvalidRequestException("UUFI config payload must be a JSON object");
    }
    JsonNode cleaned = stripNullObjectFields(rawNode);
    if (containsExtraField(cleaned)) {
      throw new InvalidRequestException(
          "Internal field '" + EXTRA_FIELD_KEY + "' is not permitted on UUFI config writes");
    }
    JsonNode verNode = cleaned.get(VERSION_KEY);
    JsonNode tsNode = cleaned.get(TIMESTAMP_KEY);
    if (verNode == null || !verNode.isTextual() || verNode.asText().isEmpty()
        || tsNode == null || !tsNode.isTextual() || tsNode.asText().isEmpty()) {
      throw new SchemaValidationException(
          "UUFI whole-block config write requires string version and RFC 3339 UTC timestamp");
    }
    validateStrictSchema(schemaName, cleaned);
    return toMap(cleaned);
  }

  private static boolean containsExtraField(JsonNode node) {
    if (node.has(EXTRA_FIELD_KEY)) {
      return true;
    }
    if (node instanceof ObjectNode obj) {
      var fields = obj.fields();
      while (fields.hasNext()) {
        if (containsExtraField(fields.next().getValue())) {
          return true;
        }
      }
    }
    return false;
  }

  static Map<String, Object> validateAndNormalizeEventNode(
      SubFolder subFolder, JsonNode rawNode) {
    String schemaName = subFolder == null ? null : EVENT_WRITE_SCHEMAS.get(subFolder);
    if (schemaName == null) {
      throw new InvalidRequestException(
          "UUFI event writes are not supported for subFolder: " + subFolder);
    }
    if (!(rawNode instanceof ObjectNode)) {
      throw new InvalidRequestException("UUFI event payload must be a JSON object");
    }
    JsonNode cleaned = stripNullObjectFields(rawNode);
    validateStrictSchema(schemaName, cleaned);
    return toMap(cleaned);
  }

  static void validateSafeTopicSegment(String fieldName, @Nullable String value) {
    if (value == null) {
      return;
    }
    if (value.isEmpty()) {
      throw new InvalidRequestException("Empty UUFI envelope field: " + fieldName);
    }
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      if (c == '/' || c == '\\' || c == '+' || c == '#' || Character.isWhitespace(c)) {
        throw new InvalidRequestException(
            "Invalid character in UUFI envelope field " + fieldName + ": " + value);
      }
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
      throw new InvalidRequestException(
          "UUFI config operations require a sticky config provider");
    }
  }

  static ConfigMutationResult applyScopedEntryConfigChange(IotAccessBase iotAccess,
      Envelope envelope, @Nullable Map<String, Object> entryMap, ScopedEntrySpec spec,
      Consumer<String> debugLogger) {
    return applyScopedEntryConfigChange(iotAccess, envelope, entryMap, spec, true, debugLogger);
  }

  static ConfigMutationResult applyScopedEntryConfigChange(IotAccessBase iotAccess,
      Envelope envelope, @Nullable Map<String, Object> entryMap, ScopedEntrySpec spec,
      boolean requireSticky, Consumer<String> debugLogger) {
    requireConfigDeviceId(envelope);
    if (!requireSticky) {
      debugLogger.accept(format("Modifying device config %s/%s/%s %s", envelope.deviceRegistryId,
          envelope.deviceId, envelope.subFolder, envelope.transactionId));
      String updated = iotAccess.modifyConfig(envelope, previous ->
          updateScopedEntryConfig(previous, envelope, entryMap, spec, null, debugLogger));
      return new ConfigMutationResult(updated, null);
    }
    requireStickyConfigSupport(iotAccess, envelope);
    String expectedUpdateFrom = normalizeExpectedUpdateFrom(envelope.updateFrom);
    Long casHint = parseNumericHint(expectedUpdateFrom);
    AtomicReference<Long> observedVersion = new AtomicReference<>(0L);

    debugLogger.accept(format("Modifying device config %s/%s/%s %s", envelope.deviceRegistryId,
        envelope.deviceId, envelope.subFolder, envelope.transactionId));
    ConfigUpdateResult result = iotAccess.modifyConfigWithVersion(envelope, casHint, previous -> {
      long currentVer = (previous != null && previous.getKey() != null) ? previous.getKey() : 0L;
      observedVersion.set(currentVer);
      return updateScopedEntryConfig(previous, envelope, entryMap, spec, expectedUpdateFrom,
          debugLogger);
    });
    if (result == null || result.configJson() == null) {
      return new ConfigMutationResult(null, observedVersion.get());
    }
    return new ConfigMutationResult(result.configJson(), result.version());
  }

  static ConfigMutationResult applySubBlockConfigDelete(IotAccessBase iotAccess, Envelope envelope,
      Consumer<String> debugLogger) {
    requireConfigDeviceId(envelope);
    requireStickyConfigSupport(iotAccess, envelope);
    validateSubBlockDeleteFolder(envelope.subFolder);
    String expectedUpdateFrom = normalizeExpectedUpdateFrom(envelope.updateFrom);
    Long casHint = parseNumericHint(expectedUpdateFrom);
    AtomicReference<Long> observedVersion = new AtomicReference<>(0L);

    debugLogger.accept(format("Deleting device config block %s/%s/%s %s", envelope.deviceRegistryId,
        envelope.deviceId, envelope.subFolder, envelope.transactionId));
    ConfigUpdateResult result = iotAccess.modifyConfigWithVersion(envelope, casHint, previous -> {
      long currentVer = (previous != null && previous.getKey() != null) ? previous.getKey() : 0L;
      observedVersion.set(currentVer);
      checkExpectedUpdateFrom(previous, envelope, expectedUpdateFrom);
      final Map<String, Object> fullConfig;
      try {
        String prevVal = previous != null ? previous.getValue() : null;
        fullConfig = asMap(isNotEmpty(prevVal) ? prevVal : EMPTY_JSON);
      } catch (Exception e) {
        throw new PreviousParseException("parsing previous config", e);
      }
      String subFolderKey = envelope.subFolder.value();
      if (!fullConfig.containsKey(subFolderKey) || fullConfig.get(subFolderKey) == null) {
        return null;
      }
      fullConfig.remove(subFolderKey);
      String updateTimestamp = isoConvert();
      fullConfig.put(TIMESTAMP_KEY, updateTimestamp);
      fullConfig.put(VERSION_KEY, UDMI_VERSION);
      Long prevVersion = previous != null ? previous.getKey() : null;
      augmentPayload(fullConfig, envelope.transactionId, prevVersion, debugLogger);
      debugLogger.accept(format("Munge config %s:delete, %s/%s last_config %s %s", subFolderKey,
          envelope.deviceRegistryId, envelope.deviceId, updateTimestamp, envelope.transactionId));
      return compressJsonString(fullConfig, MAX_CONFIG_LENGTH);
    });
    if (result == null || result.configJson() == null) {
      return new ConfigMutationResult(null, observedVersion.get());
    }
    return new ConfigMutationResult(result.configJson(), result.version());
  }

  static ConfigMutationResult applyWholeBlockConfigChange(IotAccessBase iotAccess,
      Envelope envelope, Object payload, @Nullable Date newLastStart,
      boolean allowTestBackdoors, boolean requireSticky,
      Consumer<String> debugLogger, Consumer<String> warnLogger) {
    requireConfigDeviceId(envelope);
    if (!requireSticky) {
      debugLogger.accept(format("Modifying device config %s/%s/%s %s", envelope.deviceRegistryId,
          envelope.deviceId, envelope.subFolder, envelope.transactionId));
      String updated = iotAccess.modifyConfig(envelope, previous ->
          updateWholeBlockConfig(previous, envelope, payload, newLastStart,
              allowTestBackdoors, null, debugLogger, warnLogger));
      return new ConfigMutationResult(updated, null);
    }
    requireStickyConfigSupport(iotAccess, envelope);
    String expectedUpdateFrom = normalizeExpectedUpdateFrom(envelope.updateFrom);
    Long casHint = parseNumericHint(expectedUpdateFrom);
    AtomicReference<Long> observedVersion = new AtomicReference<>(0L);

    debugLogger.accept(format("Modifying device config %s/%s/%s %s", envelope.deviceRegistryId,
        envelope.deviceId, envelope.subFolder, envelope.transactionId));
    ConfigUpdateResult result = iotAccess.modifyConfigWithVersion(envelope, casHint, previous -> {
      long currentVer = (previous != null && previous.getKey() != null) ? previous.getKey() : 0L;
      observedVersion.set(currentVer);
      return updateWholeBlockConfig(previous, envelope, payload, newLastStart,
          allowTestBackdoors, expectedUpdateFrom, debugLogger, warnLogger);
    });
    if (result == null || result.configJson() == null) {
      return new ConfigMutationResult(null, observedVersion.get());
    }
    return new ConfigMutationResult(result.configJson(), result.version());
  }

  private static @Nullable String normalizeExpectedUpdateFrom(@Nullable String updateFrom) {
    return isNotEmpty(updateFrom) ? updateFrom : null;
  }

  private static @Nullable Long parseNumericHint(@Nullable String expectedUpdateFrom) {
    if (expectedUpdateFrom == null) {
      return null;
    }
    try {
      return Long.parseLong(expectedUpdateFrom);
    } catch (NumberFormatException e) {
      return -1L;
    }
  }

  private static void checkExpectedUpdateFrom(@Nullable Entry<Long, String> previous,
      Envelope envelope, @Nullable String expectedUpdateFrom) {
    if (expectedUpdateFrom == null) {
      return;
    }
    long actualVersion = (previous != null && previous.getKey() != null) ? previous.getKey() : 0L;
    if (!String.valueOf(actualVersion).equals(expectedUpdateFrom)) {
      throw new ConfigConflictException(format(
          "Config updateFrom conflict for %s/%s: expected %s, actual %d",
          envelope.deviceRegistryId, envelope.deviceId, expectedUpdateFrom, actualVersion),
          actualVersion);
    }
  }

  private static String updateScopedEntryConfig(Entry<Long, String> previous, Envelope attributes,
      @Nullable Map<String, Object> entryMap, ScopedEntrySpec spec,
      @Nullable String expectedUpdateFrom, Consumer<String> debugLogger) {
    checkExpectedUpdateFrom(previous, attributes, expectedUpdateFrom);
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
      @Nullable String expectedUpdateFrom, Consumer<String> debugLogger,
      Consumer<String> warnLogger) {
    checkExpectedUpdateFrom(previous, attributes, expectedUpdateFrom);
    if (rawPayload instanceof String stringPayload) {
      if (!allowTestBackdoors) {
        throw new InvalidRequestException("Raw string config payload is not supported over UUFI");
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
      Long prevVersion = previous != null ? previous.getKey() : null;
      payload = asMap(isNotEmpty(prevVal) ? prevVal : EMPTY_JSON);
      augmentPayload(payload, attributes.transactionId, prevVersion, warnLogger);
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
