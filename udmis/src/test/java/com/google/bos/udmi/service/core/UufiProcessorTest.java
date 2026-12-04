package com.google.bos.udmi.service.core;

import static com.google.bos.udmi.service.core.ProcessorBase.FUNCTIONS_VERSION_MAX;
import static com.google.bos.udmi.service.core.ProcessorBase.FUNCTIONS_VERSION_MIN;
import static com.google.udmi.util.JsonUtil.convertTo;
import static com.google.udmi.util.JsonUtil.stringify;
import static com.google.udmi.util.JsonUtil.toMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.bos.udmi.service.access.IotAccessBase.AbortLoopException;
import com.google.bos.udmi.service.messaging.impl.MessageBase.Bundle;
import com.google.bos.udmi.service.messaging.impl.MessageDispatcherImpl;
import com.google.bos.udmi.service.pod.ContainerBase;
import com.google.bos.udmi.service.pod.UdmiServicePod;
import java.util.AbstractMap.SimpleEntry;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Set;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import udmi.schema.Category;
import udmi.schema.CloudModel;
import udmi.schema.CloudModel.Auth_type;
import udmi.schema.Credential;
import udmi.schema.EndpointConfiguration;
import udmi.schema.EndpointConfiguration.Protocol;
import udmi.schema.Envelope;
import udmi.schema.Envelope.SubFolder;
import udmi.schema.Envelope.SubType;
import udmi.schema.Level;
import udmi.schema.PointsetEvents;
import udmi.schema.SetupUdmiState;
import udmi.schema.UdmiConfig;
import udmi.schema.UdmiState;
import udmi.schema.UufiControl;
import udmi.schema.UufiControlBlock.Result;

/**
 * Tests for the UUFI processor function.
 */
public class UufiProcessorTest extends ProcessorTestBase {

  private static final String TEST_PRINCIPAL = "test-client";
  private static final String TEST_PROJECT_ID = "vibrant";
  private static final String TEST_TIME = "2026-11-24T19:00:01Z";
  private static final String TEST_SHA256 =
      "abcdef1234567890abcdef1234567890abcdef1234567890abcdef1234567890";

  private static Bundle uufiBundle(Envelope envelope, Object message) {
    Bundle bundle = new Bundle(envelope, message);
    bundle.uufiChannel = true;
    return bundle;
  }

  private static Bundle uufiBundle(Envelope envelope, Object message, String uufiTopic) {
    Bundle bundle = new Bundle(envelope, message);
    bundle.uufiChannel = true;
    bundle.uufiTopic = uufiTopic;
    return bundle;
  }

  private static Map<String, Object> withMqttHeaders(Map<String, Object> map) {
    Map<String, Object> copy = new HashMap<>(map);
    copy.putIfAbsent("projectId", TEST_PROJECT_ID);
    copy.putIfAbsent("publishTime", TEST_TIME);
    copy.putIfAbsent("source", TEST_PRINCIPAL);
    copy.putIfAbsent("principal", TEST_PRINCIPAL);
    return copy;
  }

  private static Map<String, Object> queryControlPayload() {
    return Map.of(
        "version", TEST_VERSION,
        "timestamp", TEST_TIME,
        "control", Map.of("action", "query"));
  }

  private void activeTestInstance(Runnable action) {
    action.run();
    terminateAndWait();
  }

  /**
   * Initializes the test instance before each test.
   */
  @BeforeEach
  public void initializeInstance() {
    writeVersionDeployFile();
    UufiProcessor processor = initializeTestInstance(UufiProcessor.class);
    UdmiServicePod.putComponent(ContainerBase.getName(UufiProcessor.class), () -> processor);
  }

  /**
   * Test that the UUFI handshake works.
   */
  @Test
  public void handshakeTest() {
    UdmiState state = new UdmiState();
    state.setup = new SetupUdmiState();
    state.setup.user = TEST_USER;
    state.setup.transaction_id = "test-txn";

    Envelope envelope = new Envelope();
    envelope.subType = SubType.STATE;
    envelope.subFolder = SubFolder.UDMI;
    envelope.source = "test-client";
    envelope.transactionId = "test-txn";

    Map<String, Object> wrapper = withMqttHeaders(Map.of(
        "subType", "state",
        "subFolder", "udmi",
        "transactionId", "test-txn",
        "payload", toMap(state)));

    activeTestInstance(() -> getReverseDispatcher().publish(uufiBundle(envelope, wrapper)));

    assertEquals(1, captured.size(), "captured message count");
    @SuppressWarnings("unchecked")
    Map<String, Object> capturedMap = (Map<String, Object>) captured.get(0);
    assertEquals(TEST_PROJECT_ID, capturedMap.get("projectId"));
    UdmiConfig config = convertTo(UdmiConfig.class, capturedMap.get("payload"));

    assertEquals(FUNCTIONS_VERSION_MIN, config.setup.functions_min);
    assertEquals(FUNCTIONS_VERSION_MAX, config.setup.functions_max);
    assertEquals("test-txn", config.reply.transaction_id);
  }

  /**
   * Test that inbound UUFI-wrapped messages are correctly unwrapped and routed.
   */
  @Test
  public void inboundRoutingTest() {
    Envelope innerEnvelope = new Envelope();
    innerEnvelope.subType = SubType.EVENTS;
    innerEnvelope.subFolder = SubFolder.POINTSET;
    innerEnvelope.deviceId = "dev-1";
    innerEnvelope.deviceRegistryId = "reg-1";
    innerEnvelope.principal = TEST_PRINCIPAL;
    innerEnvelope.transactionId = "UUFI:ev-1";

    Map<String, Object> uufiWrapper = withMqttHeaders(toMap(innerEnvelope));
    uufiWrapper.put("payload", Map.of("points", Map.of("temp", 22)));

    Envelope transportEnvelope = new Envelope();
    transportEnvelope.source = "test-client";

    activeTestInstance(() -> getReverseDispatcher().publish(
        uufiBundle(transportEnvelope, uufiWrapper)));

    assertEquals(1, captured.size(), "captured message count");
    Map<String, Object> unwrapped = toMap(captured.get(0));
    assertNotNull(unwrapped.get("points"));
  }

  /**
   * Test that inbound UUFI-wrapped config messages with subFolder are merged via processConfig
   * and emit a single same-channel Success Ack preserving principal, transactionId, and
   * configVersion (without double-publishing directly to device MQTT config).
   */
  @Test
  @SuppressWarnings("unchecked")
  public void inboundConfigRoutingTest() {
    when(provider.modifyConfig(any(Envelope.class), any(Function.class))).thenAnswer(inv -> {
      Function<Entry<Long, String>, String> munger = inv.getArgument(1);
      return munger.apply(new SimpleEntry<>(0L, "{}"));
    });

    Envelope innerEnvelope = new Envelope();
    innerEnvelope.subType = SubType.CONFIG;
    innerEnvelope.subFolder = SubFolder.POINTSET;
    innerEnvelope.deviceId = "dev-1";
    innerEnvelope.deviceRegistryId = "reg-1";
    innerEnvelope.principal = TEST_PRINCIPAL;
    innerEnvelope.transactionId = "UUFI:cfg-1";

    Map<String, Object> uufiWrapper = withMqttHeaders(toMap(innerEnvelope));
    Map<String, Object> innerPayload = Map.of(
        "version", TEST_VERSION,
        "timestamp", "2026-07-28T00:00:00Z",
        "points", Map.of("temp", Map.of("set_value", 22)));
    uufiWrapper.put("payload", innerPayload);

    Envelope transportEnvelope = new Envelope();
    transportEnvelope.source = "test-client";

    activeTestInstance(() -> getReverseDispatcher().publish(
        uufiBundle(transportEnvelope, uufiWrapper)));

    ArgumentCaptor<Function<Entry<Long, String>, String>> configCaptor =
        ArgumentCaptor.forClass(Function.class);

    verify(provider, times(1)).modifyConfig(any(Envelope.class), configCaptor.capture());

    String updatedConfigJson = configCaptor.getValue().apply(new SimpleEntry<>(0L, "{}"));
    Map<String, Object> unwrapped = toMap(updatedConfigJson);
    assertEquals(TEST_VERSION, unwrapped.get("version"));
    assertNotNull(unwrapped.get("timestamp"));
    assertNotNull(unwrapped.get("pointset"), "pointset field present in top-level config");
    Map<String, Object> pointsetMap = (Map<String, Object>) unwrapped.get("pointset");
    assertNotNull(pointsetMap.get("points"));

    // On MQTT, only the single same-channel UUFI Success Ack is published (no duplicate bus send)
    assertEquals(1, captured.size(), "expected single UUFI Success Ack on MQTT");
    Envelope ackEnv = capturedEnvelopes.get(0);
    assertNull(ackEnv.gatewayId, "UUFI reply must not set synthetic gatewayId=uufi");
    assertEquals("udmis", ackEnv.source);
    assertEquals(TEST_PRINCIPAL, ackEnv.principal);
    assertEquals("UUFI:cfg-1", ackEnv.transactionId);
    assertEquals("1", ackEnv.configVersion);
    assertEquals(SubType.CONFIG, ackEnv.subType);
    assertEquals(SubFolder.POINTSET, ackEnv.subFolder);
    Map<String, Object> ackWrapper = toMap(captured.get(0));
    assertEquals("1", ackWrapper.get("configVersion"));
    Map<String, Object> ackPayload = (Map<String, Object>) ackWrapper.get("payload");
    assertEquals(TEST_VERSION, ackPayload.get("version"));
    assertNotNull(ackPayload.get("timestamp"));
    assertNotNull(ackPayload.get("points"));
  }

  /**
   * Test that Client -> System messages without principal are dropped without reply.
   */
  @Test
  public void inboundMissingPrincipalDroppedWithoutReplyTest() {
    Envelope writeEnv = new Envelope();
    writeEnv.subType = SubType.CONFIG;
    writeEnv.subFolder = SubFolder.POINTSET;
    writeEnv.deviceId = "dev-1";
    writeEnv.deviceRegistryId = "reg-1";
    writeEnv.transactionId = "UUFI:no-principal-1";

    Map<String, Object> writeWrapper = toMap(writeEnv);
    writeWrapper.put("payload", Map.of("points", Map.of("temp", Map.of("set_value", 22))));

    Map<String, Object> queryWrapper = toMap(writeEnv);
    queryWrapper.put("payload", queryControlPayload());

    Envelope transportEnvelope = new Envelope();
    transportEnvelope.source = "test-client";
    transportEnvelope.subType = SubType.CONFIG;
    transportEnvelope.subFolder = SubFolder.POINTSET;

    activeTestInstance(() -> {
      getReverseDispatcher().publish(uufiBundle(transportEnvelope, writeWrapper));
      getReverseDispatcher().publish(uufiBundle(transportEnvelope, queryWrapper));
    });

    assertEquals(0, captured.size(), "Messages without principal must be dropped without reply");
  }

  /**
   * Test that client-originated system control replies (status or result without action) are
   * dropped without reply to prevent loopback/error storms.
   */
  @Test
  public void inboundClientControlDroppedWithoutReplyTest() {
    Envelope innerEnvelope = new Envelope();
    innerEnvelope.subType = SubType.CONFIG;
    innerEnvelope.subFolder = SubFolder.POINTSET;
    innerEnvelope.deviceId = "dev-1";
    innerEnvelope.deviceRegistryId = "reg-1";
    innerEnvelope.principal = TEST_PRINCIPAL;
    innerEnvelope.transactionId = "UUFI:ctrl-loop-status";

    Map<String, Object> statusWrapper = withMqttHeaders(toMap(innerEnvelope));
    statusWrapper.put("payload", Map.of(
        "version", TEST_VERSION,
        "timestamp", "2026-11-24T19:00:01Z",
        "control", Map.of("status", Map.of(
            "message", "Client control attempt",
            "category", Category.SYSTEM_CONFIG_PARSE,
            "level", 500,
            "timestamp", "2026-11-24T19:00:01Z"
        ))));

    Map<String, Object> resultWrapper = withMqttHeaders(toMap(innerEnvelope));
    resultWrapper.put("transactionId", "UUFI:ctrl-loop-result");
    resultWrapper.put("payload", Map.of(
        "version", TEST_VERSION,
        "timestamp", "2026-11-24T19:00:01Z",
        "control", Map.of("result", "deleted")));

    Envelope transportEnvelope = new Envelope();
    transportEnvelope.source = "test-client";
    transportEnvelope.subType = SubType.CONFIG;
    transportEnvelope.subFolder = SubFolder.POINTSET;

    activeTestInstance(() -> {
      getReverseDispatcher().publish(uufiBundle(transportEnvelope, statusWrapper));
      getReverseDispatcher().publish(uufiBundle(transportEnvelope, resultWrapper));
    });

    assertEquals(0, captured.size(),
        "Client-originated system control messages must drop without reply");
  }

  /**
   * Test single-channel UufiControl action='query' requests for config, state, model, and absent
   * targets.
   */
  @Test
  @SuppressWarnings("unchecked")
  public void inboundSingleChannelQueriesTest() {
    String storedConfig = stringify(Map.of(
        "version", TEST_VERSION,
        "timestamp", "2026-11-24T19:00:00Z",
        "pointset", Map.of("points", Map.of("temp", Map.of("set_value", 21)))));
    when(provider.fetchConfig("reg-1", "dev-1")).thenReturn(new SimpleEntry<>(1L, storedConfig));

    String storedState = stringify(Map.of(
        "version", TEST_VERSION,
        "timestamp", "2026-11-24T19:00:02Z",
        "blobset", Map.of("blobs", Map.of("system", Map.of("phase", "applied")))));
    when(provider.fetchState("reg-1", "dev-1")).thenReturn(storedState);

    CloudModel storedDevice = new CloudModel();
    storedDevice.version = TEST_VERSION;
    storedDevice.metadata = Map.of("udmi_metadata",
        "{\"system\":{\"guid\":\"guid-123\",\"software\":{\"system\":\"2.0.0\"}}}");
    when(provider.fetchDevice("reg-1", "dev-1")).thenReturn(storedDevice);
    when(provider.fetchState("reg-1", "dev-missing")).thenReturn(null);

    Envelope transport = new Envelope();
    transport.source = "app-1";
    transport.deviceRegistryId = "reg-1";

    Map<String, Object> configQuery = withMqttHeaders(Map.of(
        "subType", "config",
        "subFolder", "pointset",
        "deviceRegistryId", "reg-1",
        "deviceId", "dev-1",
        "transactionId", "UUFI:q-cfg",
        "payload", queryControlPayload()));

    Map<String, Object> stateQuery = new HashMap<>(configQuery);
    stateQuery.put("subType", "state");
    stateQuery.put("subFolder", "blobset");
    stateQuery.put("transactionId", "UUFI:q-state");

    Map<String, Object> modelQuery = new HashMap<>(configQuery);
    modelQuery.put("subType", "model");
    modelQuery.put("subFolder", "system");
    modelQuery.put("transactionId", "UUFI:q-model");

    Map<String, Object> missingQuery = new HashMap<>(stateQuery);
    missingQuery.put("deviceId", "dev-missing");
    missingQuery.put("transactionId", "UUFI:q-missing");

    activeTestInstance(() -> {
      getReverseDispatcher().publish(uufiBundle(transport, configQuery));
      getReverseDispatcher().publish(uufiBundle(transport, stateQuery));
      getReverseDispatcher().publish(uufiBundle(transport, modelQuery));
      getReverseDispatcher().publish(uufiBundle(transport, missingQuery));
    });

    assertEquals(4, captured.size(), "expected 4 query replies");
    Map<String, Map<String, Object>> byTxn = new HashMap<>();
    for (Object item : captured) {
      Map<String, Object> m = toMap(item);
      byTxn.put((String) m.get("transactionId"), m);
    }

    Map<String, Object> cfgReply = byTxn.get("UUFI:q-cfg");
    assertEquals("udmis", cfgReply.get("source"));
    assertEquals(TEST_PRINCIPAL, cfgReply.get("principal"));
    assertEquals("config", cfgReply.get("subType"));
    assertEquals("pointset", cfgReply.get("subFolder"));
    assertEquals("1", cfgReply.get("configVersion"));
    assertNotNull(((Map<String, Object>) cfgReply.get("payload")).get("points"));

    Map<String, Object> stateReply = byTxn.get("UUFI:q-state");
    assertEquals("state", stateReply.get("subType"));
    assertEquals("blobset", stateReply.get("subFolder"));
    assertNotNull(((Map<String, Object>) stateReply.get("payload")).get("blobs"));

    Map<String, Object> modelReply = byTxn.get("UUFI:q-model");
    assertEquals("model", modelReply.get("subType"));
    assertEquals("system", modelReply.get("subFolder"));
    assertEquals("guid-123", modelReply.get("deviceGuid"));
    assertNotNull(((Map<String, Object>) modelReply.get("payload")).get("software"));

    Map<String, Object> missingReply = byTxn.get("UUFI:q-missing");
    UufiControl missingCtrl = convertTo(UufiControl.class, missingReply.get("payload"));
    assertNotNull(missingCtrl.control, "Absent query target should return UufiControl reply");
    assertEquals(Result.MISSING, missingCtrl.control.result,
        "Absent query target should return control.result='missing'");
    assertNull(missingCtrl.control.status);
  }

