package com.google.bos.udmi.service.core;

import static com.google.bos.udmi.service.pod.UdmiServicePod.UDMI_VERSION;
import static com.google.udmi.util.GeneralUtils.catchToNull;
import static com.google.udmi.util.GeneralUtils.deepCopy;
import static com.google.udmi.util.GeneralUtils.friendlyStackTrace;
import static com.google.udmi.util.GeneralUtils.getSubMapNull;
import static com.google.udmi.util.GeneralUtils.isNotEmpty;
import static com.google.udmi.util.JsonUtil.convertTo;
import static com.google.udmi.util.JsonUtil.convertToStrict;
import static com.google.udmi.util.JsonUtil.fromString;
import static com.google.udmi.util.JsonUtil.isoConvert;
import static com.google.udmi.util.JsonUtil.toMap;
import static java.util.Optional.ofNullable;

import com.google.bos.udmi.service.access.IotAccessBase.ConfigConflictException;
import com.google.bos.udmi.service.core.DeviceConfigService.ConfigMutationResult;
import com.google.bos.udmi.service.core.DeviceConfigService.SubSetConfigSpec;
import com.google.bos.udmi.service.messaging.MessageContinuation;
import com.google.bos.udmi.service.messaging.StateUpdate;
import com.google.bos.udmi.service.messaging.impl.MessageBase.BundleException;
import com.google.bos.udmi.service.messaging.impl.PubSubPipe;
import com.google.bos.udmi.service.pod.UdmiServicePod;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Strings;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.google.common.util.concurrent.Striped;
import com.google.udmi.util.CleanDateFormat;
import com.google.udmi.util.Common;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;
import java.util.regex.Pattern;
import org.jetbrains.annotations.Nullable;
import udmi.schema.Category;
import udmi.schema.CloudModel;
import udmi.schema.EndpointConfiguration;
import udmi.schema.EndpointConfiguration.Protocol;
import udmi.schema.Entry;
import udmi.schema.Envelope;
import udmi.schema.Envelope.SubFolder;
import udmi.schema.Envelope.SubType;
import udmi.schema.Level;
import udmi.schema.Metadata;
import udmi.schema.SystemModel;
import udmi.schema.UdmiConfig;
import udmi.schema.UdmiState;
import udmi.schema.UufiControl;
import udmi.schema.UufiControlBlock;
import udmi.schema.UufiControlBlock.Action;
import udmi.schema.UufiControlBlock.Result;

/**
 * Processor for the Unified UDMI Functional Interface (UUFI).
 */
@ComponentName("uufi")
public class UufiProcessor extends ProcessorBase {

  private static final String UDMIS_SOURCE = "udmis";
  private static final String PUBSUB_UDMIS_SOURCE =
      PubSubPipe.PUBSUB_SOURCE + Common.SOURCE_SEPARATOR + UDMIS_SOURCE;
  private static final String CONTROL_KEY = "control";
  private static final String CONTROL_ACTION_KEY = "action";
  private static final String CONTROL_RESULT_KEY = "result";
  private static final String CONTROL_STATUS_KEY = "status";
  private static final String SCHEMA_VALIDATION_PREFIX = "Schema validation failed";
  private static final Pattern SCHEMA_VERSION_PATTERN =
      Pattern.compile("^[0-9]+(\\.[0-9]+)*(-[A-Za-z0-9.]+)?$");
  private static final long DEDUP_TTL_MINUTES = 5;
  private static final long DEDUP_MAX_SIZE = 10_000;
  private static final int DEDUP_LOCK_STRIPES = 64;
  private static final int MAX_ERROR_CAUSE_DEPTH = 5;

  enum FlowRole {
    INGRESS,
    OUTBOUND,
    EVENTS_OUTBOUND
  }

  private record CachedReply(Envelope envelope, Object payload, @Nullable String uufiTopic) {
  }

  private boolean pubSubProtocol;
  private final FlowRole flowRole;
  private final Cache<String, CachedReply> mutationReplyCache = CacheBuilder.newBuilder()
      .expireAfterWrite(DEDUP_TTL_MINUTES, TimeUnit.MINUTES)
      .maximumSize(DEDUP_MAX_SIZE)
      .build();
  private final Striped<Lock> mutationDedupLocks = Striped.lock(DEDUP_LOCK_STRIPES);

  /**
   * Create a new UUFI processor instance.
   */
  public UufiProcessor(EndpointConfiguration config) {
    super(config);
    pubSubProtocol = Protocol.PUBSUB.equals(config.protocol);
    flowRole = resolveFlowRole(config);
    info("UUFI Processor initialized (pubsub=%s, role=%s)", pubSubProtocol, flowRole);
  }

  private static FlowRole resolveFlowRole(EndpointConfiguration config) {
    String name = config != null ? config.name : null;
    if ("uufi_events".equals(name)) {
      return FlowRole.EVENTS_OUTBOUND;
    }
    if ("uufi_out".equals(name) || "uufi_state".equals(name)) {
      return FlowRole.OUTBOUND;
    }
    return FlowRole.INGRESS;
  }

  @VisibleForTesting
  void setPubSubProtocolForTest(boolean pubSubProtocol) {
    this.pubSubProtocol = pubSubProtocol;
  }

  private static boolean isSystemSource(Object source) {
    return UDMIS_SOURCE.equals(source) || PUBSUB_UDMIS_SOURCE.equals(source);
  }

  private static boolean isExcludedErrorChannel(Envelope envelope) {
    return envelope != null
        && (envelope.subFolder == SubFolder.ERROR || envelope.subType == SubType.ERRORS);
  }

  private static boolean hasControlRoot(Object payload) {
    return payload instanceof Map<?, ?> payloadMap && payloadMap.containsKey(CONTROL_KEY);
  }

  private static boolean isSystemControlPayload(Object payload) {
    if (!(payload instanceof Map<?, ?> payloadMap) || !payloadMap.containsKey(CONTROL_KEY)) {
      return false;
    }
    Object controlObj = payloadMap.get(CONTROL_KEY);
    if (!(controlObj instanceof Map<?, ?> controlMap)) {
      return false;
    }
    return !controlMap.containsKey(CONTROL_ACTION_KEY)
        && (controlMap.containsKey(CONTROL_STATUS_KEY)
            || controlMap.containsKey(CONTROL_RESULT_KEY));
  }

