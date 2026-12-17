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
import static com.google.udmi.util.JsonUtil.parseJsonObjectStrict;
import static com.google.udmi.util.JsonUtil.stripNullObjectFields;
import static com.google.udmi.util.JsonUtil.toMap;
import static java.util.Objects.requireNonNull;
import static java.util.Optional.ofNullable;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.bos.udmi.service.access.IotAccessBase.ConfigConflictException;
import com.google.bos.udmi.service.core.DeviceConfigService.ConfigMutationResult;
import com.google.bos.udmi.service.core.DeviceConfigService.InvalidRequestException;
import com.google.bos.udmi.service.core.DeviceConfigService.SchemaValidationException;
import com.google.bos.udmi.service.core.DeviceConfigService.ScopedEntrySpec;
import com.google.bos.udmi.service.core.UufiAuthenticator.IssuedToken;
import com.google.bos.udmi.service.core.UufiAuthenticator.VerificationOutcome;
import com.google.bos.udmi.service.core.UufiAuthorizer.AuthorizationException;
import com.google.bos.udmi.service.messaging.MessageContinuation;
import com.google.bos.udmi.service.messaging.impl.MessageBase.BundleException;
import com.google.bos.udmi.service.pod.ContainerBase;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Strings;
import com.google.udmi.util.CleanDateFormat;
import com.google.udmi.util.Common;
import com.google.udmi.util.JsonUtil;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jetbrains.annotations.Nullable;
import udmi.schema.AuthUdmiConfig;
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
import udmi.schema.SetupUdmiConfig;
import udmi.schema.SystemModel;
import udmi.schema.UdmiConfig;
import udmi.schema.UufiControl;
import udmi.schema.UufiControlBlock;

/**
 * Ingress request-reply processor for the Unified UDMI Functional Interface (UUFI).
 */
@ComponentName("uufi")
public class UufiIngressProcessor extends ProcessorBase {

  static final String UDMIS_SOURCE = "udmis";
  static final String ACTION_QUERY = "query";
  static final String ACTION_DELETE = "delete";
  static final String RESULT_DELETED = "deleted";
  static final String RESULT_MISSING = "missing";
  static final String RESULT_CONFLICT = "conflict";
  static final String RESULT_ERROR = "error";
  private static final String CONTROL_KEY = "control";
  private static final String CONTROL_ACTION_KEY = "action";
  private static final String CONTROL_RESULT_KEY = "result";
  private static final String CONTROL_STATUS_KEY = "status";
  private static final int MAX_ERROR_CAUSE_DEPTH = 5;
  private static final List<String> REQUIRED_ENVELOPE_FIELDS = List.of(
      Common.PLANE_KEY,
      Common.SUBTYPE_PROPERTY_KEY,
      Common.SUBFOLDER_PROPERTY_KEY,
      Common.PRINCIPAL_KEY,
      Common.TRANSACTION_KEY,
      Common.SOURCE_KEY,
      Common.PUBLISH_TIME_KEY
  );

  private final UufiAuthorizer authorizer;
  private final @Nullable UufiAuthenticator authenticator;
  private boolean pubSubProtocol;

  /**
   * Create a new UUFI ingress processor instance with the default authorization policy, loading
   * the required {@link UufiAuthenticator#AUTH_KEY_ENV} signing key when the flow is enabled.
   */
  public UufiIngressProcessor(EndpointConfiguration config) {
    super(config);
    this.authorizer = UufiAuthorizer.DEFAULT;
    this.authenticator = isEnabled() ? UufiAuthenticator.fromEnvironment() : null;
    this.pubSubProtocol = Protocol.PUBSUB.equals(config.protocol);
    info("UUFI Ingress Processor initialized (enabled=%s, pubsub=%s)", isEnabled(), pubSubProtocol);
  }

  UufiIngressProcessor(EndpointConfiguration config, UufiAuthorizer authorizer,
      UufiAuthenticator authenticator) {
    super(config);
    this.authorizer = requireNonNull(authorizer, "authorizer must not be null");
    this.authenticator = requireNonNull(authenticator, "authenticator must not be null");
    this.pubSubProtocol = Protocol.PUBSUB.equals(config.protocol);
    info("UUFI Ingress Processor initialized (pubsub=%s)", pubSubProtocol);
  }

  @VisibleForTesting
  void setPubSubProtocolForTest(boolean pubSubProtocol) {
    this.pubSubProtocol = pubSubProtocol;
  }

  static boolean isExcludedErrorChannel(@Nullable Envelope envelope) {
    return envelope != null
        && (envelope.subFolder == SubFolder.ERROR || envelope.subType == SubType.ERRORS);
  }