  /**
   * Test bare string payloads, unsupported control actions, and retired SubType.QUERY return
   * UufiControl with result='error' and status level 500.
   */
  @Test
  @SuppressWarnings("unchecked")
  public void inboundInvalidPayloadAndRetiredQueryReturnControlErrorTest() {
    Envelope transport = new Envelope();
    transport.source = "app-1";
    transport.deviceRegistryId = "reg-1";
    transport.deviceId = "dev-1";

    Map<String, Object> bareString = withMqttHeaders(Map.of(
        "subType", "config",
        "subFolder", "pointset",
        "deviceRegistryId", "reg-1",
        "deviceId", "dev-1",
        "transactionId", "UUFI:bare-string",
        "payload", "bogus_token"));

    Map<String, Object> badAction = new HashMap<>(bareString);
    badAction.put("transactionId", "UUFI:bad-action");
    badAction.put("payload", Map.of(
        "version", TEST_VERSION,
        "timestamp", "2026-11-24T19:00:01Z",
        "control", Map.of("action", "unsupported_action")));

    Map<String, Object> deleteWithoutKey = new HashMap<>(bareString);
    deleteWithoutKey.put("transactionId", "UUFI:delete-no-key");
    deleteWithoutKey.put("payload", Map.of(
        "version", TEST_VERSION,
        "timestamp", "2026-11-24T19:00:01Z",
        "control", Map.of("action", "delete")));

    Map<String, Object> nullPayload = new HashMap<>(bareString);
    nullPayload.put("transactionId", "UUFI:null-payload");
    nullPayload.put("payload", null);

    Map<String, Object> retiredQuery = new HashMap<>(bareString);
    retiredQuery.put("subType", "query");
    retiredQuery.put("subFolder", "system");
    retiredQuery.put("transactionId", "UUFI:retired-query");
    retiredQuery.put("payload", Map.of());

    activeTestInstance(() -> {
      getReverseDispatcher().publish(uufiBundle(transport, bareString));
      getReverseDispatcher().publish(uufiBundle(transport, badAction));
      getReverseDispatcher().publish(uufiBundle(transport, deleteWithoutKey));
      getReverseDispatcher().publish(uufiBundle(transport, nullPayload));
      getReverseDispatcher().publish(uufiBundle(transport, retiredQuery));
    });

    assertEquals(5, captured.size(), "expected 5 control error replies");
    for (Object item : captured) {
      Map<String, Object> wrapper = toMap(item);
      assertEquals("udmis", wrapper.get("source"));
      assertEquals(TEST_PRINCIPAL, wrapper.get("principal"));
      UufiControl control = convertTo(UufiControl.class, wrapper.get("payload"));
      assertNotNull(control.control);
      assertEquals(Result.ERROR, control.control.result);
      assertNotNull(control.control.status);
      assertEquals(Level.ERROR.value(), control.control.status.level);
    }
  }

  /**
   * Test that SubFolder.ERROR and SubType.ERRORS are excluded from UUFI inbound and outbound paths.
   */
  @Test
  public void errorChannelExcludedInboundAndOutboundTest() {
    Envelope outboundErrorFolder = new Envelope();
    outboundErrorFolder.subType = SubType.EVENTS;
    outboundErrorFolder.subFolder = SubFolder.ERROR;
    outboundErrorFolder.deviceRegistryId = "reg-1";
    outboundErrorFolder.deviceId = "dev-1";

    Envelope outboundErrorsType = new Envelope();
    outboundErrorsType.subType = SubType.ERRORS;
    outboundErrorsType.subFolder = SubFolder.SYSTEM;
    outboundErrorsType.deviceRegistryId = "reg-1";
    outboundErrorsType.deviceId = "dev-1";

    Envelope inboundErrorFolder = new Envelope();
    inboundErrorFolder.source = "client-1";
    inboundErrorFolder.subType = SubType.EVENTS;
    inboundErrorFolder.subFolder = SubFolder.ERROR;

    Map<String, Object> inboundWrapper = withMqttHeaders(Map.of(
        "subType", "events",
        "subFolder", "error",
        "deviceRegistryId", "reg-1",
        "deviceId", "dev-1",
        "transactionId", "UUFI:err-chan",
        "payload", Map.of("message", "bad")));

    activeTestInstance(() -> {
      getReverseDispatcher().publish(new Bundle(outboundErrorFolder, Map.of("error", "boom")));
      getReverseDispatcher().publish(new Bundle(outboundErrorsType, Map.of("error", "boom")));
      getReverseDispatcher().publish(uufiBundle(inboundErrorFolder, inboundWrapper));
    });

    assertEquals(0, captured.size(), "Error channels must be excluded from UUFI");
  }

  /**
   * Test that outbound system messages are correctly wrapped for UUFI clients,
   * preserving transactionId and clearing principal on unsolicited broadcast streams.
   */
  @Test
  public void outboundWrappingTest() {
    Envelope systemEnvelope = new Envelope();
    systemEnvelope.subType = SubType.EVENTS;
    systemEnvelope.subFolder = SubFolder.POINTSET;
    systemEnvelope.deviceId = "dev-1";
    systemEnvelope.deviceRegistryId = "reg-1";
    systemEnvelope.transactionId = "SYS:txn-99";
    systemEnvelope.principal = "should-be-cleared-for-broadcast";

    Map<String, Object> payload = Map.of("points", Map.of("temp", 25));

    activeTestInstance(() -> getReverseDispatcher().publish(new Bundle(systemEnvelope, payload)));

    assertEquals(1, captured.size(), "captured message count");
    Map<String, Object> wrapped = toMap(captured.get(0));
    Envelope outEnv = capturedEnvelopes.get(0);
    assertNotNull(wrapped.get("payload"), "wrapped payload should not be null");
    assertEquals(SubType.EVENTS.value(), wrapped.get("subType"));
    assertEquals("SYS:txn-99", outEnv.transactionId, "transactionId must be preserved");
    assertNull(outEnv.principal, "Unsolicited event stream must have null principal");
    assertNull(wrapped.get("principal"));
  }

  /**
   * Test that inbound UUFI-wrapped messages omitting required device registry/ID
   * are rejected and emit a UufiControl error reply when principal is present.
   */
  @Test
  public void inboundRoutingRedundancyTest() {
    Envelope innerEnvelope = new Envelope();
    innerEnvelope.subType = SubType.EVENTS;
    innerEnvelope.subFolder = SubFolder.POINTSET;
    innerEnvelope.principal = TEST_PRINCIPAL;
    innerEnvelope.transactionId = "UUFI:err-dev";
    innerEnvelope.deviceId = null;
    innerEnvelope.deviceRegistryId = null;

    Map<String, Object> uufiWrapper = withMqttHeaders(toMap(innerEnvelope));
    uufiWrapper.put("payload", Map.of(
        "points", Map.of(),
        "version", "1",
        "timestamp", "2026-07-17T12:00:00Z"
    ));

    Envelope transportEnvelope = new Envelope();
    transportEnvelope.source = "test-client";
    transportEnvelope.deviceId = "dev-1";
    transportEnvelope.deviceRegistryId = "reg-1";
    transportEnvelope.subType = SubType.EVENTS;
    transportEnvelope.subFolder = SubFolder.POINTSET;

    List<Envelope> forwardedEvents = new ArrayList<>();
    getReverseDispatcher().registerHandler(PointsetEvents.class, (message) -> {
      Envelope env = getReverseDispatcher().getContinuation(message).getEnvelope();
      forwardedEvents.add(env);
    });

    activeTestInstance(() -> getReverseDispatcher().publish(
        uufiBundle(transportEnvelope, uufiWrapper)));

    assertEquals(0, forwardedEvents.size(), "invalid message must not forward to internal bus");
    assertEquals(1, captured.size(), "expected UufiControl error reply");
    UufiControl ctrl = convertTo(UufiControl.class, toMap(captured.get(0)).get("payload"));
    assertEquals(Level.ERROR.value(), ctrl.control.status.level);
    assertEquals("UUFI:err-dev", capturedEnvelopes.get(0).transactionId);
    assertEquals(TEST_PRINCIPAL, capturedEnvelopes.get(0).principal);
  }

  /**
   * Test that inbound UUFI-wrapped messages with omitted subType and subFolder
   * are rejected and emit a UufiControl error reply on transport coordinates.
   */
  @Test
  public void inboundRoutingSubTypeRedundancyTest() {
    final Map<String, Object> uufiWrapper = withMqttHeaders(Map.of(
        "transactionId", "UUFI:err-sub",
        "payload", Map.of(
            "points", Map.of(),
            "version", "1",
            "timestamp", "2026-07-17T12:00:00Z"
        )));

    Envelope transportEnvelope = new Envelope();
    transportEnvelope.source = "test-client";
    transportEnvelope.deviceId = "dev-1";
    transportEnvelope.deviceRegistryId = "reg-1";
    transportEnvelope.subType = SubType.EVENTS;
    transportEnvelope.subFolder = SubFolder.POINTSET;

    List<Envelope> forwardedEvents = new ArrayList<>();
    getReverseDispatcher().registerHandler(PointsetEvents.class, (message) -> {
      Envelope env = getReverseDispatcher().getContinuation(message).getEnvelope();
      forwardedEvents.add(env);
    });

    activeTestInstance(() -> getReverseDispatcher().publish(
        uufiBundle(transportEnvelope, uufiWrapper)));

    assertEquals(0, forwardedEvents.size(), "invalid message must not forward to internal bus");
    assertEquals(1, captured.size(), "expected UufiControl error reply");
    UufiControl ctrl = convertTo(UufiControl.class, toMap(captured.get(0)).get("payload"));
    assertEquals(Level.ERROR.value(), ctrl.control.status.level);
  }

  /**
   * Test that inbound UUFI-wrapped messages with conflicting topic coordinates vs inner envelope
   * are rejected and emit a UufiControl error reply.
   */
  @Test
  public void inboundRoutingCoordinateMismatchTest() {
    Envelope innerEnvelope = new Envelope();
    innerEnvelope.subType = SubType.CONFIG;
    innerEnvelope.subFolder = SubFolder.SYSTEM;
    innerEnvelope.deviceId = "dev-1";
    innerEnvelope.deviceRegistryId = "reg-1";
    innerEnvelope.principal = TEST_PRINCIPAL;
    innerEnvelope.transactionId = "UUFI:err-mismatch";

    Map<String, Object> uufiWrapper = withMqttHeaders(toMap(innerEnvelope));
    uufiWrapper.put("payload", Map.of(
        "version", "1",
        "timestamp", "2026-07-17T12:00:00Z"
    ));

    Envelope transportEnvelope = new Envelope();
    transportEnvelope.source = "test-client";
    transportEnvelope.deviceId = "dev-1";
    transportEnvelope.deviceRegistryId = "reg-1";
    transportEnvelope.subType = SubType.EVENTS;
    transportEnvelope.subFolder = SubFolder.SYSTEM;

    List<Envelope> forwardedEvents = new ArrayList<>();
    getReverseDispatcher().registerHandler(PointsetEvents.class, (message) -> {
      Envelope env = getReverseDispatcher().getContinuation(message).getEnvelope();
      forwardedEvents.add(env);
    });

    activeTestInstance(() -> getReverseDispatcher().publish(
        uufiBundle(transportEnvelope, uufiWrapper)));

    assertEquals(0, forwardedEvents.size(), "mismatched message must not forward");
    assertEquals(1, captured.size(), "expected UufiControl error reply");
    UufiControl ctrl = convertTo(UufiControl.class, toMap(captured.get(0)).get("payload"));
    assertEquals(Level.ERROR.value(), ctrl.control.status.level);
  }

  /**
   * Test that outbound monolithic state messages (having null or UPDATE subfolder)
   * are correctly sharded into individual sub-blocks and published on compliant paths.
   */
  @Test
  public void outboundMonolithicStateShardingTest() {
    Envelope stateEnvelope = new Envelope();
    stateEnvelope.subType = SubType.STATE;
    stateEnvelope.subFolder = SubFolder.UPDATE;
    stateEnvelope.deviceId = "dev-1";
    stateEnvelope.deviceRegistryId = "reg-1";
    stateEnvelope.transactionId = "STATE:shard-1";

    com.google.bos.udmi.service.messaging.StateUpdate monolithicState =
        new com.google.bos.udmi.service.messaging.StateUpdate();
    monolithicState.version = "1";
    monolithicState.timestamp = new Date();
    monolithicState.system = new udmi.schema.SystemState();
    monolithicState.pointset = new udmi.schema.PointsetState();

    activeTestInstance(() -> getReverseDispatcher().publish(
        new Bundle(stateEnvelope, monolithicState)));

    assertEquals(2, captured.size(), "captured message count should match sharded count");

    Map<String, Object> wrappedMsg1 = toMap(captured.get(0));
    Map<String, Object> wrappedMsg2 = toMap(captured.get(1));

    Set<String> subFolders = new HashSet<>();
    subFolders.add((String) wrappedMsg1.get("subFolder"));
    subFolders.add((String) wrappedMsg2.get("subFolder"));

    Set<String> expectedSubFolders =
        Set.of(SubFolder.SYSTEM.value(), SubFolder.POINTSET.value());
    assertEquals(expectedSubFolders, subFolders, "sharded subfolders mismatch");
    assertEquals("STATE:shard-1", capturedEnvelopes.get(0).transactionId);
  }

  @Test
  public void outboundSystemModelPropagatesDeviceGuidTest() {
    final String expectedGuid = "11111111-2222-3333-4444-555555555555";
    Envelope systemEnvelope = new Envelope();
    systemEnvelope.subType = SubType.MODEL;
    systemEnvelope.subFolder = SubFolder.SYSTEM;
    systemEnvelope.deviceId = "dev-1";
    systemEnvelope.deviceRegistryId = "reg-1";

    udmi.schema.SystemModel systemModel = new udmi.schema.SystemModel();
    systemModel.guid = expectedGuid;

    Envelope cloudEnvelope = new Envelope();
    cloudEnvelope.subType = SubType.MODEL;
    cloudEnvelope.subFolder = SubFolder.CLOUD;
    cloudEnvelope.deviceId = "dev-2";
    cloudEnvelope.deviceRegistryId = "reg-1";

    udmi.schema.CloudModel cloudModel = new udmi.schema.CloudModel();
    cloudModel.metadata = Map.of(
        "udmi_metadata", "{\"system\":{\"guid\":\"" + expectedGuid + "\"}}");

    activeTestInstance(() -> {
      getReverseDispatcher().publish(new Bundle(systemEnvelope, systemModel));
      getReverseDispatcher().publish(new Bundle(cloudEnvelope, cloudModel));
    });

    assertEquals(2, captured.size(), "captured message count");
    assertEquals(expectedGuid, toMap(captured.get(0)).get("deviceGuid"));
    assertEquals(expectedGuid, capturedEnvelopes.get(0).deviceGuid);
    assertEquals(expectedGuid, toMap(captured.get(1)).get("deviceGuid"));
    assertEquals(expectedGuid, capturedEnvelopes.get(1).deviceGuid);
  }