  private static Action extractControlAction(Map<?, ?> payloadMap) {
    if (!(payloadMap.get(Common.VERSION_KEY) instanceof String versionStr)
        || versionStr.isEmpty()
        || !(payloadMap.get(Common.TIMESTAMP_KEY) instanceof String timestampStr)
        || timestampStr.isEmpty()) {
      throw new IllegalArgumentException(
          "UUFI control payload requires string version and RFC 3339 timestamp");
    }
    final UufiControl parsed;
    try {
      parsed = convertToStrict(UufiControl.class, payloadMap);
    } catch (Exception e) {
      throw new IllegalArgumentException(
          "Invalid UUFI control payload: " + Common.getExceptionMessage(e), e);
    }
    if (parsed == null || parsed.timestamp == null) {
      throw new IllegalArgumentException("UUFI control payload requires valid timestamp");
    }
    if (parsed.control == null || parsed.control.action == null) {
      throw new IllegalArgumentException("UUFI control action request requires control.action");
    }
    if (parsed.control.result != null || parsed.control.status != null) {
      throw new IllegalArgumentException(
          "UUFI control action cannot be combined with result or status");
    }
    return parsed.control.action;
  }

  private static void requireDeviceCoordinates(Envelope envelope, String operation) {
    if (Strings.isNullOrEmpty(envelope.deviceRegistryId)
        || Strings.isNullOrEmpty(envelope.deviceId)) {
      throw new IllegalArgumentException(
          "Missing required deviceRegistryId/deviceId for UUFI " + operation);
    }
  }

  private static void validateEnvelopeSubSetKey(String subSetKey) {
    if (subSetKey != null
        && !DeviceConfigService.SUBSET_KEY_ENVELOPE_PATTERN.matcher(subSetKey).matches()) {
      throw new IllegalArgumentException("Invalid subSetKey: " + subSetKey);
    }
  }

  private static void validateEnvelopeSchemaVersion(@Nullable String schemaVersion) {
    if (schemaVersion != null && !SCHEMA_VERSION_PATTERN.matcher(schemaVersion).matches()) {
      throw new IllegalArgumentException("Invalid schemaVersion: " + schemaVersion);
    }
  }

  private static String extractString(Object primary, String fallback) {
    if (primary instanceof String str && !str.isEmpty()) {
      return str;
    }
    return fallback;
  }

