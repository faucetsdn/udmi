package com.google.bos.udmi.service.messaging.impl;

import static com.google.common.base.Preconditions.checkState;
import static com.google.udmi.util.Common.DEVICE_ID_KEY;
import static com.google.udmi.util.Common.GATEWAY_ID_KEY;
import static com.google.udmi.util.Common.REGISTRY_ID_PROPERTY_KEY;
import static com.google.udmi.util.Common.SOURCE_KEY;
import static com.google.udmi.util.Common.SUBFOLDER_PROPERTY_KEY;
import static com.google.udmi.util.Common.SUBSET_KEY;
import static com.google.udmi.util.Common.SUBTYPE_PROPERTY_KEY;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.bos.udmi.service.messaging.impl.MessageBase.Bundle;
import com.google.bos.udmi.service.pod.ContainerBase;
import com.google.common.base.Strings;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import udmi.schema.Auth_provider;
import udmi.schema.Basic;
import udmi.schema.EndpointConfiguration;
import udmi.schema.EndpointConfiguration.Protocol;
import udmi.schema.Envelope;
import udmi.schema.Envelope.SubFolder;
import udmi.schema.Envelope.SubType;

class SimpleMqttPipeTest extends MessagePipeTestBase {

  // Ex. broker URL: MQTT_TEST_BROKER=tcp://localhost:1883
  private static final String TEST_BROKER_ENV = "MQTT_TEST_BROKER";
  private static final String BROKER_URL = System.getenv(TEST_BROKER_ENV);
  private static final String URL_FORMAT = "(.+)://(.+):(.+)";
  private static final Pattern URL_PATTERN = Pattern.compile(URL_FORMAT);
  private static final String DEVICE_USERNAME = "rocket";
  private static final String DEVICE_PASSWORD = "monkey";
  private static final String DEVICE_CLIENT_ID = "ZZ-TRI-FECTA/testing";
  private static final String SERVICE_USERNAME = "kiwi";
  private static final String SERVICE_PASSWORD = "possum";
  private static final String SERVICE_CLIENT_ID = "ZZ-TRI-FECTA/other";

  protected boolean environmentIsEnabled() {
    boolean environmentEnabled = !Strings.isNullOrEmpty(BROKER_URL);
    if (!environmentEnabled) {
      debug("Skipping test because no broker defined in " + TEST_BROKER_ENV);
    }
    return environmentEnabled;
  }

  private Auth_provider makeBasicAuth(boolean reversed) {
    Auth_provider authProvider = new Auth_provider();
    authProvider.basic = new Basic();
    authProvider.basic.username = reversed ? SERVICE_USERNAME : DEVICE_USERNAME;
    authProvider.basic.password = reversed ? SERVICE_PASSWORD : DEVICE_PASSWORD;
    return authProvider;
  }

  public void augmentConfig(EndpointConfiguration endpoint, boolean reversed) {
    Matcher matcher = URL_PATTERN.matcher(BROKER_URL.trim());
    checkState(matcher.matches(), "Endpoint URL does not match format " + URL_FORMAT);
    endpoint.protocol = Protocol.MQTT;
    endpoint.transport = EndpointConfiguration.Transport.fromValue(matcher.group(1));
    endpoint.hostname = matcher.group(2);
    endpoint.port = Integer.parseInt(matcher.group(3));
    endpoint.auth_provider = makeBasicAuth(reversed);
    endpoint.client_id = reversed ? SERVICE_CLIENT_ID : DEVICE_CLIENT_ID;
  }

  private Map<String, String> parseEnvelopeTopic(String topic) {
    return SimpleMqttPipe.parseEnvelopeTopic(topic);
  }