  /**
   * Test PubSub wire mode with sidecar pipe across loopback, query, config ack, error, progress.
   */
  @Test
  @SuppressWarnings("unchecked")
  public void pubSubModeWithSidecarFullFlowTest() {
    // Shut down default MQTT-style instance and spin up a PubSub + sidecar UufiProcessor
    terminateAndWait();
    UdmiServicePod.resetForTest();
    super.resetAfter();

    final String sidecarQueue = "uufi_sidecar_out";
    final String psRecv = "ps_uufi_in";
    final String psSend = "ps_target_out";

    EndpointConfiguration config = new EndpointConfiguration();
    config.name = "uufi";
    config.protocol = Protocol.LOCAL;
    config.hostname = TEST_NAMESPACE;
    config.recv_id = psRecv;
    config.send_id = psSend;
    config.side_id = sidecarQueue;

    UufiProcessor psProcessor = new UufiProcessor(config);
    psProcessor.setPubSubProtocolForTest(true);
    UdmiServicePod.putComponent(ProcessorBase.IOT_ACCESS_COMPONENT, () -> provider);
    psProcessor.activate();

    // Reverse dispatcher to inject into psRecv and capture from psSend (internal bus)
    EndpointConfiguration mainPeerConfig = new EndpointConfiguration();
    mainPeerConfig.protocol = Protocol.LOCAL;
    mainPeerConfig.hostname = TEST_NAMESPACE;
    mainPeerConfig.recv_id = psSend;
    mainPeerConfig.send_id = psRecv;
    MessageDispatcherImpl mainPeer = new MessageDispatcherImpl(mainPeerConfig);
    List<Object> internalForwards = Collections.synchronizedList(new ArrayList<>());
    mainPeer.registerHandler(Object.class, internalForwards::add);
    mainPeer.activate();

    // Sidecar listener capturing UUFI PubSub replies published to side_id
    EndpointConfiguration sidePeerConfig = new EndpointConfiguration();
    sidePeerConfig.protocol = Protocol.LOCAL;
    sidePeerConfig.hostname = TEST_NAMESPACE;
    sidePeerConfig.recv_id = sidecarQueue;
    MessageDispatcherImpl sidePeer = new MessageDispatcherImpl(sidePeerConfig);
    List<Entry<Envelope, Object>> sideMessages = Collections.synchronizedList(new ArrayList<>());
    sidePeer.registerHandler(Object.class, msg -> {
      Envelope env = sidePeer.getContinuation(msg).getEnvelope();
      sideMessages.add(new SimpleEntry<>(env, msg));
    });
    sidePeer.activate();

    when(provider.modifyConfig(any(Envelope.class), any(Function.class))).thenAnswer(inv -> {
      Function<Entry<Long, String>, String> munger = inv.getArgument(1);
      return munger.apply(new SimpleEntry<>(0L, "{}"));
    });
    when(provider.fetchState(eq("reg-1"), eq("dev-absent"))).thenReturn(null);

    // 1. Loopback with source="pubsub+udmis" must be ignored
    Envelope loopback = new Envelope();
    loopback.subType = SubType.CONFIG;
    loopback.subFolder = SubFolder.POINTSET;
    loopback.deviceRegistryId = "reg-1";
    loopback.deviceId = "dev-1";
    loopback.source = "pubsub+udmis";
    loopback.principal = "app@";
    loopback.transactionId = "UUFI:loop-1";
    mainPeer.publish(new Bundle(loopback, Map.of("points", Map.of())));

    // 2. UufiControl query action on absent state -> unwrapped UufiControl(result=missing)
    Envelope queryEnv = new Envelope();
    queryEnv.subType = SubType.STATE;
    queryEnv.subFolder = SubFolder.BLOBSET;
    queryEnv.deviceRegistryId = "reg-1";
    queryEnv.deviceId = "dev-absent";
    queryEnv.source = "pubsub+app";
    queryEnv.principal = "app@";
    queryEnv.transactionId = "UUFI:ps-q1";
    mainPeer.publish(new Bundle(queryEnv, queryControlPayload()));

    // 3. Valid CONFIG write -> internal forward (UPDATE) + unwrapped Success Ack on sidecar
    Envelope cfgEnv = new Envelope();
    cfgEnv.subType = SubType.CONFIG;
    cfgEnv.subFolder = SubFolder.POINTSET;
    cfgEnv.deviceRegistryId = "reg-1";
    cfgEnv.deviceId = "dev-1";
    cfgEnv.source = "pubsub+app";
    cfgEnv.principal = "app@";
    cfgEnv.transactionId = "UUFI:ps-cfg1";
    mainPeer.publish(uufiBundle(cfgEnv, Map.of(
        "version", TEST_VERSION,
        "timestamp", TEST_TIME,
        "points", Map.of("temp", Map.of("set_value", 23)))));

    // 4. Unsupported control action write -> unwrapped UufiControl result=error on sidecar
    Envelope badCtrlEnv = new Envelope();
    badCtrlEnv.subType = SubType.CONFIG;
    badCtrlEnv.subFolder = SubFolder.POINTSET;
    badCtrlEnv.deviceRegistryId = "reg-1";
    badCtrlEnv.deviceId = "dev-1";
    badCtrlEnv.source = "pubsub+app";
    badCtrlEnv.principal = "app@";
    badCtrlEnv.transactionId = "UUFI:ps-bad-action";
    mainPeer.publish(new Bundle(badCtrlEnv, Map.of(
        "version", TEST_VERSION,
        "timestamp", "2026-11-24T19:00:01Z",
        "control", Map.of("action", "unknown_op"))));

    // 5. Interim progress control reply -> unwrapped UufiControl (no result, level 200) on sidecar
    psProcessor.sendControlProgress(cfgEnv, "app@", "UUFI:ps-prog",
        Category.SYSTEM_CONFIG_RECEIVE, "Applying step 1/2");

    // Flush queues
    ((MessageDispatcherImpl) psProcessor.getDispatcher()).terminate();
    ((MessageDispatcherImpl) psProcessor.getDispatcher()).awaitShutdown();
    mainPeer.terminate();
    mainPeer.awaitShutdown();
    sidePeer.terminate();
    sidePeer.awaitShutdown();
    psProcessor.shutdown();

    assertEquals(1, internalForwards.size(), "Only valid CONFIG write should forward internally");
    assertEquals(4, sideMessages.size(),
        "Expected 4 unwrapped PubSub replies on sidecar (query, config ack, error, progress)");

    Map<String, Object> replyByTxn = new HashMap<>();
    for (Entry<Envelope, Object> entry : sideMessages) {
      Envelope env = entry.getKey();
      replyByTxn.put(env.transactionId, entry.getValue());
      assertEquals("udmis", env.source);
      assertEquals("app@", env.principal);
      assertNull(env.gatewayId, "PubSub replies must not carry gatewayId=uufi");
    }

    UufiControl missingCtrl = convertTo(UufiControl.class, replyByTxn.get("UUFI:ps-q1"));
    assertNotNull(missingCtrl.control);
    assertEquals(Result.MISSING, missingCtrl.control.result);
    assertNull(missingCtrl.control.status);

    Map<String, Object> cfgAck = toMap(replyByTxn.get("UUFI:ps-cfg1"));
    assertNull(cfgAck.get("payload"), "PubSub Ack payload must be unwrapped (no wrapper key)");
    assertNotNull(cfgAck.get("points"));

    UufiControl errCtrl = convertTo(UufiControl.class, replyByTxn.get("UUFI:ps-bad-action"));
    assertEquals(Result.ERROR, errCtrl.control.result);
    assertEquals(Level.ERROR.value(), errCtrl.control.status.level);

    UufiControl progCtrl = convertTo(UufiControl.class, replyByTxn.get("UUFI:ps-prog"));
    assertNull(progCtrl.control.result, "Interim progress must omit control.result");
    assertEquals(Level.INFO.value(), progCtrl.control.status.level);
    assertEquals("Applying step 1/2", progCtrl.control.status.message);
  }

  /**
   * Test that PubSub uufi -> udmi_target -> uufi_events wiring avoids spurious config/null
   * echoes and duplicate model/system replies while still forwarding external events and
   * external model/system broadcasts from udmi_target.
   */
  @Test
  @SuppressWarnings("unchecked")
  public void pubSubOutboundTopologyAvoidsDuplicateAcksAndConfigNullTest() {
    terminateAndWait();
    UdmiServicePod.resetForTest();
    super.resetAfter();

    final String psUufiIn = "ps_topo_uufi_in";
    final String psTarget = "ps_topo_target";
    final String psUufiOut = "ps_topo_uufi_out";

    EndpointConfiguration uufiConfig = new EndpointConfiguration();
    uufiConfig.name = "uufi";
    uufiConfig.protocol = Protocol.LOCAL;
    uufiConfig.hostname = TEST_NAMESPACE;
    uufiConfig.recv_id = psUufiIn;
    uufiConfig.send_id = psTarget;
    uufiConfig.side_id = psUufiOut;
    UufiProcessor uufiProc = new UufiProcessor(uufiConfig);
    uufiProc.setPubSubProtocolForTest(true);

    EndpointConfiguration eventsConfig = new EndpointConfiguration();
    eventsConfig.name = "uufi_events";
    eventsConfig.protocol = Protocol.LOCAL;
    eventsConfig.hostname = TEST_NAMESPACE;
    eventsConfig.recv_id = psTarget;
    eventsConfig.send_id = psUufiOut;
    UufiProcessor eventsProc = new UufiProcessor(eventsConfig);
    eventsProc.setPubSubProtocolForTest(true);

    UdmiServicePod.putComponent(ProcessorBase.IOT_ACCESS_COMPONENT, () -> provider);
    uufiProc.activate();
    eventsProc.activate();

    EndpointConfiguration inPeerConfig = new EndpointConfiguration();
    inPeerConfig.protocol = Protocol.LOCAL;
    inPeerConfig.hostname = TEST_NAMESPACE;
    inPeerConfig.send_id = psUufiIn;
    final MessageDispatcherImpl inPeer = new MessageDispatcherImpl(inPeerConfig);

    EndpointConfiguration targetPeerConfig = new EndpointConfiguration();
    targetPeerConfig.protocol = Protocol.LOCAL;
    targetPeerConfig.hostname = TEST_NAMESPACE;
    targetPeerConfig.send_id = psTarget;
    final MessageDispatcherImpl targetPeer = new MessageDispatcherImpl(targetPeerConfig);

    EndpointConfiguration outPeerConfig = new EndpointConfiguration();
    outPeerConfig.protocol = Protocol.LOCAL;
    outPeerConfig.hostname = TEST_NAMESPACE;
    outPeerConfig.recv_id = psUufiOut;
    MessageDispatcherImpl outPeer = new MessageDispatcherImpl(outPeerConfig);
    List<Entry<Envelope, Object>> uufiReplies = Collections.synchronizedList(new ArrayList<>());
    outPeer.registerHandler(Object.class, msg -> {
      Envelope env = outPeer.getContinuation(msg).getEnvelope();
      uufiReplies.add(new SimpleEntry<>(env, msg));
    });
    outPeer.activate();

    when(provider.modifyConfig(any(Envelope.class), any(Function.class))).thenAnswer(inv -> {
      Function<Entry<Long, String>, String> munger = inv.getArgument(1);
      return munger.apply(new SimpleEntry<>(0L, "{}"));
    });

    // 1. Inbound config/pointset write -> single Success Ack (no config/null echo)
    Envelope cfgEnv = new Envelope();
    cfgEnv.subType = SubType.CONFIG;
    cfgEnv.subFolder = SubFolder.POINTSET;
    cfgEnv.deviceRegistryId = "reg-1";
    cfgEnv.deviceId = "dev-1";
    cfgEnv.source = "pubsub+app";
    cfgEnv.principal = "app@";
    cfgEnv.transactionId = "UUFI:topo-cfg";
    inPeer.publish(uufiBundle(cfgEnv, Map.of(
        "version", TEST_VERSION,
        "timestamp", TEST_TIME,
        "points", Map.of("temp", Map.of("set_value", 21)))));

    // 2. Inbound model/system write -> single level-500 Control Ack (not forwarded to target)
    Envelope modelWriteEnv = new Envelope();
    modelWriteEnv.subType = SubType.MODEL;
    modelWriteEnv.subFolder = SubFolder.SYSTEM;
    modelWriteEnv.deviceRegistryId = "reg-1";
    modelWriteEnv.deviceId = "dev-1";
    modelWriteEnv.source = "pubsub+app";
    modelWriteEnv.principal = "app@";
    modelWriteEnv.transactionId = "UUFI:topo-model-write";
    inPeer.publish(
        new Bundle(modelWriteEnv, Map.of("software", Map.of("system", "2.0.0"))));

    // 3. Externally-originated model/system broadcast on udmi_target -> forwarded once
    Envelope extModelEnv = new Envelope();
    extModelEnv.subType = SubType.MODEL;
    extModelEnv.subFolder = SubFolder.SYSTEM;
    extModelEnv.deviceRegistryId = "reg-1";
    extModelEnv.deviceId = "dev-1";
    extModelEnv.source = "implicit";
    extModelEnv.transactionId = "RP:topo-ext-model";
    targetPeer.publish(
        new Bundle(extModelEnv, Map.of("software", Map.of("system", "2.1.0"))));

    // 4. External events/pointset broadcast on udmi_target -> forwarded once
    Envelope extEventEnv = new Envelope();
    extEventEnv.subType = SubType.EVENTS;
    extEventEnv.subFolder = SubFolder.POINTSET;
    extEventEnv.deviceRegistryId = "reg-1";
    extEventEnv.deviceId = "dev-1";
    extEventEnv.source = "device";
    extEventEnv.transactionId = "DEV:topo-ev";
    targetPeer.publish(
        new Bundle(extEventEnv, Map.of("points", Map.of("temp", Map.of("present_value", 21.5)))));

    ((MessageDispatcherImpl) uufiProc.getDispatcher()).terminate();
    ((MessageDispatcherImpl) uufiProc.getDispatcher()).awaitShutdown();
    ((MessageDispatcherImpl) eventsProc.getDispatcher()).terminate();
    ((MessageDispatcherImpl) eventsProc.getDispatcher()).awaitShutdown();
    outPeer.terminate();
    outPeer.awaitShutdown();
    uufiProc.shutdown();
    eventsProc.shutdown();

    assertEquals(4, uufiReplies.size(),
        "Expected config ack + model write error + external model + external event without echoes");
    Map<String, Entry<Envelope, Object>> byTxn = new HashMap<>();
    for (Entry<Envelope, Object> entry : uufiReplies) {
      assertNotNull(entry.getKey().subFolder,
          "UUFI outbound reply must never emit a null subFolder");
      byTxn.put(entry.getKey().transactionId, entry);
    }
    assertEquals(4, byTxn.size(), "Expected distinct transactions without duplicate echoes");

    UufiControl modelErr =
        convertTo(UufiControl.class, byTxn.get("UUFI:topo-model-write").getValue());
    assertNotNull(modelErr.control, "Inbound model write should return UufiControl error");
    assertEquals(Level.ERROR.value(), modelErr.control.status.level);
    assertNull(byTxn.get("RP:topo-ext-model").getKey().principal,
        "External model/system broadcast should have null principal");
    assertNull(byTxn.get("DEV:topo-ev").getKey().principal,
        "External events/pointset broadcast should have null principal");
  }

  /**
   * Test that inbound model/* writes over UUFI are rejected with a level-500 Control Ack
   * and are not forwarded to the internal bus.
   */
  @Test
  public void inboundModelWriteRejectedWithControlErrorTest() {
    Envelope transport = new Envelope();
    transport.source = "app-1";
    transport.deviceRegistryId = "reg-1";
    transport.deviceId = "dev-1";
    transport.subType = SubType.MODEL;
    transport.subFolder = SubFolder.SYSTEM;

    Map<String, Object> wrapper = withMqttHeaders(Map.of(
        "subType", "model",
        "subFolder", "system",
        "deviceRegistryId", "reg-1",
        "deviceId", "dev-1",
        "transactionId", "UUFI:model-write",
        "payload", Map.of("software", Map.of("system", "2.0.0"))));

    activeTestInstance(() -> getReverseDispatcher().publish(uufiBundle(transport, wrapper)));

    assertEquals(1, captured.size(),
        "Inbound model write must emit only a Control Ack without forwarding to internal bus");
    Envelope ackEnv = capturedEnvelopes.get(0);
    assertNull(ackEnv.gatewayId);
    assertEquals(TEST_PRINCIPAL, ackEnv.principal);
    assertEquals("UUFI:model-write", ackEnv.transactionId);
    UufiControl ctrl = convertTo(UufiControl.class, toMap(captured.get(0)).get("payload"));
    assertNotNull(ctrl.control, "Inbound model write must return UufiControl error");
    assertEquals(Level.ERROR.value(), ctrl.control.status.level);
  }