  private static @Nullable String dedupKey(@Nullable String principal,
      @Nullable String transactionId) {
    if (Strings.isNullOrEmpty(principal) || Strings.isNullOrEmpty(transactionId)) {
      return null;
    }
    return principal + "\0" + transactionId;
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> scrubCloudModelMap(Map<String, Object> raw) {
    Map<String, Object> scrubbed = new HashMap<>(raw);
    scrubbed.remove("password");
    scrubbed.remove("credentials");
    Object deviceIdsObj = scrubbed.get("device_ids");
    if (deviceIdsObj instanceof Map<?, ?> deviceIdsMap) {
      Map<String, Object> scrubbedDevices = new HashMap<>();
      for (Map.Entry<?, ?> entry : deviceIdsMap.entrySet()) {
        Object val = entry.getValue();
        if (val instanceof Map<?, ?> childMap) {
          scrubbedDevices.put(String.valueOf(entry.getKey()),
              scrubCloudModelMap((Map<String, Object>) childMap));
        } else if (val != null) {
          scrubbedDevices.put(String.valueOf(entry.getKey()),
              scrubCloudModelMap(toMap(val)));
        }
      }
      scrubbed.put("device_ids", scrubbedDevices);
    }
    return scrubbed;
  }

  private static String errorCategoryFor(Envelope envelope, Exception e) {
    if (e instanceof ConfigConflictException) {
      return Category.SYSTEM_CONFIG_APPLY;
    }
    boolean isConfig = envelope != null && envelope.subType == SubType.CONFIG;
    if (e instanceof IllegalArgumentException) {
      if (isConfig && e.getMessage() != null
          && e.getMessage().startsWith(SCHEMA_VALIDATION_PREFIX)) {
        return Category.VALIDATION_DEVICE_SCHEMA;
      }
      return isConfig ? Category.SYSTEM_CONFIG_PARSE : Category.VALIDATION_DEVICE_RECEIVE;
    }
    return isConfig ? Category.SYSTEM_CONFIG_APPLY : Category.VALIDATION_DEVICE_RECEIVE;
  }

  private static String buildErrorDetail(Exception e) {
    List<String> parts = new ArrayList<>();
    Throwable current = e;
    int depth = 0;
    while (current != null && depth < MAX_ERROR_CAUSE_DEPTH) {
      String msg = current.getMessage();
      String entry = Strings.isNullOrEmpty(msg)
          ? current.getClass().getSimpleName()
          : current.getClass().getSimpleName() + ": " + msg;
      parts.add(entry);
      current = current.getCause();
      depth++;
    }
    return String.join("; caused by: ", parts);
  }

  @Override
  protected void exceptionHandler(Exception e) {
    if (e instanceof BundleException bundleException) {
      handleUufiBundleException(bundleException);
      return;
    }
    error("Unhandled UUFI processor exception (suppressed from reflect error channel): "
        + friendlyStackTrace(e));
  }

  private void handleUufiBundleException(BundleException bundleException) {
    Map<String, String> attrs =
        bundleException.bundle != null ? bundleException.bundle.attributesMap : null;
    if (attrs == null) {
      warn("Dropping UUFI BundleException without attributes: %s",
          Common.getExceptionMessage(bundleException));
      return;
    }
    String source = attrs.get(Common.SOURCE_KEY);
    if (isSystemSource(source)) {
      debug("Dropping UUFI BundleException from system source %s", source);
      return;
    }
    final String principal = attrs.get(Common.PRINCIPAL_KEY);
    final String transactionId = attrs.get(Common.TRANSACTION_KEY);
    Envelope reqEnv = new Envelope();
    reqEnv.subType = catchToNull(() -> SubType.fromValue(attrs.get(Common.SUBTYPE_PROPERTY_KEY)));
    reqEnv.subFolder = catchToNull(
        () -> SubFolder.fromValue(attrs.get(Common.SUBFOLDER_PROPERTY_KEY)));
    if (isExcludedErrorChannel(reqEnv)
        || (reqEnv.subType == SubType.CONFIG && reqEnv.subFolder == SubFolder.UDMI)) {
      debug("Dropping UUFI BundleException on excluded/handshake channel %s/%s",
          reqEnv.subType, reqEnv.subFolder);
      return;
    }
    reqEnv.deviceRegistryId = attrs.get(Common.REGISTRY_ID_PROPERTY_KEY);
    reqEnv.deviceId = attrs.get(Common.DEVICE_ID_KEY);
    reqEnv.deviceGuid = attrs.get(Common.DEVICE_GUID_KEY);
    reqEnv.providerId = attrs.get(Common.PROVIDER_ID_KEY);
    reqEnv.subSetKey = attrs.get(Common.SUBSET_KEY);
    reqEnv.projectId = attrs.get(Common.PROJECT_ID_PROPERTY_KEY);
    reqEnv.principal = principal;
    reqEnv.transactionId = transactionId;

    boolean hasMinimalProps = !Strings.isNullOrEmpty(principal)
        && reqEnv.subType != null && reqEnv.subFolder != null;
    if (!hasMinimalProps) {
      warn("Dropping UUFI BundleException without minimal routing properties "
          + "(pubsub=%s, principal=%s, subType=%s, subFolder=%s): %s",
          pubSubProtocol, principal, reqEnv.subType, reqEnv.subFolder,
          Common.getExceptionMessage(bundleException));
      return;
    }
    String uufiTopic = bundleException.bundle != null ? bundleException.bundle.uufiTopic : null;
    sendControlError(reqEnv, principal, transactionId,
        errorCategoryFor(reqEnv, bundleException), bundleException, uufiTopic);
  }

  @Override
  protected void defaultHandler(Object message) {
    MessageContinuation continuation = getContinuation(message);
    Envelope envelope = continuation.getEnvelope();

    boolean isUufiIngress = continuation.isUufiChannel()
        || (pubSubProtocol && flowRole == FlowRole.INGRESS);

    try {
      if (isUufiIngress) {
        if (pubSubProtocol) {
          handlePubSubIngress(envelope, message);
        } else {
          handleMqttIngress(envelope, message, continuation.getUufiTopic());
        }
      } else {
        if (isExcludedErrorChannel(envelope)) {
          debug("Dropping excluded error channel %s/%s from UUFI outbound",
              envelope.subType, envelope.subFolder);
          return;
        }
        info("Processing UUFI outbound message %s/%s", envelope.subType, envelope.subFolder);
        handleUufiOutbound(envelope, message);
      }
    } catch (Exception e) {
      error("Error processing UUFI message: " + friendlyStackTrace(e));
    }
  }

  private void handlePubSubIngress(Envelope envelope, Object message) {
    info("Received UUFI PubSub message: type=%s, folder=%s, source=%s, principal=%s",
        envelope.subType, envelope.subFolder, envelope.source, envelope.principal);

    if (isSystemSource(envelope.source)) {
      debug("Ignoring loopback of PubSub message from source %s", envelope.source);
      return;
    }

    if (isHandshake(envelope)) {
      info("Processing UUFI handshake request");
      handleHandshake(envelope, convertTo(UdmiState.class, message));
      return;
    }

    if (envelope.subType == SubType.CONFIG && envelope.subFolder == SubFolder.UDMI) {
      info("Ignoring loopback of UUFI handshake reply");
      return;
    }

    if (isExcludedErrorChannel(envelope)) {
      debug("Dropping excluded error channel %s/%s on UUFI PubSub ingress",
          envelope.subType, envelope.subFolder);
      return;
    }

    String reqPrincipal = envelope.principal;
    String reqTxnId = envelope.transactionId;
    if (Strings.isNullOrEmpty(reqPrincipal)) {
      warn("Dropping UUFI PubSub client message without principal for %s/%s",
          envelope.subType, envelope.subFolder);
      return;
    }

    Object payload = toMap(message);

    if (isSystemControlPayload(payload)) {
      warn("Dropping client-originated UUFI system control message for %s/%s "
          + "(principal=%s, txn=%s)",
          envelope.subType, envelope.subFolder, reqPrincipal, reqTxnId);
      return;
    }

    try {
      if (envelope.subType == null || envelope.subFolder == null) {
        throw new IllegalArgumentException(String.format(
            "Missing required UUFI envelope fields: subType=%s, subFolder=%s",
            envelope.subType, envelope.subFolder));
      }
      validateEnvelopeSubSetKey(envelope.subSetKey);
      validateEnvelopeSchemaVersion(envelope.schemaVersion);
      Envelope innerEnvelope = deepCopy(envelope);
      innerEnvelope.payload = null;
      innerEnvelope.gatewayId = null;
      dispatchUufiRequest(innerEnvelope, payload, reqPrincipal, reqTxnId, null);
    } catch (Exception e) {
      error("Error processing UUFI PubSub request: " + friendlyStackTrace(e));
      sendControlError(envelope, reqPrincipal, reqTxnId,
          errorCategoryFor(envelope, e), e, null);
    }
  }

  private void handleMqttIngress(Envelope envelope, Object message, @Nullable String uufiTopic) {
    Map<String, Object> messageMap = toMap(message);
    String principal = extractString(messageMap.get(Common.PRINCIPAL_KEY), envelope.principal);

    info("Received UUFI message: type=%s, folder=%s, source=%s, principal=%s",
        envelope.subType, envelope.subFolder, envelope.source, principal);

    if (isSystemSource(envelope.source) || isSystemSource(messageMap.get(Common.SOURCE_KEY))) {
      debug("Ignoring loopback of message from udmis source");
      return;
    }

    if (isHandshake(envelope)) {
      info("Processing UUFI handshake request");
      try {
        handleHandshake(envelope, extractHandshakeState(envelope, messageMap));
      } catch (Exception e) {
        String reqTxnId = extractString(
            messageMap.get(Common.TRANSACTION_KEY), envelope.transactionId);
        error("Error processing UUFI MQTT handshake: " + friendlyStackTrace(e));
        sendControlError(envelope, principal, reqTxnId,
            errorCategoryFor(envelope, e), e, uufiTopic);
      }
      return;
    }

    if (envelope.subType == SubType.CONFIG && envelope.subFolder == SubFolder.UDMI) {
      info("Ignoring loopback of UUFI handshake reply");
      return;
    }

    if (isExcludedErrorChannel(envelope)) {
      debug("Dropping excluded error channel %s/%s on UUFI MQTT ingress",
          envelope.subType, envelope.subFolder);
      return;
    }

    debug("UUFI message keys: " + messageMap.keySet());
    if (messageMap.get(Common.GATEWAY_ID_KEY) instanceof String gatewayId
        && DistributorPipe.clientId != null
        && gatewayId.startsWith(DistributorPipe.clientId)) {
      info("Ignoring loopback of system message from gateway " + gatewayId);
      return;
    }

    info("Processing UUFI inbound message %s/%s", envelope.subType, envelope.subFolder);
    handleUufiMqttInbound(envelope, messageMap, uufiTopic);
  }

  private boolean isHandshake(Envelope envelope) {
    return envelope.subType == SubType.STATE && envelope.subFolder == SubFolder.UDMI;
  }

  private UdmiState extractHandshakeState(Envelope envelope, Map<String, Object> messageMap) {
    if (envelope.principal == null
        && messageMap.get(Common.PRINCIPAL_KEY) instanceof String p && !p.isEmpty()) {
      envelope.principal = p;
    }
    if (envelope.transactionId == null
        && messageMap.get(Common.TRANSACTION_KEY) instanceof String txn && !txn.isEmpty()) {
      envelope.transactionId = txn;
    }
    if (messageMap.get(Common.SOURCE_KEY) instanceof String src && !src.isEmpty()) {
      envelope.source = src;
    }
    if (messageMap.get(Common.PROJECT_ID_PROPERTY_KEY) instanceof String proj && !proj.isEmpty()) {
      envelope.projectId = proj;
    }
    Object nestedPayload = messageMap.get(PAYLOAD_KEY);
    if (!(nestedPayload instanceof Map<?, ?>)) {
      throw new IllegalArgumentException(
          "UUFI MQTT handshake requires wrapped payload object under 'payload' key");
    }
    return convertTo(UdmiState.class, nestedPayload);
  }

  private void handleHandshake(Envelope envelope, UdmiState state) {
    String source = Optional.ofNullable(state.setup).map(setup -> setup.msg_source)
        .orElse(envelope.source);
    String transactionId = Optional.ofNullable(state.setup).map(setup -> setup.transaction_id)
        .orElse(envelope.transactionId);

    debug("Received UUFI handshake from %s (txn: %s)", source, transactionId);

    Envelope replyEnvelope = new Envelope();
    replyEnvelope.subType = SubType.CONFIG;
    replyEnvelope.subFolder = SubFolder.UDMI;
    replyEnvelope.projectId = envelope.projectId;
    replyEnvelope.source = UDMIS_SOURCE;
    replyEnvelope.principal = Optional.ofNullable(envelope.principal).orElse(source);
    replyEnvelope.transactionId = transactionId;
    replyEnvelope.publishTime = CleanDateFormat.cleanDate();

    info("Sending UUFI handshake reply to %s (txn: %s)", source, transactionId);

    UdmiConfig config = UdmiServicePod.getUdmiConfig(state);
    publishUufiMessage(replyEnvelope, config, null);
  }

  private void handleUufiMqttInbound(Envelope envelope, Map<String, Object> messageMap,
      @Nullable String uufiTopic) {
    Map<String, Object> mutableMap = toMap(messageMap);
    final Object payloadRaw = mutableMap.remove(PAYLOAD_KEY);

    String reqPrincipal = extractString(mutableMap.get(Common.PRINCIPAL_KEY), envelope.principal);
    String reqTxnId = extractString(mutableMap.get(Common.TRANSACTION_KEY), envelope.transactionId);

    if (Strings.isNullOrEmpty(reqPrincipal)) {
      warn("Dropping UUFI MQTT client message without principal for %s/%s",
          envelope.subType, envelope.subFolder);
      return;
    }

    if (isSystemControlPayload(payloadRaw)) {
      warn("Dropping client-originated UUFI system control message for %s/%s "
          + "(principal=%s, txn=%s)",
          envelope.subType, envelope.subFolder, reqPrincipal, reqTxnId);
      return;
    }

    Envelope replyCoords = deepCopy(envelope);
    try {
      Envelope innerEnvelope = convertTo(Envelope.class, mutableMap);
      boolean hasTopicPath = envelope.subType != null || envelope.subFolder != null
          || envelope.subSetKey != null;
      if (innerEnvelope.subType == null || innerEnvelope.subFolder == null
          || Strings.isNullOrEmpty(innerEnvelope.transactionId)
          || Strings.isNullOrEmpty(innerEnvelope.projectId)
          || Strings.isNullOrEmpty(innerEnvelope.source)
          || innerEnvelope.publishTime == null
          || (envelope.deviceRegistryId != null && innerEnvelope.deviceRegistryId == null)
          || (envelope.deviceId != null && innerEnvelope.deviceId == null)
          || (envelope.subSetKey != null && innerEnvelope.subSetKey == null)) {
        String msg = String.format("Missing required UUFI envelope fields: "
            + "subType=%s, subFolder=%s, registry=%s, device=%s, subSetKey=%s, "
            + "projectId=%s, transactionId=%s, source=%s, publishTime=%s",
            innerEnvelope.subType, innerEnvelope.subFolder,
            innerEnvelope.deviceRegistryId, innerEnvelope.deviceId, innerEnvelope.subSetKey,
            innerEnvelope.projectId, innerEnvelope.transactionId,
            innerEnvelope.source, innerEnvelope.publishTime);
        throw new IllegalArgumentException(msg);
      }
      boolean registryMismatch = hasTopicPath
          ? !Objects.equals(envelope.deviceRegistryId, innerEnvelope.deviceRegistryId)
          : (envelope.deviceRegistryId != null
              && !Objects.equals(envelope.deviceRegistryId, innerEnvelope.deviceRegistryId));
      boolean deviceMismatch = hasTopicPath
          ? !Objects.equals(envelope.deviceId, innerEnvelope.deviceId)
          : (envelope.deviceId != null
              && !Objects.equals(envelope.deviceId, innerEnvelope.deviceId));
      boolean subSetKeyMismatch = hasTopicPath
          ? !Objects.equals(envelope.subSetKey, innerEnvelope.subSetKey)
          : (envelope.subSetKey != null
              && !Objects.equals(envelope.subSetKey, innerEnvelope.subSetKey));
      if ((envelope.subType != null && innerEnvelope.subType != envelope.subType)
          || (envelope.subFolder != null && innerEnvelope.subFolder != envelope.subFolder)
          || registryMismatch || deviceMismatch || subSetKeyMismatch) {
        String msg = String.format("Mismatch between topic coordinates (%s/%s/%s/%s/%s) "
            + "and inner envelope fields (%s/%s/%s/%s/%s)",
            envelope.deviceRegistryId, envelope.deviceId,
            envelope.subType, envelope.subFolder, envelope.subSetKey,
            innerEnvelope.deviceRegistryId, innerEnvelope.deviceId,
            innerEnvelope.subType, innerEnvelope.subFolder, innerEnvelope.subSetKey);
        throw new IllegalArgumentException(msg);
      }

      if (isExcludedErrorChannel(innerEnvelope)) {
        debug("Dropping excluded error channel %s/%s on UUFI MQTT inner envelope",
            innerEnvelope.subType, innerEnvelope.subFolder);
        return;
      }

      innerEnvelope.payload = null;
      innerEnvelope.gatewayId = null;
      innerEnvelope.principal = reqPrincipal;
      innerEnvelope.transactionId = reqTxnId;
      replyCoords = innerEnvelope;
      validateEnvelopeSubSetKey(innerEnvelope.subSetKey);
      validateEnvelopeSchemaVersion(innerEnvelope.schemaVersion);

      dispatchUufiRequest(innerEnvelope, payloadRaw, reqPrincipal, reqTxnId, uufiTopic);
    } catch (Exception e) {
      error("Error processing UUFI inbound request: " + friendlyStackTrace(e));
      sendControlError(replyCoords, reqPrincipal, reqTxnId,
          errorCategoryFor(replyCoords, e), e, uufiTopic);
    }
  }

  private void dispatchUufiRequest(Envelope innerEnvelope, Object innerPayload,
      String reqPrincipal, String reqTxnId, @Nullable String uufiTopic) {
    if (innerEnvelope.subType == SubType.QUERY) {
      throw new IllegalArgumentException(
          "Unsupported UUFI subType 'query'; send a UufiControl query action on the target "
              + "channel");
    }

    if (!(innerPayload instanceof Map<?, ?> payloadMap)) {
      throw new IllegalArgumentException("UUFI payload must be a JSON object");
    }

    if (hasControlRoot(payloadMap)) {
      handleControlRequest(innerEnvelope, payloadMap, reqPrincipal, reqTxnId, uufiTopic);
      return;
    }

    debug("Forwarding UUFI message %s/%s from %s",
        innerEnvelope.subType, innerEnvelope.subFolder, innerEnvelope.source);

    switch (innerEnvelope.subType) {
      case CONFIG -> {
        requireDeviceCoordinates(innerEnvelope, "config write");
        withMutationDedupLock(reqPrincipal, reqTxnId, () -> {
          if (replayCachedMutationReply(reqPrincipal, reqTxnId)) {
            return;
          }
          ConfigMutationResult mutation = processUufiConfigChange(innerEnvelope, payloadMap);
          if (mutation == null || mutation.configJson() == null) {
            throw new IllegalStateException("UUFI config update failed or produced no result");
          }
          Map<String, Object> fullConfig = publishMergedConfig(
              innerEnvelope, mutation.configJson());
          Object ackPayload = isNotEmpty(innerEnvelope.subSetKey)
              ? extractSubSetEntryPayload(
                  fullConfig, innerEnvelope.subFolder, innerEnvelope.subSetKey)
              : extractSubBlockPayload(fullConfig, innerEnvelope.subFolder);
          Envelope replyEnvelope = makeReplyEnvelope(innerEnvelope, reqPrincipal, reqTxnId);
          if (mutation.configVersion() != null) {
            replyEnvelope.configVersion = mutation.configVersion().toString();
          }
          if (isNotEmpty(innerEnvelope.subSetKey) && !(ackPayload instanceof UufiControl)) {
            replyEnvelope.schemaVersion = UDMI_VERSION;
          }
          cacheMutationReply(reqPrincipal, reqTxnId, replyEnvelope, ackPayload, null);
          publishUufiMessage(replyEnvelope, ackPayload, null);
        });
      }
      case EVENTS -> {
        requireDeviceCoordinates(innerEnvelope, "event publish");
        if (isNotEmpty(innerEnvelope.subSetKey)) {
          throw new IllegalArgumentException(
              "subSetKey writes are only supported for subType 'config', got: "
                  + innerEnvelope.subType);
        }
        publish(innerEnvelope, payloadMap);
      }
      case MODEL -> throw new IllegalArgumentException(
          "UUFI model writes are not supported; use registrar/reflector for model updates");
      case STATE -> throw new IllegalArgumentException("UUFI state writes are not supported");
      default -> throw new IllegalArgumentException(
          "Unsupported UUFI inbound subType: " + innerEnvelope.subType);
    }
  }

  private void withMutationDedupLock(String principal, String transactionId, Runnable action) {
    String key = dedupKey(principal, transactionId);
    Lock lock = key != null ? mutationDedupLocks.get(key) : null;
    if (lock != null) {
      lock.lock();
    }
    try {
      action.run();
    } finally {
      if (lock != null) {
        lock.unlock();
      }
    }
  }

  private boolean replayCachedMutationReply(String principal, String transactionId) {
    String key = dedupKey(principal, transactionId);
    if (key == null) {
      return false;
    }
    CachedReply cached = mutationReplyCache.getIfPresent(key);
    if (cached == null) {
      return false;
    }
    debug("Replaying deduplicated UUFI mutation reply for principal=%s txn=%s",
        principal, transactionId);
    Envelope replayEnvelope = deepCopy(cached.envelope());
    replayEnvelope.publishTime = CleanDateFormat.cleanDate();
    publishUufiMessage(replayEnvelope, cached.payload(), cached.uufiTopic());
    return true;
  }

  private void cacheMutationReply(String principal, String transactionId,
      Envelope replyEnvelope, Object payload, @Nullable String uufiTopic) {
    String key = dedupKey(principal, transactionId);
    if (key != null) {
      mutationReplyCache.put(key, new CachedReply(deepCopy(replyEnvelope), payload, uufiTopic));
    }
  }

  private Map<String, Object> publishMergedConfig(Envelope innerEnvelope, String configUpdate) {
    Map<String, Object> fullConfig = toMap(configUpdate);
    if (pubSubProtocol) {
      Envelope busEnvelope = deepCopy(innerEnvelope);
      busEnvelope.subFolder = SubFolder.UPDATE;
      busEnvelope.subSetKey = null;
      publish(busEnvelope, fullConfig);
    }
    return fullConfig;
  }

  private void handleControlRequest(Envelope innerEnvelope, Map<?, ?> payloadMap,
      String reqPrincipal, String reqTxnId, @Nullable String uufiTopic) {
    Action action = extractControlAction(payloadMap);
    if (action == Action.QUERY) {
      handleUufiQuery(innerEnvelope, reqPrincipal, reqTxnId);
      return;
    }
    if (action == Action.DELETE
        && innerEnvelope.subType == SubType.CONFIG && isNotEmpty(innerEnvelope.subSetKey)) {
      requireDeviceCoordinates(innerEnvelope, "config delete");
      withMutationDedupLock(reqPrincipal, reqTxnId, () -> {
        if (replayCachedMutationReply(reqPrincipal, reqTxnId)) {
          return;
        }
        ConfigMutationResult mutation = deleteUufiSubSetConfig(innerEnvelope);
        Envelope replyEnvelope = makeReplyEnvelope(innerEnvelope, reqPrincipal, reqTxnId);
        final UufiControl ctrlReply;
        if (mutation != null && mutation.configJson() != null) {
          publishMergedConfig(innerEnvelope, mutation.configJson());
          if (mutation.configVersion() != null) {
            replyEnvelope.configVersion = mutation.configVersion().toString();
          }
          ctrlReply = makeControlResult(Result.DELETED);
        } else {
          ctrlReply = makeControlResult(Result.MISSING);
        }
        cacheMutationReply(reqPrincipal, reqTxnId, replyEnvelope, ctrlReply, null);
        publishUufiMessage(replyEnvelope, ctrlReply, null);
      });
      return;
    }
    String target = innerEnvelope.subSetKey != null
        ? innerEnvelope.subType + "/" + innerEnvelope.subFolder + "/" + innerEnvelope.subSetKey
        : innerEnvelope.subType + "/" + innerEnvelope.subFolder;
    throw new IllegalArgumentException(
        "Unsupported UUFI control action '" + action.value() + "' for " + target);
  }

  private void handleUufiQuery(Envelope requestEnvelope, String reqPrincipal, String reqTxnId) {
    requireDeviceCoordinates(requestEnvelope, "query");
    String registryId = requestEnvelope.deviceRegistryId;
    String deviceId = requestEnvelope.deviceId;
    if (isNotEmpty(requestEnvelope.subSetKey) && requestEnvelope.subType != SubType.CONFIG) {
      throw new IllegalArgumentException(
          "subSetKey queries are only supported for subType 'config', got: "
              + requestEnvelope.subType);
    }

    switch (requestEnvelope.subType) {
      case CONFIG -> {
        if (isNotEmpty(requestEnvelope.subSetKey)) {
          DeviceConfigService.validateSubSetConfigRequest(
              requestEnvelope.subFolder, requestEnvelope.subSetKey);
        } else {
          DeviceConfigService.validateConfigQuerySubFolder(requestEnvelope.subFolder);
        }
        Map.Entry<Long, String> entry = iotAccess.fetchConfig(registryId, deviceId);
        Object replyPayload;
        if (entry == null || Strings.isNullOrEmpty(entry.getValue())) {
          replyPayload = makeControlResult(Result.MISSING);
        } else {
          Map<String, Object> fullDoc = toMap(entry.getValue());
          if (requestEnvelope.subFolder == SubFolder.UPDATE && fullDoc.isEmpty()) {
            replyPayload = makeControlResult(Result.MISSING);
          } else if (isNotEmpty(requestEnvelope.subSetKey)) {
            replyPayload = extractSubSetEntryPayload(
                fullDoc, requestEnvelope.subFolder, requestEnvelope.subSetKey);
          } else {
            replyPayload = extractSubBlockPayload(fullDoc, requestEnvelope.subFolder);
          }
        }
        Envelope replyEnvelope = makeReplyEnvelope(requestEnvelope, reqPrincipal, reqTxnId);
        if (entry != null && entry.getKey() != null && !(replyPayload instanceof UufiControl)) {
          replyEnvelope.configVersion = entry.getKey().toString();
        }
        if (isNotEmpty(requestEnvelope.subSetKey) && !(replyPayload instanceof UufiControl)) {
          replyEnvelope.schemaVersion = UDMI_VERSION;
        }
        publishUufiMessage(replyEnvelope, replyPayload, null);
      }
      case STATE -> {
        DeviceConfigService.validateStateQuerySubFolder(requestEnvelope.subFolder);
        String stateJson = iotAccess.fetchState(registryId, deviceId);
        Object replyPayload;
        if (Strings.isNullOrEmpty(stateJson)) {
          replyPayload = makeControlResult(Result.MISSING);
        } else {
          Map<String, Object> fullDoc = toMap(stateJson);
          if (requestEnvelope.subFolder == SubFolder.UPDATE && fullDoc.isEmpty()) {
            replyPayload = makeControlResult(Result.MISSING);
          } else {
            replyPayload = extractSubBlockPayload(fullDoc, requestEnvelope.subFolder);
          }
        }
        sendUufiSuccessReply(requestEnvelope, reqPrincipal, reqTxnId, replyPayload);
      }
      case MODEL -> {
        if (requestEnvelope.subFolder != SubFolder.SYSTEM
            && requestEnvelope.subFolder != SubFolder.CLOUD) {
          throw new IllegalArgumentException(
              "Unsupported model query subFolder: " + requestEnvelope.subFolder);
        }
        CloudModel deviceModel = iotAccess.fetchDevice(registryId, deviceId);
        if (deviceModel == null) {
          sendUufiSuccessReply(requestEnvelope, reqPrincipal, reqTxnId,
              makeControlResult(Result.MISSING));
          return;
        }
        if (requestEnvelope.subFolder == SubFolder.SYSTEM) {
          String metadataStr = deviceModel.metadata != null
              ? deviceModel.metadata.get("udmi_metadata") : null;
          if (Strings.isNullOrEmpty(metadataStr)) {
            sendUufiSuccessReply(requestEnvelope, reqPrincipal, reqTxnId,
                makeControlResult(Result.MISSING));
            return;
          }
          final Metadata metadata;
          try {
            metadata = fromString(Metadata.class, metadataStr);
          } catch (Exception e) {
            throw new IllegalStateException(
                "Corrupted udmi_metadata for " + registryId + "/" + deviceId, e);
          }
          SystemModel systemModel = metadata != null ? metadata.system : null;
          if (systemModel == null) {
            sendUufiSuccessReply(requestEnvelope, reqPrincipal, reqTxnId,
                makeControlResult(Result.MISSING));
            return;
          }
          Envelope replyCoords = deepCopy(requestEnvelope);
          if (replyCoords.deviceGuid == null) {
            replyCoords.deviceGuid = systemModel.guid;
          }
          Map<String, Object> payloadMap = toMap(systemModel);
          payloadMap.put("timestamp", isoConvert());
          payloadMap.put("version", ofNullable(deviceModel.version).orElse(UDMI_VERSION));
          sendUufiSuccessReply(replyCoords, reqPrincipal, reqTxnId, payloadMap);
        } else {
          Map<String, Object> payloadMap = scrubCloudModelMap(toMap(deviceModel));
          payloadMap.putIfAbsent("timestamp", isoConvert());
          payloadMap.putIfAbsent("version", ofNullable(deviceModel.version).orElse(UDMI_VERSION));
          sendUufiSuccessReply(requestEnvelope, reqPrincipal, reqTxnId, payloadMap);
        }
      }
      default -> throw new IllegalArgumentException(
          "UUFI query not supported for subType: " + requestEnvelope.subType);
    }
  }

  private Object extractSubSetEntryPayload(Map<String, Object> fullDocument, SubFolder subFolder,
      String subSetKey) {
    SubSetConfigSpec spec = DeviceConfigService.validateSubSetConfigRequest(subFolder, subSetKey);
    Map<String, Object> subBlock = getSubMapNull(fullDocument, subFolder.value());
    Map<String, Object> container = getSubMapNull(subBlock, spec.containerField());
    if (container == null || !container.containsKey(subSetKey)
        || container.get(subSetKey) == null) {
      return makeControlResult(Result.MISSING);
    }
    return toMap(container.get(subSetKey));
  }

  private Object extractSubBlockPayload(Map<String, Object> fullDocument, SubFolder subFolder) {
    if (subFolder == SubFolder.UPDATE) {
      return fullDocument;
    }
    Object subBlock = fullDocument.get(subFolder.value());
    if (subBlock == null) {
      return makeControlResult(Result.MISSING);
    }
    Map<String, Object> subMap = toMap(subBlock);
    if (!subMap.containsKey("version") && fullDocument.get("version") != null) {
      subMap.put("version", fullDocument.get("version"));
    }
    if (!subMap.containsKey("timestamp") && fullDocument.get("timestamp") != null) {
      subMap.put("timestamp", fullDocument.get("timestamp"));
    }
    return subMap;
  }

  private UufiControl makeControlResult(Result result) {
    UufiControl control = new UufiControl();
    control.timestamp = CleanDateFormat.cleanDate();
    control.version = UDMI_VERSION;
    control.control = new UufiControlBlock();
    control.control.result = result;
    return control;
  }

  protected void sendControlProgress(Envelope requestEnvelope, String principal,
      String transactionId, String category, String message) {
    sendControlReply(requestEnvelope, principal, transactionId, null, category,
        Level.INFO.value(), message, null, null);
  }

  private void sendControlError(Envelope requestEnvelope, String principal,
      String transactionId, String category, Exception e, @Nullable String uufiTopic) {
    String message = ofNullable(Common.getExceptionMessage(e))
        .orElse(e.getClass().getSimpleName());
    String detail = buildErrorDetail(e);
    sendControlReply(requestEnvelope, principal, transactionId, Result.ERROR, category,
        Level.ERROR.value(), message, detail, uufiTopic);
  }

  private void sendControlReply(Envelope requestEnvelope, String principal,
      String transactionId, Result result, String category, int level, String message,
      String detail, @Nullable String uufiTopic) {
    if (Strings.isNullOrEmpty(principal)) {
      debug("Suppressing UUFI control reply because principal is absent");
      return;
    }
    if (requestEnvelope == null || requestEnvelope.subType == null
        || requestEnvelope.subFolder == null) {
      warn("Cannot send UUFI control reply without subType/subFolder coordinates");
      return;
    }
    final Date now = CleanDateFormat.cleanDate();
    Entry status = new Entry();
    status.message = message;
    status.detail = detail;
    status.category = category;
    status.level = level;
    status.timestamp = now;

    UufiControl control = new UufiControl();
    control.timestamp = now;
    control.version = UDMI_VERSION;
    control.control = new UufiControlBlock();
    control.control.result = result;
    control.control.status = status;

    Envelope replyEnvelope = makeReplyEnvelope(requestEnvelope, principal, transactionId);
    publishUufiMessage(replyEnvelope, control, uufiTopic);
  }

  private void sendUufiSuccessReply(Envelope requestEnvelope, String principal,
      String transactionId, Object payload) {
    Envelope replyEnvelope = makeReplyEnvelope(requestEnvelope, principal, transactionId);
    publishUufiMessage(replyEnvelope, payload, null);
  }

  private Envelope copyCoordinates(Envelope source) {
    Envelope target = new Envelope();
    if (source != null) {
      target.subType = source.subType;
      target.subFolder = source.subFolder;
      target.deviceRegistryId = source.deviceRegistryId;
      target.deviceId = source.deviceId;
      target.deviceGuid = source.deviceGuid;
      target.gatewayId = source.gatewayId;
      target.providerId = source.providerId;
      target.subSetKey = source.subSetKey;
      target.projectId = source.projectId;
    }
    return target;
  }

  private Envelope makeReplyEnvelope(Envelope requestEnvelope, String principal,
      String transactionId) {
    Envelope reply = copyCoordinates(requestEnvelope);
    reply.gatewayId = null;
    reply.source = UDMIS_SOURCE;
    reply.principal = principal;
    reply.transactionId = transactionId;
    reply.publishTime = CleanDateFormat.cleanDate();
    return reply;
  }

  private void publishUufiMessage(Envelope uufiEnvelope, Object payload,
      @Nullable String uufiTopic) {
    if (isExcludedErrorChannel(uufiEnvelope)) {
      debug("Dropping excluded error channel %s/%s from UUFI publish",
          uufiEnvelope.subType, uufiEnvelope.subFolder);
      return;
    }
    uufiEnvelope.source = UDMIS_SOURCE;
    if (uufiEnvelope.publishTime == null) {
      uufiEnvelope.publishTime = CleanDateFormat.cleanDate();
    }
    if (pubSubProtocol) {
      publishUufiSidecarOrMain(uufiEnvelope, payload, null);
    } else {
      Map<String, Object> wrapper = toMap(uufiEnvelope);
      wrapper.put(Common.SOURCE_KEY, UDMIS_SOURCE);
      if (uufiEnvelope.principal != null) {
        wrapper.put(Common.PRINCIPAL_KEY, uufiEnvelope.principal);
      } else {
        wrapper.remove(Common.PRINCIPAL_KEY);
      }
      wrapper.put(PAYLOAD_KEY, payload);
      publishUufiSidecarOrMain(uufiEnvelope, wrapper, uufiTopic);
    }
  }

  private void handleUufiOutbound(Envelope envelope, Object message) {
    if (isExcludedErrorChannel(envelope)) {
      debug("Dropping excluded error channel %s/%s from UUFI outbound",
          envelope.subType, envelope.subFolder);
      return;
    }

    boolean isStateUpdate = envelope.subType == SubType.STATE
        && (envelope.subFolder == null || envelope.subFolder == SubFolder.UPDATE);
    if (isStateUpdate) {
      try {
        StateUpdate stateUpdate = convertTo(StateUpdate.class, message);
        Arrays.stream(udmi.schema.State.class.getFields()).forEach(field -> {
          try {
            String fieldName = field.getName();
            Object fieldMessage = field.get(stateUpdate);
            if (fieldMessage != null) {
              SubFolder subFolder = catchToNull(() -> SubFolder.fromValue(fieldName));
              if (subFolder != null && subFolder != SubFolder.ERROR) {
                Map<String, Object> shardedPayload = toMap(fieldMessage);
                shardedPayload.put("version", stateUpdate.version);
                shardedPayload.put("timestamp", stateUpdate.timestamp);

                Envelope shardedEnvelope = deepCopy(envelope);
                shardedEnvelope.subFolder = subFolder;

                handleUufiOutbound(shardedEnvelope, shardedPayload);
              }
            }
          } catch (Exception e) {
            error("Error sharding outbound state field " + field.getName() + ": "
                + friendlyStackTrace(e));
          }
        });
        return;
      } catch (Exception e) {
        error("Error processing monolithic outbound state update: " + friendlyStackTrace(e));
      }
    }

    if (envelope.subFolder == null) {
      debug("Dropping outbound message with null subFolder for subType=%s", envelope.subType);
      return;
    }

    if (flowRole == FlowRole.EVENTS_OUTBOUND) {
      boolean allowedTargetBroadcast = envelope.subType == SubType.EVENTS
          || (envelope.subType == SubType.MODEL
              && envelope.subFolder == SubFolder.SYSTEM
              && Strings.isNullOrEmpty(envelope.principal));
      if (!allowedTargetBroadcast) {
        debug("Dropping non-broadcast message %s/%s (principal=%s) on %s",
            envelope.subType, envelope.subFolder, envelope.principal, containerId);
        return;
      }
    }

    Object outboundMessage = message;

    if (envelope.deviceGuid == null && message instanceof SystemModel systemModel) {
      envelope.deviceGuid = systemModel.guid;
    } else if (envelope.deviceGuid == null && message instanceof CloudModel cloudModel) {
      envelope.deviceGuid = catchToNull(() -> fromString(
          Metadata.class, cloudModel.metadata.get("udmi_metadata")).system.guid);
    }

    if (envelope.subFolder == SubFolder.SYSTEM && message instanceof CloudModel cloudModel) {
      String metadataStr = (cloudModel.metadata != null)
          ? cloudModel.metadata.get("udmi_metadata") : null;
      SystemModel systemModel = null;
      if (metadataStr != null) {
        Metadata metadata = fromString(Metadata.class, metadataStr);
        systemModel = metadata.system;
      }
      if (systemModel == null) {
        systemModel = new SystemModel();
      }
      Map<String, Object> payloadMap = toMap(systemModel);
      payloadMap.put("timestamp", ofNullable(envelope.publishTime)
          .map(t -> isoConvert(t)).orElseGet(() -> isoConvert()));
      payloadMap.put("version", Optional.ofNullable(cloudModel.version).orElse(UDMI_VERSION));
      outboundMessage = payloadMap;
    } else if (envelope.subFolder == SubFolder.CLOUD && message instanceof CloudModel) {
      outboundMessage = scrubCloudModelMap(toMap(message));
    }

    Envelope uufiEnvelope = copyCoordinates(envelope);
    uufiEnvelope.transactionId = envelope.transactionId;
    uufiEnvelope.publishTime = envelope.publishTime;
    uufiEnvelope.source = UDMIS_SOURCE;
    boolean isBroadcastStream = envelope.subType == SubType.EVENTS
        || envelope.subType == SubType.STATE
        || UdmiServicePod.INSTANCE_ID.equals(envelope.principal);
    uufiEnvelope.principal = isBroadcastStream ? null : envelope.principal;

    debug("Forwarding system message %s/%s to UUFI clients",
        envelope.subType, envelope.subFolder);
    publishUufiMessage(uufiEnvelope, outboundMessage, null);
  }
}
