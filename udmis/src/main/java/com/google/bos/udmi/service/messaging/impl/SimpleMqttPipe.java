package com.google.bos.udmi.service.messaging.impl;

import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.base.Preconditions.checkState;
import static com.google.udmi.util.Common.PLANE_KEY;
import static com.google.udmi.util.Common.PRINCIPAL_KEY;
import static com.google.udmi.util.Common.PUBLISH_TIME_KEY;
import static com.google.udmi.util.Common.SOURCE_KEY;
import static com.google.udmi.util.Common.SUBTYPE_PROPERTY_KEY;
import static com.google.udmi.util.Common.TRANSACTION_KEY;
import static com.google.udmi.util.Common.TRANSACTION_PARTS_KEY;
import static com.google.udmi.util.Common.UPDATE_FROM_KEY;
import static com.google.udmi.util.GeneralUtils.catchToElse;
import static com.google.udmi.util.GeneralUtils.friendlyStackTrace;
import static com.google.udmi.util.GeneralUtils.ifNotNullGet;
import static com.google.udmi.util.GeneralUtils.ifNotNullThen;
import static com.google.udmi.util.GeneralUtils.ifTrueGet;
import static com.google.udmi.util.GeneralUtils.ifTrueThen;
import static com.google.udmi.util.GeneralUtils.isNotEmpty;
import static com.google.udmi.util.GeneralUtils.nullAsNull;
import static com.google.udmi.util.GeneralUtils.stackTraceString;
import static com.google.udmi.util.JsonUtil.isoConvert;
import static com.google.udmi.util.JsonUtil.toStringMap;
import static java.lang.String.format;
import static java.util.Optional.ofNullable;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.bos.udmi.service.messaging.MessagePipe;
import com.google.common.base.Strings;
import com.google.udmi.util.CertManager;
import com.google.udmi.util.JsonUtil;
import java.io.File;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import javax.net.SocketFactory;
import javax.net.ssl.SSLSocketFactory;
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken;
import org.eclipse.paho.client.mqttv3.MqttCallback;
import org.eclipse.paho.client.mqttv3.MqttClient;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import udmi.schema.Basic;
import udmi.schema.EndpointConfiguration;
import udmi.schema.EndpointConfiguration.Transport;
import udmi.schema.Envelope;
import udmi.schema.Envelope.SubFolder;
import udmi.schema.Envelope.SubType;
import udmi.schema.IotAccess.IotProvider;

/**
 * Simple pipe implementation that uses an MQTT broker.
 */
public class SimpleMqttPipe extends MessageBase {

  private static final int MAX_INFLIGHT = 1000;
  private static final String IMPLICIT_CHANNEL = IotProvider.IMPLICIT.value();
  private static final String SEND_CHANNEL_DESIGNATOR = "c";
  private static final String SEND_CHANNEL_PREFIX = SEND_CHANNEL_DESIGNATOR + "/";
  private static final int INITIALIZE_TIME_MS = 5000;
  private static final String BROKER_URL_FORMAT = "%s://%s:%s";
  private static final long RECONNECT_SEC = 10;
  private static final int DEFAULT_PORT = 8883;
  private static final String LEGACY_TOPIC_PREFIX = "/devices/";
  private static final String IMPLICIT_TOPIC_PREFIX = "/r/";
  private static final Envelope EXCEPTION_ENVELOPE = makeExceptionEnvelope();
  private static final String SUB_BASE_FORMAT = "/r/+/d/+/%s";
  private static final String DEFAULT_NAMESPACE = "default";
  private static final long CONNECT_TIMEOUT_SEC = 30;
  private final String autoId = format("mqtt-%08x", (long) (Math.random() * 0x100000000L));
  private final String clientId;
  private final String namespace;
  private final EndpointConfiguration endpoint;
  private final MqttClient mqttClient;
  private final ScheduledExecutorService reconnectExecutor =
      Executors.newSingleThreadScheduledExecutor();
  private final ScheduledFuture<?> scheduledFuture;
  private final CertManager certManager;
  private final List<String> subscribeTopics;
  private final CountDownLatch connectLatch = new CountDownLatch(1);
  private final boolean publishMessages;
  private final String sendTopicChannel;