  /**
   * Test that model/cloud queries over UUFI succeed while scrubbing sensitive fields
   * (password and credentials, including nested device_ids) and preserving non-secret metadata.
   */
  @Test
  @SuppressWarnings("unchecked")
  public void inboundModelCloudQueryScrubsSensitiveCredentialsTest() {
    Credential cred = new Credential();
    cred.key_data = "PRIVATE-OR-AUTH-KEY";

    CloudModel childModel = new CloudModel();
    childModel.num_id = "111222";
    childModel.password = "nested-secret-pass";
    childModel.credentials = List.of(cred);

    CloudModel secretModel = new CloudModel();
    secretModel.version = TEST_VERSION;
    secretModel.auth_type = Auth_type.ES_256;
    secretModel.num_id = "987654321";
    secretModel.blocked = false;
    secretModel.password = "secret-broker-pass";
    secretModel.credentials = List.of(cred);
    secretModel.device_ids = Map.of("child-1", childModel);
    when(provider.fetchDevice("reg-1", "dev-1")).thenReturn(secretModel);

    Envelope transport = new Envelope();
    transport.source = "app-1";
    transport.deviceRegistryId = "reg-1";
    transport.deviceId = "dev-1";
    transport.subType = SubType.MODEL;
    transport.subFolder = SubFolder.CLOUD;

    Map<String, Object> queryWrapper = withMqttHeaders(Map.of(
        "subType", "model",
        "subFolder", "cloud",
        "deviceRegistryId", "reg-1",
        "deviceId", "dev-1",
        "transactionId", "UUFI:q-cloud",
        "payload", queryControlPayload()));

    activeTestInstance(() -> getReverseDispatcher().publish(uufiBundle(transport, queryWrapper)));

    assertEquals(1, captured.size(), "expected a single scrubbed model/cloud Success Ack");
    String rawReply = stringify(captured.get(0));
    assertFalse(rawReply.contains("secret-broker-pass"),
        "UUFI model/cloud query must scrub device password");
    assertFalse(rawReply.contains("nested-secret-pass"),
        "UUFI model/cloud query must scrub nested device_ids password");
    assertFalse(rawReply.contains("PRIVATE-OR-AUTH-KEY"),
        "UUFI model/cloud query must scrub device credentials");

    Map<String, Object> payload = toMap(toMap(captured.get(0)).get("payload"));
    assertNull(payload.get("control"), "model/cloud query should succeed without error control");
    assertNull(payload.get("password"), "password must be removed");
    assertNull(payload.get("credentials"), "credentials must be removed");
    assertEquals("987654321", payload.get("num_id"), "non-secret num_id must be preserved");
    assertEquals("ES256", payload.get("auth_type"), "non-secret auth_type must be preserved");
    assertNotNull(payload.get("timestamp"), "model/cloud reply should include timestamp");
    assertNotNull(payload.get("version"), "model/cloud reply should include version");

    Map<String, Object> deviceIds = (Map<String, Object>) payload.get("device_ids");
    Map<String, Object> childMap = toMap(deviceIds.get("child-1"));
    assertEquals("111222", childMap.get("num_id"), "nested non-secret fields must be preserved");
    assertNull(childMap.get("password"), "nested password must be removed");
    assertNull(childMap.get("credentials"), "nested credentials must be removed");
  }

  /**
   * Test that registry-less MQTT topic (/uufi/c/...) cannot mutate a scoped device via
   * inner envelope deviceRegistryId/deviceId (prevents MQTT topic-ACL bypass).
   */
  @Test
  @SuppressWarnings("unchecked")
  public void inboundUnscopedTopicWithScopedInnerEnvelopeRejectedTest() {
    when(provider.modifyConfig(any(Envelope.class), any(Function.class))).thenAnswer(inv -> {
      Function<Entry<Long, String>, String> munger = inv.getArgument(1);
      return munger.apply(new SimpleEntry<>(0L, "{}"));
    });

    Envelope transport = new Envelope();
    transport.source = "app-1";
    transport.subType = SubType.CONFIG;
    transport.subFolder = SubFolder.POINTSET;
    // Simulates /uufi/c/config/pointset where topic has no registry/device segments.
    transport.deviceRegistryId = null;
    transport.deviceId = null;

    Map<String, Object> wrapper = withMqttHeaders(Map.of(
        "subType", "config",
        "subFolder", "pointset",
        "deviceRegistryId", "reg-restricted",
        "deviceId", "dev-1",
        "transactionId", "UUFI:acl-bypass",
        "payload", Map.of(
            "version", TEST_VERSION,
            "timestamp", TEST_TIME,
            "points", Map.of("temp", Map.of("set_value", 99)))));

    activeTestInstance(() -> getReverseDispatcher().publish(uufiBundle(transport, wrapper)));

    verify(provider, never()).modifyConfig(any(Envelope.class), any(Function.class));
    assertEquals(1, captured.size(), "expected UufiControl error reply for coordinate mismatch");
    UufiControl ctrl = convertTo(UufiControl.class, toMap(captured.get(0)).get("payload"));
    assertNotNull(ctrl.control);
    assertEquals(Level.ERROR.value(), ctrl.control.status.level);
  }

  /**
   * Test that non-object config write payloads fail fast with a level 500 Control Ack
   * instead of calling modifyConfig and silently hanging when processConfigChange returns null.
   */
  @Test
  @SuppressWarnings("unchecked")
  public void inboundConfigWriteNonMapPayloadReturnsControlErrorTest() {
    when(provider.modifyConfig(any(Envelope.class), any(Function.class))).thenReturn(null);

    Envelope transport = new Envelope();
    transport.source = "app-1";
    transport.deviceRegistryId = "reg-1";
    transport.deviceId = "dev-1";
    transport.subType = SubType.CONFIG;
    transport.subFolder = SubFolder.POINTSET;

    Map<String, Object> wrapper = withMqttHeaders(Map.of(
        "subType", "config",
        "subFolder", "pointset",
        "deviceRegistryId", "reg-1",
        "deviceId", "dev-1",
        "transactionId", "UUFI:bad-cfg-type",
        "payload", 123));

    activeTestInstance(() -> getReverseDispatcher().publish(uufiBundle(transport, wrapper)));

    verify(provider, never()).modifyConfig(any(Envelope.class), any(Function.class));
    assertEquals(1, captured.size(), "expected level 500 Control Ack instead of silent drop");
    UufiControl ctrl = convertTo(UufiControl.class, toMap(captured.get(0)).get("payload"));
    assertNotNull(ctrl.control);
    assertEquals(Level.ERROR.value(), ctrl.control.status.level);
  }

  /**
   * Test that PubSub config writes omitting deviceRegistryId/deviceId fail fast with Control Ack.
   */
  @Test
  @SuppressWarnings("unchecked")
  public void inboundPubSubConfigWriteMissingDeviceCoordsReturnsControlErrorTest() {
    terminateAndWait();
    UdmiServicePod.resetForTest();
    super.resetAfter();

    final String psRecv = "ps_missing_dev_in";
    final String psSend = "ps_missing_dev_target";
    final String sideQueue = "ps_missing_dev_out";

    EndpointConfiguration config = new EndpointConfiguration();
    config.name = "uufi";
    config.protocol = Protocol.LOCAL;
    config.hostname = TEST_NAMESPACE;
    config.recv_id = psRecv;
    config.send_id = psSend;
    config.side_id = sideQueue;

    UufiProcessor psProcessor = new UufiProcessor(config);
    psProcessor.setPubSubProtocolForTest(true);
    UdmiServicePod.putComponent(ProcessorBase.IOT_ACCESS_COMPONENT, () -> provider);
    psProcessor.activate();

    EndpointConfiguration inPeerConfig = new EndpointConfiguration();
    inPeerConfig.protocol = Protocol.LOCAL;
    inPeerConfig.hostname = TEST_NAMESPACE;
    inPeerConfig.send_id = psRecv;
    final MessageDispatcherImpl inPeer = new MessageDispatcherImpl(inPeerConfig);

    EndpointConfiguration sidePeerConfig = new EndpointConfiguration();
    sidePeerConfig.protocol = Protocol.LOCAL;
    sidePeerConfig.hostname = TEST_NAMESPACE;
    sidePeerConfig.recv_id = sideQueue;
    MessageDispatcherImpl sidePeer = new MessageDispatcherImpl(sidePeerConfig);
    List<Object> sideMessages = Collections.synchronizedList(new ArrayList<>());
    sidePeer.registerHandler(Object.class, sideMessages::add);
    sidePeer.activate();

    Envelope cfgEnv = new Envelope();
    cfgEnv.subType = SubType.CONFIG;
    cfgEnv.subFolder = SubFolder.POINTSET;
    cfgEnv.source = "pubsub+app";
    cfgEnv.principal = "app@";
    cfgEnv.transactionId = "UUFI:ps-missing-dev";
    inPeer.publish(new Bundle(cfgEnv, Map.of("points", Map.of())));

    Envelope delMissingDev = new Envelope();
    delMissingDev.subType = SubType.CONFIG;
    delMissingDev.subFolder = SubFolder.POINTSET;
    delMissingDev.deviceRegistryId = "reg-1";
    delMissingDev.subSetKey = "zone_temp";
    delMissingDev.source = "pubsub+app";
    delMissingDev.principal = "app@";
    delMissingDev.transactionId = "UUFI:ps-del-missing-dev";
    inPeer.publish(new Bundle(delMissingDev, Map.of(
        "version", TEST_VERSION,
        "timestamp", "2026-11-24T19:00:01Z",
        "control", Map.of("action", "delete"))));

    ((MessageDispatcherImpl) psProcessor.getDispatcher()).terminate();
    ((MessageDispatcherImpl) psProcessor.getDispatcher()).awaitShutdown();
    sidePeer.terminate();
    sidePeer.awaitShutdown();
    psProcessor.shutdown();

    verify(provider, never()).modifyConfig(any(Envelope.class), any(Function.class));
    assertEquals(2, sideMessages.size(), "expected two error Control Acks on sidecar");
    for (Object sideMsg : sideMessages) {
      UufiControl ctrl = convertTo(UufiControl.class, sideMsg);
      assertNotNull(ctrl.control);
      assertEquals(Result.ERROR, ctrl.control.result);
      assertEquals(Level.ERROR.value(), ctrl.control.status.level);
      assertTrue(ctrl.control.status.message.contains("Missing required deviceRegistryId/deviceId"),
          "Expected consistent missing-coords error, got: " + ctrl.control.status.message);
    }
  }

  /**
   * Test that an MQTT bare string payload that happens to be valid base64 JSON (e.g. "e30=")
   * is not speculatively base64-decoded and applied as a config object.
   */
  @Test
  @SuppressWarnings("unchecked")
  public void inboundBase64LikeStringPayloadNotDecodedAsConfigObjectTest() {
    when(provider.modifyConfig(any(Envelope.class), any(Function.class))).thenAnswer(inv -> {
      Function<Entry<Long, String>, String> munger = inv.getArgument(1);
      return munger.apply(new SimpleEntry<>(0L, "{}"));
    });

    Envelope transport = new Envelope();
    transport.source = "app-1";
    transport.deviceRegistryId = "reg-1";
    transport.deviceId = "dev-1";
    transport.subType = SubType.CONFIG;
    transport.subFolder = SubFolder.POINTSET;

    Map<String, Object> wrapper = withMqttHeaders(Map.of(
        "subType", "config",
        "subFolder", "pointset",
        "deviceRegistryId", "reg-1",
        "deviceId", "dev-1",
        "transactionId", "UUFI:b64-sentinel",
        "payload", "e30="));

    activeTestInstance(() -> getReverseDispatcher().publish(uufiBundle(transport, wrapper)));

    verify(provider, never()).modifyConfig(any(Envelope.class), any(Function.class));
    assertEquals(1, captured.size(), "expected error Control Ack for bare string payload");
    UufiControl ctrl = convertTo(UufiControl.class, toMap(captured.get(0)).get("payload"));
    assertNotNull(ctrl.control, "base64-like string payload must not be applied as JSON object");
    assertEquals(Result.ERROR, ctrl.control.result);
    assertEquals(Level.ERROR.value(), ctrl.control.status.level);
  }

  /**
   * Test that malformed UUFI JSON producing a BundleException does not reflect to UDMI-REFLECT,
   * and returns a terminal error Control Ack when MQTT routing properties
   * (principal/subType/subFolder) are present.
   */
  @Test
  public void inboundMalformedBundleExceptionReturnsControlAckWithoutReflectingTest() {
    Bundle malformedBundle = new Bundle();
    malformedBundle.uufiChannel = true;
    malformedBundle.uufiTopic = "/uufi/r/reg-1/d/dev-1/c/config/pointset";
    malformedBundle.message = "While parsing json object";
    malformedBundle.payload = "{not-json";
    malformedBundle.attributesMap = new HashMap<>(Map.of(
        "deviceRegistryId", "reg-1",
        "deviceId", "dev-1",
        "subType", "config",
        "subFolder", "pointset",
        "principal", TEST_PRINCIPAL,
        "transactionId", "UUFI:malformed-json"));

    activeTestInstance(() -> getReverseDispatcher().publish(malformedBundle));

    verify(provider, never()).sendCommand(any(Envelope.class), any(SubFolder.class), any());
    assertEquals(1, captured.size(),
        "Malformed UUFI bundle with principal/subType/subFolder should emit Control Ack");
    Envelope ackEnv = capturedEnvelopes.get(0);
    assertEquals(TEST_PRINCIPAL, ackEnv.principal);
    assertEquals("UUFI:malformed-json", ackEnv.transactionId);
    UufiControl ctrl = convertTo(UufiControl.class, toMap(captured.get(0)).get("payload"));
    assertNotNull(ctrl.control, "Expected UufiControl error reply");
    assertEquals(Result.ERROR, ctrl.control.result);
    assertEquals(Level.ERROR.value(), ctrl.control.status.level);
  }

  /**
   * Test that PubSub malformed bundles with only principal (minimal routing property) and
   * null-payload Layer 1 handshakes with principal emit level-500 Control Acks on sidecar
   * without reflecting to UDMI-REFLECT.
   */
  @Test
  public void inboundPubSubMalformedBundleMinimalPrincipalAndNullHandshakeTest() {
    terminateAndWait();
    UdmiServicePod.resetForTest();
    super.resetAfter();

    final String psRecv = "ps_err_in";
    final String psSend = "ps_err_target";
    final String sideQueue = "ps_err_out";

    EndpointConfiguration config = new EndpointConfiguration();
    config.name = "uufi";
    config.protocol = Protocol.LOCAL;
    config.hostname = TEST_NAMESPACE;
    config.recv_id = psRecv;
    config.send_id = psSend;
    config.side_id = sideQueue;

    UufiProcessor psProcessor = new UufiProcessor(config);
    psProcessor.setPubSubProtocolForTest(true);
    UdmiServicePod.putComponent(ProcessorBase.IOT_ACCESS_COMPONENT, () -> provider);
    psProcessor.activate();

    EndpointConfiguration inPeerConfig = new EndpointConfiguration();
    inPeerConfig.protocol = Protocol.LOCAL;
    inPeerConfig.hostname = TEST_NAMESPACE;
    inPeerConfig.send_id = psRecv;
    final MessageDispatcherImpl inPeer = new MessageDispatcherImpl(inPeerConfig);

    EndpointConfiguration sidePeerConfig = new EndpointConfiguration();
    sidePeerConfig.protocol = Protocol.LOCAL;
    sidePeerConfig.hostname = TEST_NAMESPACE;
    sidePeerConfig.recv_id = sideQueue;
    MessageDispatcherImpl sidePeer = new MessageDispatcherImpl(sidePeerConfig);
    List<Entry<Envelope, Object>> sideMessages =
        Collections.synchronizedList(new ArrayList<>());
    sidePeer.registerHandler(Object.class, msg -> {
      Envelope env = sidePeer.getContinuation(msg).getEnvelope();
      sideMessages.add(new SimpleEntry<>(env, msg));
    });
    sidePeer.activate();

    // 1. PubSub malformed BundleException missing subType/subFolder must be dropped (unroutable)
    Bundle malformedBundle = new Bundle();
    malformedBundle.uufiChannel = true;
    malformedBundle.message = "While parsing json object";
    malformedBundle.payload = "{not-json";
    malformedBundle.attributesMap = new HashMap<>(Map.of(
        "principal", "app@",
        "transactionId", "UUFI:ps-bad-json"));
    inPeer.publish(malformedBundle);

    // 2. PubSub non-object ("null") Layer 1 handshake BundleException with subType/subFolder
    Bundle nullHandshakeBundle = new Bundle();
    nullHandshakeBundle.uufiChannel = true;
    nullHandshakeBundle.message = "UUFI payload must be a JSON object";
    nullHandshakeBundle.payload = "null";
    nullHandshakeBundle.attributesMap = new HashMap<>(Map.of(
        "subType", "state",
        "subFolder", "udmi",
        "principal", "app@",
        "transactionId", "UUFI:ps-null-hs"));
    inPeer.publish(nullHandshakeBundle);

    ((MessageDispatcherImpl) psProcessor.getDispatcher()).terminate();
    ((MessageDispatcherImpl) psProcessor.getDispatcher()).awaitShutdown();
    sidePeer.terminate();
    sidePeer.awaitShutdown();
    psProcessor.shutdown();

    verify(provider, never()).sendCommand(any(Envelope.class), any(SubFolder.class), any());
    assertEquals(1, sideMessages.size(),
        "Expected Control Ack only for routable null handshake (unroutable bundle dropped)");
    assertEquals("UUFI:ps-null-hs", sideMessages.get(0).getKey().transactionId);
    assertEquals("app@", sideMessages.get(0).getKey().principal);
    UufiControl nullHsCtrl =
        convertTo(UufiControl.class, sideMessages.get(0).getValue());
    assertNotNull(nullHsCtrl.control);
    assertEquals(Result.ERROR, nullHsCtrl.control.result);
    assertEquals(Level.ERROR.value(), nullHsCtrl.control.status.level);
  }