  @Test
  public void staticEnvelopeTopic() {
    assertThrows(Exception.class, () -> parseEnvelopeTopic("garbage"));
    assertThrows(Exception.class, () -> parseEnvelopeTopic("/f/reg/d/dev/events"));
    assertThrows(Exception.class, () -> parseEnvelopeTopic("/r/registry"));
    assertThrows(Exception.class, () -> parseEnvelopeTopic("/r/registry/d"));
    assertThrows(Exception.class, () -> parseEnvelopeTopic("/r/registry/x/dev/events"));
    assertThrows(Exception.class, () -> parseEnvelopeTopic("/r/registry/d/dev/t/f/g/x"));
    assertThrows(Exception.class, () -> parseEnvelopeTopic("/r/registry/d/dev/c/d/t/f/g/x"));
    Map<String, String> basicEvent = parseEnvelopeTopic("/r/registry/d/dev/events");
    assertEquals("registry", basicEvent.get(REGISTRY_ID_PROPERTY_KEY));
    assertEquals("dev", basicEvent.get(DEVICE_ID_KEY));
    assertEquals("events", basicEvent.get(SUBTYPE_PROPERTY_KEY));
    assertNull(basicEvent.get(SUBFOLDER_PROPERTY_KEY));
    assertEquals(3, basicEvent.keySet().size());
    Map<String, String> pointsetEvent = parseEnvelopeTopic("/r/reg/d/dev/events/pointset");
    assertEquals("pointset", pointsetEvent.get(SUBFOLDER_PROPERTY_KEY));
    assertNull(pointsetEvent.get(GATEWAY_ID_KEY));
    assertEquals(4, pointsetEvent.keySet().size());
    Map<String, String> gatewayState = parseEnvelopeTopic("/r/reg/d/dev/state/pointset/gateway");
    assertEquals("reg", gatewayState.get(REGISTRY_ID_PROPERTY_KEY));
    assertEquals("dev", gatewayState.get(DEVICE_ID_KEY));
    assertEquals("state", gatewayState.get(SUBTYPE_PROPERTY_KEY));
    assertEquals("pointset", gatewayState.get(SUBFOLDER_PROPERTY_KEY));
    assertEquals("gateway", gatewayState.get(GATEWAY_ID_KEY));
    assertEquals(5, gatewayState.keySet().size());
    Map<String, String> channelState = parseEnvelopeTopic("/r/reg/d/dev/c/control/state/p/g");
    assertEquals("reg", channelState.get(REGISTRY_ID_PROPERTY_KEY));
    assertEquals("dev", channelState.get(DEVICE_ID_KEY));
    assertEquals("state", channelState.get(SUBTYPE_PROPERTY_KEY));
    assertEquals("invalid", channelState.get(SUBFOLDER_PROPERTY_KEY));
    assertEquals("g", channelState.get(GATEWAY_ID_KEY));
    assertEquals("control", channelState.get(SOURCE_KEY));
    assertEquals(6, channelState.keySet().size());

    Map<String, String> legacyBasic = parseEnvelopeTopic("/devices/my-dev/events");
    assertEquals("my-dev", legacyBasic.get(DEVICE_ID_KEY));
    assertEquals("events", legacyBasic.get(SUBTYPE_PROPERTY_KEY));
    assertNull(legacyBasic.get(SUBFOLDER_PROPERTY_KEY));
    assertEquals(2, legacyBasic.keySet().size());

    Map<String, String> legacyPointset = parseEnvelopeTopic("/devices/my-dev/events/pointset");
    assertEquals("my-dev", legacyPointset.get(DEVICE_ID_KEY));
    assertEquals("events", legacyPointset.get(SUBTYPE_PROPERTY_KEY));
    assertEquals("pointset", legacyPointset.get(SUBFOLDER_PROPERTY_KEY));
    assertEquals(3, legacyPointset.keySet().size());

    Map<String, String> implicitUpload =
        parseEnvelopeTopic("/r/reg/d/dev/uploads/discovery/bacnet_trace");
    assertEquals("uploads", implicitUpload.get(SUBTYPE_PROPERTY_KEY));
    assertEquals("discovery", implicitUpload.get(SUBFOLDER_PROPERTY_KEY));
    assertEquals("bacnet_trace", implicitUpload.get(SUBSET_KEY));
    assertNull(implicitUpload.get(GATEWAY_ID_KEY));

    Map<String, String> implicitDownload =
        parseEnvelopeTopic("/r/reg/d/dev/downloads/blobset/tls_client_key");
    assertEquals("downloads", implicitDownload.get(SUBTYPE_PROPERTY_KEY));
    assertEquals("blobset", implicitDownload.get(SUBFOLDER_PROPERTY_KEY));
    assertEquals("tls_client_key", implicitDownload.get(SUBSET_KEY));
    assertNull(implicitDownload.get(GATEWAY_ID_KEY));

    Map<String, String> channelDownload =
        parseEnvelopeTopic("/r/reg/d/dev/c/control/downloads/blobset/tls_client_key");
    assertEquals("control", channelDownload.get(SOURCE_KEY));
    assertEquals("downloads", channelDownload.get(SUBTYPE_PROPERTY_KEY));
    assertEquals("blobset", channelDownload.get(SUBFOLDER_PROPERTY_KEY));
    assertEquals("tls_client_key", channelDownload.get(SUBSET_KEY));
    assertNull(channelDownload.get(GATEWAY_ID_KEY));

    Map<String, String> implicitEmptySubFolder =
        parseEnvelopeTopic("/r/reg/d/dev/uploads//bacnet_trace");
    assertEquals("uploads", implicitEmptySubFolder.get(SUBTYPE_PROPERTY_KEY));
    assertNull(implicitEmptySubFolder.get(SUBFOLDER_PROPERTY_KEY));
    assertNull(implicitEmptySubFolder.get(SUBSET_KEY));
    Map<String, String> implicitNullSubFolder =
        parseEnvelopeTopic("/r/reg/d/dev/uploads/null/bacnet_trace");
    assertNull(implicitNullSubFolder.get(SUBFOLDER_PROPERTY_KEY));
    assertNull(implicitNullSubFolder.get(SUBSET_KEY));
    assertTrue(
        assertThrows(RuntimeException.class,
            () -> parseEnvelopeTopic("/r/reg/d/dev/uploads/discovery/bacnet_trace/extra"))
            .getCause() instanceof IllegalArgumentException);
    assertTrue(
        assertThrows(RuntimeException.class,
            () -> parseEnvelopeTopic("/r/reg/d/dev/uploads/discovery/bacnet_trace/"))
            .getCause() instanceof IllegalArgumentException);

    Map<String, String> legacyUpload =
        parseEnvelopeTopic("/devices/my-dev/uploads/discovery/bacnet_trace");
    assertEquals("my-dev", legacyUpload.get(DEVICE_ID_KEY));
    assertEquals("uploads", legacyUpload.get(SUBTYPE_PROPERTY_KEY));
    assertEquals("discovery", legacyUpload.get(SUBFOLDER_PROPERTY_KEY));
    assertEquals("bacnet_trace", legacyUpload.get(SUBSET_KEY));

    Map<String, String> legacyDownload =
        parseEnvelopeTopic("/devices/my-dev/downloads/blobset/tls_client_key");
    assertEquals("my-dev", legacyDownload.get(DEVICE_ID_KEY));
    assertEquals("downloads", legacyDownload.get(SUBTYPE_PROPERTY_KEY));
    assertEquals("blobset", legacyDownload.get(SUBFOLDER_PROPERTY_KEY));
    assertEquals("tls_client_key", legacyDownload.get(SUBSET_KEY));

    Map<String, String> legacyEventExtra =
        parseEnvelopeTopic("/devices/my-dev/events/pointset/not_subset");
    assertNull(legacyEventExtra.get(SUBSET_KEY));

    Map<String, String> legacyEmptySubFolder =
        parseEnvelopeTopic("/devices/my-dev/uploads//bacnet_trace");
    assertNull(legacyEmptySubFolder.get(SUBFOLDER_PROPERTY_KEY));
    assertNull(legacyEmptySubFolder.get(SUBSET_KEY));

    Map<String, String> legacyNullSubFolder =
        parseEnvelopeTopic("/devices/my-dev/uploads/null/bacnet_trace");
    assertNull(legacyNullSubFolder.get(SUBFOLDER_PROPERTY_KEY));
    assertNull(legacyNullSubFolder.get(SUBSET_KEY));

    Map<String, String> legacyFourSegments =
        parseEnvelopeTopic("/devices/my-dev/uploads/discovery/bacnet_trace/extra");
    assertNull(legacyFourSegments.get(SUBSET_KEY));

    Map<String, String> legacyTrailingSlash =
        parseEnvelopeTopic("/devices/my-dev/uploads/discovery/bacnet_trace/");
    assertNull(legacyTrailingSlash.get(SUBSET_KEY));
  }