  static Envelope copyCoordinates(@Nullable Envelope source) {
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

  static void publishUufiFrame(ProcessorBase processor, boolean pubSubProtocol,
      Envelope uufiEnvelope, Object payload) {
    requireNonNull(uufiEnvelope.plane, "UUFI outbound envelope requires plane");
    if (isExcludedErrorChannel(uufiEnvelope)) {
      processor.debug("Dropping excluded error channel %s/%s from UUFI publish",
          uufiEnvelope.subType, uufiEnvelope.subFolder);
      return;
    }
    uufiEnvelope.source = UDMIS_SOURCE;
    uufiEnvelope.payload = null;
    uufiEnvelope.content = null;
    uufiEnvelope.authToken = null;
    if (uufiEnvelope.publishTime == null) {
      uufiEnvelope.publishTime = CleanDateFormat.cleanDate();
    }
    if (pubSubProtocol) {
      processor.publishSidecarOrMain(uufiEnvelope, payload);
    } else {
      Map<String, Object> wrapper = toMap(uufiEnvelope);
      wrapper.put(Common.SOURCE_KEY, UDMIS_SOURCE);
      wrapper.remove(PAYLOAD_KEY);
      wrapper.remove(Common.AUTH_TOKEN_KEY);
      if (uufiEnvelope.principal != null) {
        wrapper.put(Common.PRINCIPAL_KEY, uufiEnvelope.principal);
      } else {
        wrapper.remove(Common.PRINCIPAL_KEY);
      }
      wrapper.put(Common.CONTENT_KEY, payload);
      processor.publishSidecarOrMain(uufiEnvelope, wrapper);
    }
  }

  private static String versionToken(@Nullable Long version) {
    return String.valueOf(version != null ? version : 0L);
  }

  private static @Nullable String textOrNull(ObjectNode node, String key) {
    JsonNode value = node.get(key);
    return (value != null && value.isTextual() && !value.asText().isEmpty())
        ? value.asText() : null;
  }

  static void verifyTransactionParts(@Nullable String transactionParts) {
    if (!Strings.isNullOrEmpty(transactionParts) && !"1".equals(transactionParts)) {
      throw new UnsupportedOperationException(
          "Not yet implemented: transactionParts=" + transactionParts);
    }
  }

  private static boolean isValidPrincipal(@Nullable String principal) {
    return UufiAuthenticator.isCanonicalPrincipal(principal);
  }

  private static boolean isSessionHandshake(@Nullable SubType subType,
      @Nullable SubFolder subFolder, @Nullable String plane, @Nullable JsonNode bodyNode) {
    if (subType != SubType.CONFIG || subFolder != SubFolder.UDMI
        || !Common.PLANE_CONTROL.equals(plane) || !(bodyNode instanceof ObjectNode obj)) {
      return false;
    }
    JsonNode controlNode = obj.get(CONTROL_KEY);
    return controlNode instanceof ObjectNode ctrl
        && ACTION_QUERY.equals(textOrNull(ctrl, CONTROL_ACTION_KEY));
  }

  private boolean verifyOrHandleAuthFailure(Envelope replyCoords, String principal,
      @Nullable String transactionId, @Nullable String authToken) {
    VerificationOutcome outcome = authenticator.verify(authToken, principal);
    return switch (outcome.status()) {
      case VALID -> true;
      case EXPIRED -> {
        info("Rejecting expired UUFI authToken for %s/%s (principal=%s, txn=%s)",
            replyCoords.subType, replyCoords.subFolder, principal, transactionId);
        sendControlError(replyCoords, principal, transactionId, Category.SYSTEM_AUTH_FAIL,
            new AuthorizationException(
                "UUFI authToken expired; re-initiate session query on config/udmi"));
        yield false;
      }
      case INVALID -> {
        warn("Dropping unauthenticated UUFI message for %s/%s (principal=%s, txn=%s): %s",
            replyCoords.subType, replyCoords.subFolder, principal, transactionId,
            outcome.reason());
        yield false;
      }
    };
  }

  private static boolean isSystemControlNode(@Nullable JsonNode bodyNode) {
    if (!(bodyNode instanceof ObjectNode obj)) {
      return false;
    }
    JsonNode controlNode = obj.get(CONTROL_KEY);
    if (!(controlNode instanceof ObjectNode ctrl)) {
      return false;
    }
    return !ctrl.has(CONTROL_ACTION_KEY)
        && (ctrl.has(CONTROL_RESULT_KEY) || ctrl.has(CONTROL_STATUS_KEY));
  }

  private static String validateControlAction(JsonNode bodyNode) {
    if (!(bodyNode instanceof ObjectNode)) {
      throw new InvalidRequestException("UUFI control payload must be a JSON object");
    }
    JsonNode cleaned = stripNullObjectFields(bodyNode);
    DeviceConfigService.validateStrictSchema("control_uufi", cleaned);
    final UufiControl parsed;
    try {
      parsed = convertToStrict(UufiControl.class, cleaned);
    } catch (Exception e) {
      throw new InvalidRequestException(
          "Invalid UUFI control payload: " + Common.getExceptionMessage(e), e);
    }
    if (parsed == null || parsed.control == null || parsed.control.action == null) {
      throw new InvalidRequestException("UUFI control request requires control.action");
    }
    if (!ACTION_QUERY.equals(parsed.control.action)
        && !ACTION_DELETE.equals(parsed.control.action)) {
      throw new InvalidRequestException(
          "Unsupported UUFI control action: " + parsed.control.action);
    }
    if (parsed.control.result != null || parsed.control.status != null) {
      throw new InvalidRequestException(
          "UUFI control action cannot be combined with result or status");
    }
    return parsed.control.action;
  }

  private static void requireDeviceCoordinates(Envelope envelope, String operation) {
    if (Strings.isNullOrEmpty(envelope.deviceRegistryId)
        || Strings.isNullOrEmpty(envelope.deviceId)) {
      throw new InvalidRequestException(
          "Missing required deviceRegistryId/deviceId for UUFI " + operation);
    }
  }

  private static boolean isSafeSegment(@Nullable String value) {
    if (value == null) {
      return true;
    }
    if (value.isEmpty()) {
      return false;
    }
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      if (c == '/' || c == '\\' || c == '+' || c == '#' || Character.isWhitespace(c)) {
        return false;
      }
    }
    return true;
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

  private static String errorCategoryFor(@Nullable Envelope envelope, Exception e) {
    if (e instanceof ConfigConflictException) {
      return Category.SYSTEM_CONFIG_APPLY;
    }
    if (e instanceof SchemaValidationException) {
      return Category.VALIDATION_DEVICE_SCHEMA;
    }
    if (e instanceof AuthorizationException) {
      return Category.VALIDATION_DEVICE_RECEIVE;
    }
    boolean isConfig = envelope != null && envelope.subType == SubType.CONFIG;
    if (e instanceof InvalidRequestException || e instanceof IllegalArgumentException) {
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

  private static ObjectNode toRawObjectNode(Object message) {
    if (message instanceof String rawJson) {
      return parseJsonObjectStrict(rawJson);
    }
    if (message instanceof ObjectNode objNode) {
      return objNode;
    }
    if (message instanceof Map<?, ?>) {
      JsonNode node = JsonUtil.OBJECT_MAPPER.valueToTree(message);
      if (node instanceof ObjectNode objNode) {
        return objNode;
      }
    }
    throw new InvalidRequestException("UUFI payload must be a JSON object");
  }

  private static void verifyRequiredEnvelopeFields(ObjectNode envNode) {
    List<String> missing = new ArrayList<>();
    for (String field : REQUIRED_ENVELOPE_FIELDS) {
      if (textOrNull(envNode, field) == null) {
        missing.add(field);
      }
    }
    if (!missing.isEmpty()) {
      throw new InvalidRequestException(
          "Missing required UUFI envelope fields: " + String.join(", ", missing));
    }
  }

  private static void verifyMqttTopicMatchesEnvelope(Envelope topicEnv, ObjectNode envNode) {
    String topicType = topicEnv.subType != null ? topicEnv.subType.value() : null;
    String topicFolder = topicEnv.subFolder != null ? topicEnv.subFolder.value() : null;
    String envType = textOrNull(envNode, Common.SUBTYPE_PROPERTY_KEY);
    String envFolder = textOrNull(envNode, Common.SUBFOLDER_PROPERTY_KEY);
    String envReg = textOrNull(envNode, Common.REGISTRY_ID_PROPERTY_KEY);
    String envDev = textOrNull(envNode, Common.DEVICE_ID_KEY);
    String envSubSet = textOrNull(envNode, Common.SUBSET_KEY);

    if (!Objects.equals(topicType, envType)
        || !Objects.equals(topicFolder, envFolder)
        || !Objects.equals(topicEnv.deviceRegistryId, envReg)
        || !Objects.equals(topicEnv.deviceId, envDev)
        || !Objects.equals(topicEnv.subSetKey, envSubSet)) {
      throw new InvalidRequestException(String.format(
          "Mismatch between topic coordinates (%s/%s/%s/%s/%s) and envelope (%s/%s/%s/%s/%s)",
          topicEnv.deviceRegistryId, topicEnv.deviceId, topicType, topicFolder, topicEnv.subSetKey,
          envReg, envDev, envType, envFolder, envSubSet));
    }
  }

  @Override
  protected void exceptionHandler(Exception e) {
    if (e instanceof BundleException bundleException) {
      handleUufiBundleException(bundleException);
      return;
    }
    error("Unhandled UUFI ingress exception (suppressed from reflect error channel): "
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
    if (UDMIS_SOURCE.equals(source)) {
      debug("Dropping UUFI BundleException from system source %s", source);
      return;
    }
    String principal = attrs.get(Common.PRINCIPAL_KEY);
    if (!isValidPrincipal(principal)) {
      warn("Dropping UUFI BundleException without valid principal: %s",
          Common.getExceptionMessage(bundleException));
      return;
    }
    SubType subType = catchToNull(() -> SubType.fromValue(attrs.get(Common.SUBTYPE_PROPERTY_KEY)));
    SubFolder subFolder = catchToNull(
        () -> SubFolder.fromValue(attrs.get(Common.SUBFOLDER_PROPERTY_KEY)));
    if (subType == null || subFolder == null
        || subType == SubType.INVALID || subFolder == SubFolder.INVALID) {
      warn("Dropping UUFI BundleException with unrecognized subType/subFolder (%s/%s): %s",
          attrs.get(Common.SUBTYPE_PROPERTY_KEY), attrs.get(Common.SUBFOLDER_PROPERTY_KEY),
          Common.getExceptionMessage(bundleException));
      return;
    }
    Envelope reqEnv = new Envelope();
    reqEnv.subType = subType;
    reqEnv.subFolder = subFolder;
    if (isExcludedErrorChannel(reqEnv)) {
      debug("Dropping UUFI BundleException on excluded error channel %s/%s", subType, subFolder);
      return;
    }
    reqEnv.deviceRegistryId = attrs.get(Common.REGISTRY_ID_PROPERTY_KEY);
    reqEnv.deviceId = attrs.get(Common.DEVICE_ID_KEY);
    reqEnv.deviceGuid = attrs.get(Common.DEVICE_GUID_KEY);
    reqEnv.providerId = attrs.get(Common.PROVIDER_ID_KEY);
    reqEnv.subSetKey = attrs.get(Common.SUBSET_KEY);
    reqEnv.projectId = attrs.get(Common.PROJECT_ID_PROPERTY_KEY);
    reqEnv.principal = principal;
    reqEnv.transactionId = attrs.get(Common.TRANSACTION_KEY);
    if (!verifyOrHandleAuthFailure(reqEnv, principal, reqEnv.transactionId,
        attrs.get(Common.AUTH_TOKEN_KEY))) {
      return;
    }
    sendControlError(reqEnv, principal, reqEnv.transactionId,
        errorCategoryFor(reqEnv, bundleException), bundleException);
  }

  @Override
  protected void defaultHandler(Object message) {
    MessageContinuation continuation = getContinuation(message);
    Envelope transportEnv = continuation.getEnvelope();
    try {
      handleIngress(transportEnv, message);
    } catch (Exception e) {
      error("Error processing UUFI ingress message: " + friendlyStackTrace(e));
    }
  }

  private void handleIngress(Envelope transportEnv, Object message) {
    if (UDMIS_SOURCE.equals(transportEnv.source)) {
      debug("Ignoring loopback of UUFI message from udmis source");
      return;
    }
    if (isExcludedErrorChannel(transportEnv)) {
      debug("Dropping excluded error channel %s/%s on UUFI ingress",
          transportEnv.subType, transportEnv.subFolder);
      return;
    }

    final ObjectNode rawNode;
    try {
      rawNode = toRawObjectNode(message);
    } catch (Exception e) {
      if (pubSubProtocol && isValidPrincipal(transportEnv.principal)
          && transportEnv.subType != null && transportEnv.subFolder != null) {
        if (verifyOrHandleAuthFailure(transportEnv, transportEnv.principal,
            transportEnv.transactionId, transportEnv.authToken)) {
          sendControlError(transportEnv, transportEnv.principal, transportEnv.transactionId,
              errorCategoryFor(transportEnv, e), e);
        }
      } else {
        warn("Dropping non-object UUFI message on %s/%s: %s",
            transportEnv.subType, transportEnv.subFolder, friendlyStackTrace(e));
      }
      return;
    }

    if (!pubSubProtocol && UDMIS_SOURCE.equals(textOrNull(rawNode, Common.SOURCE_KEY))) {
      debug("Ignoring loopback of UUFI MQTT message from udmis source");
      return;
    }

    String reqPrincipal = pubSubProtocol
        ? transportEnv.principal : textOrNull(rawNode, Common.PRINCIPAL_KEY);
    String reqTxnId = pubSubProtocol
        ? transportEnv.transactionId : textOrNull(rawNode, Common.TRANSACTION_KEY);
    final String reqAuthToken = pubSubProtocol
        ? transportEnv.authToken : textOrNull(rawNode, Common.AUTH_TOKEN_KEY);
    transportEnv.authToken = null;

    if (!isValidPrincipal(reqPrincipal)) {
      warn("Dropping UUFI client message without valid canonical principal for %s/%s",
          transportEnv.subType, transportEnv.subFolder);
      return;
    }
    if (!pubSubProtocol) {
      if (transportEnv.principal == null) {
        warn("Dropping UUFI MQTT client message on shared broadcast topic for %s/%s (principal=%s)",
            transportEnv.subType, transportEnv.subFolder, reqPrincipal);
        return;
      }
      if (!transportEnv.principal.equals(reqPrincipal)) {
        warn("Dropping UUFI MQTT message with topic/envelope principal mismatch (topic=%s, env=%s)",
            transportEnv.principal, reqPrincipal);
        return;
      }
    }

    Envelope replyCoords = deepCopy(transportEnv);
    String candidatePlane = pubSubProtocol
        ? transportEnv.plane : textOrNull(rawNode, Common.PLANE_KEY);
    JsonNode candidateBody = pubSubProtocol ? rawNode : rawNode.get(Common.CONTENT_KEY);
    if (Common.PLANE_CONTROL.equals(candidatePlane) && isSystemControlNode(candidateBody)) {
      warn("Dropping client-originated UUFI control response for %s/%s (principal=%s, txn=%s)",
          transportEnv.subType, transportEnv.subFolder, reqPrincipal, reqTxnId);
      return;
    }
    boolean isHandshake = isSessionHandshake(
        transportEnv.subType, transportEnv.subFolder, candidatePlane, candidateBody);
    if (!isHandshake
        && !verifyOrHandleAuthFailure(replyCoords, reqPrincipal, reqTxnId, reqAuthToken)) {
      return;
    }

    try {
      final ObjectNode envNode;
      final JsonNode bodyNode;
      if (pubSubProtocol) {
        if (transportEnv.payload != null) {
          throw new InvalidRequestException(
              "UUFI PubSub messages must not set envelope 'payload' attribute");
        }
        envNode = (ObjectNode) stripNullObjectFields(
            JsonUtil.OBJECT_MAPPER.valueToTree(transportEnv));
        bodyNode = rawNode;
      } else {
        if (rawNode.has(PAYLOAD_KEY) && !rawNode.get(PAYLOAD_KEY).isNull()) {
          throw new InvalidRequestException(
              "UUFI MQTT messages must use 'content' JSON object, not 'payload'");
        }
        envNode = (ObjectNode) stripNullObjectFields(rawNode);
        bodyNode = envNode.get(Common.CONTENT_KEY);
        verifyMqttTopicMatchesEnvelope(transportEnv, envNode);
        if (!(bodyNode instanceof ObjectNode)) {
          throw new InvalidRequestException("UUFI MQTT message requires 'content' JSON object");
        }
      }

      verifyRequiredEnvelopeFields(envNode);
      DeviceConfigService.validateStrictSchema("envelope", envNode);

      ObjectNode envWithoutContent = envNode.deepCopy();
      envWithoutContent.remove(Common.CONTENT_KEY);
      Envelope innerEnvelope = convertTo(Envelope.class, envWithoutContent);
      innerEnvelope.payload = null;
      innerEnvelope.content = null;
      innerEnvelope.authToken = null;
      innerEnvelope.gatewayId = null;
      innerEnvelope.principal = reqPrincipal;
      innerEnvelope.transactionId = reqTxnId;

      if (innerEnvelope.subType == SubType.INVALID
          || innerEnvelope.subFolder == SubFolder.INVALID) {
        warn("Dropping UUFI message with invalid subType/subFolder (%s/%s)",
            innerEnvelope.subType, innerEnvelope.subFolder);
        return;
      }
      if (isExcludedErrorChannel(innerEnvelope)) {
        debug("Dropping excluded error channel %s/%s on UUFI ingress",
            innerEnvelope.subType, innerEnvelope.subFolder);
        return;
      }

      DeviceConfigService.validateSafeTopicSegment(
          Common.REGISTRY_ID_PROPERTY_KEY, innerEnvelope.deviceRegistryId);
      DeviceConfigService.validateSafeTopicSegment(
          Common.DEVICE_ID_KEY, innerEnvelope.deviceId);
      DeviceConfigService.validateSafeTopicSegment(
          Common.SUBSET_KEY, innerEnvelope.subSetKey);
      replyCoords = innerEnvelope;

      if (Common.PLANE_CONTROL.equals(innerEnvelope.plane) && isSystemControlNode(bodyNode)) {
        warn("Dropping client-originated UUFI control response for %s/%s (principal=%s, txn=%s)",
            innerEnvelope.subType, innerEnvelope.subFolder, reqPrincipal, reqTxnId);
        return;
      }
      verifyTransactionParts(innerEnvelope.transactionParts);

      if (Common.PLANE_CONTROL.equals(innerEnvelope.plane)) {
        handleControlRequest(innerEnvelope, bodyNode, reqPrincipal, reqTxnId);
      } else if (Common.PLANE_DATA.equals(innerEnvelope.plane)) {
        handleDataRequest(innerEnvelope, bodyNode, reqPrincipal, reqTxnId);
      } else {
        throw new InvalidRequestException("Unsupported UUFI plane: " + innerEnvelope.plane);
      }
    } catch (ConfigConflictException e) {
      info("UUFI config CAS conflict for %s/%s (principal=%s, txn=%s): %s",
          replyCoords.deviceRegistryId, replyCoords.deviceId, reqPrincipal, reqTxnId,
          e.getMessage());
      sendControlConflict(replyCoords, reqPrincipal, reqTxnId, e);
    } catch (Exception e) {
      error("Error processing UUFI request: " + friendlyStackTrace(e));
      sendControlError(replyCoords, reqPrincipal, reqTxnId,
          errorCategoryFor(replyCoords, e), e);
    }
  }

  private void handleDataRequest(Envelope innerEnvelope, JsonNode bodyNode,
      String reqPrincipal, String reqTxnId) {
    if (innerEnvelope.subType == SubType.QUERY) {
      throw new InvalidRequestException(
          "Unsupported UUFI subType 'query'; send plane='control' with control.action='query'");
    }
    if (!(bodyNode instanceof ObjectNode objNode)) {
      throw new InvalidRequestException("UUFI payload must be a JSON object");
    }
    if (objNode.has(CONTROL_KEY)) {
      throw new InvalidRequestException(
          "Control directives require envelope plane='control'");
    }

    authorizer.authorize(reqPrincipal, innerEnvelope, null);

    switch (innerEnvelope.subType) {
      case CONFIG -> handleConfigWrite(innerEnvelope, objNode, reqPrincipal, reqTxnId);
      case EVENTS -> handleEventWrite(innerEnvelope, objNode, reqPrincipal, reqTxnId);
      default -> throw new InvalidRequestException(
          "Unsupported UUFI data-plane subType: " + innerEnvelope.subType);
    }
  }

  private void handleConfigWrite(Envelope innerEnvelope, ObjectNode bodyNode,
      String reqPrincipal, String reqTxnId) {
    requireDeviceCoordinates(innerEnvelope, "config write");
    final ConfigMutationResult mutation;
    final ScopedEntrySpec scopedSpec;
    if (isNotEmpty(innerEnvelope.subSetKey)) {
      scopedSpec = DeviceConfigService.validateScopedConfigRequest(
          innerEnvelope.subFolder, innerEnvelope.subSetKey);
      Map<String, Object> entryMap =
          DeviceConfigService.validateAndNormalizeScopedConfigNode(bodyNode, scopedSpec);
      mutation = DeviceConfigService.applyScopedEntryConfigChange(
          iotAccess, innerEnvelope, entryMap, scopedSpec, this::debug);
      reflectConfigUpdate(innerEnvelope, mutation.configJson(), null, true);
    } else {
      scopedSpec = null;
      Map<String, Object> blockMap = DeviceConfigService.validateAndNormalizeWholeBlockConfigNode(
          innerEnvelope.subFolder, bodyNode);
      mutation = DeviceConfigService.applyWholeBlockConfigChange(
          iotAccess, innerEnvelope, blockMap, null, false, true, this::debug, this::warn);
      reflectConfigUpdate(innerEnvelope, mutation.configJson(), null, false);
    }
    if (mutation.configJson() == null) {
      throw new IllegalStateException("UUFI config update failed or produced no result");
    }
    Map<String, Object> fullConfig = publishMergedConfig(innerEnvelope, mutation.configJson());
    Object ackPayload = scopedSpec != null
        ? extractScopedEntryPayload(
            fullConfig, innerEnvelope.subFolder, innerEnvelope.subSetKey, scopedSpec)
        : extractSubBlockPayload(fullConfig, innerEnvelope.subFolder);
    Envelope replyEnvelope = makeReplyEnvelope(
        innerEnvelope, Common.PLANE_DATA, reqPrincipal, reqTxnId);
    replyEnvelope.updateFrom = versionToken(mutation.configVersion());
    if (ackPayload instanceof UufiControl) {
      replyEnvelope.plane = Common.PLANE_CONTROL;
    }
    publishUufiFrame(this, pubSubProtocol, replyEnvelope, ackPayload);
  }

  private void handleEventWrite(Envelope innerEnvelope, ObjectNode bodyNode,
      String reqPrincipal, String reqTxnId) {
    requireDeviceCoordinates(innerEnvelope, "event publish");
    if (isNotEmpty(innerEnvelope.subSetKey)) {
      throw new InvalidRequestException(
          "subSetKey writes are only supported for subType 'config', got: "
              + innerEnvelope.subType);
    }
    final Map<String, Object> eventMap =
        DeviceConfigService.validateAndNormalizeEventNode(innerEnvelope.subFolder, bodyNode);
    Envelope busEnvelope = deepCopy(innerEnvelope);
    busEnvelope.plane = null;
    busEnvelope.updateFrom = null;
    busEnvelope.content = null;
    publish(busEnvelope, eventMap);
    Envelope ackEnvelope = makeReplyEnvelope(
        innerEnvelope, Common.PLANE_DATA, reqPrincipal, reqTxnId);
    publishUufiFrame(this, pubSubProtocol, ackEnvelope, eventMap);
  }

  private Map<String, Object> publishMergedConfig(Envelope innerEnvelope, String configUpdate) {
    Map<String, Object> fullConfig = toMap(configUpdate);
    if (pubSubProtocol) {
      Envelope busEnvelope = deepCopy(innerEnvelope);
      busEnvelope.plane = null;
      busEnvelope.updateFrom = null;
      busEnvelope.content = null;
      busEnvelope.subFolder = SubFolder.UPDATE;
      busEnvelope.subSetKey = null;
      publish(busEnvelope, fullConfig);
    }
    return fullConfig;
  }

  private void handleControlRequest(Envelope innerEnvelope, JsonNode bodyNode,
      String reqPrincipal, String reqTxnId) {
    String action = validateControlAction(bodyNode);
    authorizer.authorize(reqPrincipal, innerEnvelope, action);
    if (ACTION_QUERY.equals(action)) {
      handleQuery(innerEnvelope, reqPrincipal, reqTxnId);
      return;
    }
    if (ACTION_DELETE.equals(action) && innerEnvelope.subType == SubType.CONFIG) {
      handleConfigDelete(innerEnvelope, reqPrincipal, reqTxnId);
      return;
    }
    String target = innerEnvelope.subSetKey != null
        ? innerEnvelope.subType + "/" + innerEnvelope.subFolder + "/" + innerEnvelope.subSetKey
        : innerEnvelope.subType + "/" + innerEnvelope.subFolder;
    throw new InvalidRequestException(
        "Unsupported UUFI control action '" + action + "' for " + target);
  }

  private void handleConfigDelete(Envelope innerEnvelope, String reqPrincipal, String reqTxnId) {
    requireDeviceCoordinates(innerEnvelope, "config delete");
    final ConfigMutationResult mutation;
    final boolean clearSubSetKey = isNotEmpty(innerEnvelope.subSetKey);
    if (clearSubSetKey) {
      ScopedEntrySpec spec = DeviceConfigService.validateScopedConfigRequest(
          innerEnvelope.subFolder, innerEnvelope.subSetKey);
      mutation = DeviceConfigService.applyScopedEntryConfigChange(
          iotAccess, innerEnvelope, null, spec, this::debug);
    } else {
      DeviceConfigService.validateSubBlockDeleteFolder(innerEnvelope.subFolder);
      mutation = DeviceConfigService.applySubBlockConfigDelete(
          iotAccess, innerEnvelope, this::debug);
    }
    Envelope replyEnvelope = makeReplyEnvelope(
        innerEnvelope, Common.PLANE_CONTROL, reqPrincipal, reqTxnId);
    replyEnvelope.updateFrom = versionToken(mutation.configVersion());
    final UufiControl ctrlReply;
    if (mutation.configJson() != null) {
      reflectConfigUpdate(innerEnvelope, mutation.configJson(), null, clearSubSetKey);
      publishMergedConfig(innerEnvelope, mutation.configJson());
      ctrlReply = makeControlResult(RESULT_DELETED);
    } else {
      ctrlReply = makeControlResult(RESULT_MISSING);
    }
    publishUufiFrame(this, pubSubProtocol, replyEnvelope, ctrlReply);
  }

  private void handleQuery(Envelope requestEnvelope, String reqPrincipal, String reqTxnId) {
    if (requestEnvelope.subType == SubType.CONFIG && requestEnvelope.subFolder == SubFolder.UDMI) {
      handleSessionQuery(requestEnvelope, reqPrincipal, reqTxnId);
      return;
    }
    requireDeviceCoordinates(requestEnvelope, "query");
    String registryId = requestEnvelope.deviceRegistryId;
    String deviceId = requestEnvelope.deviceId;

    switch (requestEnvelope.subType) {
      case CONFIG -> handleConfigQuery(requestEnvelope, reqPrincipal, reqTxnId,
          registryId, deviceId);
      case STATE -> handleStateQuery(requestEnvelope, reqPrincipal, reqTxnId,
          registryId, deviceId);
      case MODEL -> handleModelQuery(requestEnvelope, reqPrincipal, reqTxnId,
          registryId, deviceId);
      default -> throw new InvalidRequestException(
          "UUFI query not supported for subType: " + requestEnvelope.subType);
    }
  }

  private void handleSessionQuery(Envelope requestEnvelope, String reqPrincipal, String reqTxnId) {
    if (requestEnvelope.deviceRegistryId != null
        || requestEnvelope.deviceId != null
        || requestEnvelope.subSetKey != null) {
      throw new InvalidRequestException(
          "UUFI session query on config/udmi must not include deviceRegistryId, deviceId, "
              + "or subSetKey");
    }
    UdmiConfig session = new UdmiConfig();
    session.timestamp = CleanDateFormat.cleanDate();
    session.version = UDMI_VERSION;
    session.setup = new SetupUdmiConfig();
    session.setup.functions_min = ContainerBase.FUNCTIONS_VERSION_MIN;
    session.setup.functions_max = ContainerBase.FUNCTIONS_VERSION_MAX;
    IssuedToken issued = authenticator.mint(reqPrincipal);
    session.auth = new AuthUdmiConfig();
    session.auth.token = issued.token();
    session.auth.expires_at = issued.expiresAt();
    Envelope replyEnvelope = makeReplyEnvelope(
        requestEnvelope, Common.PLANE_DATA, reqPrincipal, reqTxnId);
    publishUufiFrame(this, pubSubProtocol, replyEnvelope, session);
  }

  private void handleConfigQuery(Envelope requestEnvelope, String reqPrincipal, String reqTxnId,
      String registryId, String deviceId) {
    DeviceConfigService.requireStickyConfigSupport(iotAccess, requestEnvelope);
    final ScopedEntrySpec spec = isNotEmpty(requestEnvelope.subSetKey)
        ? DeviceConfigService.validateScopedConfigRequest(
            requestEnvelope.subFolder, requestEnvelope.subSetKey)
        : null;
    if (spec == null) {
      DeviceConfigService.validateConfigQuerySubFolder(requestEnvelope.subFolder);
    }
    Map.Entry<Long, String> entry = iotAccess.fetchConfig(registryId, deviceId);
    Object replyPayload;
    if (entry == null || Strings.isNullOrEmpty(entry.getValue())) {
      replyPayload = makeControlResult(RESULT_MISSING);
    } else {
      Map<String, Object> fullDoc = toMap(entry.getValue());
      if (requestEnvelope.subFolder == SubFolder.UPDATE && fullDoc.isEmpty()) {
        replyPayload = makeControlResult(RESULT_MISSING);
      } else if (spec != null) {
        replyPayload = extractScopedEntryPayload(
            fullDoc, requestEnvelope.subFolder, requestEnvelope.subSetKey, spec);
      } else {
        replyPayload = extractSubBlockPayload(fullDoc, requestEnvelope.subFolder);
      }
    }
    String replyPlane = replyPayload instanceof UufiControl
        ? Common.PLANE_CONTROL : Common.PLANE_DATA;
    Envelope replyEnvelope = makeReplyEnvelope(
        requestEnvelope, replyPlane, reqPrincipal, reqTxnId);
    replyEnvelope.updateFrom = versionToken(entry != null ? entry.getKey() : null);
    publishUufiFrame(this, pubSubProtocol, replyEnvelope, replyPayload);
  }

  private void handleStateQuery(Envelope requestEnvelope, String reqPrincipal, String reqTxnId,
      String registryId, String deviceId) {
    final ScopedEntrySpec spec = isNotEmpty(requestEnvelope.subSetKey)
        ? DeviceConfigService.validateScopedStateRequest(
            requestEnvelope.subFolder, requestEnvelope.subSetKey)
        : null;
    if (spec == null) {
      DeviceConfigService.validateStateQuerySubFolder(requestEnvelope.subFolder);
    }
    String stateJson = iotAccess.fetchState(registryId, deviceId);
    Object replyPayload;
    if (Strings.isNullOrEmpty(stateJson)) {
      replyPayload = makeControlResult(RESULT_MISSING);
    } else {
      Map<String, Object> fullDoc = toMap(stateJson);
      if (requestEnvelope.subFolder == SubFolder.UPDATE && fullDoc.isEmpty()) {
        replyPayload = makeControlResult(RESULT_MISSING);
      } else if (spec != null) {
        replyPayload = extractScopedEntryPayload(
            fullDoc, requestEnvelope.subFolder, requestEnvelope.subSetKey, spec);
      } else {
        replyPayload = extractSubBlockPayload(fullDoc, requestEnvelope.subFolder);
      }
    }
    String replyPlane = replyPayload instanceof UufiControl
        ? Common.PLANE_CONTROL : Common.PLANE_DATA;
    Envelope replyEnvelope = makeReplyEnvelope(
        requestEnvelope, replyPlane, reqPrincipal, reqTxnId);
    publishUufiFrame(this, pubSubProtocol, replyEnvelope, replyPayload);
  }

  private void handleModelQuery(Envelope requestEnvelope, String reqPrincipal, String reqTxnId,
      String registryId, String deviceId) {
    if (isNotEmpty(requestEnvelope.subSetKey)) {
      throw new InvalidRequestException("subSetKey queries are not supported for subType 'model'");
    }
    if (requestEnvelope.subFolder != SubFolder.SYSTEM
        && requestEnvelope.subFolder != SubFolder.CLOUD) {
      throw new InvalidRequestException(
          "Unsupported model query subFolder: " + requestEnvelope.subFolder);
    }
    CloudModel deviceModel = iotAccess.fetchDevice(registryId, deviceId);
    if (deviceModel == null) {
      publishUufiFrame(this, pubSubProtocol,
          makeReplyEnvelope(requestEnvelope, Common.PLANE_CONTROL, reqPrincipal, reqTxnId),
          makeControlResult(RESULT_MISSING));
      return;
    }
    if (requestEnvelope.subFolder == SubFolder.SYSTEM) {
      String metadataStr = deviceModel.metadata != null
          ? deviceModel.metadata.get("udmi_metadata") : null;
      if (Strings.isNullOrEmpty(metadataStr)) {
        publishUufiFrame(this, pubSubProtocol,
            makeReplyEnvelope(requestEnvelope, Common.PLANE_CONTROL, reqPrincipal, reqTxnId),
            makeControlResult(RESULT_MISSING));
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
        publishUufiFrame(this, pubSubProtocol,
            makeReplyEnvelope(requestEnvelope, Common.PLANE_CONTROL, reqPrincipal, reqTxnId),
            makeControlResult(RESULT_MISSING));
        return;
      }
      Envelope replyCoords = deepCopy(requestEnvelope);
      if (replyCoords.deviceGuid == null) {
        replyCoords.deviceGuid = systemModel.guid;
      }
      Map<String, Object> payloadMap = toMap(systemModel);
      payloadMap.put(Common.TIMESTAMP_KEY, isoConvert());
      payloadMap.put(Common.VERSION_KEY, ofNullable(deviceModel.version).orElse(UDMI_VERSION));
      publishUufiFrame(this, pubSubProtocol,
          makeReplyEnvelope(replyCoords, Common.PLANE_DATA, reqPrincipal, reqTxnId), payloadMap);
    } else {
      Map<String, Object> payloadMap = scrubCloudModelMap(toMap(deviceModel));
      payloadMap.putIfAbsent(Common.TIMESTAMP_KEY, isoConvert());
      payloadMap.putIfAbsent(
          Common.VERSION_KEY, ofNullable(deviceModel.version).orElse(UDMI_VERSION));
      publishUufiFrame(this, pubSubProtocol,
          makeReplyEnvelope(requestEnvelope, Common.PLANE_DATA, reqPrincipal, reqTxnId),
          payloadMap);
    }
  }

  private Object extractScopedEntryPayload(Map<String, Object> fullDocument, SubFolder subFolder,
      String subSetKey, ScopedEntrySpec spec) {
    Map<String, Object> subBlock = getSubMapNull(fullDocument, subFolder.value());
    Map<String, Object> container = getSubMapNull(subBlock, spec.containerField());
    if (container == null || container.get(subSetKey) == null) {
      return makeControlResult(RESULT_MISSING);
    }
    return toMap(container.get(subSetKey));
  }

  private Object extractSubBlockPayload(Map<String, Object> fullDocument, SubFolder subFolder) {
    if (subFolder == SubFolder.UPDATE) {
      return fullDocument;
    }
    Object subBlock = fullDocument.get(subFolder.value());
    if (subBlock == null) {
      return makeControlResult(RESULT_MISSING);
    }
    Map<String, Object> subMap = toMap(subBlock);
    if (!subMap.containsKey(Common.VERSION_KEY) && fullDocument.get(Common.VERSION_KEY) != null) {
      subMap.put(Common.VERSION_KEY, fullDocument.get(Common.VERSION_KEY));
    }
    if (!subMap.containsKey(Common.TIMESTAMP_KEY)
        && fullDocument.get(Common.TIMESTAMP_KEY) != null) {
      subMap.put(Common.TIMESTAMP_KEY, fullDocument.get(Common.TIMESTAMP_KEY));
    }
    return subMap;
  }

  private UufiControl makeControlResult(String result) {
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

  private void sendControlConflict(Envelope requestEnvelope, String principal,
      String transactionId, ConfigConflictException e) {
    String message = ofNullable(Common.getExceptionMessage(e))
        .orElse(e.getClass().getSimpleName());
    String detail = buildErrorDetail(e);
    sendControlReply(requestEnvelope, principal, transactionId, RESULT_CONFLICT,
        Category.SYSTEM_CONFIG_APPLY, Level.WARNING.value(), message, detail,
        versionToken(e.getActualVersion()));
  }

  private void sendControlError(Envelope requestEnvelope, String principal,
      String transactionId, String category, Exception e) {
    String message = ofNullable(Common.getExceptionMessage(e))
        .orElse(e.getClass().getSimpleName());
    String detail = buildErrorDetail(e);
    sendControlReply(requestEnvelope, principal, transactionId, RESULT_ERROR, category,
        Level.ERROR.value(), message, detail, null);
  }

  private void sendControlReply(Envelope requestEnvelope, String principal,
      String transactionId, @Nullable String result, String category, int level, String message,
      @Nullable String detail, @Nullable String updateFrom) {
    if (!isValidPrincipal(principal)) {
      debug("Suppressing UUFI control reply because principal is absent or invalid");
      return;
    }
    if (requestEnvelope == null || requestEnvelope.subType == null
        || requestEnvelope.subFolder == null
        || requestEnvelope.subType == SubType.INVALID
        || requestEnvelope.subFolder == SubFolder.INVALID) {
      warn("Cannot send UUFI control reply without valid subType/subFolder coordinates");
      return;
    }
    if (!pubSubProtocol
        && (!isSafeSegment(requestEnvelope.deviceRegistryId)
            || !isSafeSegment(requestEnvelope.deviceId)
            || !isSafeSegment(requestEnvelope.subSetKey)
            || (requestEnvelope.deviceId != null && requestEnvelope.deviceRegistryId == null))) {
      warn("Suppressing UUFI MQTT control reply due to unsafe topic coordinates");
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

    Envelope replyEnvelope = makeReplyEnvelope(
        requestEnvelope, Common.PLANE_CONTROL, principal, transactionId);
    replyEnvelope.updateFrom = updateFrom;
    publishUufiFrame(this, pubSubProtocol, replyEnvelope, control);
  }

  private Envelope makeReplyEnvelope(Envelope requestEnvelope, String plane, String principal,
      @Nullable String transactionId) {
    Envelope reply = copyCoordinates(requestEnvelope);
    reply.gatewayId = null;
    reply.plane = plane;
    reply.source = UDMIS_SOURCE;
    reply.principal = principal;
    reply.transactionId = transactionId;
    reply.publishTime = CleanDateFormat.cleanDate();
    return reply;
  }
}