  /**
   * Test that PubSub UUFI Success Acks, Control Progress/Error replies, and BundleException
   * error replies preserve providerId, subSetKey, and deviceGuid from the originating request.
   */
  @Test
  @SuppressWarnings("unchecked")
  public void replyEnvelopePreservesProviderIdAndSubSetKeyOnPubSubTest() {
    terminateAndWait();
    UdmiServicePod.resetForTest();
    super.resetAfter();

    final String psRecv = "ps_meta_in";
    final String psSend = "ps_meta_target";
    final String sideQueue = "ps_meta_out";

    EndpointConfiguration config = new EndpointConfiguration();
    config.name = "uufi";
    config.protocol = Protocol.LOCAL;
    config.hostname = TEST_NAMESPACE;
    config.recv_id = psRecv;
    config.send_id = psSend;
    config.side_id = sideQueue;

    UufiProcessor psProcessor = new UufiProcessor(config);
    psProcessor.setPubSubProtocolForTest(true);
    UdmiServicePod.putComponent(ProcessorBase.IOT_ACCESS_COMPONENT, () -> provider);
    psProcessor.activate();

    EndpointConfiguration inPeerConfig = new EndpointConfiguration();
    inPeerConfig.protocol = Protocol.LOCAL;
    inPeerConfig.hostname = TEST_NAMESPACE;
    inPeerConfig.send_id = psRecv;
    final MessageDispatcherImpl inPeer = new MessageDispatcherImpl(inPeerConfig);

    EndpointConfiguration sidePeerConfig = new EndpointConfiguration();
    sidePeerConfig.protocol = Protocol.LOCAL;
    sidePeerConfig.hostname = TEST_NAMESPACE;
    sidePeerConfig.recv_id = sideQueue;
    MessageDispatcherImpl sidePeer = new MessageDispatcherImpl(sidePeerConfig);
    List<Entry<Envelope, Object>> sideMessages =
        Collections.synchronizedList(new ArrayList<>());
    sidePeer.registerHandler(Object.class, msg -> {
      Envelope env = sidePeer.getContinuation(msg).getEnvelope();
      sideMessages.add(new SimpleEntry<>(env, msg));
    });
    sidePeer.activate();

    when(provider.modifyConfig(any(Envelope.class), any(Function.class))).thenAnswer(inv -> {
      Function<Entry<Long, String>, String> munger = inv.getArgument(1);
      return munger.apply(new SimpleEntry<>(0L, "{}"));
    });

    // 1. Device-scoped CONFIG write carrying subSetKey -> Success Ack preserves subSetKey
    Envelope cfgEnv = new Envelope();
    cfgEnv.subType = SubType.CONFIG;
    cfgEnv.subFolder = SubFolder.POINTSET;
    cfgEnv.deviceRegistryId = "reg-1";
    cfgEnv.deviceId = "dev-1";
    cfgEnv.subSetKey = "zone_temp";
    cfgEnv.source = "pubsub+app";
    cfgEnv.principal = "app@";
    cfgEnv.transactionId = "UUFI:ps-subset-ack";
    inPeer.publish(new Bundle(cfgEnv, Map.of("set_value", 22.5)));

    // 2. Provider-scoped request (deviceId == null, providerId + subSetKey) -> Control Error reply
    Envelope providerReq = new Envelope();
    providerReq.subType = SubType.CONFIG;
    providerReq.subFolder = SubFolder.DISCOVERY;
    providerReq.deviceRegistryId = "reg-1";
    providerReq.providerId = "zanzara";
    providerReq.subSetKey = "model";
    providerReq.source = "pubsub+app";
    providerReq.principal = "app@";
    providerReq.transactionId = "UUFI:ps-provider-err";
    inPeer.publish(new Bundle(providerReq, Map.of("families", Map.of("iot", Map.of()))));

    // 3. Interim Control Progress reply for provider-scoped request
    psProcessor.sendControlProgress(providerReq, "app@", "UUFI:ps-provider-prog",
        Category.SYSTEM_CONFIG_RECEIVE, "Processing provider request");

    // 4. Malformed BundleException carrying providerId, subSetKey, and deviceGuid
    Bundle malformedBundle = new Bundle();
    malformedBundle.message = "While parsing json object";
    malformedBundle.payload = "{not-json";
    malformedBundle.attributesMap = new HashMap<>(Map.of(
        "subType", "config",
        "subFolder", "discovery",
        "deviceRegistryId", "reg-1",
        "providerId", "zanzara",
        "subSetKey", "model",
        "deviceGuid", "11111111-2222-3333-4444-555555555555",
        "principal", "app@",
        "transactionId", "UUFI:ps-bundle-meta"));
    inPeer.publish(malformedBundle);

    ((MessageDispatcherImpl) psProcessor.getDispatcher()).terminate();
    ((MessageDispatcherImpl) psProcessor.getDispatcher()).awaitShutdown();
    sidePeer.terminate();
    sidePeer.awaitShutdown();
    psProcessor.shutdown();

    assertEquals(4, sideMessages.size(), "Expected 4 PubSub replies on sidecar");
    Map<String, Envelope> envByTxn = new HashMap<>();
    for (Entry<Envelope, Object> entry : sideMessages) {
      envByTxn.put(entry.getKey().transactionId, entry.getKey());
    }

    Envelope subsetAck = envByTxn.get("UUFI:ps-subset-ack");
    assertEquals("dev-1", subsetAck.deviceId);
    assertNull(subsetAck.providerId);
    assertEquals("zone_temp", subsetAck.subSetKey,
        "Success Ack must preserve subSetKey");

    Envelope providerErr = envByTxn.get("UUFI:ps-provider-err");
    assertNull(providerErr.deviceId);
    assertEquals("zanzara", providerErr.providerId,
        "Control Error reply must preserve providerId");
    assertEquals("model", providerErr.subSetKey,
        "Control Error reply must preserve subSetKey");

    Envelope providerProg = envByTxn.get("UUFI:ps-provider-prog");
    assertNull(providerProg.deviceId);
    assertEquals("zanzara", providerProg.providerId,
        "Control Progress reply must preserve providerId");
    assertEquals("model", providerProg.subSetKey,
        "Control Progress reply must preserve subSetKey");

    Envelope bundleErr = envByTxn.get("UUFI:ps-bundle-meta");
    assertEquals("zanzara", bundleErr.providerId,
        "BundleException Control Error reply must preserve providerId");
    assertEquals("model", bundleErr.subSetKey,
        "BundleException Control Error reply must preserve subSetKey");
    assertEquals("11111111-2222-3333-4444-555555555555", bundleErr.deviceGuid,
        "BundleException Control Error reply must preserve deviceGuid");
  }

  /**
   * Test that MQTT UUFI replies preserve subSetKey and providerId in both the transport envelope
   * and the serialized JSON wrapper.
   */
  @Test
  public void mqttReplyPreservesProviderIdAndSubSetKeyTest() {
    Envelope deviceTransport = new Envelope();
    deviceTransport.source = "app-1";
    deviceTransport.deviceRegistryId = "reg-1";
    deviceTransport.deviceId = "dev-1";
    deviceTransport.subType = SubType.CONFIG;
    deviceTransport.subFolder = SubFolder.POINTSET;
    deviceTransport.subSetKey = "zone_temp";

    final Map<String, Object> subsetWrapper = withMqttHeaders(Map.of(
        "subType", "config",
        "subFolder", "pointset",
        "deviceRegistryId", "reg-1",
        "deviceId", "dev-1",
        "subSetKey", "zone_temp",
        "transactionId", "UUFI:mqtt-subset-err",
        "payload", "bogus_token"));

    Envelope providerTransport = new Envelope();
    providerTransport.source = "app-1";
    providerTransport.deviceRegistryId = "reg-1";
    providerTransport.subType = SubType.CONFIG;
    providerTransport.subFolder = SubFolder.DISCOVERY;
    providerTransport.subSetKey = "model";

    Map<String, Object> providerWrapper = withMqttHeaders(Map.of(
        "subType", "config",
        "subFolder", "discovery",
        "deviceRegistryId", "reg-1",
        "providerId", "zanzara",
        "subSetKey", "model",
        "transactionId", "UUFI:mqtt-provider-err",
        "payload", Map.of("families", Map.of("iot", Map.of()))));

    activeTestInstance(() -> {
      getReverseDispatcher().publish(uufiBundle(deviceTransport, subsetWrapper));
      getReverseDispatcher().publish(uufiBundle(providerTransport, providerWrapper));
    });

    assertEquals(2, captured.size(), "expected 2 MQTT Control Error replies");
    Map<String, Envelope> envByTxn = new HashMap<>();
    Map<String, Map<String, Object>> mapByTxn = new HashMap<>();
    for (int i = 0; i < captured.size(); i++) {
      Envelope env = capturedEnvelopes.get(i);
      envByTxn.put(env.transactionId, env);
      mapByTxn.put(env.transactionId, toMap(captured.get(i)));
    }

    assertEquals("zone_temp", envByTxn.get("UUFI:mqtt-subset-err").subSetKey);
    assertEquals("zone_temp", mapByTxn.get("UUFI:mqtt-subset-err").get("subSetKey"));
    assertNull(envByTxn.get("UUFI:mqtt-subset-err").providerId);

    assertEquals("zanzara", envByTxn.get("UUFI:mqtt-provider-err").providerId);
    assertEquals("zanzara", mapByTxn.get("UUFI:mqtt-provider-err").get("providerId"));
    assertEquals("model", envByTxn.get("UUFI:mqtt-provider-err").subSetKey);
    assertEquals("model", mapByTxn.get("UUFI:mqtt-provider-err").get("subSetKey"));
    assertNull(envByTxn.get("UUFI:mqtt-provider-err").deviceId);
  }

  /**
   * Test that outbound UUFI broadcasts preserve providerId and subSetKey (e.g. site model
   * discovery events with deviceId == null, providerId == "zanzara", subSetKey == "model").
   */
  @Test
  public void outboundBroadcastPreservesProviderIdAndSubSetKeyTest() {
    Envelope outbound = new Envelope();
    outbound.subType = SubType.EVENTS;
    outbound.subFolder = SubFolder.DISCOVERY;
    outbound.deviceRegistryId = "reg-1";
    outbound.deviceId = null;
    outbound.providerId = "zanzara";
    outbound.subSetKey = "model";
    outbound.transactionId = "2026-11-25T00:00:00Z";

    Map<String, Object> payload = Map.of(
        "version", TEST_VERSION,
        "timestamp", "2026-11-25T00:00:00Z",
        "family", "iot",
        "event_no", 0);

    activeTestInstance(() -> getReverseDispatcher().publish(new Bundle(outbound, payload)));

    assertEquals(1, captured.size(), "expected 1 outbound UUFI broadcast");
    Envelope outEnv = capturedEnvelopes.get(0);
    assertNull(outEnv.deviceId);
    assertNull(outEnv.principal);
    assertEquals("zanzara", outEnv.providerId,
        "Outbound UUFI broadcast must preserve providerId");
    assertEquals("model", outEnv.subSetKey,
        "Outbound UUFI broadcast must preserve subSetKey");
    Map<String, Object> wrapped = toMap(captured.get(0));
    assertEquals("zanzara", wrapped.get("providerId"),
        "Outbound UUFI MQTT wrapper must preserve providerId");
    assertEquals("model", wrapped.get("subSetKey"),
        "Outbound UUFI MQTT wrapper must preserve subSetKey");
  }

  /**
   * Test value-only partial config updates for pointset.points, discovery.scans, and blobset.blobs,
   * verifying wholesale entry replacement, sibling & block-level field preservation, and clean
   * bus/reflect envelope subSetKey clearing.
   */
  @Test
  @SuppressWarnings("unchecked")
  public void subSetKeyReplacePreservesSiblingsAcrossSubFoldersTest() {
    final String[] storedConfig = {
        stringify(Map.of(
            "version", TEST_VERSION,
            "timestamp", "2026-11-24T19:00:00Z",
            "pointset", Map.of(
                "sample_rate_sec", 10,
                "points", Map.of(
                    "existing_pt", Map.of("set_value", 10),
                    "zone_temp", Map.of("set_value", 19, "units", "C"))),
            "discovery", Map.of(
                "generation", "2026-11-24T00:00:00Z",
                "scans", Map.of("existing_scan", Map.of("family", "ipv4"))),
            "blobset", Map.of(
                "blobs", Map.of("existing_blob", Map.of("phase", "final")))))
    };

    when(provider.modifyConfig(any(Envelope.class), any(Function.class))).thenAnswer(inv -> {
      synchronized (storedConfig) {
        Function<Entry<Long, String>, String> munger = inv.getArgument(1);
        String updated = munger.apply(new SimpleEntry<>(1L, storedConfig[0]));
        if (updated != null) {
          storedConfig[0] = updated;
        }
        return updated;
      }
    });

    Envelope ptTransport = new Envelope();
    ptTransport.source = "app-1";
    ptTransport.deviceRegistryId = "reg-1";
    ptTransport.deviceId = "dev-1";
    ptTransport.subType = SubType.CONFIG;
    ptTransport.subFolder = SubFolder.POINTSET;
    ptTransport.subSetKey = "zone_temp";

    final Map<String, Object> ptReq = withMqttHeaders(Map.of(
        "subType", "config",
        "subFolder", "pointset",
        "deviceRegistryId", "reg-1",
        "deviceId", "dev-1",
        "subSetKey", "zone_temp",
        "transactionId", "UUFI:sub-pt",
        "payload", Map.of("set_value", 22.5)));

    Envelope discTransport = new Envelope();
    discTransport.source = "app-1";
    discTransport.deviceRegistryId = "reg-1";
    discTransport.deviceId = "dev-1";
    discTransport.subType = SubType.CONFIG;
    discTransport.subFolder = SubFolder.DISCOVERY;
    discTransport.subSetKey = "bacnet_nightly";

    final Map<String, Object> discReq = withMqttHeaders(Map.of(
        "subType", "config",
        "subFolder", "discovery",
        "deviceRegistryId", "reg-1",
        "deviceId", "dev-1",
        "subSetKey", "bacnet_nightly",
        "transactionId", "UUFI:sub-disc",
        "payload", Map.of("family", "bacnet", "scan_duration_sec", 60)));

    Envelope blobTransport = new Envelope();
    blobTransport.source = "app-1";
    blobTransport.deviceRegistryId = "reg-1";
    blobTransport.deviceId = "dev-1";
    blobTransport.subType = SubType.CONFIG;
    blobTransport.subFolder = SubFolder.BLOBSET;
    blobTransport.subSetKey = "_iot_endpoint_config";

    Map<String, Object> blobEntry = Map.of(
        "phase", "final",
        "url", "https://example.com/iot_endpoint.json",
        "sha256", TEST_SHA256,
        "generation", "2026-11-30T00:00:00Z");
    Map<String, Object> blobReq = withMqttHeaders(Map.of(
        "subType", "config",
        "subFolder", "blobset",
        "deviceRegistryId", "reg-1",
        "deviceId", "dev-1",
        "subSetKey", "_iot_endpoint_config",
        "transactionId", "UUFI:sub-blob",
        "payload", blobEntry));

    activeTestInstance(() -> {
      getReverseDispatcher().publish(uufiBundle(ptTransport, ptReq));
      getReverseDispatcher().publish(uufiBundle(discTransport, discReq));
      getReverseDispatcher().publish(uufiBundle(blobTransport, blobReq));
    });

    Map<String, Object> finalConfig = toMap(storedConfig[0]);
    Map<String, Object> pointset = (Map<String, Object>) finalConfig.get("pointset");
    assertEquals(10, pointset.get("sample_rate_sec"), "block-level field must be preserved");
    Map<String, Object> points = (Map<String, Object>) pointset.get("points");
    assertEquals(Map.of("set_value", 10), points.get("existing_pt"));
    assertEquals(Map.of("set_value", 22.5), points.get("zone_temp"),
        "zone_temp must be wholesale replaced without stale 'units' field");

    Map<String, Object> discovery = (Map<String, Object>) finalConfig.get("discovery");
    assertEquals("2026-11-24T00:00:00Z", discovery.get("generation"));
    Map<String, Object> scans = (Map<String, Object>) discovery.get("scans");
    assertEquals(Map.of("family", "ipv4"), scans.get("existing_scan"));
    assertEquals(Map.of("family", "bacnet", "scan_duration_sec", 60),
        scans.get("bacnet_nightly"));

    Map<String, Object> blobset = (Map<String, Object>) finalConfig.get("blobset");
    Map<String, Object> blobs = (Map<String, Object>) blobset.get("blobs");
    assertEquals(Map.of("phase", "final"), blobs.get("existing_blob"));
    assertEquals(blobEntry, blobs.get("_iot_endpoint_config"));

    // On MQTT, only the 3 UUFI value-only Acks are published (no duplicate internal bus publish)
    assertEquals(3, captured.size(), "Expected 3 UUFI value-only Acks on MQTT");
    Map<String, Map<String, Object>> uufiAcks = new HashMap<>();
    for (int i = 0; i < captured.size(); i++) {
      Envelope env = capturedEnvelopes.get(i);
      assertNull(env.gatewayId);
      assertEquals(TEST_VERSION, env.schemaVersion);
      assertNotNull(env.configVersion);
      uufiAcks.put(env.transactionId, toMap(captured.get(i)));
    }

    Map<String, Object> ptAck = (Map<String, Object>) uufiAcks.get("UUFI:sub-pt").get("payload");
    assertEquals(Map.of("set_value", 22.5), ptAck);
    assertFalse(ptAck.containsKey("version"));
    assertFalse(ptAck.containsKey("timestamp"));
    assertEquals("zone_temp", uufiAcks.get("UUFI:sub-pt").get("subSetKey"));
    assertEquals(TEST_VERSION, uufiAcks.get("UUFI:sub-pt").get("schemaVersion"));

    Map<String, Object> discAck =
        (Map<String, Object>) uufiAcks.get("UUFI:sub-disc").get("payload");
    assertEquals(Map.of("family", "bacnet", "scan_duration_sec", 60), discAck);
    assertEquals("bacnet_nightly", uufiAcks.get("UUFI:sub-disc").get("subSetKey"));

    Map<String, Object> blobAck =
        (Map<String, Object>) uufiAcks.get("UUFI:sub-blob").get("payload");
    assertEquals(blobEntry, blobAck);
    assertEquals("_iot_endpoint_config", uufiAcks.get("UUFI:sub-blob").get("subSetKey"));

    // Verify UDMI-REFLECT config/update messages cleared subSetKey
    ArgumentCaptor<String> cmdCaptor = ArgumentCaptor.forClass(String.class);
    verify(provider, times(3)).sendCommand(any(Envelope.class), eq(SubFolder.UDMI),
        cmdCaptor.capture());
    for (String cmd : cmdCaptor.getAllValues()) {
      Map<String, Object> reflectedEnv = toMap(cmd);
      assertEquals("update", reflectedEnv.get("subFolder"));
      assertNull(reflectedEnv.get("subSetKey"), "Reflected config/update must clear subSetKey");
    }
  }