  @Test
  public void shutdownTerminatesReconnectExecutor() throws Exception {
    java.util.Set<Thread> threadsBefore = new java.util.HashSet<>(
        Thread.getAllStackTraces().keySet());
    EndpointConfiguration endpoint = new EndpointConfiguration();
    endpoint.protocol = Protocol.MQTT;
    endpoint.transport = EndpointConfiguration.Transport.TCP;
    endpoint.hostname = "127.0.0.1";
    endpoint.port = 1;
    SimpleMqttPipe pipe = new SimpleMqttPipe(endpoint);
    pipe.shutdown();

    java.util.Set<Thread> leakedThreads = java.util.Set.of();
    for (int attempt = 0; attempt < 20; attempt++) {
      leakedThreads = Thread.getAllStackTraces().keySet().stream()
          .filter(t -> !threadsBefore.contains(t) && t.isAlive()
              && t.getName().startsWith("pool-"))
          .collect(java.util.stream.Collectors.toSet());
      if (leakedThreads.isEmpty()) {
        break;
      }
      Thread.sleep(20);
    }
    assertEquals(java.util.Set.of(), leakedThreads,
        "Reconnect executor thread should be terminated on shutdown");
  }

  @Test
  public void shouldRetainMessageExcludesUufiConfig() {
    Envelope deviceConfig = new Envelope();
    deviceConfig.subType = SubType.CONFIG;
    deviceConfig.subFolder = SubFolder.POINTSET;
    assertTrue(SimpleMqttPipe.shouldRetainMessage(new Bundle(deviceConfig, Map.of())),
        "Device config messages should be retained");

    Envelope proxyConfig = new Envelope();
    proxyConfig.subType = SubType.CONFIG;
    proxyConfig.gatewayId = "gw-1";
    assertTrue(SimpleMqttPipe.shouldRetainMessage(new Bundle(proxyConfig, Map.of())),
        "Proxy device config messages should be retained");

    Envelope uufiConfig = new Envelope();
    uufiConfig.plane = "data";
    uufiConfig.subType = SubType.CONFIG;
    uufiConfig.subFolder = SubFolder.POINTSET;
    Bundle uufiBundle = new Bundle(uufiConfig, Map.of());
    assertFalse(SimpleMqttPipe.shouldRetainMessage(uufiBundle),
        "UUFI config messages must not be retained");

    Envelope deviceEvents = new Envelope();
    deviceEvents.subType = SubType.EVENTS;
    assertFalse(SimpleMqttPipe.shouldRetainMessage(new Bundle(deviceEvents, Map.of())),
        "Event messages must not be retained");
  }