  /**
   * Create new pipe instance for the given config.
   */
  public SimpleMqttPipe(EndpointConfiguration config) {
    super(config);
    endpoint = config;
    String namespaceRaw = variableSubstitution(endpoint.topic_prefix);
    namespace = ifTrueGet(isNotEmpty(namespaceRaw), namespaceRaw, DEFAULT_NAMESPACE);
    subscribeTopics = resolveSubscribeTopics(namespace, multiSubstitution(endpoint.recv_id));

    publishMessages = endpoint.send_id != null;
    String sendId = variableSubstitution(endpoint.send_id);
    sendTopicChannel =
        (publishMessages && sendId.startsWith(SEND_CHANNEL_PREFIX)) ? ("/" + sendId) : "";

    clientId = ofNullable(config.client_id).orElse(autoId);
    boolean useSsl = Transport.SSL.equals(endpoint.transport)
        || (endpoint.port != null && endpoint.port == 8883);
    if (useSsl) {
      checkState(isNotEmpty(endpoint.ca_file),
          "Missing required ca_file in endpoint configuration for SSL connection");
      checkState(isNotEmpty(endpoint.cert_file),
          "Missing required cert_file in endpoint configuration for SSL connection");
      checkState(isNotEmpty(endpoint.key_file),
          "Missing required key_file in endpoint configuration for SSL connection");
      String pass = ifNotNullGet(endpoint.auth_provider,
          p -> ifNotNullGet(p.basic, b -> b.password));
      certManager = new CertManager(new File(endpoint.ca_file), new File(endpoint.cert_file),
          new File(endpoint.key_file), endpoint.transport, pass, this::info);
    } else {
      certManager = null;
    }
    mqttClient = createMqttClient();
    tryConnect(true);
    scheduledFuture = reconnectExecutor.scheduleWithFixedDelay(
        () -> SimpleMqttPipe.this.tryConnect(true), RECONNECT_SEC, RECONNECT_SEC, TimeUnit.SECONDS);
  }

  private static SubFolder convertSubFolder(String part) {
    return catchToElse(() -> ofNullable(nullAsNull(part)).map(SubFolder::fromValue).orElse(null),
        SubFolder.INVALID);
  }

  private static SubType convertSubType(String part) {
    return catchToElse(() -> ofNullable(nullAsNull(part))
        .map(SubType::fromValue).orElse(null), SubType.INVALID);
  }

  public static MessagePipe fromConfig(EndpointConfiguration config) {
    return new SimpleMqttPipe(config);
  }

  private static Envelope makeExceptionEnvelope() {
    Envelope envelope = new Envelope();
    envelope.subFolder = SubFolder.ERROR;
    envelope.subType = SubType.INVALID;
    return envelope;
  }

  public static boolean isLegacyTopic(String topic) {
    return topic != null && topic.startsWith(LEGACY_TOPIC_PREFIX);
  }

  private static Map<String, String> parseLegacyTopic(String topic) {
    if (topic == null) {
      throw new IllegalArgumentException("Topic cannot be null");
    }
    String cleanTopic = topic.startsWith("/") ? topic.substring(1) : topic;
    String[] parts = cleanTopic.split("/", -1);
    Envelope envelope = new Envelope();
    if (parts.length >= 2 && !parts[1].isEmpty()) {
      envelope.deviceId = nullAsNull(parts[1]);
    }
    if (parts.length >= 3 && !parts[2].isEmpty()) {
      envelope.subType = convertSubType(parts[2]);
    }
    if (parts.length >= 4 && !parts[3].isEmpty()) {
      // TODO: technically the subfolder is the remainder including all slashes until the end.
      envelope.subFolder = convertSubFolder(parts[3]);
    }
    if (parts.length == 5 && envelope.subFolder != null && !parts[4].isEmpty()
        && (envelope.subType == SubType.UPLOADS || envelope.subType == SubType.DOWNLOADS)) {
      envelope.subSetKey = nullAsNull(parts[4]);
    }
    return toStringMap(envelope);
  }

