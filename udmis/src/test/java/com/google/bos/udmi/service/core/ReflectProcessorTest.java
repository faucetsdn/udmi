package com.google.bos.udmi.service.core;

import static com.google.bos.udmi.service.core.ProcessorBase.FUNCTIONS_VERSION_MAX;
import static com.google.bos.udmi.service.core.ProcessorBase.FUNCTIONS_VERSION_MIN;
import static com.google.bos.udmi.service.messaging.impl.MessagePipeTestBase.REFLECT_REGISTRY;
import static com.google.udmi.util.GeneralUtils.encodeBase64;
import static com.google.udmi.util.JsonUtil.convertToStrict;
import static com.google.udmi.util.JsonUtil.stringify;
import static com.google.udmi.util.JsonUtil.toMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.notNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.bos.udmi.service.messaging.impl.MessageBase.Bundle;
import com.google.bos.udmi.service.messaging.impl.MessagePipeTestBase;
import com.google.bos.udmi.service.pod.ContainerBase;
import com.google.common.collect.ImmutableMap;
import com.google.udmi.util.JsonUtil;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.function.Function;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import udmi.schema.CloudModel;
import udmi.schema.CloudModel.ModelOperation;
import udmi.schema.CloudModel.Resource_type;
import udmi.schema.Envelope;
import udmi.schema.Envelope.SubFolder;
import udmi.schema.Envelope.SubType;
import udmi.schema.Level;
import udmi.schema.SetupUdmiState;
import udmi.schema.UdmiConfig;
import udmi.schema.UdmiState;

/**
 * Tests for the reflect processor function.
 */
public class ReflectProcessorTest extends ProcessorTestBase {

  public final String transactionId = Long.toString(System.currentTimeMillis());

  private void activeTestInstance(Runnable action) {
    verify(provider, times(1)).activate();
    verify(provider, times(0)).shutdown();
    action.run();
    terminateAndWait();
    verify(provider, times(1)).activate();
    verify(provider, times(1)).shutdown();
  }

  @NotNull
  private Envelope makeEnvelope(SubType subType, SubFolder subFolder) {
    Envelope envelope = new Envelope();
    envelope.subType = subType;
    envelope.subFolder = subFolder;
    envelope.projectId = TEST_NAMESPACE;
    envelope.deviceId = TEST_REGISTRY;
    envelope.deviceRegistryId = REFLECT_REGISTRY;
    return envelope;
  }

  private Bundle makeModelBundle(CloudModel model) {
    Envelope reflect = makeTestEnvelope(false);
    reflect.transactionId = transactionId;
    reflect.subType = SubType.MODEL;
    reflect.payload = encodeBase64(stringify(model));
    return new Bundle(makeEnvelope(SubType.MODEL, SubFolder.UDMI), reflect);
  }

  private Bundle makeUdmiStateBundle(boolean asError) {
    return new Bundle(makeEnvelope(null, null), makeUdmiStateMessage(asError));
  }

  @NotNull
  private Object makeUdmiStateMessage(boolean asError) {
    UdmiState udmiState = new UdmiState();
    udmiState.setup = new SetupUdmiState();
    udmiState.setup.user = TEST_USER;
    udmiState.timestamp = TEST_TIMESTAMP;
    return asError ? udmiState : ImmutableMap.of(SubFolder.UDMI.value(), udmiState);
  }

  private void validateUdmiConfig(UdmiConfig config) {
    assertEquals(FUNCTIONS_VERSION_MIN, config.setup.functions_min, "min func version");
    assertEquals(FUNCTIONS_VERSION_MAX, config.setup.functions_max, "min func version");
    assertEquals(TEST_USER, config.setup.deployed_by, "deployed by user");
    assertEquals(TEST_TIMESTAMP, config.setup.deployed_at, "deployed at time");
  }

  /**
   * Test that the basic udmi-reflect state/config handshake works. When a client connects it
   * updates the state of the device entry, which then should trigger the underlying logic to output
   * an updated config message.
   */
  @Test
  public void initialInitExchange() {
    activeTestInstance(() -> getReverseDispatcher().publish(makeUdmiStateBundle(false)));

    assertEquals(0, getExceptionCount(), "exception count");
    assertEquals(1, getDefaultCount(), "default handler count");

    @SuppressWarnings("rawtypes")
    ArgumentCaptor<Function> configCaptor = ArgumentCaptor.forClass(Function.class);

    //noinspection unchecked
    verify(provider, times(1)).modifyConfig(
        any(Envelope.class),
        (Function<Entry<Long, String>, String>) configCaptor.capture());

    // @SuppressWarnings("unchecked")
    String newConfig = (String) configCaptor.getValue().apply(null);

    Map<String, Object> stringObjectMap = toMap(newConfig);
    UdmiConfig udmi =
        convertToStrict(UdmiConfig.class, stringObjectMap.get(SubFolder.UDMI.value()));
    validateUdmiConfig(udmi);
  }