  @Test
  public void uufiTopicSubSetKeyParsingAndFormatting() {
    Map<String, String> wholeBlock = parseEnvelopeTopic("/uufi/r/reg/d/dev/c/config/pointset");
    assertEquals("reg", wholeBlock.get(REGISTRY_ID_PROPERTY_KEY));
    assertEquals("dev", wholeBlock.get(DEVICE_ID_KEY));
    assertEquals("config", wholeBlock.get(SUBTYPE_PROPERTY_KEY));
    assertEquals("pointset", wholeBlock.get(SUBFOLDER_PROPERTY_KEY));
    assertNull(wholeBlock.get(SUBSET_KEY));
    assertNull(wholeBlock.get(GATEWAY_ID_KEY));
    assertTrue(SimpleMqttPipe.isUufiTopic("/uufi/r/reg/d/dev/c/config/pointset"));
    assertEquals("", SimpleMqttPipe.extractUufiPrefix("/uufi/r/reg/d/dev/c/config/pointset"));

    Map<String, String> pointSubset =
        parseEnvelopeTopic("/uufi/r/reg/d/dev/c/config/pointset/zone_temp");
    assertEquals("reg", pointSubset.get(REGISTRY_ID_PROPERTY_KEY));
    assertEquals("dev", pointSubset.get(DEVICE_ID_KEY));
    assertEquals("config", pointSubset.get(SUBTYPE_PROPERTY_KEY));
    assertEquals("pointset", pointSubset.get(SUBFOLDER_PROPERTY_KEY));
    assertEquals("zone_temp", pointSubset.get(SUBSET_KEY));
    assertNull(pointSubset.get(GATEWAY_ID_KEY));

    Map<String, String> blobSubset =
        parseEnvelopeTopic("/uufi/r/reg/d/dev/c/config/blobset/_iot_endpoint_config");
    assertEquals("_iot_endpoint_config", blobSubset.get(SUBSET_KEY));

    Map<String, String> registrySubset =
        parseEnvelopeTopic("/uufi/r/reg/c/events/discovery/model");
    assertEquals("reg", registrySubset.get(REGISTRY_ID_PROPERTY_KEY));
    assertNull(registrySubset.get(DEVICE_ID_KEY));
    assertEquals("events", registrySubset.get(SUBTYPE_PROPERTY_KEY));
    assertEquals("discovery", registrySubset.get(SUBFOLDER_PROPERTY_KEY));
    assertEquals("model", registrySubset.get(SUBSET_KEY));

    assertThrows(Exception.class,
        () -> parseEnvelopeTopic("/uufi/r/reg/d/dev/c/config/pointset/"));
    assertThrows(Exception.class,
        () -> parseEnvelopeTopic("/uufi/r/reg/d/dev/c/config/pointset/zone_temp/extra"));
    assertThrows(Exception.class,
        () -> parseEnvelopeTopic("/uufi/r/reg/d/dev/c/config"));
    assertFalse(SimpleMqttPipe.isUufiTopic("uufi/r/reg/d/dev/c/config/pointset"),
        "Topics without leading slash must not be classified as UUFI");

    // Unrecognized subType/subFolder segments fail fast instead of coercing to 'invalid'
    assertThrows(Exception.class,
        () -> parseEnvelopeTopic("/uufi/r/null/d/null/c/null/null"));
    assertThrows(Exception.class,
        () -> parseEnvelopeTopic("/uufi/r/reg/d/dev/c/bogus/pointset"));
    assertThrows(Exception.class,
        () -> parseEnvelopeTopic("/uufi/r/reg/d/dev/c/config/bogus"));
    assertThrows(Exception.class,
        () -> parseEnvelopeTopic("/uufi/r/reg/d/dev/c/invalid/pointset"));

    Envelope deviceEnv = new Envelope();
    deviceEnv.deviceRegistryId = "reg";
    deviceEnv.deviceId = "dev";
    deviceEnv.subType = SubType.CONFIG;
    deviceEnv.subFolder = SubFolder.POINTSET;
    assertEquals("/uufi/r/reg/d/dev/c/config/pointset",
        SimpleMqttPipe.makeUufiTopic("default", deviceEnv));

    deviceEnv.subSetKey = "zone_temp";
    assertEquals("/uufi/r/reg/d/dev/c/config/pointset/zone_temp",
        SimpleMqttPipe.makeUufiTopic("default", deviceEnv));
    String namespacedTopic = SimpleMqttPipe.makeUufiTopic("ns", deviceEnv);
    assertEquals("/ns/uufi/r/reg/d/dev/c/config/pointset/zone_temp", namespacedTopic);

    Map<String, String> parsedNamespaced = parseEnvelopeTopic(namespacedTopic);
    assertEquals("reg", parsedNamespaced.get(REGISTRY_ID_PROPERTY_KEY));
    assertEquals("dev", parsedNamespaced.get(DEVICE_ID_KEY));
    assertEquals("config", parsedNamespaced.get(SUBTYPE_PROPERTY_KEY));
    assertEquals("pointset", parsedNamespaced.get(SUBFOLDER_PROPERTY_KEY));
    assertEquals("zone_temp", parsedNamespaced.get(SUBSET_KEY));
    assertEquals("ns", SimpleMqttPipe.extractUufiPrefix(namespacedTopic));

    String multiSegmentTopic = SimpleMqttPipe.makeUufiTopic("/org/env/team/", deviceEnv);
    assertEquals("/org/env/team/uufi/r/reg/d/dev/c/config/pointset/zone_temp", multiSegmentTopic);
    assertTrue(SimpleMqttPipe.isUufiTopic(multiSegmentTopic));
    assertEquals("org/env/team", SimpleMqttPipe.extractUufiPrefix(multiSegmentTopic));
    Map<String, String> parsedMulti = parseEnvelopeTopic(multiSegmentTopic);
    assertEquals("reg", parsedMulti.get(REGISTRY_ID_PROPERTY_KEY));
    assertEquals("dev", parsedMulti.get(DEVICE_ID_KEY));
    assertEquals("zone_temp", parsedMulti.get(SUBSET_KEY));

    Map<String, String> implicitUufiReg = parseEnvelopeTopic("/r/uufi/d/dev/events/pointset");
    assertEquals("uufi", implicitUufiReg.get(REGISTRY_ID_PROPERTY_KEY));
    assertEquals("dev", implicitUufiReg.get(DEVICE_ID_KEY));
    assertFalse(SimpleMqttPipe.isUufiTopic("/r/uufi/d/dev/events/pointset"),
        "Implicit topic for registry named 'uufi' must not be misclassified as UUFI");

    Envelope registryEnv = new Envelope();
    registryEnv.deviceRegistryId = "reg";
    registryEnv.subType = SubType.EVENTS;
    registryEnv.subFolder = SubFolder.DISCOVERY;
    registryEnv.subSetKey = "model";
    assertEquals("/uufi/r/reg/c/events/discovery/model",
        SimpleMqttPipe.makeUufiTopic("default", registryEnv));

    // Session topic with no registry/device
    Envelope sessionEnv = new Envelope();
    sessionEnv.subType = SubType.CONFIG;
    sessionEnv.subFolder = SubFolder.UDMI;
    assertEquals("/uufi/c/config/udmi", SimpleMqttPipe.makeUufiTopic("default", sessionEnv));

    // Fail fast when deviceId is set without deviceRegistryId or segments have wildcards/slashes
    Envelope orphanDevice = new Envelope();
    orphanDevice.deviceId = "AHU-1";
    orphanDevice.subType = SubType.CONFIG;
    orphanDevice.subFolder = SubFolder.POINTSET;
    assertThrows(IllegalStateException.class,
        () -> SimpleMqttPipe.makeUufiTopic("default", orphanDevice));

    Envelope wildcardReg = new Envelope();
    wildcardReg.deviceRegistryId = "reg+1";
    wildcardReg.subType = SubType.CONFIG;
    wildcardReg.subFolder = SubFolder.POINTSET;
    assertThrows(IllegalStateException.class,
        () -> SimpleMqttPipe.makeUufiTopic("default", wildcardReg));
  }