  private static int findUufiRootIndex(String[] parts) {
    if (parts.length < 2 || !parts[0].isEmpty()) {
      return -1;
    }
    if ("r".equals(parts[1]) || "devices".equals(parts[1])) {
      return -1;
    }
    for (int i = 1; i < parts.length; i++) {
      if (parts[i].isEmpty()) {
        return -1;
      }
      if ("uufi".equals(parts[i])) {
        return i;
      }
    }
    return -1;
  }

  static boolean isUufiTopic(String topic) {
    if (topic == null) {
      return false;
    }
    return findUufiRootIndex(topic.split("/", -1)) >= 0;
  }

  static String extractUufiPrefix(String topic) {
    if (topic == null) {
      return "";
    }
    String[] parts = topic.split("/", -1);
    int uufiIdx = findUufiRootIndex(parts);
    if (uufiIdx <= 1) {
      return "";
    }
    return String.join("/", Arrays.copyOfRange(parts, 1, uufiIdx));
  }

  private static String normalizeUufiPrefix(String rawNamespace) {
    if (!isNotEmpty(rawNamespace) || DEFAULT_NAMESPACE.equals(rawNamespace)) {
      return "";
    }
    return rawNamespace.replaceAll("^/+|/+$", "");
  }

  private static Map<String, String> parseUufiTopic(String topic) {
    String[] parts = topic.split("/", -1);
    int uufiIdx = findUufiRootIndex(parts);
    checkState(uufiIdx >= 0, "not a UUFI topic: " + topic);
    Envelope envelope = new Envelope();

    // UUFI topic: [/{prefix}]/uufi/[r/REG/[d/DEV/]]c/TYPE/FOLDER[/SUBSET_KEY]
    int base = uufiIdx + 1;
    checkState(parts.length > base, "unexpected UUFI topic length: " + topic);
    if ("r".equals(parts[base])) {
      checkState(parts.length > base + 2, "unexpected UUFI topic length: " + topic);
      checkState(!parts[base + 1].isEmpty(), "empty deviceRegistryId in topic: " + topic);
      envelope.deviceRegistryId = parts[base + 1];
      base += 2;
      if ("d".equals(parts[base])) {
        checkState(parts.length > base + 2, "unexpected UUFI topic length: " + topic);
        checkState(!parts[base + 1].isEmpty(), "empty deviceId in topic: " + topic);
        envelope.deviceId = parts[base + 1];
        base += 2;
      }
    }
    checkState("c".equals(parts[base]), "expected commands");
    checkState(parts.length >= base + 3 && parts.length <= base + 4,
        "unexpected UUFI topic length: " + topic);
    checkState(!parts[base + 1].isEmpty(), "empty subType in topic: " + topic);
    checkState(!parts[base + 2].isEmpty(), "empty subFolder in topic: " + topic);
    final String rawType = parts[base + 1];
    final String rawFolder = parts[base + 2];
    final SubType parsedType;
    final SubFolder parsedFolder;
    try {
      parsedType = SubType.fromValue(rawType);
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException("Unrecognized UUFI subType in topic: " + rawType, e);
    }
    try {
      parsedFolder = SubFolder.fromValue(rawFolder);
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException("Unrecognized UUFI subFolder in topic: " + rawFolder, e);
    }
    checkState(parsedType != SubType.INVALID && parsedFolder != SubFolder.INVALID,
        "invalid UUFI subType/subFolder in topic: " + topic);
    envelope.subType = parsedType;
    envelope.subFolder = parsedFolder;
    if (parts.length == base + 4) {
      checkState(!parts[base + 3].isEmpty(), "empty subSetKey in topic: " + topic);
      envelope.subSetKey = parts[base + 3];
    }
    return toStringMap(envelope);
  }

