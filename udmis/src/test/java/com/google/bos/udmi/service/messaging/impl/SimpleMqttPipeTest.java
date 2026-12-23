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

    // Session topic with no registry/device (broadcast vs principal-private)
    Envelope sessionEnv = new Envelope();
    sessionEnv.subType = SubType.CONFIG;
    sessionEnv.subFolder = SubFolder.UDMI;
    assertEquals("/uufi/c/config/udmi", SimpleMqttPipe.makeUufiTopic("default", sessionEnv));

    sessionEnv.principal = "app@project.iam.gserviceaccount.com";
    String privateSessionTopic = SimpleMqttPipe.makeUufiTopic("default", sessionEnv);
    assertEquals("/uufi/p/app~project.iam.gserviceaccount.com/c/config/udmi", privateSessionTopic);
    Map<String, String> parsedPrivate = parseEnvelopeTopic(privateSessionTopic);
    assertEquals("app@project.iam.gserviceaccount.com", parsedPrivate.get("principal"));
    assertEquals("config", parsedPrivate.get(SUBTYPE_PROPERTY_KEY));
    assertEquals("udmi", parsedPrivate.get(SUBFOLDER_PROPERTY_KEY));

    Envelope privateDev = new Envelope();
    privateDev.principal = "building_orchestrator";
    privateDev.deviceRegistryId = "reg";
    privateDev.deviceId = "dev";
    privateDev.subType = SubType.CONFIG;
    privateDev.subFolder = SubFolder.POINTSET;
    privateDev.subSetKey = "zone_temp";
    String privateDevTopic = SimpleMqttPipe.makeUufiTopic("ns", privateDev);
    assertEquals("/ns/uufi/p/building_orchestrator/r/reg/d/dev/c/config/pointset/zone_temp",
        privateDevTopic);
    Map<String, String> parsedPrivateDev = parseEnvelopeTopic(privateDevTopic);
    assertEquals("building_orchestrator", parsedPrivateDev.get("principal"));
    assertEquals("reg", parsedPrivateDev.get(REGISTRY_ID_PROPERTY_KEY));
    assertEquals("dev", parsedPrivateDev.get(DEVICE_ID_KEY));
    assertEquals("zone_temp", parsedPrivateDev.get(SUBSET_KEY));

    assertThrows(Exception.class,
        () -> parseEnvelopeTopic("/uufi/p//c/config/udmi"));
    assertThrows(Exception.class,
        () -> parseEnvelopeTopic("/uufi/p/Bad-Slug/c/config/udmi"));
    assertThrows(Exception.class,
        () -> parseEnvelopeTopic("/uufi/p/app@example.com/c/config/udmi"));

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
}