  @Test
  public void resolveSubscribeTopicsExpandsMultiSubstitutionAndPrefix() {
    var expander = new ContainerBase() {
      Set<String> expand(String raw) {
        return multiSubstitution(raw);
      }
    };
    Set<String> expandedStream = expander.expand("!{events,state,model}/#");
    assertEquals(
        List.of("/r/+/d/+/events/#", "/r/+/d/+/model/#", "/r/+/d/+/state/#"),
        SimpleMqttPipe.resolveSubscribeTopics("default", expandedStream));
    assertEquals(
        List.of("/org/env/uufi/#"),
        SimpleMqttPipe.resolveSubscribeTopics("org/env", expander.expand("/uufi/#")));
    assertEquals(
        List.of(),
        SimpleMqttPipe.resolveSubscribeTopics("default", expander.expand(null)));
  }

  @Test
  public void makeTopicUsesSubSetKeyForUploadsDownloadsAndGatewayIdOtherwise() {
    Envelope uploadEnv = new Envelope();
    uploadEnv.deviceRegistryId = "reg";
    uploadEnv.deviceId = "dev";
    uploadEnv.subType = SubType.UPLOADS;
    uploadEnv.subFolder = SubFolder.DISCOVERY;
    uploadEnv.subSetKey = "bacnet_trace";
    uploadEnv.gatewayId = "ignored-gw";
    assertEquals("/r/reg/d/dev/uploads/discovery/bacnet_trace",
        SimpleMqttPipe.makeTopic(uploadEnv, ""));

    Envelope downloadEnv = new Envelope();
    downloadEnv.deviceRegistryId = "reg";
    downloadEnv.deviceId = "dev";
    downloadEnv.subType = SubType.DOWNLOADS;
    downloadEnv.subFolder = SubFolder.BLOBSET;
    downloadEnv.subSetKey = "tls_client_key";
    String downloadTopic = SimpleMqttPipe.makeTopic(downloadEnv, "/c/control");
    assertEquals("/r/reg/d/dev/c/control/downloads/blobset/tls_client_key", downloadTopic);
    Map<String, String> roundTrip = parseEnvelopeTopic(downloadTopic);
    assertEquals("control", roundTrip.get(SOURCE_KEY));
    assertEquals("downloads", roundTrip.get(SUBTYPE_PROPERTY_KEY));
    assertEquals("blobset", roundTrip.get(SUBFOLDER_PROPERTY_KEY));
    assertEquals("tls_client_key", roundTrip.get(SUBSET_KEY));

    Envelope emptySubSetEnv = new Envelope();
    emptySubSetEnv.deviceRegistryId = "reg";
    emptySubSetEnv.deviceId = "dev";
    emptySubSetEnv.subType = SubType.UPLOADS;
    emptySubSetEnv.subFolder = SubFolder.DISCOVERY;
    emptySubSetEnv.subSetKey = "";
    assertEquals("/r/reg/d/dev/uploads/discovery",
        SimpleMqttPipe.makeTopic(emptySubSetEnv, ""));

    Envelope eventEnv = new Envelope();
    eventEnv.deviceRegistryId = "reg";
    eventEnv.deviceId = "dev";
    eventEnv.subType = SubType.EVENTS;
    eventEnv.subFolder = SubFolder.POINTSET;
    eventEnv.gatewayId = "gw-1";
    eventEnv.subSetKey = "ignored-subset";
    assertEquals("/r/reg/d/dev/events/pointset/gw-1",
        SimpleMqttPipe.makeTopic(eventEnv, ""));
  }