  /**
   * Test UufiControl delete action on present key returns control.result='deleted' and mutates
   * config, while second delete on absent key skips config write/reflect/bus and returns
   * control.result='missing'.
   */
  @Test
  @SuppressWarnings("unchecked")
  public void subSetKeyDeletePresentAndAbsentTest() {
    final String[] storedConfig = {
        stringify(Map.of(
            "version", TEST_VERSION,
            "timestamp", "2026-11-24T19:00:00Z",
            "pointset", Map.of("points", Map.of(
                "keep_pt", Map.of("set_value", 1),
                "drop_pt", Map.of("set_value", 2)))))
    };
    final int[] persistCount = {0};

    when(provider.modifyConfig(any(Envelope.class), any(Function.class))).thenAnswer(inv -> {
      Function<Entry<Long, String>, String> munger = inv.getArgument(1);
      String updated = munger.apply(new SimpleEntry<>(1L, storedConfig[0]));
      if (updated != null) {
        storedConfig[0] = updated;
        persistCount[0]++;
      }
      return updated;
    });

    Envelope transport = new Envelope();
    transport.source = "app-1";
    transport.deviceRegistryId = "reg-1";
    transport.deviceId = "dev-1";
    transport.subType = SubType.CONFIG;
    transport.subFolder = SubFolder.POINTSET;
    transport.subSetKey = "drop_pt";

    Map<String, Object> deletePayload = Map.of(
        "version", TEST_VERSION,
        "timestamp", "2026-11-24T19:00:01Z",
        "control", Map.of("action", "delete"));

    Map<String, Object> del1 = withMqttHeaders(Map.of(
        "subType", "config",
        "subFolder", "pointset",
        "deviceRegistryId", "reg-1",
        "deviceId", "dev-1",
        "subSetKey", "drop_pt",
        "transactionId", "UUFI:del-1",
        "payload", deletePayload));

    Map<String, Object> del2 = new HashMap<>(del1);
    del2.put("transactionId", "UUFI:del-2");

    activeTestInstance(() -> {
      getReverseDispatcher().publish(uufiBundle(transport, del1));
      // Wait for first delete to complete before sending second delete
      long deadline = System.currentTimeMillis() + 5000;
      while (persistCount[0] == 0 && System.currentTimeMillis() < deadline) {
        try {
          Thread.sleep(10);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          break;
        }
      }
      getReverseDispatcher().publish(uufiBundle(transport, del2));
    });

    assertEquals(1, persistCount[0], "Second delete of absent key must skip config write");
    Map<String, Object> points = (Map<String, Object>)
        ((Map<String, Object>) toMap(storedConfig[0]).get("pointset")).get("points");
    assertEquals(Map.of("set_value", 1), points.get("keep_pt"));
    assertFalse(points.containsKey("drop_pt"), "drop_pt must be removed");

    assertEquals(2, captured.size(), "Expected 2 UUFI delete replies on MQTT");
    Map<String, Map<String, Object>> uufiReplies = new HashMap<>();
    for (int i = 0; i < captured.size(); i++) {
      Envelope env = capturedEnvelopes.get(i);
      assertNull(env.gatewayId);
      uufiReplies.put(env.transactionId, toMap(captured.get(i)));
    }
    assertEquals("2", uufiReplies.get("UUFI:del-1").get("configVersion"));
    UufiControl del1Ctrl =
        convertTo(UufiControl.class, uufiReplies.get("UUFI:del-1").get("payload"));
    assertNotNull(del1Ctrl.control);
    assertEquals(Result.DELETED, del1Ctrl.control.result);
    assertNull(del1Ctrl.control.status);
    assertEquals("drop_pt", uufiReplies.get("UUFI:del-1").get("subSetKey"));

    UufiControl del2Ctrl =
        convertTo(UufiControl.class, uufiReplies.get("UUFI:del-2").get("payload"));
    assertNotNull(del2Ctrl.control);
    assertEquals(Result.MISSING, del2Ctrl.control.result);
    assertNull(del2Ctrl.control.status);
    assertEquals("drop_pt", uufiReplies.get("UUFI:del-2").get("subSetKey"));
    verify(provider, times(1)).sendCommand(any(Envelope.class), eq(SubFolder.UDMI), any());
  }

  /**
   * Test single-entry subSetKey Query returns value-only entry when present, UufiControl
   * result='missing' when absent, and rejects non-CONFIG subSetKey queries.
   */
  @Test
  @SuppressWarnings("unchecked")
  public void subSetKeySingleEntryQueryTest() {
    String storedConfig = stringify(Map.of(
        "version", TEST_VERSION,
        "timestamp", "2026-11-24T19:00:00Z",
        "pointset", Map.of("points", Map.of("zone_temp", Map.of("set_value", 21.5))),
        "blobset", Map.of("blobs", Map.of("_iot_endpoint_config", Map.of("phase", "final")))));
    when(provider.fetchConfig("reg-1", "dev-1")).thenReturn(new SimpleEntry<>(1L, storedConfig));

    Envelope ptPresentT = new Envelope();
    ptPresentT.source = "app-1";
    ptPresentT.deviceRegistryId = "reg-1";
    ptPresentT.deviceId = "dev-1";
    ptPresentT.subType = SubType.CONFIG;
    ptPresentT.subFolder = SubFolder.POINTSET;
    ptPresentT.subSetKey = "zone_temp";

    final Map<String, Object> queryPresent = withMqttHeaders(Map.of(
        "subType", "config",
        "subFolder", "pointset",
        "deviceRegistryId", "reg-1",
        "deviceId", "dev-1",
        "subSetKey", "zone_temp",
        "transactionId", "UUFI:q-present",
        "payload", queryControlPayload()));

    Envelope ptAbsentT = new Envelope();
    ptAbsentT.source = "app-1";
    ptAbsentT.deviceRegistryId = "reg-1";
    ptAbsentT.deviceId = "dev-1";
    ptAbsentT.subType = SubType.CONFIG;
    ptAbsentT.subFolder = SubFolder.POINTSET;
    ptAbsentT.subSetKey = "absent_pt";

    Map<String, Object> queryAbsent = new HashMap<>(queryPresent);
    queryAbsent.put("subSetKey", "absent_pt");
    queryAbsent.put("transactionId", "UUFI:q-absent");

    Envelope blobT = new Envelope();
    blobT.source = "app-1";
    blobT.deviceRegistryId = "reg-1";
    blobT.deviceId = "dev-1";
    blobT.subType = SubType.CONFIG;
    blobT.subFolder = SubFolder.BLOBSET;
    blobT.subSetKey = "_iot_endpoint_config";

    Map<String, Object> queryBlob = new HashMap<>(queryPresent);
    queryBlob.put("subFolder", "blobset");
    queryBlob.put("subSetKey", "_iot_endpoint_config");
    queryBlob.put("transactionId", "UUFI:q-blob");

    Envelope stateT = new Envelope();
    stateT.source = "app-1";
    stateT.deviceRegistryId = "reg-1";
    stateT.deviceId = "dev-1";
    stateT.subType = SubType.STATE;
    stateT.subFolder = SubFolder.POINTSET;
    stateT.subSetKey = "zone_temp";

    Map<String, Object> queryStateErr = new HashMap<>(queryPresent);
    queryStateErr.put("subType", "state");
    queryStateErr.put("transactionId", "UUFI:q-state-err");

    activeTestInstance(() -> {
      getReverseDispatcher().publish(uufiBundle(ptPresentT, queryPresent));
      getReverseDispatcher().publish(uufiBundle(ptAbsentT, queryAbsent));
      getReverseDispatcher().publish(uufiBundle(blobT, queryBlob));
      getReverseDispatcher().publish(uufiBundle(stateT, queryStateErr));
    });

    assertEquals(4, captured.size(), "Expected 4 query replies");
    Map<String, Map<String, Object>> byTxn = new HashMap<>();
    for (Object item : captured) {
      Map<String, Object> m = toMap(item);
      byTxn.put((String) m.get("transactionId"), m);
    }

    Map<String, Object> presentPayload =
        (Map<String, Object>) byTxn.get("UUFI:q-present").get("payload");
    assertEquals(Map.of("set_value", 21.5), presentPayload);
    assertFalse(presentPayload.containsKey("version"));
    assertFalse(presentPayload.containsKey("timestamp"));

    UufiControl absentCtrl =
        convertTo(UufiControl.class, byTxn.get("UUFI:q-absent").get("payload"));
    assertNotNull(absentCtrl.control);
    assertEquals(Result.MISSING, absentCtrl.control.result);
    assertNull(absentCtrl.control.status);
    assertEquals(Map.of("phase", "final"), byTxn.get("UUFI:q-blob").get("payload"));

    UufiControl stateErrCtrl =
        convertTo(UufiControl.class, byTxn.get("UUFI:q-state-err").get("payload"));
    assertNotNull(stateErrCtrl.control);
    assertEquals(Result.ERROR, stateErrCtrl.control.result);
    assertEquals(Level.ERROR.value(), stateErrCtrl.control.status.level);
  }

  /**
   * Test fail-fast rejection for unsupported subFolders, invalid subSetKey patterns,
   * bare strings, invalid control payloads, and topic/wrapper subSetKey mismatches.
   */
  @Test
  public void subSetKeyValidationAndMismatchRejectionTest() {
    // 1. Unsupported subFolder (config/system/foo)
    Envelope sysT = new Envelope();
    sysT.source = "app-1";
    sysT.deviceRegistryId = "reg-1";
    sysT.deviceId = "dev-1";
    sysT.subType = SubType.CONFIG;
    sysT.subFolder = SubFolder.SYSTEM;
    sysT.subSetKey = "foo";
    final Map<String, Object> sysReq = withMqttHeaders(Map.of(
        "subType", "config",
        "subFolder", "system",
        "deviceRegistryId", "reg-1",
        "deviceId", "dev-1",
        "subSetKey", "foo",
        "transactionId", "UUFI:err-sys",
        "payload", Map.of("min_loglevel", 200)));

    // 2. Leading underscore rejected on pointset
    Envelope leadT = new Envelope();
    leadT.source = "app-1";
    leadT.deviceRegistryId = "reg-1";
    leadT.deviceId = "dev-1";
    leadT.subType = SubType.CONFIG;
    leadT.subFolder = SubFolder.POINTSET;
    leadT.subSetKey = "_bad_point";
    Map<String, Object> leadReq = new HashMap<>(sysReq);
    leadReq.put("subFolder", "pointset");
    leadReq.put("subSetKey", "_bad_point");
    leadReq.put("transactionId", "UUFI:err-lead");
    leadReq.put("payload", Map.of("set_value", 1));

    // 3. Bare string payload ("delete") rejected now that string sentinels are removed
    Envelope sentT = new Envelope();
    sentT.source = "app-1";
    sentT.deviceRegistryId = "reg-1";
    sentT.deviceId = "dev-1";
    sentT.subType = SubType.CONFIG;
    sentT.subFolder = SubFolder.POINTSET;
    sentT.subSetKey = "zone_temp";
    Map<String, Object> bareStrReq = new HashMap<>(leadReq);
    bareStrReq.put("subSetKey", "zone_temp");
    bareStrReq.put("transactionId", "UUFI:err-bare-str");
    bareStrReq.put("payload", "delete");

    // 4. Conflicting control block combining action + result
    Map<String, Object> conflictCtrlReq = new HashMap<>(bareStrReq);
    conflictCtrlReq.put("transactionId", "UUFI:err-conflict-ctrl");
    conflictCtrlReq.put("payload", Map.of(
        "version", TEST_VERSION,
        "timestamp", "2026-11-24T19:00:01Z",
        "control", Map.of("action", "delete", "result", "deleted")));

    // 5. Topic has subSetKey, wrapper omits subSetKey
    Map<String, Object> omitReq = new HashMap<>(bareStrReq);
    omitReq.remove("subSetKey");
    omitReq.put("transactionId", "UUFI:err-omit");
    omitReq.put("payload", Map.of("set_value", 1));

    // 6. Topic has no subSetKey, wrapper includes subSetKey
    Envelope noKeyT = new Envelope();
    noKeyT.source = "app-1";
    noKeyT.deviceRegistryId = "reg-1";
    noKeyT.deviceId = "dev-1";
    noKeyT.subType = SubType.CONFIG;
    noKeyT.subFolder = SubFolder.POINTSET;
    Map<String, Object> extraKeyReq = new HashMap<>(bareStrReq);
    extraKeyReq.put("transactionId", "UUFI:err-extra");
    extraKeyReq.put("payload", Map.of("set_value", 1));

    // 7. Topic subSetKey != wrapper subSetKey
    Map<String, Object> mismatchReq = new HashMap<>(bareStrReq);
    mismatchReq.put("subSetKey", "other_key");
    mismatchReq.put("transactionId", "UUFI:err-mismatch");
    mismatchReq.put("payload", Map.of("set_value", 1));

    activeTestInstance(() -> {
      getReverseDispatcher().publish(uufiBundle(sysT, sysReq));
      getReverseDispatcher().publish(uufiBundle(leadT, leadReq));
      getReverseDispatcher().publish(uufiBundle(sentT, bareStrReq));
      getReverseDispatcher().publish(uufiBundle(sentT, conflictCtrlReq));
      getReverseDispatcher().publish(uufiBundle(sentT, omitReq));
      getReverseDispatcher().publish(uufiBundle(noKeyT, extraKeyReq));
      getReverseDispatcher().publish(uufiBundle(sentT, mismatchReq));
    });

    verify(provider, never()).modifyConfig(any(Envelope.class), any());
    assertEquals(7, captured.size(), "Expected 7 Control Error replies");
    for (Object item : captured) {
      Map<String, Object> wrapper = toMap(item);
      UufiControl ctrl = convertTo(UufiControl.class, wrapper.get("payload"));
      assertNotNull(ctrl.control, "Expected UufiControl reply for " + wrapper.get("transactionId"));
      assertEquals(Result.ERROR, ctrl.control.result);
      assertEquals(Level.ERROR.value(), ctrl.control.status.level);
    }
  }

