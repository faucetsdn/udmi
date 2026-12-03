package com.google.bos.udmi.service.core;

import static com.google.bos.udmi.service.access.IotAccessBase.MAX_CONFIG_LENGTH;
import static com.google.bos.udmi.service.messaging.MessageDispatcher.messageHandlerFor;
import static com.google.bos.udmi.service.pod.UdmiServicePod.UDMI_VERSION;
import static com.google.common.base.Preconditions.checkState;
import static com.google.udmi.util.Common.DEVICE_ID_KEY;
import static com.google.udmi.util.Common.REGISTRY_ID_PROPERTY_KEY;
import static com.google.udmi.util.Common.SUBFOLDER_PROPERTY_KEY;
import static com.google.udmi.util.Common.SUBTYPE_PROPERTY_KEY;
import static com.google.udmi.util.Common.TIMESTAMP_KEY;
import static com.google.udmi.util.Common.VERSION_KEY;
import static com.google.udmi.util.GeneralUtils.compressJsonString;
import static com.google.udmi.util.GeneralUtils.deepCopy;
import static com.google.udmi.util.GeneralUtils.encodeBase64;
import static com.google.udmi.util.GeneralUtils.friendlyStackTrace;
import static com.google.udmi.util.GeneralUtils.fromJsonString;
import static com.google.udmi.util.GeneralUtils.getSubMapDefault;
import static com.google.udmi.util.GeneralUtils.getSubMapNull;
import static com.google.udmi.util.GeneralUtils.ifNotNullGet;
import static com.google.udmi.util.GeneralUtils.ifNotNullThen;
import static com.google.udmi.util.GeneralUtils.ifNotTrueThen;
import static com.google.udmi.util.GeneralUtils.ifTrueGet;
import static com.google.udmi.util.GeneralUtils.isNotEmpty;
import static com.google.udmi.util.GeneralUtils.isNullOrTruthy;
import static com.google.udmi.util.JsonUtil.asMap;
import static com.google.udmi.util.JsonUtil.getDate;
import static com.google.udmi.util.JsonUtil.isoConvert;
import static com.google.udmi.util.JsonUtil.mapCast;
import static com.google.udmi.util.JsonUtil.stringify;
import static com.google.udmi.util.JsonUtil.stringifyTerse;
import static com.google.udmi.util.JsonUtil.toStringMap;
import static java.lang.String.format;
import static java.util.Optional.ofNullable;
import static udmi.schema.Envelope.SubFolder.INVALID;
import static udmi.schema.Envelope.SubFolder.UPDATE;

import com.google.bos.udmi.service.access.IotAccessBase;
import com.google.bos.udmi.service.messaging.ConfigUpdate;
import com.google.bos.udmi.service.messaging.MessageContinuation;
import com.google.bos.udmi.service.messaging.MessageDispatcher;
import com.google.bos.udmi.service.messaging.MessageDispatcher.HandlerSpecification;
import com.google.bos.udmi.service.messaging.StateUpdate;
import com.google.bos.udmi.service.messaging.impl.MessageBase;
import com.google.bos.udmi.service.messaging.impl.MessageBase.Bundle;
import com.google.bos.udmi.service.messaging.impl.MessageBase.BundleException;
import com.google.bos.udmi.service.messaging.impl.MessageDispatcherImpl;
import com.google.bos.udmi.service.pod.ContainerBase;
import com.google.bos.udmi.service.pod.SimpleHandler;
import com.google.bos.udmi.service.pod.UdmiServicePod;
import com.google.common.collect.ImmutableList;
import com.google.udmi.util.Common;
import java.util.Arrays;
import java.util.Collection;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import org.jetbrains.annotations.TestOnly;
import udmi.schema.EndpointConfiguration;
import udmi.schema.Envelope;
import udmi.schema.Envelope.SubFolder;
import udmi.schema.Envelope.SubType;
import udmi.schema.UufiControlBlock.Action;

/**
 * Base class for UDMIS components.
 */
public abstract class ProcessorBase extends ContainerBase implements SimpleHandler {