  private static Map<String, String> parseImplicitTopic(String topic) {
    if (topic == null) {
      throw new IllegalArgumentException("Topic cannot be null");
    }
    // 0/1/2       /3/4     /5   [/6     [/7      ]]
    //  /r/REGISTRY/d/DEVICE/TYPE[/FOLDER[/GATEWAY]]
    String[] parts = topic.split("/", 12);
    if (parts.length < 6 || parts.length > 10) {
      throw new IllegalArgumentException("Unexpected topic length: " + topic);
    }
    Envelope envelope = new Envelope();
    checkState(Strings.isNullOrEmpty(parts[0]), "non-empty prefix");
    checkState("r".equals(parts[1]), "expected registries");
    envelope.deviceRegistryId = nullAsNull(parts[2]);
    checkState("d".equals(parts[3]), "expected devices");
    envelope.deviceId = nullAsNull(parts[4]);
    int base = parts[5].equals(SEND_CHANNEL_DESIGNATOR) ? 2 : 0;
    if (parts.length < base + 6) {
      throw new IllegalArgumentException("Unexpected topic length for implicit topic: " + topic);
    }
    if (base > 0) {
      envelope.source = parts[6];
    }
    envelope.subType = convertSubType(parts[base + 5]);
    if (parts.length > base + 6 && !parts[base + 6].isEmpty()) {
      envelope.subFolder = convertSubFolder(parts[base + 6]);
    }
    if (parts.length > base + 7 && !parts[base + 7].isEmpty()) {
      if (envelope.subType == SubType.UPLOADS || envelope.subType == SubType.DOWNLOADS) {
        if (envelope.subFolder != null) {
          envelope.subSetKey = nullAsNull(parts[base + 7]);
        }
      } else {
        envelope.gatewayId = nullAsNull(parts[base + 7]);
      }
    }
    if (parts.length > base + 8) {
      throw new IllegalArgumentException("Unrecognized extra topic arguments: " + parts[base + 8]);
    }
    return toStringMap(envelope);
  }

  /**
   * Parse an MQTT envelope topic (either legacy or implicit format) into attributes map.
   *
   * @param topic The MQTT topic string
   * @return Map of envelope attributes
   */
  public static Map<String, String> parseEnvelopeTopic(String topic) {
    try {
      if (isUufiTopic(topic)) {
        return parseUufiTopic(topic);
      } else if (isLegacyTopic(topic)) {
        return parseLegacyTopic(topic);
      } else if (topic != null && topic.startsWith(IMPLICIT_TOPIC_PREFIX)) {
        return parseImplicitTopic(topic);
      } else {
        throw new IllegalArgumentException("Unrecognized topic structure: " + topic);
      }
    } catch (Exception e) {
      throw new RuntimeException("While parsing envelope topic " + topic, e);
    }
  }

  private static boolean isUufiBundle(Bundle bundle) {
    return bundle != null && bundle.envelope != null && bundle.envelope.plane != null;
  }

  @Override
  public void publishRaw(Bundle bundle) {
    if (endpoint.send_id == null && !isUufiBundle(bundle)) {
      trace("Dropping message because no send_id");
      return;
    }
    try {
      String topic = makeMqttTopic(bundle);
      MqttMessage message = makeMqttMessage(bundle);
      byte[] payloadBytes = message.getPayload();
      SubType transferType = resolveTransferSubType(bundle.envelope, topic);
      if (shouldCaptureMessage(transferType)) {
        captureMessage(topic, new String(payloadBytes), false);
      }
      debug("MQTT publish from %s to %s", clientId, topic);
      trace("MQTT publish payload: %s", formatPayloadForTrace(transferType, payloadBytes));
      mqttClient.publish(topic, message);



      int tokens = mqttClient.getPendingDeliveryTokens().length;
      ifTrueThen(tokens > 2, () ->
          debug("Client has %d inFlight tokens, from %s", tokens, topic));
    } catch (Exception e) {
      throw new RuntimeException("While publishing to mqtt client " + clientId, e);
    }
  }

  private void captureMessage(String topic, String message, boolean incoming) {
    File captureFile = new File("out/udmis_messages.log");
    try (PrintWriter out = new PrintWriter(new FileOutputStream(captureFile, true))) {
      String direction = incoming ? "<<<" : ">>>";
      out.printf("%s %s %s %s: %s%n", JsonUtil.currentIsoMs(), clientId, direction, topic, message);
    } catch (Exception e) {
      // Ignore errors writing to capture log
    }
  }