  /**
   * Test PubSub subSetKey delete via UufiControl (present -> result='deleted',
   * absent -> result='missing') and invalid key error.
   */
  @Test
  @SuppressWarnings("unchecked")
  public void subSetKeyPubSubDeleteAndValidationTest() {
    terminateAndWait();
    UdmiServicePod.resetForTest();
    super.resetAfter();

    final String psRecv = "ps_sub_in";
    final String psSend = "ps_sub_target";
    final String sideQueue = "ps_sub_out";

    EndpointConfiguration config = new EndpointConfiguration();
    config.name = "uufi";
    config.protocol = Protocol.LOCAL;
    config.hostname = TEST_NAMESPACE;
    config.recv_id = psRecv;
    config.send_id = psSend;
    config.side_id = sideQueue;

    UufiProcessor psProcessor = new UufiProcessor(config);
    psProcessor.setPubSubProtocolForTest(true);
    UdmiServicePod.putComponent(ProcessorBase.IOT_ACCESS_COMPONENT, () -> provider);
    psProcessor.activate();

    EndpointConfiguration inPeerConfig = new EndpointConfiguration();
    inPeerConfig.protocol = Protocol.LOCAL;
    inPeerConfig.hostname = TEST_NAMESPACE;
    inPeerConfig.send_id = psRecv;
    final MessageDispatcherImpl inPeer = new MessageDispatcherImpl(inPeerConfig);

    EndpointConfiguration sidePeerConfig = new EndpointConfiguration();
    sidePeerConfig.protocol = Protocol.LOCAL;
    sidePeerConfig.hostname = TEST_NAMESPACE;
    sidePeerConfig.recv_id = sideQueue;
    MessageDispatcherImpl sidePeer = new MessageDispatcherImpl(sidePeerConfig);
    List<Entry<Envelope, Object>> sideMessages =
        Collections.synchronizedList(new ArrayList<>());
    sidePeer.registerHandler(Object.class, msg -> {
      Envelope env = sidePeer.getContinuation(msg).getEnvelope();
      sideMessages.add(new SimpleEntry<>(env, msg));
    });
    sidePeer.activate();

    final String[] storedConfig = {
        stringify(Map.of(
            "version", TEST_VERSION,
            "pointset", Map.of("points", Map.of("zone_temp", Map.of("set_value", 20)))))
    };
    when(provider.modifyConfig(any(Envelope.class), any(Function.class))).thenAnswer(inv -> {
      synchronized (storedConfig) {
        Function<Entry<Long, String>, String> munger = inv.getArgument(1);
        String updated = munger.apply(new SimpleEntry<>(1L, storedConfig[0]));
        if (updated != null) {
          storedConfig[0] = updated;
        }
        return updated;
      }
    });

    Envelope delPresent = new Envelope();
    delPresent.subType = SubType.CONFIG;
    delPresent.subFolder = SubFolder.POINTSET;
    delPresent.deviceRegistryId = "reg-1";
    delPresent.deviceId = "dev-1";
    delPresent.subSetKey = "zone_temp";
    delPresent.source = "pubsub+app";
    delPresent.principal = "app@";
    delPresent.transactionId = "UUFI:ps-del-1";

    Envelope delAbsent = new Envelope();
    delAbsent.subType = SubType.CONFIG;
    delAbsent.subFolder = SubFolder.POINTSET;
    delAbsent.deviceRegistryId = "reg-1";
    delAbsent.deviceId = "dev-1";
    delAbsent.subSetKey = "no_such_pt";
    delAbsent.source = "pubsub+app";
    delAbsent.principal = "app@";
    delAbsent.transactionId = "UUFI:ps-del-2";

    Envelope badKey = new Envelope();
    badKey.subType = SubType.CONFIG;
    badKey.subFolder = SubFolder.POINTSET;
    badKey.deviceRegistryId = "reg-1";
    badKey.deviceId = "dev-1";
    badKey.subSetKey = "Bad-Key";
    badKey.source = "pubsub+app";
    badKey.principal = "app@";
    badKey.transactionId = "UUFI:ps-bad-key";

    Map<String, Object> deleteControl = Map.of(
        "version", TEST_VERSION,
        "timestamp", "2026-11-24T19:00:01Z",
        "control", Map.of("action", "delete"));

    inPeer.publish(new Bundle(delPresent, deleteControl));
    inPeer.publish(new Bundle(delAbsent, deleteControl));
    inPeer.publish(new Bundle(badKey, Map.of("set_value", 1)));

    ((MessageDispatcherImpl) psProcessor.getDispatcher()).terminate();
    ((MessageDispatcherImpl) psProcessor.getDispatcher()).awaitShutdown();
    sidePeer.terminate();
    sidePeer.awaitShutdown();
    psProcessor.shutdown();

    assertEquals(3, sideMessages.size(), "Expected 3 PubSub replies");
    Map<String, Entry<Envelope, Object>> byTxn = new HashMap<>();
    for (Entry<Envelope, Object> entry : sideMessages) {
      byTxn.put(entry.getKey().transactionId, entry);
    }

    UufiControl del1Ctrl = convertTo(UufiControl.class, byTxn.get("UUFI:ps-del-1").getValue());
    assertNotNull(del1Ctrl.control);
    assertEquals(Result.DELETED, del1Ctrl.control.result);
    assertNull(del1Ctrl.control.status);
    assertEquals("zone_temp", byTxn.get("UUFI:ps-del-1").getKey().subSetKey);

    UufiControl del2Ctrl = convertTo(UufiControl.class, byTxn.get("UUFI:ps-del-2").getValue());
    assertNotNull(del2Ctrl.control);
    assertEquals(Result.MISSING, del2Ctrl.control.result);
    assertNull(del2Ctrl.control.status);
    assertEquals("no_such_pt", byTxn.get("UUFI:ps-del-2").getKey().subSetKey);

    UufiControl badKeyCtrl = convertTo(UufiControl.class, byTxn.get("UUFI:ps-bad-key").getValue());
    assertNotNull(badKeyCtrl.control);
    assertEquals(Result.ERROR, badKeyCtrl.control.result);
    assertEquals(Level.ERROR.value(), badKeyCtrl.control.status.level);
  }

  /**
   * Test that an empty value-only point entry ({}) on PubSub subSetKey config/pointset is not
   * coerced into PointsetConfig (which would inject sample_rate_sec=300).
   */
  @Test
  @SuppressWarnings("unchecked")
  public void subSetKeyPubSubEmptyPointEntryPreservedWithoutSampleRateTest() {
    terminateAndWait();
    UdmiServicePod.resetForTest();
    super.resetAfter();

    final String psRecv = "ps_empty_pt_in";
    final String psSend = "ps_empty_pt_target";
    final String sideQueue = "ps_empty_pt_out";

    EndpointConfiguration config = new EndpointConfiguration();
    config.name = "uufi";
    config.protocol = Protocol.LOCAL;
    config.hostname = TEST_NAMESPACE;
    config.recv_id = psRecv;
    config.send_id = psSend;
    config.side_id = sideQueue;

    UufiProcessor psProcessor = new UufiProcessor(config);
    psProcessor.setPubSubProtocolForTest(true);
    UdmiServicePod.putComponent(ProcessorBase.IOT_ACCESS_COMPONENT, () -> provider);
    psProcessor.activate();

    EndpointConfiguration inPeerConfig = new EndpointConfiguration();
    inPeerConfig.protocol = Protocol.LOCAL;
    inPeerConfig.hostname = TEST_NAMESPACE;
    inPeerConfig.send_id = psRecv;
    final MessageDispatcherImpl inPeer = new MessageDispatcherImpl(inPeerConfig);

    EndpointConfiguration sidePeerConfig = new EndpointConfiguration();
    sidePeerConfig.protocol = Protocol.LOCAL;
    sidePeerConfig.hostname = TEST_NAMESPACE;
    sidePeerConfig.recv_id = sideQueue;
    MessageDispatcherImpl sidePeer = new MessageDispatcherImpl(sidePeerConfig);
    List<Entry<Envelope, Object>> sideMessages =
        Collections.synchronizedList(new ArrayList<>());
    sidePeer.registerHandler(Object.class, msg -> {
      Envelope env = sidePeer.getContinuation(msg).getEnvelope();
      sideMessages.add(new SimpleEntry<>(env, msg));
    });
    sidePeer.activate();

    final String[] storedConfig = {
        stringify(Map.of("version", TEST_VERSION, "pointset", Map.of("points", Map.of())))
    };
    when(provider.modifyConfig(any(Envelope.class), any(Function.class))).thenAnswer(inv -> {
      synchronized (storedConfig) {
        Function<Entry<Long, String>, String> munger = inv.getArgument(1);
        String updated = munger.apply(new SimpleEntry<>(1L, storedConfig[0]));
        if (updated != null) {
          storedConfig[0] = updated;
        }
        return updated;
      }
    });

    Envelope emptyPtEnv = new Envelope();
    emptyPtEnv.subType = SubType.CONFIG;
    emptyPtEnv.subFolder = SubFolder.POINTSET;
    emptyPtEnv.deviceRegistryId = "reg-1";
    emptyPtEnv.deviceId = "dev-1";
    emptyPtEnv.subSetKey = "zone_temp";
    emptyPtEnv.source = "pubsub+app";
    emptyPtEnv.principal = "app@";
    emptyPtEnv.transactionId = "UUFI:ps-empty-pt";
    inPeer.publish(new Bundle(emptyPtEnv, Map.of()));

    ((MessageDispatcherImpl) psProcessor.getDispatcher()).terminate();
    ((MessageDispatcherImpl) psProcessor.getDispatcher()).awaitShutdown();
    sidePeer.terminate();
    sidePeer.awaitShutdown();
    psProcessor.shutdown();

    Map<String, Object> persistedPoints = (Map<String, Object>)
        ((Map<String, Object>) toMap(storedConfig[0]).get("pointset")).get("points");
    assertEquals(Map.of(), persistedPoints.get("zone_temp"),
        "Empty point entry on PubSub must not gain PointsetConfig defaults like sample_rate_sec");

    assertEquals(1, sideMessages.size(), "Expected 1 PubSub Ack");
    assertEquals(Map.of(), toMap(sideMessages.get(0).getValue()),
        "PubSub Ack for empty point entry must be empty object {}");
  }

  /**
   * Test that BundleExceptions from system sources or excluded channels are dropped without reply,
   * that UufiControl requests missing required version/timestamp fail fast, and that client writes
   * to STATE or non-CONFIG subSetKey channels are rejected with control.result='error'.
   */
  @Test
  public void controlSchemaRequiredFieldsStateWritesAndBundleExceptionLoopbackGuardTest() {
    Envelope transport = new Envelope();
    transport.source = "app-1";
    transport.deviceRegistryId = "reg-1";
    transport.deviceId = "dev-1";
    transport.subType = SubType.CONFIG;
    transport.subFolder = SubFolder.POINTSET;

    // 1. UufiControl missing version/timestamp
    Map<String, Object> missingMeta = withMqttHeaders(Map.of(
        "subType", "config",
        "subFolder", "pointset",
        "deviceRegistryId", "reg-1",
        "deviceId", "dev-1",
        "transactionId", "UUFI:missing-meta",
        "payload", Map.of("control", Map.of("action", "query"))));

    // 2. UufiControl with malformed timestamp
    Map<String, Object> badTimestamp = new HashMap<>(missingMeta);
    badTimestamp.put("transactionId", "UUFI:bad-ts");
    badTimestamp.put("payload", Map.of(
        "version", TEST_VERSION,
        "timestamp", "not-a-date",
        "control", Map.of("action", "query")));

    // 3. Client STATE write rejected
    Envelope stateTransport = new Envelope();
    stateTransport.source = "app-1";
    stateTransport.deviceRegistryId = "reg-1";
    stateTransport.deviceId = "dev-1";
    stateTransport.subType = SubType.STATE;
    stateTransport.subFolder = SubFolder.POINTSET;

    Map<String, Object> stateWrite = new HashMap<>(missingMeta);
    stateWrite.put("subType", "state");
    stateWrite.put("transactionId", "UUFI:state-write");
    stateWrite.put("payload", Map.of("version", TEST_VERSION, "points", Map.of()));

    // 4. Client EVENTS write with subSetKey rejected
    Envelope eventSubTransport = new Envelope();
    eventSubTransport.source = "app-1";
    eventSubTransport.deviceRegistryId = "reg-1";
    eventSubTransport.deviceId = "dev-1";
    eventSubTransport.subType = SubType.EVENTS;
    eventSubTransport.subFolder = SubFolder.POINTSET;
    eventSubTransport.subSetKey = "zone_temp";

    Map<String, Object> eventSubWrite = new HashMap<>(missingMeta);
    eventSubWrite.put("subType", "events");
    eventSubWrite.put("subSetKey", "zone_temp");
    eventSubWrite.put("transactionId", "UUFI:event-sub-write");
    eventSubWrite.put("payload", Map.of("set_value", 1));

    // 5. System-source BundleException must drop silently (no loopback error reply)
    Bundle sysLoopbackErr = new Bundle();
    sysLoopbackErr.uufiChannel = true;
    sysLoopbackErr.message = "UUFI payload must be a JSON object";
    sysLoopbackErr.payload = "null";
    sysLoopbackErr.attributesMap = new HashMap<>(Map.of(
        "subType", "config",
        "subFolder", "pointset",
        "source", "pubsub+udmis",
        "principal", TEST_PRINCIPAL,
        "transactionId", "UUFI:sys-loop-err"));

    // 6. Excluded error-channel BundleException must drop silently
    Bundle errChanBundle = new Bundle();
    errChanBundle.uufiChannel = true;
    errChanBundle.message = "UUFI payload must be a JSON object";
    errChanBundle.payload = "null";
    errChanBundle.attributesMap = new HashMap<>(Map.of(
        "subType", "events",
        "subFolder", "error",
        "source", "app-1",
        "principal", TEST_PRINCIPAL,
        "transactionId", "UUFI:err-chan-bundle"));

    activeTestInstance(() -> {
      getReverseDispatcher().publish(uufiBundle(transport, missingMeta));
      getReverseDispatcher().publish(uufiBundle(transport, badTimestamp));
      getReverseDispatcher().publish(uufiBundle(stateTransport, stateWrite));
      getReverseDispatcher().publish(uufiBundle(eventSubTransport, eventSubWrite));
      getReverseDispatcher().publish(sysLoopbackErr);
      getReverseDispatcher().publish(errChanBundle);
    });

    assertEquals(4, captured.size(),
        "Expected exactly 4 control error replies (loopback & error-channel bundles dropped)");
    for (Object item : captured) {
      Map<String, Object> wrapper = toMap(item);
      UufiControl ctrl = convertTo(UufiControl.class, wrapper.get("payload"));
      assertNotNull(ctrl.control);
      assertEquals(Result.ERROR, ctrl.control.result);
      assertEquals(Level.ERROR.value(), ctrl.control.status.level);
    }
  }

