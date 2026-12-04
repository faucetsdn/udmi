package com.google.bos.udmi.service.core;

import static com.google.bos.udmi.service.messaging.MessageDispatcher.messageHandlerFor;
import static com.google.common.base.Preconditions.checkState;
import static com.google.udmi.util.Common.DEVICE_ID_KEY;
import static com.google.udmi.util.Common.REGISTRY_ID_PROPERTY_KEY;
import static com.google.udmi.util.Common.SUBFOLDER_PROPERTY_KEY;
import static com.google.udmi.util.Common.SUBTYPE_PROPERTY_KEY;
import static com.google.udmi.util.GeneralUtils.deepCopy;
import static com.google.udmi.util.GeneralUtils.encodeBase64;
import static com.google.udmi.util.GeneralUtils.friendlyStackTrace;
import static com.google.udmi.util.GeneralUtils.fromJsonString;
import static com.google.udmi.util.GeneralUtils.ifNotNullGet;
import static com.google.udmi.util.GeneralUtils.ifNotNullThen;
import static com.google.udmi.util.GeneralUtils.ifNotTrueThen;
import static com.google.udmi.util.GeneralUtils.ifTrueGet;
import static com.google.udmi.util.GeneralUtils.isNullOrTruthy;
import static com.google.udmi.util.JsonUtil.isoConvert;
import static com.google.udmi.util.JsonUtil.mapCast;
import static com.google.udmi.util.JsonUtil.stringify;
import static com.google.udmi.util.JsonUtil.stringifyTerse;
import static com.google.udmi.util.JsonUtil.toStringMap;
import static java.lang.String.format;
import static java.util.Optional.ofNullable;
import static udmi.schema.Envelope.SubFolder.UPDATE;

import com.google.bos.udmi.service.access.IotAccessBase;
import com.google.bos.udmi.service.core.DeviceConfigService.ConfigMutationResult;
import com.google.bos.udmi.service.core.DeviceConfigService.SubSetConfigSpec;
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
import java.util.function.Consumer;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.TestOnly;
import udmi.schema.EndpointConfiguration;
import udmi.schema.Envelope;
import udmi.schema.Envelope.SubFolder;
import udmi.schema.Envelope.SubType;

/**
 * Base class for UDMIS components.
 */
public abstract class ProcessorBase extends ContainerBase implements SimpleHandler {

  public static final String IOT_ACCESS_COMPONENT = "iot-access";
  public static final String PAYLOAD_KEY = "payload";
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

  protected ConfigMutationResult deleteUufiSubSetConfig(Envelope envelope) {
    SubSetConfigSpec subSetSpec =
        DeviceConfigService.validateSubSetConfigRequest(envelope.subFolder, envelope.subSetKey);
    ConfigMutationResult result = DeviceConfigService.applySubSetConfigChange(
        iotAccess, envelope, null, subSetSpec, this::debug);
    reflectConfigUpdate(envelope, result.configJson(), null, true);
    return result;
  }

  protected ConfigMutationResult processUufiConfigChange(Envelope envelope, Object payload) {
    if (envelope.subSetKey != null) {
      SubSetConfigSpec subSetSpec =
          DeviceConfigService.validateSubSetConfigRequest(envelope.subFolder, envelope.subSetKey);
      DeviceConfigService.validateSubSetEntryPayload(payload, subSetSpec, true);
      ConfigMutationResult result = DeviceConfigService.applySubSetConfigChange(
          iotAccess, envelope, mapCast(payload), subSetSpec, this::debug);
      reflectConfigUpdate(envelope, result.configJson(), null, true);
      return result;
    }
    ConfigMutationResult result = DeviceConfigService.applyWholeBlockConfigChange(
        iotAccess, envelope, payload, null, false, true, this::debug, this::warn);
    reflectConfigUpdate(envelope, result.configJson(), null, false);
    return result;
  }

  private String reflectConfigUpdate(Envelope envelope, String configUpdate, Date newLastStart,
      boolean clearSubSetKey) {
    if (configUpdate == null) {
      return null;
    }
    Envelope useAttributes = deepCopy(envelope);
    ifNotNullThen(newLastStart, start -> useAttributes.subType = SubType.CONFIG);
    useAttributes.subFolder = UPDATE;
    if (clearSubSetKey) {
      useAttributes.subSetKey = null;
    }
    checkState(useAttributes.subType == SubType.CONFIG);
    debug("Acknowledging config/%s %s %s", envelope.subFolder, useAttributes.transactionId,
        isoConvert(newLastStart));
    reflectMessage(useAttributes, configUpdate);
    return configUpdate;
  }

  protected String processConfigChange(Envelope envelope, Object payload, Date newLastStart) {
    // Internal reflector/state path (preserves legacy sequencer backdoors).
    if (newLastStart == null && envelope.subSetKey != null) {
      SubSetConfigSpec subSetSpec =
          DeviceConfigService.validateSubSetConfigRequest(envelope.subFolder, envelope.subSetKey);
      DeviceConfigService.validateSubSetEntryPayload(payload, subSetSpec, false);
      ConfigMutationResult result = DeviceConfigService.applySubSetConfigChange(
          iotAccess, envelope, mapCast(payload), subSetSpec, this::debug);
      return reflectConfigUpdate(envelope, result.configJson(), null, true);
    }
    ConfigMutationResult result = DeviceConfigService.applyWholeBlockConfigChange(
        iotAccess, envelope, payload, newLastStart, true, false, this::debug, this::warn);
    return reflectConfigUpdate(envelope, result.configJson(), newLastStart, false);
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

  protected void publishUufiSidecarOrMain(Envelope envelope, Object message,
      @Nullable String uufiTopic) {
    MessageDispatcher target = sidecar != null ? sidecar : dispatcher;
    if (target instanceof MessageDispatcherImpl impl) {
      Bundle bundle = impl.makeMessageBundle(envelope, message);
      bundle.uufiChannel = true;
      bundle.uufiTopic = uufiTopic;
      impl.publishBundle(bundle);
    } else {
      target.withEnvelope(envelope).publish(message);
    }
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