  @Test
  public void messageQosUsesZeroForDownloadsAndOneOtherwise() {
    Envelope downloadEnv = new Envelope();
    downloadEnv.subType = SubType.DOWNLOADS;
    Bundle downloadBundle = new Bundle(downloadEnv, Map.of());
    assertEquals(0, SimpleMqttPipe.messageQos(downloadBundle));
    assertFalse(SimpleMqttPipe.shouldRetainMessage(downloadBundle));

    Envelope uploadEnv = new Envelope();
    uploadEnv.subType = SubType.UPLOADS;
    Bundle uploadBundle = new Bundle(uploadEnv, Map.of());
    assertEquals(1, SimpleMqttPipe.messageQos(uploadBundle));
    assertFalse(SimpleMqttPipe.shouldRetainMessage(uploadBundle));

    Envelope eventEnv = new Envelope();
    eventEnv.subType = SubType.EVENTS;
    Bundle eventBundle = new Bundle(eventEnv, Map.of());
    assertEquals(1, SimpleMqttPipe.messageQos(eventBundle));

    Bundle nullEnvBundle = new Bundle((Envelope) null, Map.of());
    nullEnvBundle.envelope = null;
    assertEquals(1, SimpleMqttPipe.messageQos(nullEnvBundle));

    assertEquals(0, SimpleMqttPipe.subscribeQos("/r/+/d/+/downloads/#"));
    assertEquals(0, SimpleMqttPipe.subscribeQos("/r/reg/d/dev/c/control/downloads/#"));
    assertEquals(0, SimpleMqttPipe.subscribeQos("/devices/dev/downloads/#"));
    assertEquals(0, SimpleMqttPipe.subscribeQos("/uufi/r/+/d/+/c/downloads/#"));
    assertEquals(1, SimpleMqttPipe.subscribeQos("/r/+/d/+/uploads/#"));
    assertEquals(1, SimpleMqttPipe.subscribeQos("/r/downloads/d/downloads/events/#"));
  }