  public static final String IOT_ACCESS_COMPONENT = "iot-access";
  public static final String PAYLOAD_KEY = "payload";
  static final Pattern SUBSET_KEY_ENVELOPE_PATTERN =
      Pattern.compile("^_?[a-z][a-z0-9]*(_[a-z0-9]+)*$");
  static final Pattern SUBSET_KEY_STRICT_PATTERN =
      Pattern.compile("^[a-z][a-z0-9]*(_[a-z0-9]+)*$");
  static final String CONTROL_KEY = "control";
  static final String CONTROL_ACTION_KEY = "action";
  static final String CONTROL_RESULT_KEY = "result";
  static final String CONTROL_STATUS_KEY = "status";
  private static final Map<SubFolder, SubSetConfigSpec> SUBSET_CONFIG_SPECS = Map.of(
      SubFolder.POINTSET, new SubSetConfigSpec("points", SUBSET_KEY_STRICT_PATTERN),
      SubFolder.DISCOVERY, new SubSetConfigSpec("scans", SUBSET_KEY_STRICT_PATTERN),
      SubFolder.BLOBSET, new SubSetConfigSpec("blobs", SUBSET_KEY_ENVELOPE_PATTERN)
  );
  private static final String RESET_CONFIG_VALUE = "reset_config";
  private static final String BREAK_CONFIG_VALUE = "break_json";
  private static final String EXTRA_FIELD_KEY = "extra_field";
  private static final String BROKEN_CONFIG_JSON =
      format("{ broken by %s == %s", EXTRA_FIELD_KEY, BREAK_CONFIG_VALUE);
  private static final String JSON_EMPTY_STRING = "\"\"";
  protected final MessageDispatcher dispatcher;
  private final MessageDispatcher sidecar;
  private final boolean isEnabled;
  protected IotAccessBase iotAccess;
  private final ImmutableList<HandlerSpecification> baseHandlers = ImmutableList.of(
      messageHandlerFor(Object.class, this::defaultHandler),
      messageHandlerFor(Exception.class, this::exceptionHandler)
  );
  protected DistributorPipe distributor;

  /**
   * Create a new configured component.
   */
  public ProcessorBase(EndpointConfiguration config) {
    super(config);
    isEnabled = isNullOrTruthy(variableSubstitution(config.enabled));
    ifNotTrueThen(isEnabled, () -> debug("Processor %s is disabled", containerId));
    dispatcher = ifTrueGet(isEnabled, () -> MessageDispatcher.from(config));
    sidecar = ifTrueGet(isEnabled, () -> MessageDispatcher.from(makeSidecarConfig(config)));
  }

  /**
   * Create a new instance of the given target class with the provided configuration.
   */
  public static <T extends ProcessorBase> T create(Class<T> clazz, EndpointConfiguration config) {
    try {
      return clazz.getDeclaredConstructor(EndpointConfiguration.class).newInstance(config);
    } catch (Exception e) {
      throw new RuntimeException("While instantiating class " + clazz.getName(), e);
    }
  }

  private static EndpointConfiguration makeSidecarConfig(EndpointConfiguration config) {
    if (config.side_id == null || config.side_id.isEmpty()) {
      return null;
    }
    EndpointConfiguration sidecar = deepCopy(config);
    sidecar.recv_id = null;
    sidecar.send_id = sidecar.side_id;
    sidecar.side_id = null;
    return sidecar;
  }

  /**
   * The default message handler. Defaults to ignore unexpected message types, but can be overridden
   * to provide component-specific behavior.
   */
  protected void defaultHandler(Object defaultedMessage) {
  }

  /**
   * Processing exception handler.
   */
  protected void exceptionHandler(Exception e) {
    if (e instanceof BundleException bundleException) {
      reflectError(getExceptionSubType(), bundleException);
      return;
    }
    MessageContinuation continuation = getContinuation(e);
    Envelope envelope = continuation == null ? new Envelope() : continuation.getEnvelope();
    String message = Common.getExceptionMessage(e);
    String payload = friendlyStackTrace(e);
    error(format("Received message exception: %s", payload));
    e.printStackTrace();
    BundleException bundleException = new BundleException(message, toStringMap(envelope), payload);
    reflectError(SubType.EVENTS, bundleException);
  }