  private void connect(boolean forceDisconnect) {
    try {
      synchronized (mqttClient) {
        if (mqttClient.isConnected()) {
          return;
        }

        MqttConnectOptions options = new MqttConnectOptions();
        options.setMqttVersion(MqttConnectOptions.MQTT_VERSION_3_1_1);
        options.setMaxInflight(MAX_INFLIGHT);
        options.setConnectionTimeout((int) TimeUnit.MILLISECONDS.toSeconds(INITIALIZE_TIME_MS));

        ifNotNullThen(endpoint.auth_provider, provider -> {
          options.setSocketFactory(getSocketFactory());
          Basic basicAuth = checkNotNull(provider.basic, "basic auth not defined");
          options.setUserName(checkNotNull(basicAuth.username, "MQTT username not defined"));
          options.setPassword(
              checkNotNull(basicAuth.password, "MQTT password not defined").toCharArray());
          info("Set MQTT basic auth username as %s for client %s", basicAuth.username, clientId);
        });

        info("Attempting mqtt connection for %s to %s", clientId, mqttClient.getServerURI());
        mqttClient.connect(options);
        info("Established mqtt connection as %s", clientId);
        subscribeToMessages();
      }
    } catch (Exception e) {
      // Sometimes a forced disconnect is necessary else the connection attempt gets stuck somehow.
      ifTrueThen(forceDisconnect, this::forceDisconnect);
      throw new RuntimeException("While connecting mqtt client", e);
    }
  }

  private MqttClient createMqttClient() {
    String broker = makeBrokerUrl(endpoint);
    info(format("Creating new mqtt client %s to %s", clientId, broker));
    try {
      MqttClient client = new MqttClient(broker, clientId, new MemoryPersistence());
      client.setCallback(new MqttCallbackHandler());
      client.setTimeToWait(INITIALIZE_TIME_MS);
      return client;
    } catch (Exception e) {
      throw new RuntimeException("While creating mqtt client", e);
    }
  }

  private void forceDisconnect() {
    try {
      mqttClient.disconnectForcibly(0, 0, false);
    } catch (Exception e) {
      error("Exception during forced disconnect %s: %s", clientId, friendlyStackTrace(e));
    }
  }

  private SocketFactory getSocketFactory() {
    return ofNullable(certManager).map(CertManager::getSocketFactory)
        .orElse(SSLSocketFactory.getDefault());
  }

  private String makeBrokerUrl(EndpointConfiguration endpoint) {
    Transport transport = ofNullable(endpoint.transport).orElse(Transport.SSL);
    int port = ofNullable(endpoint.port).orElse(DEFAULT_PORT);
    return format(BROKER_URL_FORMAT, transport, endpoint.hostname, port);
  }

  private MqttMessage makeMqttMessage(Bundle bundle) {
    MqttMessage message = new MqttMessage();
    message.setPayload(bundle.sendBytes());
    message.setQos(messageQos(bundle));
    message.setRetained(shouldRetainMessage(bundle));
    return message;
  }

  private String makeMqttTopic(Bundle bundle) {
    if (isUufiBundle(bundle)) {
      return makeUufiTopic(namespace, bundle.envelope);
    }
    Envelope envelope = bundle.envelope;
    return envelope == null ? makeTopic(EXCEPTION_ENVELOPE) : makeTopic(envelope);
  }