  @Test
  public void makeTopicRejectsMissingSubFolderOrInvalidSubSetKey() {
    Envelope nullSubFolder = new Envelope();
    nullSubFolder.deviceRegistryId = "reg";
    nullSubFolder.deviceId = "dev";
    nullSubFolder.subType = SubType.UPLOADS;
    nullSubFolder.subFolder = null;
    nullSubFolder.subSetKey = "bacnet_trace";
    assertThrows(NullPointerException.class,
        () -> SimpleMqttPipe.makeTopic(nullSubFolder, ""));

    for (String badKey : List.of("foo/bar", "a+b", "a#b", "a\\b", "a b", "key\n")) {
      Envelope invalidKeyEnv = new Envelope();
      invalidKeyEnv.deviceRegistryId = "reg";
      invalidKeyEnv.deviceId = "dev";
      invalidKeyEnv.subType = SubType.DOWNLOADS;
      invalidKeyEnv.subFolder = SubFolder.BLOBSET;
      invalidKeyEnv.subSetKey = badKey;
      assertThrows(IllegalStateException.class,
          () -> SimpleMqttPipe.makeTopic(invalidKeyEnv, ""));
    }
  }

  @Test
  public void transferPayloadsSkipCaptureAndRedactOrSummarizeTrace() {
    Envelope downloadEnv = new Envelope();
    downloadEnv.subType = SubType.DOWNLOADS;
    String downloadTopic = "/r/reg/d/dev/downloads/blobset/tls_client_key";
    assertFalse(SimpleMqttPipe.shouldCaptureMessage(downloadEnv, downloadTopic));
    assertFalse(SimpleMqttPipe.shouldCaptureMessage(null, downloadTopic));
    byte[] secretBytes = "{\"data\":\"TOP_SECRET_KEY\"}".getBytes();
    String downloadTrace =
        SimpleMqttPipe.formatPayloadForTrace(downloadEnv, downloadTopic, secretBytes);
    assertEquals("<redacted downloads payload, " + secretBytes.length + " bytes>", downloadTrace);
    assertFalse(downloadTrace.contains("TOP_SECRET_KEY"));
    assertEquals(downloadTrace,
        SimpleMqttPipe.formatPayloadForTrace(null, downloadTopic, secretBytes));

    // Malformed downloads topic still skips capture and redacts secrets.
    String malformedDownload = "/r/reg/d/dev/downloads/blobset/tls_client_key/extra";
    assertFalse(SimpleMqttPipe.shouldCaptureMessage(null, malformedDownload));
    assertFalse(SimpleMqttPipe.formatPayloadForTrace(null, malformedDownload, secretBytes)
        .contains("TOP_SECRET_KEY"));

    Envelope uploadEnv = new Envelope();
    uploadEnv.subType = SubType.UPLOADS;
    String uploadTopic = "/r/reg/d/dev/uploads/discovery/bacnet_trace";
    assertFalse(SimpleMqttPipe.shouldCaptureMessage(uploadEnv, uploadTopic));
    assertFalse(SimpleMqttPipe.shouldCaptureMessage(null, uploadTopic));
    byte[] chunkBytes = "{\"data\":\"BASE64_PCAP_CHUNK\"}".getBytes();
    String uploadTrace =
        SimpleMqttPipe.formatPayloadForTrace(uploadEnv, uploadTopic, chunkBytes);
    assertEquals("<uploads payload, " + chunkBytes.length + " bytes>", uploadTrace);
    assertFalse(uploadTrace.contains("BASE64_PCAP_CHUNK"));

    // Regular events (including gatewayId named "downloads") still capture & trace normally.
    Envelope eventEnv = new Envelope();
    eventEnv.subType = SubType.EVENTS;
    String eventTopic = "/r/reg/d/dev/events/pointset/downloads";
    assertTrue(SimpleMqttPipe.shouldCaptureMessage(eventEnv, eventTopic));
    assertTrue(SimpleMqttPipe.shouldCaptureMessage(null, eventTopic));
    byte[] eventBytes = "{\"points\":{}}".getBytes();
    assertEquals("{\"points\":{}}",
        SimpleMqttPipe.formatPayloadForTrace(null, eventTopic, eventBytes));
  }
}