  protected SubType getExceptionSubType() {
    return null;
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

  static Action extractControlAction(Map<?, ?> payloadMap) {
    for (Object key : payloadMap.keySet()) {
      if (!CONTROL_KEY.equals(key) && !VERSION_KEY.equals(key) && !TIMESTAMP_KEY.equals(key)) {
        throw new IllegalArgumentException(
            "Unexpected root property in UUFI control payload: " + key);
      }
    }
    Object controlObj = payloadMap.get(CONTROL_KEY);
    if (!(controlObj instanceof Map<?, ?> controlMap)) {
      throw new IllegalArgumentException("UUFI control block must be a JSON object");
    }
    if (controlMap.isEmpty()) {
      throw new IllegalArgumentException("UUFI control block cannot be empty");
    }
    for (Object key : controlMap.keySet()) {
      if (!CONTROL_ACTION_KEY.equals(key)) {
        throw new IllegalArgumentException(
            "Invalid property in UUFI control action request: " + key);
      }
    }
    Object actionObj = controlMap.get(CONTROL_ACTION_KEY);
    if (!(actionObj instanceof String actionStr)) {
      throw new IllegalArgumentException("UUFI control action must be a string");
    }
    try {
      return Action.fromValue(actionStr);
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException("Unsupported UUFI control action: " + actionStr);
    }
  }

  private static boolean isDeleteControl(Object rawPayload) {
    return rawPayload instanceof Map<?, ?> payloadMap
        && payloadMap.containsKey(CONTROL_KEY)
        && extractControlAction(payloadMap) == Action.DELETE;
  }

  private static void validateSubSetPayload(Object rawPayload) {
    if (!(rawPayload instanceof Map<?, ?> payloadMap)) {
      throw new IllegalArgumentException(
          "Partial config update payload must be a JSON object");
    }
    if (payloadMap.containsKey(CONTROL_KEY)) {
      Action action = extractControlAction(payloadMap);
      if (action != Action.DELETE) {
        throw new IllegalArgumentException(
            "Unsupported UUFI control action '" + action.value()
                + "' for partial config update");
      }
    }
  }

  protected String processConfigChange(Envelope envelope, Object payload, Date newLastStart) {
    // TODO: This should really be pushed down to ReflectProcessor, not sure why it's here.
    checkState(envelope != null && isNotEmpty(envelope.deviceId),
        "Config change requires deviceId (subFolder=%s, subSetKey=%s)",
        envelope != null ? envelope.subFolder : null,
        envelope != null ? envelope.subSetKey : null);
    SubFolder subFolder = envelope.subFolder;
    boolean partialSubSet = newLastStart == null && envelope.subSetKey != null;
    SubSetConfigSpec subSetSpec = null;
    if (partialSubSet) {
      subSetSpec = validateSubSetConfigRequest(subFolder, envelope.subSetKey);
      validateSubSetPayload(payload);
    }

    debug(format("Modifying device config %s/%s/%s %s", envelope.deviceRegistryId,
        envelope.deviceId, subFolder, envelope.transactionId));

    final SubSetConfigSpec activeSpec = subSetSpec;
    String configUpdate = iotAccess.modifyConfig(
        envelope, previous -> partialSubSet
            ? updateSubSetConfig(previous, envelope, payload, activeSpec)
            : updateConfig(previous, envelope, payload, newLastStart));

    if (configUpdate == null) {
      return null;
    }
    Envelope useAttributes = deepCopy(envelope);
    ifNotNullThen(newLastStart, start -> useAttributes.subType = SubType.CONFIG);
    useAttributes.subFolder = UPDATE;
    if (partialSubSet) {
      useAttributes.subSetKey = null;
    }
    checkState(useAttributes.subType == SubType.CONFIG);
    debug("Acknowledging config/%s %s %s", subFolder, useAttributes.transactionId,
        isoConvert(newLastStart));
    reflectMessage(useAttributes, configUpdate);
    return configUpdate;
  }

  protected void reflectError(SubType subType, BundleException bundleException) {
    Bundle bundle = bundleException.bundle;
    Map<String, String> errorMap = bundle.attributesMap;

    String invalid = errorMap.get(MessageBase.INVALID_ENVELOPE_KEY);
    if (invalid != null) {
      reflectInvalidEnvelope(bundleException, invalid);
      return;
    }

    // If the error comes from the reflect registry, then don't use the registry as the device,
    // so revert the default behavior (otherwise the message goes nowhere!).
    String registryId = errorMap.get(REGISTRY_ID_PROPERTY_KEY);
    if (reflectRegistry != null && reflectRegistry.equals(registryId)) {
      errorMap.put(REGISTRY_ID_PROPERTY_KEY, errorMap.get(DEVICE_ID_KEY));
      errorMap.put(DEVICE_ID_KEY, null);
    } else if (reflectRegistry == null) {
      warn("reflectRegistry is null, cannot perform registry-level error reflection correctly");
    }

    errorMap.put(SUBTYPE_PROPERTY_KEY, ifNotNullGet(subType, SubType::value));
    errorMap.computeIfAbsent(SUBFOLDER_PROPERTY_KEY, k -> SubFolder.ERROR.value());
    ErrorMessage errorMessage = new ErrorMessage();
    errorMessage.error = (String) bundle.message;
    errorMessage.data = encodeBase64(bundle.payload);
    errorMessage.version = UdmiServicePod.getDeployedConfig().udmi_version;
    errorMessage.timestamp = isoConvert();
    errorMap.put(PAYLOAD_KEY, encodeBase64(stringify(errorMessage)));
    error(format("Reflecting error %s/%s for %s, txn %s", errorMap.get(SUBTYPE_PROPERTY_KEY),
        errorMap.get(SUBFOLDER_PROPERTY_KEY),
        errorMap.get(DEVICE_ID_KEY),
        bundle.attributesMap.get("transactionId")));
    reflectString(makeReflectEnvelope(registryId, null, null), stringify(errorMap));
  }

  protected void reflectMessage(Envelope envelope, String message) {
    String deviceRegistryId = envelope.deviceRegistryId;

    if (deviceRegistryId == null) {
      return;
    }

    try {
      checkState(envelope.payload == null, "envelope payload is not null");
      String jsonEncoded = message.isEmpty() ? JSON_EMPTY_STRING : message;
      envelope.payload = encodeBase64(jsonEncoded);
      String principal = ofNullable(envelope.principal).orElse(UdmiServicePod.INSTANCE_ID);
      reflectString(makeReflectEnvelope(deviceRegistryId, envelope.source, principal),
          stringify(envelope));
    } catch (Exception e) {
      error(format("Message reflection error %s", friendlyStackTrace(e)));
    } finally {
      envelope.payload = null;
    }
  }

  /**
   * Register component specific handlers. Default implementation will scan methods for the
   * `@ProcessMessage` annotation.
   */
  protected void registerHandlers() {
    Arrays.stream(getClass().getMethods()).forEach(method -> {
      MessageHandler annotation = method.getAnnotation(MessageHandler.class);
      if (annotation != null) {
        Class<?>[] parameterTypes = method.getParameterTypes();
        checkState(parameterTypes.length == 1,
            "dispatch handlers should have exactly one argument");
        Class<?> messageType = parameterTypes[0];
        dispatcher.registerHandler(messageType, message -> {
          try {
            method.invoke(this, messageType.cast(message));
          } catch (Exception e) {
            throw new RuntimeException(
                "While invoking message annotation on " + getClass().getSimpleName(), e);
          }
        });
      }
    });
  }

  /**
   * Register default component handlers. Can be overridden to change underlying behavior.
   */
  protected void registerHandlers(Collection<HandlerSpecification> messageHandlers) {
    dispatcher.registerHandlers(messageHandlers);
  }

  protected void sideProcess(Envelope envelope, Object message) {
    ifNotNullThen(sidecar, car -> car.withEnvelope(envelope).publish(message),
        () -> processMessage(envelope, message));
  }

  protected void publishSidecarOrMain(Envelope envelope, Object message) {
    MessageDispatcher target = sidecar != null ? sidecar : dispatcher;
    target.withEnvelope(envelope).publish(message);
  }

  private void mungeConfigDebug(Envelope attributes, Object lastConfig, String reason) {
    debug("Munge config %s, %s/%s last_config %s %s", reason,
        attributes.deviceRegistryId, attributes.deviceId, lastConfig, attributes.transactionId);
  }

  private void reflectInvalidEnvelope(BundleException bundleException, String invalid) {
    Map<String, String> envelopeMap = bundleException.bundle.attributesMap;
    error(format("Reflecting invalid %s/%s for %s: %s", envelopeMap.get(SUBTYPE_PROPERTY_KEY),
        envelopeMap.get(SUBFOLDER_PROPERTY_KEY), envelopeMap.get(DEVICE_ID_KEY), invalid));
    String deviceRegistryId = envelopeMap.get(REGISTRY_ID_PROPERTY_KEY);
    envelopeMap.put("payload", encodeBase64(bundleException.bundle.payload));
    reflectString(makeReflectEnvelope(deviceRegistryId, null, null), stringify(envelopeMap));
  }

  private void reflectString(Envelope envelope, String commandString) {
    ifNotNullThen(iotAccess, () ->
        iotAccess.sendCommand(envelope, SubFolder.UDMI, commandString));
  }

  protected Envelope makeReflectEnvelope(String registryId, String source, String principal) {
    Envelope envelope = new Envelope();
    envelope.deviceRegistryId = reflectRegistry;
    envelope.deviceId = registryId;
    envelope.source = source;
    envelope.principal = principal;
    return envelope;
  }

  private String updateSubSetConfig(Entry<Long, String> previous, Envelope attributes,
      Object rawPayload, SubSetConfigSpec spec) {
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
    if (isDeleteControl(rawPayload)) {
      Map<String, Object> subFolderMap = getSubMapNull(fullConfig, subFolderKey);
      Map<String, Object> entriesMap = getSubMapNull(subFolderMap, spec.containerField());
      if (entriesMap == null || !entriesMap.containsKey(subSetKey)) {
        return null;
      }
      entriesMap.remove(subSetKey);
      reason = subFolderKey + "/" + subSetKey + ":delete";
    } else {
      Map<String, Object> entryMap = new HashMap<>(mapCast(rawPayload));
      Map<String, Object> subFolderMap = getSubMapDefault(fullConfig, subFolderKey);
      Map<String, Object> entriesMap = getSubMapDefault(subFolderMap, spec.containerField());
      entriesMap.put(subSetKey, entryMap);
      reason = subFolderKey + "/" + subSetKey;
    }

    String updateTimestamp = isoConvert();
    fullConfig.put(TIMESTAMP_KEY, updateTimestamp);
    fullConfig.put(VERSION_KEY, UDMI_VERSION);

    Long prevVersion = previous != null ? previous.getKey() : null;
    augmentPayload(fullConfig, attributes.transactionId, prevVersion);
    mungeConfigDebug(attributes, updateTimestamp, reason);
    return compressJsonString(fullConfig, MAX_CONFIG_LENGTH);
  }

  private String updateConfig(Entry<Long, String> previous, Envelope attributes,
      Object rawPayload, Date newLastStart) {
    if (rawPayload instanceof String stringPayload) {
      return stringPayload;
    }
    Map<String, Object> updatePayload = mapCast(rawPayload);
    Object extraField = ifNotNullGet(updatePayload, p -> p.remove(EXTRA_FIELD_KEY));
    boolean resetConfig = RESET_CONFIG_VALUE.equals(extraField);
    boolean breakConfig = BREAK_CONFIG_VALUE.equals(extraField);
    final Map<String, Object> payload;

    final String reason;

    if (resetConfig) {
      reason = Objects.toString(extraField);
      payload = new HashMap<>();
    } else if (breakConfig) {
      mungeConfigDebug(attributes, "undefined", (String) extraField);
      return BROKEN_CONFIG_JSON;
    } else if (newLastStart != null) {
      String prevVal = previous != null ? previous.getValue() : null;
      payload = asMap(isNotEmpty(prevVal) ? prevVal : EMPTY_JSON);
      augmentPayload(payload, attributes.transactionId, previous.getKey());
      String update = updateWithLastStart(payload, newLastStart);
      ifNotNullThen(update,
          () -> mungeConfigDebug(attributes, payload.get(TIMESTAMP_KEY), "last_start"));
      return update;
    } else if (attributes.subFolder == UPDATE) {
      reason = "update";
      payload = new HashMap<>(updatePayload);
    } else {
      ifNotNullThen(extraField,
          field -> warn(format("Ignoring unknown %s value %s", EXTRA_FIELD_KEY, extraField)));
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

    augmentPayload(payload, attributes.transactionId, previous.getKey());
    mungeConfigDebug(attributes, updateTimestamp, reason);
    return compressJsonString(payload, MAX_CONFIG_LENGTH);
  }

  private void augmentPayload(Map<String, Object> payload, String transactionId, Long version) {
    try {
      Map<String, Object> asMap = getSubMapNull(getSubMapNull(payload, "system"), "testing");
      ifNotNullThen(asMap, map -> map.put("transaction_id", transactionId));
      ifNotNullThen(asMap, map -> map.put("config_base", version));
    } catch (Exception e) {
      warn("Could not augment config with transactionId %s", transactionId);
    }
  }

  private String updateWithLastStart(Map<String, Object> oldPayload, Date newLastStart) {
    Map<String, Object> oldSystem = getSubMapNull(oldPayload, "system");
    Map<String, Object> oldOperation = getSubMapNull(oldSystem, "operation");
    if (oldOperation == null) {
      return null;
    }

    Date oldLastStart = getDate((String) oldOperation.get("last_start"));
    boolean shouldUpdate = oldLastStart == null || oldLastStart.before(newLastStart);
    debug("Last start was %s, now %s, updating %s", isoConvert(oldLastStart),
        isoConvert(newLastStart), shouldUpdate);
    if (!shouldUpdate) {
      return null;
    }

    Map<String, Object> newSystem = getSubMapDefault(oldPayload, "system");
    Map<String, Object> newOperation = getSubMapDefault(newSystem, "operation");
    newOperation.put("last_start", newLastStart);
    return stringify(oldPayload);
  }

  /**
   * Activate this component.
   */
  public void activate() {
    super.activate();
    iotAccess = UdmiServicePod.getComponent(IOT_ACCESS_COMPONENT);
    distributor = UdmiServicePod.maybeGetComponent(DistributorPipe.class);
    if (dispatcher != null) {
      registerHandlers(baseHandlers);
      registerHandlers();
      dispatcher.activate();
    }
  }

  public int getMessageCount(Class<?> clazz) {
    return dispatcher.getHandlerCount(clazz);
  }

  public boolean isEnabled() {
    return isEnabled;
  }

  @Override
  public void processMessage(Envelope envelope, Object message) {
    debug("Process message " + stringifyTerse(envelope));
    trace("Message payload " + stringifyTerse(message));
    ((MessageDispatcherImpl) dispatcher).processMessage(envelope, message);
  }

  /**
   * Shutdown the component.
   */
  public void shutdown() {
    if (dispatcher != null) {
      dispatcher.shutdown();
    }
    if (sidecar != null) {
      sidecar.shutdown();
    }
  }

  record SubSetConfigSpec(String containerField, Pattern keyPattern) {
  }

  /**
   * Simple exception indicator that a parse error occurred, so it wasn't something about the new
   * config, but the previous config, so should essentially be retried.
   */
  public static class PreviousParseException extends RuntimeException {

    public PreviousParseException(String message, Exception cause) {
      super(message, cause);
    }
  }

  // TODO: This really should be encapsulated in a proper JSON-schema structure.
  static class ErrorMessage {

    public String timestamp;
    public String version;
    public String error;
    public String data;
  }

  void publish(Envelope attributes, Object message) {
    dispatcher.withEnvelope(attributes).publish(message);
  }

  /**
   * Publish a message (using the internal dispatcher).
   */
  void publish(Object message) {
    dispatcher.publish(message);
  }

  <T> void registerHandler(Class<T> clazz, Consumer<T> handler) {
    dispatcher.registerHandler(clazz, handler);
  }

  public MessageContinuation getContinuation(Object message) {
    return dispatcher.getContinuation(message);
  }

  @TestOnly
  public MessageDispatcher getDispatcher() {
    return dispatcher;
  }

  void updateLastStart(Envelope envelope, StateUpdate message) {
    if (message == null || message.system == null || message.system.operation == null
        || message.system.operation.last_start == null) {
      return;
    }

    try {
      Date newLastStart = message.system.operation.last_start;
      String config = processConfigChange(envelope, new HashMap<>(), newLastStart);
      debug("Config last_start update for %s/%s against state last_start %s, updated %s",
          envelope.deviceRegistryId, envelope.deviceId, isoConvert(newLastStart), config != null);
      ifNotNullThen(config,
          newConfig -> dispatcher.publish(fromJsonString(newConfig, ConfigUpdate.class)));
    } catch (Exception e) {
      debug("Could not process config last_state update, skipping: "
          + friendlyStackTrace(e));
    }
  }
}