  private ReflectProcessor reflectProcessor;

  /**
   * Initialize a reflector instance, using the appropriate reflection registry.
   */
  @BeforeEach
  public void initializeInstance() {
    MessagePipeTestBase.useReflectRegistry = true;
    reflectProcessor = initializeTestInstance(ReflectProcessor.class);
    MessagePipeTestBase.useReflectRegistry = false;
  }

  /**
   * Test reflector initial state/config exchange sequence with an invalid bundle.
   */
  @Test
  public void invalidInitExchange() {
    // This bundle is invalid because the envelope has no payload, so expect an error.
    activeTestInstance(() -> getReverseDispatcher().publish(makeUdmiStateBundle(true)));

    ArgumentCaptor<String> commandCaptor = ArgumentCaptor.forClass(String.class);
    verify(provider, times(1)).sendCommand(any(Envelope.class), eq(SubFolder.UDMI),
        commandCaptor.capture());
    List<String> allValues = commandCaptor.getAllValues();
    assertEquals(1, allValues.size(), "Expected one sent commands");
    Envelope errorEnvelope = JsonUtil.fromStringStrict(Envelope.class, allValues.get(0));
    assertEquals(SubFolder.ERROR, errorEnvelope.subFolder, "expected error response");
  }

  @Test
  public void modelDeviceTest() {
    CloudModel returnModel = new CloudModel();
    returnModel.operation = ModelOperation.CREATE;
    returnModel.resource_type = Resource_type.DIRECT;
    when(provider.modelDevice(anyString(), anyString(), notNull(), any())).thenReturn(returnModel);

    CloudModel requestModel = new CloudModel();
    requestModel.operation = ModelOperation.BIND;
    requestModel.resource_type = Resource_type.DIRECT;
    activeTestInstance(() -> getReverseDispatcher().publish(makeModelBundle(requestModel)));
    verify(provider, times(1)).modelDevice(eq(TEST_REGISTRY), eq(TEST_DEVICE),
        eq(requestModel), any());

    ArgumentCaptor<String> commandCaptor = ArgumentCaptor.forClass(String.class);
    verify(provider, times(1)).sendCommand(
        any(Envelope.class), eq(SubFolder.UDMI), commandCaptor.capture());
    Envelope envelope = JsonUtil.fromStringStrict(Envelope.class, commandCaptor.getValue());
    assertEquals(transactionId, envelope.transactionId);
  }

  @Test
  public void modelRegistryUpdateTest() {
    CloudModel requestModel = new CloudModel();
    requestModel.operation = ModelOperation.UPDATE;
    requestModel.resource_type = Resource_type.REGISTRY;
    activeTestInstance(() -> getReverseDispatcher().publish(makeModelBundle(requestModel)));
    verify(provider, times(1)).modelRegistry(eq(TEST_REGISTRY), any(),
        eq(requestModel));
  }

  @Test
  public void updateAwarenessPayloadLogging() {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    PrintStream originalOut = System.out;
    try {
      System.setOut(new PrintStream(out));
      ContainerBase.setLogLevel(Level.DEBUG);
      Envelope env = new Envelope();
      env.deviceRegistryId = "test_reg";
      env.deviceId = "test_dev";
      UdmiState state = new UdmiState();
      state.source = "secret_tester_source";
      reflectProcessor.updateAwareness(env, state);
      String logOutput = out.toString();
      assertFalse(logOutput.contains("secret_tester_source"),
          "UdmiState payload should not be logged at DEBUG level");
      out.reset();
      ContainerBase.setLogLevel(Level.TRACE);
      reflectProcessor.updateAwareness(env, state);
      logOutput = out.toString();
      assertTrue(logOutput.contains("secret_tester_source"),
          "UdmiState payload should be logged at TRACE level");
    } finally {
      System.setOut(originalOut);
    }
  }