  /**
   * Test schema rejection, disallowed config subFolders, extra_field backdoor blocking,
   * and strict subSetKey entry validation on UUFI config writes.
   */
  @Test
  @SuppressWarnings("unchecked")
  public void uufiConfigRejectsSchemaViolationsAndExtraFieldBackdoorsTest() {
    Envelope ptT = new Envelope();
    ptT.deviceRegistryId = "reg-1";
    ptT.deviceId = "dev-1";
    ptT.subType = SubType.CONFIG;
    ptT.subFolder = SubFolder.POINTSET;

    final Map<String, Object> badSchemaWhole = withMqttHeaders(Map.of(
        "subType", "config",
        "subFolder", "pointset",
        "deviceRegistryId", "reg-1",
        "deviceId", "dev-1",
        "transactionId", "UUFI:bad-schema-whole",
        "payload", Map.of(
            "version", TEST_VERSION,
            "timestamp", TEST_TIME,
            "points", Map.of("zone_temp", 22))));

    Envelope monT = new Envelope();
    monT.deviceRegistryId = "reg-1";
    monT.deviceId = "dev-1";
    monT.subType = SubType.CONFIG;
    monT.subFolder = SubFolder.MONITORING;

    final Map<String, Object> badFolder = withMqttHeaders(Map.of(
        "subType", "config",
        "subFolder", "monitoring",
        "deviceRegistryId", "reg-1",
        "deviceId", "dev-1",
        "transactionId", "UUFI:bad-folder",
        "payload", Map.of("version", TEST_VERSION, "timestamp", TEST_TIME)));

    Envelope sysT = new Envelope();
    sysT.deviceRegistryId = "reg-1";
    sysT.deviceId = "dev-1";
    sysT.subType = SubType.CONFIG;
    sysT.subFolder = SubFolder.SYSTEM;

    final Map<String, Object> breakJson = withMqttHeaders(Map.of(
        "subType", "config",
        "subFolder", "system",
        "deviceRegistryId", "reg-1",
        "deviceId", "dev-1",
        "transactionId", "UUFI:break-json",
        "payload", Map.of(
            "version", TEST_VERSION,
            "timestamp", TEST_TIME,
            "extra_field", "break_json")));

    Envelope subT = new Envelope();
    subT.deviceRegistryId = "reg-1";
    subT.deviceId = "dev-1";
    subT.subType = SubType.CONFIG;
    subT.subFolder = SubFolder.POINTSET;
    subT.subSetKey = "zone_temp";

    Map<String, Object> versionOnSub = withMqttHeaders(Map.of(
        "subType", "config",
        "subFolder", "pointset",
        "subSetKey", "zone_temp",
        "deviceRegistryId", "reg-1",
        "deviceId", "dev-1",
        "transactionId", "UUFI:ver-on-sub",
        "payload", Map.of("version", TEST_VERSION, "set_value", 22.5)));

    activeTestInstance(() -> {
      getReverseDispatcher().publish(uufiBundle(ptT, badSchemaWhole));
      getReverseDispatcher().publish(uufiBundle(monT, badFolder));
      getReverseDispatcher().publish(uufiBundle(sysT, breakJson));
      getReverseDispatcher().publish(uufiBundle(subT, versionOnSub));
    });

    verify(provider, never()).modifyConfig(any(Envelope.class), any());
    assertEquals(4, captured.size());
    for (Object item : captured) {
      UufiControl ctrl = convertTo(UufiControl.class, toMap(item).get("payload"));
      assertEquals(Result.ERROR, ctrl.control.result);
      assertEquals(Level.ERROR.value(), ctrl.control.status.level);
    }
  }

  /**
   * Test optimistic concurrency (configVersion) match/conflict, safeMunge exception propagation on
   * DELETE (never returning Result.MISSING on server crash), and 5-min transactionId deduplication.
   */
  @Test
  @SuppressWarnings("unchecked")
  public void uufiConfigVersionConflictDeleteErrorAndDeduplicationTest() {
    final int[] modifyCalls = {0};
    final String[] storedConfig = {
        stringify(Map.of(
            "version", TEST_VERSION,
            "timestamp", TEST_TIME,
            "pointset", Map.of("points", Map.of("zone_temp", Map.of("set_value", 19)))))
    };
    final long[] currentVer = {4L};

    when(provider.modifyConfig(any(Envelope.class), any(Function.class))).thenAnswer(inv -> {
      Envelope env = inv.getArgument(0);
      if ("UUFI:del-crash".equals(env.transactionId)) {
        throw new AbortLoopException("corrupt config", new IllegalStateException("boom"));
      }
      modifyCalls[0]++;
      Function<Entry<Long, String>, String> munger = inv.getArgument(1);
      String updated = munger.apply(new SimpleEntry<>(currentVer[0], storedConfig[0]));
      if (updated != null) {
        storedConfig[0] = updated;
        currentVer[0]++;
      }
      return updated;
    });

    Envelope subT = new Envelope();
    subT.deviceRegistryId = "reg-1";
    subT.deviceId = "dev-1";
    subT.subType = SubType.CONFIG;
    subT.subFolder = SubFolder.POINTSET;
    subT.subSetKey = "zone_temp";

    // 1. Stale configVersion -> error (Category.SYSTEM_CONFIG_APPLY)
    Map<String, Object> staleWrite = withMqttHeaders(Map.of(
        "subType", "config",
        "subFolder", "pointset",
        "subSetKey", "zone_temp",
        "configVersion", "3",
        "deviceRegistryId", "reg-1",
        "deviceId", "dev-1",
        "transactionId", "UUFI:stale-ver",
        "payload", Map.of("set_value", 25)));

    // 2. Matching configVersion=4 -> succeeds (becomes version 5); duplicate txn replays cached Ack
    Map<String, Object> okWrite = withMqttHeaders(Map.of(
        "subType", "config",
        "subFolder", "pointset",
        "subSetKey", "zone_temp",
        "configVersion", "4",
        "deviceRegistryId", "reg-1",
        "deviceId", "dev-1",
        "transactionId", "UUFI:dedup-write",
        "payload", Map.of("set_value", 22.5)));

    // 3. DELETE with AbortLoopException from munger -> Result.ERROR (NOT Result.MISSING)
    Map<String, Object> crashDelete = withMqttHeaders(Map.of(
        "subType", "config",
        "subFolder", "pointset",
        "subSetKey", "zone_temp",
        "deviceRegistryId", "reg-1",
        "deviceId", "dev-1",
        "transactionId", "UUFI:del-crash",
        "payload", Map.of(
            "version", TEST_VERSION,
            "timestamp", TEST_TIME,
            "control", Map.of("action", "delete"))));

    // 4. DELETE succeeding + duplicate txn replay -> both receive Result.DELETED
    Map<String, Object> okDelete = withMqttHeaders(Map.of(
        "subType", "config",
        "subFolder", "pointset",
        "subSetKey", "zone_temp",
        "deviceRegistryId", "reg-1",
        "deviceId", "dev-1",
        "transactionId", "UUFI:dedup-del",
        "payload", Map.of(
            "version", TEST_VERSION,
            "timestamp", TEST_TIME,
            "control", Map.of("action", "delete"))));

    activeTestInstance(() -> {
      getReverseDispatcher().publish(uufiBundle(subT, staleWrite));
      getReverseDispatcher().publish(uufiBundle(subT, okWrite));
      getReverseDispatcher().publish(uufiBundle(subT, okWrite));
      getReverseDispatcher().publish(uufiBundle(subT, crashDelete));
      getReverseDispatcher().publish(uufiBundle(subT, okDelete));
      getReverseDispatcher().publish(uufiBundle(subT, okDelete));
    });

    // staleWrite (1 modifyConfig attempt throwing ConfigConflictException), okWrite (1 call, 2nd
    // replayed from dedup cache), okDelete (1 call, 2nd replayed from dedup cache) -> 3 total!
    assertEquals(3, modifyCalls[0], "Deduplicated retries must not re-invoke modifyConfig");
    assertEquals(6, captured.size());

    Map<String, List<Map<String, Object>>> byTxn = new HashMap<>();
    for (Object item : captured) {
      Map<String, Object> m = toMap(item);
      byTxn.computeIfAbsent((String) m.get("transactionId"), k -> new ArrayList<>()).add(m);
    }

    UufiControl staleCtrl = convertTo(UufiControl.class,
        byTxn.get("UUFI:stale-ver").get(0).get("payload"));
    assertEquals(Result.ERROR, staleCtrl.control.result);
    assertEquals(Category.SYSTEM_CONFIG_APPLY, staleCtrl.control.status.category);

    List<Map<String, Object>> writeReplies = byTxn.get("UUFI:dedup-write");
    assertEquals(2, writeReplies.size());
    assertEquals("5", writeReplies.get(0).get("configVersion"));
    assertEquals("5", writeReplies.get(1).get("configVersion"));

    UufiControl crashCtrl = convertTo(UufiControl.class,
        byTxn.get("UUFI:del-crash").get(0).get("payload"));
    assertEquals(Result.ERROR, crashCtrl.control.result,
        "Backend exception on DELETE must return control.result='error', never 'missing'");

    List<Map<String, Object>> delReplies = byTxn.get("UUFI:dedup-del");
    assertEquals(2, delReplies.size());
    assertEquals(Result.DELETED,
        convertTo(UufiControl.class, delReplies.get(0).get("payload")).control.result);
    assertEquals(Result.DELETED,
        convertTo(UufiControl.class, delReplies.get(1).get("payload")).control.result);
  }

  /**
   * Test unsupported inbound subTypes, invalid query subFolders, empty config/update returning
   * missing, corrupt udmi_metadata returning error, unwrapped handshake rejection, and outbound
   * gatewayId preservation + CloudModel credential scrubbing.
   */
  @Test
  @SuppressWarnings("unchecked")
  public void uufiEdgeCasesOutboundGatewayAndCloudScrubTest() {
    when(provider.fetchConfig("reg-1", "dev-empty")).thenReturn(new SimpleEntry<>(0L, "{}"));
    CloudModel corruptModel = new CloudModel();
    corruptModel.metadata = Map.of("udmi_metadata", "{not-valid-json");
    when(provider.fetchDevice("reg-1", "dev-corrupt")).thenReturn(corruptModel);

    // 1. Unsupported subType COMMANDS -> error
    Envelope cmdT = new Envelope();
    cmdT.deviceRegistryId = "reg-1";
    cmdT.deviceId = "dev-1";
    cmdT.subType = SubType.COMMANDS;
    cmdT.subFolder = SubFolder.SYSTEM;
    final Map<String, Object> cmdReq = withMqttHeaders(Map.of(
        "subType", "commands",
        "subFolder", "system",
        "deviceRegistryId", "reg-1",
        "deviceId", "dev-1",
        "transactionId", "UUFI:bad-subtype",
        "payload", Map.of("version", TEST_VERSION)));

    // 2. Invalid query subFolder config/monitoring -> error (not missing)
    Envelope badQryT = new Envelope();
    badQryT.deviceRegistryId = "reg-1";
    badQryT.deviceId = "dev-1";
    badQryT.subType = SubType.CONFIG;
    badQryT.subFolder = SubFolder.MONITORING;
    final Map<String, Object> badQry = withMqttHeaders(Map.of(
        "subType", "config",
        "subFolder", "monitoring",
        "deviceRegistryId", "reg-1",
        "deviceId", "dev-1",
        "transactionId", "UUFI:bad-qry-folder",
        "payload", queryControlPayload()));

    // 3. config/update on empty "{}" -> Result.MISSING
    Envelope emptyUpdT = new Envelope();
    emptyUpdT.deviceRegistryId = "reg-1";
    emptyUpdT.deviceId = "dev-empty";
    emptyUpdT.subType = SubType.CONFIG;
    emptyUpdT.subFolder = SubFolder.UPDATE;
    final Map<String, Object> emptyUpdQry = withMqttHeaders(Map.of(
        "subType", "config",
        "subFolder", "update",
        "deviceRegistryId", "reg-1",
        "deviceId", "dev-empty",
        "transactionId", "UUFI:empty-update",
        "payload", queryControlPayload()));

    // 4. model/system with corrupt udmi_metadata -> Result.ERROR (not MISSING)
    Envelope corruptT = new Envelope();
    corruptT.deviceRegistryId = "reg-1";
    corruptT.deviceId = "dev-corrupt";
    corruptT.subType = SubType.MODEL;
    corruptT.subFolder = SubFolder.SYSTEM;
    final Map<String, Object> corruptQry = withMqttHeaders(Map.of(
        "subType", "model",
        "subFolder", "system",
        "deviceRegistryId", "reg-1",
        "deviceId", "dev-corrupt",
        "transactionId", "UUFI:corrupt-meta",
        "payload", queryControlPayload()));

    // 5. Unwrapped MQTT handshake -> Result.ERROR
    Envelope hsT = new Envelope();
    hsT.subType = SubType.STATE;
    hsT.subFolder = SubFolder.UDMI;
    hsT.principal = TEST_PRINCIPAL;
    hsT.transactionId = "UUFI:unwrapped-hs";
    final Map<String, Object> unwrappedHs = Map.of(
        "subType", "state",
        "subFolder", "udmi",
        "principal", TEST_PRINCIPAL,
        "transactionId", "UUFI:unwrapped-hs",
        "setup", Map.of("functions_ver", 9));

    // 6. Outbound proxied event preserves real gatewayId
    Envelope proxiedOut = new Envelope();
    proxiedOut.subType = SubType.EVENTS;
    proxiedOut.subFolder = SubFolder.POINTSET;
    proxiedOut.deviceRegistryId = "reg-1";
    proxiedOut.deviceId = "AHU-1";
    proxiedOut.gatewayId = "GAT-1";
    proxiedOut.transactionId = "OUT:proxied-gw";

    // 7. Outbound model/cloud scrubs password/credentials
    Envelope cloudOut = new Envelope();
    cloudOut.subType = SubType.MODEL;
    cloudOut.subFolder = SubFolder.CLOUD;
    cloudOut.deviceRegistryId = "reg-1";
    cloudOut.deviceId = "AHU-1";
    cloudOut.transactionId = "OUT:cloud-scrub";
    CloudModel secretOut = new CloudModel();
    secretOut.num_id = "12345";
    secretOut.password = "must-not-leak";

    activeTestInstance(() -> {
      getReverseDispatcher().publish(uufiBundle(cmdT, cmdReq));
      getReverseDispatcher().publish(uufiBundle(badQryT, badQry));
      getReverseDispatcher().publish(uufiBundle(emptyUpdT, emptyUpdQry));
      getReverseDispatcher().publish(uufiBundle(corruptT, corruptQry));
      getReverseDispatcher().publish(uufiBundle(hsT, unwrappedHs));
      getReverseDispatcher().publish(new Bundle(proxiedOut, Map.of("points", Map.of())));
      getReverseDispatcher().publish(new Bundle(cloudOut, secretOut));
    });

    assertEquals(7, captured.size());
    Map<String, Map<String, Object>> byTxn = new HashMap<>();
    Map<String, Envelope> envByTxn = new HashMap<>();
    for (int i = 0; i < captured.size(); i++) {
      Envelope env = capturedEnvelopes.get(i);
      envByTxn.put(env.transactionId, env);
      byTxn.put(env.transactionId, toMap(captured.get(i)));
    }

    assertEquals(Result.ERROR,
        convertTo(UufiControl.class, byTxn.get("UUFI:bad-subtype").get("payload")).control.result);
    assertEquals(Result.ERROR,
        convertTo(UufiControl.class,
            byTxn.get("UUFI:bad-qry-folder").get("payload")).control.result);
    assertEquals(Result.MISSING,
        convertTo(UufiControl.class, byTxn.get("UUFI:empty-update").get("payload")).control.result);
    assertEquals(Result.ERROR,
        convertTo(UufiControl.class, byTxn.get("UUFI:corrupt-meta").get("payload")).control.result);
    assertEquals(Result.ERROR,
        convertTo(UufiControl.class, byTxn.get("UUFI:unwrapped-hs").get("payload")).control.result);

    assertEquals("GAT-1", envByTxn.get("OUT:proxied-gw").gatewayId,
        "Proxied device gatewayId must be preserved on UUFI outbound");
    assertEquals("GAT-1", byTxn.get("OUT:proxied-gw").get("gatewayId"));

    Map<String, Object> scrubbedCloud = (Map<String, Object>)
        byTxn.get("OUT:cloud-scrub").get("payload");
    assertEquals("12345", scrubbedCloud.get("num_id"));
    assertNull(scrubbedCloud.get("password"),
        "Outbound model/cloud must scrub password");
  }

  private UufiProcessor getProcessor() {
    return (UufiProcessor) UdmiServicePod.getComponent(UufiProcessor.class);
  }
}