  private static void validateTopicSegment(String name, String value) {
    checkState(isNotEmpty(value), "Topic segment '%s' must not be empty", name);
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      checkState(c != '/' && c != '\\' && c != '+' && c != '#' && !Character.isWhitespace(c),
          "Invalid character in topic segment '%s': %s", name, value);
    }
  }

  private static void validateUufiSegment(String name, String value) {
    validateTopicSegment(name, value);
  }

  static String makeUufiTopic(String topicNamespace, Envelope envelope) {
    checkNotNull(envelope, "UUFI envelope must not be null");
    checkNotNull(envelope.subType, "UUFI topic requires subType");
    checkNotNull(envelope.subFolder, "UUFI topic requires subFolder");
    String cleanNs = normalizeUufiPrefix(topicNamespace);
    StringBuilder topic = new StringBuilder();
    if (isNotEmpty(cleanNs)) {
      for (String nsSegment : cleanNs.split("/", -1)) {
        validateUufiSegment("prefix", nsSegment);
        topic.append('/').append(nsSegment);
      }
    }
    topic.append("/uufi");
    if (envelope.deviceId != null) {
      checkState(isNotEmpty(envelope.deviceRegistryId),
          "UUFI topic deviceId requires deviceRegistryId");
    }
    if (envelope.deviceRegistryId != null) {
      validateUufiSegment("deviceRegistryId", envelope.deviceRegistryId);
      topic.append("/r/").append(envelope.deviceRegistryId);
      if (envelope.deviceId != null) {
        validateUufiSegment("deviceId", envelope.deviceId);
        topic.append("/d/").append(envelope.deviceId);
      }
    }
    String subTypeValue = envelope.subType.value();
    String subFolderValue = envelope.subFolder.value();
    validateUufiSegment("subType", subTypeValue);
    validateUufiSegment("subFolder", subFolderValue);
    topic.append("/c/").append(subTypeValue).append('/').append(subFolderValue);
    if (envelope.subSetKey != null) {
      validateUufiSegment("subSetKey", envelope.subSetKey);
      topic.append('/').append(envelope.subSetKey);
    }
    return topic.toString();
  }

  private String makeTopic(Envelope envelope) {
    return makeTopic(envelope, sendTopicChannel);
  }

  static String makeTopic(Envelope envelope, String sendTopicChannel) {
    String topic = "";
    if (envelope.subType == SubType.UPLOADS || envelope.subType == SubType.DOWNLOADS) {
      if (isNotEmpty(envelope.subSetKey)) {
        checkNotNull(envelope.subFolder, "Topic subSetKey requires subFolder");
        validateTopicSegment("subSetKey", envelope.subSetKey);
        topic = "/" + envelope.subSetKey + topic;
      }
    } else if (envelope.gatewayId != null) {
      topic = "/" + envelope.gatewayId + topic;
    }
    if (envelope.subFolder != null || !topic.isEmpty()) {
      topic = "/" + envelope.subFolder + topic;
    }
    if (envelope.subType != null || !topic.isEmpty()) {
      topic = "/" + envelope.subType + topic;
    }
    String channel = IMPLICIT_CHANNEL.equals(envelope.source) ? "" : sendTopicChannel;
    return format("/r/%s/d/%s%s%s", envelope.deviceRegistryId, envelope.deviceId, channel, topic);
  }

  private String makeTransactionId() {
    return format("MP:%08x", (long) (Math.random() * 0x100000000L));
  }

  private String extractStringField(String payload, String fieldKey) {
    try {
      Map<String, String> payloadMap = toStringMap(payload);
      return payloadMap == null ? null : payloadMap.get(fieldKey);
    } catch (Exception e) {
      return null;
    }
  }

  private static String textField(ObjectNode node, String fieldKey) {
    JsonNode field = node.get(fieldKey);
    return (field != null && field.isTextual() && !field.asText().isEmpty())
        ? field.asText() : null;
  }

  static SubType resolveTransferSubType(Envelope envelope, String topic) {
    if (envelope != null && envelope.subType != null) {
      return (envelope.subType == SubType.UPLOADS || envelope.subType == SubType.DOWNLOADS)
          ? envelope.subType : null;
    }
    if (isNotEmpty(topic)) {
      try {
        Map<String, String> parsed = parseEnvelopeTopic(topic);
        String rawSubType = parsed.get(SUBTYPE_PROPERTY_KEY);
        if (SubType.UPLOADS.value().equals(rawSubType)) {
          return SubType.UPLOADS;
        }
        if (SubType.DOWNLOADS.value().equals(rawSubType)) {
          return SubType.DOWNLOADS;
        }
      } catch (Exception e) {
        String[] segments = topic.split("/");
        for (String segment : segments) {
          if (SubType.DOWNLOADS.value().equals(segment)) {
            return SubType.DOWNLOADS;
          }
          if (SubType.UPLOADS.value().equals(segment)) {
            return SubType.UPLOADS;
          }
        }
      }
    }
    return null;
  }

  static boolean shouldCaptureMessage(SubType transferType) {
    return transferType == null;
  }

  static boolean shouldCaptureMessage(Envelope envelope, String topic) {
    return shouldCaptureMessage(resolveTransferSubType(envelope, topic));
  }

  static String formatPayloadForTrace(SubType transferType, byte[] payloadBytes) {
    int byteLen = payloadBytes == null ? 0 : payloadBytes.length;
    if (transferType == SubType.DOWNLOADS) {
      return format("<redacted downloads payload, %d bytes>", byteLen);
    }
    if (transferType == SubType.UPLOADS) {
      return format("<uploads payload, %d bytes>", byteLen);
    }
    return payloadBytes == null ? "" : new String(payloadBytes);
  }

  static String formatPayloadForTrace(Envelope envelope, String topic, byte[] payloadBytes) {
    return formatPayloadForTrace(resolveTransferSubType(envelope, topic), payloadBytes);
  }

  static int messageQos(Bundle bundle) {
    return bundle.envelope != null && bundle.envelope.subType == SubType.DOWNLOADS ? 0 : 1;
  }

  static int subscribeQos(String subscribeTopic) {
    if (!isNotEmpty(subscribeTopic)) {
      return 1;
    }
    String trimmed = subscribeTopic.startsWith("/") ? subscribeTopic.substring(1) : subscribeTopic;
    String[] parts = trimmed.split("/");
    String downloads = SubType.DOWNLOADS.value();
    if (parts.length >= 5 && "r".equals(parts[0]) && "d".equals(parts[2])) {
      int subTypeIdx = (parts.length >= 7 && SEND_CHANNEL_DESIGNATOR.equals(parts[4])) ? 6 : 4;
      if (subTypeIdx < parts.length && downloads.equals(parts[subTypeIdx])) {
        return 0;
      }
    } else if (parts.length >= 3 && "devices".equals(parts[0]) && downloads.equals(parts[2])) {
      return 0;
    } else {
      for (int i = 0; i < parts.length; i++) {
        if ("uufi".equals(parts[i])) {
          int idx = i + 1;
          if (idx + 1 < parts.length && "r".equals(parts[idx])) {
            idx += 2;
            if (idx + 1 < parts.length && "d".equals(parts[idx])) {
              idx += 2;
            }
          }
          if (idx + 1 < parts.length && "c".equals(parts[idx])
              && downloads.equals(parts[idx + 1])) {
            return 0;
          }
          break;
        }
      }
    }
    return 1;
  }

  static boolean shouldRetainMessage(Bundle bundle) {
    return bundle.envelope != null
        && bundle.envelope.subType == SubType.CONFIG
        && bundle.envelope.plane == null;
  }

  static List<String> resolveSubscribeTopics(String topicNamespace, Set<String> recvIds) {
    if (recvIds == null || recvIds.isEmpty()) {
      return List.of();
    }
    String cleanNs = normalizeUufiPrefix(topicNamespace);
    return recvIds.stream()
        .map(rawRecvId -> {
          String effectiveRecvId = (rawRecvId.startsWith("/uufi") && isNotEmpty(cleanNs))
              ? "/" + cleanNs + rawRecvId : rawRecvId;
          return effectiveRecvId.startsWith("/")
              ? effectiveRecvId : format(SUB_BASE_FORMAT, effectiveRecvId);
        })
        .sorted()
        .toList();
  }

  private void subscribeToMessages() {
    if (subscribeTopics.isEmpty()) {
      info("No recv_id defined, not subscribing for component " + endpoint.name);
      return;
    }
    synchronized (mqttClient) {
      boolean connected = mqttClient.isConnected();
      trace("Subscribing %s, active=%s connected=%s", clientId, isActive(), connected);
      if (isActive() && connected) {
        for (String subscribeTopic : subscribeTopics) {
          try {
            mqttClient.subscribe(subscribeTopic, subscribeQos(subscribeTopic));
            info("Subscribed %s to topic %s", clientId, subscribeTopic);
          } catch (Exception e) {
            throw new RuntimeException("While subscribing to mqtt topic: " + subscribeTopic, e);
          }
        }
      }
    }
  }

  private void tryConnect(boolean forceDisconnect) {
    try {
      connect(forceDisconnect);
      connectLatch.countDown();
    } catch (Exception e) {
      error("While attempting scheduled connect for %s: %s", clientId, friendlyStackTrace(e));
    }
  }

  @Override
  public void activate(Consumer<Bundle> bundleConsumer) {
    super.activate(bundleConsumer);
    try {
      checkState(connectLatch.await(CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS), "connect timeout");
    } catch (Exception e) {
      throw new RuntimeException("Failed initial connection attempt", e);
    }
    subscribeToMessages();
  }

  @Override
  public void shutdown() {
    try {
      scheduledFuture.cancel(false);
      reconnectExecutor.shutdownNow();
      if (mqttClient.isConnected()) {
        mqttClient.disconnect();
      } else {
        forceDisconnect();
      }
      mqttClient.close();
    } catch (Exception e) {
      throw new RuntimeException("While shutdown of mqtt pipe", e);
    }
    super.shutdown();
  }

  private class MqttCallbackHandler implements MqttCallback {

    @Override
    public void connectionLost(Throwable cause) {
      error("Connection lost for %s: %s", clientId, friendlyStackTrace(cause));
    }

    @Override
    public void deliveryComplete(IMqttDeliveryToken token) {
    }

    @Override
    public void messageArrived(String topic, MqttMessage message) {
      byte[] payloadBytes = message.getPayload();
      String payload = new String(payloadBytes);
      SubType transferType = resolveTransferSubType(null, topic);
      if (shouldCaptureMessage(transferType)) {
        captureMessage(topic, payload, true);
      }
      try {
        debug("MQTT message arrived on %s", topic);
        trace("MQTT arrived payload: %s",
            transferType == null ? payload : formatPayloadForTrace(transferType, payloadBytes));
        boolean isUufi = isUufiTopic(topic);
        if (isUufi) {
          String expectedPrefix = normalizeUufiPrefix(namespace);
          String actualPrefix = extractUufiPrefix(topic);
          if (!expectedPrefix.equals(actualPrefix)) {
            warn("Dropping UUFI MQTT message outside configured prefix '%s': %s",
                expectedPrefix, topic);
            return;
          }
          final Map<String, String> envelopeMap;
          try {
            envelopeMap = parseUufiTopic(topic);
          } catch (Exception e) {
            warn("Dropping invalid UUFI MQTT topic %s: %s", topic, friendlyStackTrace(e));
            return;
          }
          final ObjectNode parsedBody;
          try {
            parsedBody = JsonUtil.parseJsonObjectStrict(payload);
          } catch (Exception e) {
            warn("Dropping malformed UUFI MQTT payload on %s: %s", topic, friendlyStackTrace(e));
            return;
          }
          ifNotNullThen(textField(parsedBody, TRANSACTION_KEY),
              v -> envelopeMap.put(TRANSACTION_KEY, v));
          ifNotNullThen(textField(parsedBody, TRANSACTION_PARTS_KEY),
              v -> envelopeMap.put(TRANSACTION_PARTS_KEY, v));
          ifNotNullThen(textField(parsedBody, PRINCIPAL_KEY),
              v -> envelopeMap.put(PRINCIPAL_KEY, v));
          ifNotNullThen(textField(parsedBody, SOURCE_KEY),
              v -> envelopeMap.put(SOURCE_KEY, v));
          ifNotNullThen(textField(parsedBody, UPDATE_FROM_KEY),
              v -> envelopeMap.put(UPDATE_FROM_KEY, v));
          ifNotNullThen(textField(parsedBody, PLANE_KEY),
              v -> envelopeMap.put(PLANE_KEY, v));
          receiveValidatedRawObject(envelopeMap, payload);
          return;
        }
        Map<String, String> envelopeMap = parseEnvelopeTopic(topic);
        envelopeMap.put(PUBLISH_TIME_KEY, isoConvert());

        String transactionId = extractStringField(payload, TRANSACTION_KEY);
        if (transactionId == null) {
          transactionId = makeTransactionId();
        }
        envelopeMap.put(TRANSACTION_KEY, transactionId);
        envelopeMap.putIfAbsent(SOURCE_KEY, IMPLICIT_CHANNEL);
        receiveMessage(envelopeMap, payload);
      } catch (Exception e) {
        error("Exception receiving message on %s: %s", clientId, friendlyStackTrace(e));
        debug("Full error details for %s: %s", topic, stackTraceString(e));
      }
    }
  }

  @Override
  void resetForTest() {
    super.resetForTest();
    shutdown();
  }
}