  @Test
  public void modelDevicePropagatesDeviceGuidTest() {
    final String expectedGuid = "11111111-2222-3333-4444-555555555555";
    CloudModel returnModel = new CloudModel();
    returnModel.operation = ModelOperation.CREATE;
    returnModel.resource_type = Resource_type.DIRECT;
    when(provider.modelDevice(anyString(), anyString(), notNull(), any())).thenReturn(returnModel);

    CloudModel requestModel = new CloudModel();
    requestModel.operation = ModelOperation.CREATE;
    requestModel.resource_type = Resource_type.DIRECT;
    requestModel.metadata = ImmutableMap.of(
        "udmi_metadata", "{\"system\":{\"guid\":\"" + expectedGuid + "\"}}");

    activeTestInstance(() -> getReverseDispatcher().publish(makeModelBundle(requestModel)));
    assertEquals(1, capturedEnvelopes.size(), "expected one ModelUpdate published");
    assertEquals(expectedGuid, capturedEnvelopes.get(0).deviceGuid);
  }

  @Test
  @SuppressWarnings("unchecked")
  public void subSetKeyPartialConfigMergeClearsReflectedSubSetKeyTest() {
    final String[] storedConfig = {
        stringify(Map.of(
            "version", TEST_VERSION,
            "pointset", Map.of("points", Map.of("other_pt", Map.of("set_value", 5)))))
    };
    when(provider.modifyConfig(any(Envelope.class), any(Function.class))).thenAnswer(inv -> {
      Function<Entry<Long, String>, String> munger = inv.getArgument(1);
      String updated = munger.apply(new java.util.AbstractMap.SimpleEntry<>(1L, storedConfig[0]));
      if (updated != null) {
        storedConfig[0] = updated;
      }
      return updated;
    });

    Envelope reflect = makeTestEnvelope(false);
    reflect.transactionId = transactionId;
    reflect.subType = SubType.CONFIG;
    reflect.subFolder = SubFolder.POINTSET;
    reflect.subSetKey = "zone_temp";
    reflect.payload = encodeBase64(stringify(Map.of("set_value", 25)));
    Bundle bundle = new Bundle(makeEnvelope(SubType.CONFIG, SubFolder.UDMI), reflect);

    activeTestInstance(() -> getReverseDispatcher().publish(bundle));

    Map<String, Object> points = (Map<String, Object>)
        ((Map<String, Object>) toMap(storedConfig[0]).get("pointset")).get("points");
    assertEquals(Map.of("set_value", 5), points.get("other_pt"));
    assertEquals(Map.of("set_value", 25), points.get("zone_temp"));
    assertEquals(0, captured.size(),
        "Partial subSetKey config should not propagate bogus PointsetConfig on internal bus");

    ArgumentCaptor<String> cmdCaptor = ArgumentCaptor.forClass(String.class);
    verify(provider, times(2)).sendCommand(any(Envelope.class), eq(SubFolder.UDMI),
        cmdCaptor.capture());
    Map<String, Object> reflectedUpdate = cmdCaptor.getAllValues().stream()
        .map(JsonUtil::toMap)
        .filter(m -> "update".equals(m.get("subFolder")))
        .findFirst()
        .orElseThrow();
    assertNull(reflectedUpdate.get("subSetKey"),
        "UDMI-REFLECT config/update must clear subSetKey");
  }

  @Test
  @SuppressWarnings("unchecked")
  public void reflectedConfigWithoutDeviceIdFailsFastTest() {
    Envelope reflect = makeTestEnvelope(false);
    reflect.deviceId = null;
    reflect.transactionId = transactionId;
    reflect.subType = SubType.CONFIG;
    reflect.subFolder = SubFolder.POINTSET;
    reflect.subSetKey = "zone_temp";
    reflect.payload = encodeBase64(stringify(Map.of("set_value", 25)));
    Bundle bundle = new Bundle(makeEnvelope(SubType.CONFIG, SubFolder.UDMI), reflect);

    activeTestInstance(() -> getReverseDispatcher().publish(bundle));

    verify(provider, never()).modifyConfig(any(Envelope.class), any(Function.class));
    assertEquals(0, captured.size(),
        "Config without deviceId must not propagate to internal bus");
    ArgumentCaptor<String> cmdCaptor = ArgumentCaptor.forClass(String.class);
    verify(provider, times(1)).sendCommand(any(Envelope.class), eq(SubFolder.UDMI),
        cmdCaptor.capture());
    Envelope errEnv = JsonUtil.fromStringStrict(Envelope.class, cmdCaptor.getValue());
    assertEquals(SubFolder.ERROR, errEnv.subFolder,
        "Expected error response when reflected config omits deviceId");
    assertTrue(cmdCaptor.getValue().contains("Config change requires deviceId")
            || new String(java.util.Base64.getDecoder().decode(errEnv.payload))
                .contains("Config change requires deviceId"),
        "Expected deviceId precondition message in error response");
  }
}
