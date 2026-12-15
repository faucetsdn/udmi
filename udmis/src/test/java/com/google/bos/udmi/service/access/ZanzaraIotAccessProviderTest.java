package com.google.bos.udmi.service.access;

import static java.util.concurrent.CompletableFuture.completedFuture;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.google.bos.udmi.service.core.ReflectProcessor;
import com.google.bos.udmi.service.pod.UdmiServicePod;
import com.google.bos.udmi.service.support.ConnectionBroker;
import com.google.bos.udmi.service.support.DataRef;
import com.google.bos.udmi.service.support.IotDataProvider;
import com.google.bos.udmi.service.support.MosquittoBroker;
import com.google.bos.udmi.service.support.QueueFullException;
import java.lang.reflect.Field;
import java.util.AbstractMap.SimpleEntry;
import java.util.ArrayList;
import java.util.Collection;
import java.util.ConcurrentModificationException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import udmi.schema.CloudModel;
import udmi.schema.CloudModel.Auth_type;
import udmi.schema.CloudModel.ModelOperation;
import udmi.schema.Credential;
import udmi.schema.Credential.Key_format;
import udmi.schema.Envelope;
import udmi.schema.IotAccess;
import udmi.schema.Level;

class ZanzaraIotAccessProviderTest {

  private static final String TEST_REGISTRY = "test-reg";
  private static final String TEST_DEVICE = "test-dev";
  private static final String TEST_PASSWORD = "supersecret";
  private static final String CLIENT_ID = "/r/test-reg/d/test-dev";

  private Map<String, String> store;
  private IotDataProvider mockDatabase;
  private ZanzaraIotAccessProvider provider;
  private ConnectionBroker mockBroker;

  @BeforeEach
  void setUp() throws Exception {
    UdmiServicePod.resetForTest();
    store = new HashMap<>();
    mockDatabase = mock(IotDataProvider.class);
    when(mockDatabase.ref()).thenAnswer(inv -> new FakeDataRef(store));
    when(mockDatabase.listRegistries()).thenAnswer(inv -> {
      Set<String> regs = new TreeSet<>();
      for (String key : store.keySet()) {
        if (key.startsWith("r/")) {
          String sub = key.substring(2);
          int slashIdx = sub.indexOf('/');
          int colonIdx = sub.indexOf(':');
          int endIdx = slashIdx >= 0 && colonIdx >= 0
              ? Math.min(slashIdx, colonIdx)
              : Math.max(slashIdx, colonIdx);
          if (endIdx > 0) {
            regs.add(sub.substring(0, endIdx));
          }
        }
      }
      return regs;
    });
    UdmiServicePod.putComponent("database", () -> mockDatabase);

    ReflectProcessor mockReflect = mock(ReflectProcessor.class);
    UdmiServicePod.putComponent("reflect", () -> mockReflect);

    IotAccess iotAccess = new IotAccess();
    iotAccess.options = "enable, use_password=" + TEST_PASSWORD + ", disable_logging=true";
    provider = new ZanzaraIotAccessProvider(iotAccess);
    provider.activate();

    mockBroker = mock(ConnectionBroker.class);
    when(mockBroker.authorize(anyString(), any())).thenReturn(completedFuture(null));
    when(mockBroker.bindGateway(anyString(), anyString())).thenReturn(completedFuture(null));
    when(mockBroker.unbindGateway(anyString(), anyString())).thenReturn(completedFuture(null));

    Field brokerField = ZanzaraIotAccessProvider.class.getDeclaredField("broker");
    brokerField.setAccessible(true);
    brokerField.set(provider, mockBroker);
  }

  @AfterEach
  void tearDown() {
    if (provider != null) {
      provider.shutdown();
    }
    UdmiServicePod.resetForTest();
  }

  @Test
  void testAuthorizeWithCredentials() {
    CloudModel cloudModel = new CloudModel();
    cloudModel.operation = ModelOperation.CREATE;
    Credential credential = new Credential();
    credential.key_format = Key_format.RS_256;
    credential.key_data = "fake_key_data";
    cloudModel.credentials = List.of(credential);

    provider.modelDevice(TEST_REGISTRY, TEST_DEVICE, cloudModel, null);

    verify(mockBroker).authorize(eq(CLIENT_ID), eq(TEST_PASSWORD));
  }

  @Test
  void testAuthorizeWithAuthType() {
    CloudModel cloudModel = new CloudModel();
    cloudModel.operation = ModelOperation.CREATE;
    cloudModel.auth_type = Auth_type.RS_256;

    provider.modelDevice(TEST_REGISTRY, TEST_DEVICE, cloudModel, null);

    verify(mockBroker).authorize(eq(CLIENT_ID), eq(TEST_PASSWORD));
  }

  @Test
  void testAuthorizeWithQueueFullRetry() {
    CloudModel cloudModel = new CloudModel();
    cloudModel.operation = ModelOperation.CREATE;
    cloudModel.auth_type = Auth_type.RS_256;

    // Mock broker to throw QueueFullException then succeed
    when(mockBroker.authorize(eq(CLIENT_ID), eq(TEST_PASSWORD)))
        .thenThrow(new QueueFullException("Queue full"))
        .thenReturn(completedFuture(null));

    provider.modelDevice(TEST_REGISTRY, TEST_DEVICE, cloudModel, null);

    verify(mockBroker, times(2)).authorize(eq(CLIENT_ID), eq(TEST_PASSWORD));
  }

  @Test
  void testDoNotAuthorizeWithoutCredentialsOrAuthType() {
    CloudModel cloudModel = new CloudModel();
    cloudModel.operation = ModelOperation.CREATE;

    provider.modelDevice(TEST_REGISTRY, TEST_DEVICE, cloudModel, null);

    verifyNoInteractions(mockBroker);
  }

  @Test
  void testBindDevicesToGatewayNew() {
    store.put("r/test-reg/d/test-dev:num_id", "12345");
    CloudModel cloudModel = new CloudModel();
    cloudModel.operation = ModelOperation.BIND;
    cloudModel.functions_ver = 1;
    cloudModel.gateway = new udmi.schema.GatewayModel();
    cloudModel.gateway.proxy_ids = List.of("proxy-device-2");

    provider.modelDevice(TEST_REGISTRY, TEST_DEVICE, cloudModel, null);

    verify(mockBroker).bindGateway(
        eq("/r/test-reg/d/test-dev"),
        eq("/r/test-reg/d/proxy-device-2"));
    assertEquals("PROXIED", store.get("r/test-reg/d/proxy-device-2:resource_type"));
  }

  @Test
  void testModelProxiedDevice() {
    CloudModel cloudModel = new CloudModel();
    cloudModel.operation = ModelOperation.CREATE;
    cloudModel.resource_type = udmi.schema.CloudModel.Resource_type.PROXIED;

    provider.modelDevice(TEST_REGISTRY, TEST_DEVICE, cloudModel, null);

    assertEquals("PROXIED", store.get("r/test-reg/d/test-dev:resource_type"));
  }

  @Test
  void testUnbindDevicesFromGatewayNew() {
    store.put("r/test-reg/d/test-dev:num_id", "12345");
    CloudModel cloudModel = new CloudModel();
    cloudModel.operation = ModelOperation.UNBIND;
    cloudModel.functions_ver = 1;
    cloudModel.gateway = new udmi.schema.GatewayModel();
    cloudModel.gateway.proxy_ids = List.of("proxy-device-4");

    provider.modelDevice(TEST_REGISTRY, TEST_DEVICE, cloudModel, null);

    verify(mockBroker).unbindGateway(
        eq("/r/test-reg/d/test-dev"),
        eq("/r/test-reg/d/proxy-device-4"));
    assertEquals("DIRECT", store.get("r/test-reg/d/proxy-device-4:resource_type"));
  }

  @Test
  void testUpdateBoundDevicePreservesProxied() {
    store.put("r/test-reg/d/test-dev:bound_to", "test-gateway");
    store.put("r/test-reg/d/test-dev:bind_status", "bound");
    store.put("r/test-reg/d/test-dev:resource_type", "PROXIED");

    CloudModel updateModel = new CloudModel();
    updateModel.operation = ModelOperation.UPDATE;
    updateModel.resource_type = udmi.schema.CloudModel.Resource_type.DIRECT;

    provider.modelDevice(TEST_REGISTRY, TEST_DEVICE, updateModel, null);

    assertEquals("PROXIED", store.get("r/test-reg/d/test-dev:resource_type"));
  }

  @Test
  void testFetchLegacyBoundDeviceProjectsProxied() {
    store.put("r/test-reg/d/test-dev:bound_to", "test-gateway");
    store.put("r/test-reg/d/test-dev:bind_status", "bound");
    store.put("r/test-reg/d/test-dev:resource_type", "DIRECT");

    CloudModel fetched = provider.fetchDevice(TEST_REGISTRY, TEST_DEVICE);

    // Read projects PROXIED dynamically
    assertEquals(udmi.schema.CloudModel.Resource_type.PROXIED, fetched.resource_type);
    // Read is side-effect free: store was not mutated during read
    assertEquals("DIRECT", store.get("r/test-reg/d/test-dev:resource_type"));

    // Write operation (updateDevice) persists PROXIED to store
    CloudModel updateModel = new CloudModel();
    updateModel.operation = ModelOperation.UPDATE;
    provider.modelDevice(TEST_REGISTRY, TEST_DEVICE, updateModel, null);
    assertEquals("PROXIED", store.get("r/test-reg/d/test-dev:resource_type"));
  }

  @Test
  void testListDevicesBoundDeviceProjectsProxied() {
    store.put("r/test-reg/c/active:test-dev", "2026-08-03T10:00:00Z");
    store.put("r/test-reg/d/test-dev:bound_to", "test-gateway");
    store.put("r/test-reg/d/test-dev:bind_status", "bound");
    store.put("r/test-reg/d/test-dev:resource_type", "DIRECT");

    CloudModel listModel = provider.listDevices(TEST_REGISTRY, null);

    org.junit.jupiter.api.Assertions.assertNotNull(listModel.device_ids);
    CloudModel deviceModel = listModel.device_ids.get(TEST_DEVICE);
    org.junit.jupiter.api.Assertions.assertNotNull(deviceModel);
    assertEquals(udmi.schema.CloudModel.Resource_type.PROXIED, deviceModel.resource_type);
  }

  @Test
  void testBrokerAuthFalseNoInteractions() throws Exception {
    if (provider != null) {
      provider.shutdown();
    }
    IotAccess iotAccess = new IotAccess();
    iotAccess.options =
        "enable, use_password=" + TEST_PASSWORD + ", disable_logging=true, broker_auth=false";
    provider = new ZanzaraIotAccessProvider(iotAccess);
    provider.activate();

    ConnectionBroker authDisabledBroker = mock(ConnectionBroker.class);
    Field brokerField = ZanzaraIotAccessProvider.class.getDeclaredField("broker");
    brokerField.setAccessible(true);
    brokerField.set(provider, authDisabledBroker);

    CloudModel createModel = new CloudModel();
    createModel.operation = ModelOperation.CREATE;
    Credential credential = new Credential();
    credential.key_format = Key_format.RS_256;
    credential.key_data = "fake_key_data";
    createModel.credentials = List.of(credential);
    provider.modelDevice(TEST_REGISTRY, TEST_DEVICE, createModel, null);

    store.put("r/test-reg/d/test-dev:num_id", "12345");
    CloudModel bindModel = new CloudModel();
    bindModel.operation = ModelOperation.BIND;
    bindModel.functions_ver = 1;
    bindModel.gateway = new udmi.schema.GatewayModel();
    bindModel.gateway.proxy_ids = List.of("proxy-device-2");
    provider.modelDevice(TEST_REGISTRY, TEST_DEVICE, bindModel, null);

    CloudModel unbindModel = new CloudModel();
    unbindModel.operation = ModelOperation.UNBIND;
    unbindModel.functions_ver = 1;
    unbindModel.gateway = new udmi.schema.GatewayModel();
    unbindModel.gateway.proxy_ids = List.of("proxy-device-2");
    provider.modelDevice(TEST_REGISTRY, TEST_DEVICE, unbindModel, null);

    CloudModel blockModel = new CloudModel();
    blockModel.operation = ModelOperation.BLOCK;
    provider.modelDevice(TEST_REGISTRY, TEST_DEVICE, blockModel, null);

    CloudModel deleteModel = new CloudModel();
    deleteModel.operation = ModelOperation.DELETE;
    provider.modelDevice(TEST_REGISTRY, TEST_DEVICE, deleteModel, null);

    store.put("r/test-reg/d/gateway-1:resource_type", "GATEWAY");
    store.put("r/test-reg/d/gateway-1:num_id", "9999");
    store.put("r/test-reg/d/gateway-1/c/bound_devices:bound-dev-1", "bound");
    store.put("r/test-reg/d/bound-dev-1:bound_to", "gateway-1");
    store.put("r/test-reg/d/bound-dev-1:bind_status", "bound");
    store.put("r/test-reg/d/bound-dev-1:num_id", "8888");

    CloudModel deleteGatewayModel = new CloudModel();
    deleteGatewayModel.operation = ModelOperation.DELETE;
    provider.modelDevice(TEST_REGISTRY, "gateway-1", deleteGatewayModel, null);

    verifyNoInteractions(authDisabledBroker);
  }

  @Test
  void testDeleteDeviceWithoutNumIdInStore() {
    CloudModel cloudModel = new CloudModel();
    cloudModel.operation = ModelOperation.DELETE;

    CloudModel reply = provider.modelDevice(TEST_REGISTRY, TEST_DEVICE, cloudModel, null);
    assertEquals(ModelOperation.DELETE, reply.operation);
    String expectedNumId = ZanzaraIotAccessProvider.hashedDeviceId(TEST_REGISTRY, TEST_DEVICE);
    assertEquals(expectedNumId, reply.num_id);
  }

  @Test
  void testMosquittoDynsecMinIntervalMsOption() {
    IotAccess iotAccess = new IotAccess();
    iotAccess.options =
        "enable, use_password=" + TEST_PASSWORD
            + ", disable_logging=true, mosquitto_dynsec_min_interval_ms=500";
    ZanzaraIotAccessProvider customProvider = new ZanzaraIotAccessProvider(iotAccess);
    try {
      MosquittoBroker customBroker = (MosquittoBroker) customProvider.getBroker();
      assertEquals(500L, customBroker.getMinPublishIntervalMs());
    } finally {
      customProvider.shutdown();
    }
  }

  @Test
  void testMosquittoDynsecJitterRatioOption() {
    IotAccess iotAccess = new IotAccess();
    iotAccess.options =
        "enable, use_password=" + TEST_PASSWORD
            + ", disable_logging=true, mosquitto_dynsec_min_interval_ms=500"
            + ", mosquitto_dynsec_jitter_ratio=0.5";
    ZanzaraIotAccessProvider customProvider = new ZanzaraIotAccessProvider(iotAccess);
    try {
      MosquittoBroker customBroker = (MosquittoBroker) customProvider.getBroker();
      assertEquals(500L, customBroker.getMinPublishIntervalMs());
      assertEquals(0.5, customBroker.getJitterRatio());
    } finally {
      customProvider.shutdown();
    }
  }

  @Test
  void testModelRegistryAndGetRegistries() {
    CloudModel cloudModel = new CloudModel();
    cloudModel.operation = ModelOperation.CREATE;
    cloudModel.metadata = Map.of("location", "building-a");

    provider.modelRegistry(TEST_REGISTRY, null, cloudModel);

    Set<String> registries = provider.getRegistries();
    assertTrue(registries.contains(TEST_REGISTRY));
    assertEquals("building-a", provider.fetchRegistryMetadata(TEST_REGISTRY, "location"));
  }

  @Test
  void testModelDeviceAddsRegistryToGetRegistries() {
    CloudModel cloudModel = new CloudModel();
    cloudModel.operation = ModelOperation.CREATE;
    cloudModel.auth_type = Auth_type.RS_256;

    provider.modelDevice(TEST_REGISTRY, TEST_DEVICE, cloudModel, null);

    Set<String> registries = provider.getRegistries();
    assertTrue(registries.contains(TEST_REGISTRY));
  }

  @Test
  void testDeviceGuidPersistedOnCreateUpdateAndModify() {
    final String guid1 = "11111111-2222-3333-4444-555555555555";
    final String guid2 = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee";

    CloudModel createModel = new CloudModel();
    createModel.operation = ModelOperation.CREATE;
    createModel.metadata = Map.of(
        "udmi_metadata", "{\"system\":{\"guid\":\"" + guid1 + "\"}}");
    provider.modelDevice(TEST_REGISTRY, TEST_DEVICE, createModel, null);
    assertEquals(guid1, store.get("r/test-reg/d/test-dev:guid"));

    CloudModel updateModel = new CloudModel();
    updateModel.operation = ModelOperation.UPDATE;
    updateModel.metadata = Map.of(
        "udmi_metadata", "{\"system\":{\"guid\":\"" + guid2 + "\"}}");
    provider.modelDevice(TEST_REGISTRY, TEST_DEVICE, updateModel, null);
    assertEquals(guid2, store.get("r/test-reg/d/test-dev:guid"));

    CloudModel unrelatedModify = new CloudModel();
    unrelatedModify.operation = ModelOperation.MODIFY;
    unrelatedModify.metadata = Map.of("custom_attr", "custom_val");
    provider.modelDevice(TEST_REGISTRY, TEST_DEVICE, unrelatedModify, null);
    assertEquals(guid2, store.get("r/test-reg/d/test-dev:guid"));

    CloudModel clearGuidModify = new CloudModel();
    clearGuidModify.operation = ModelOperation.MODIFY;
    clearGuidModify.metadata = Map.of("udmi_metadata", "{\"system\":{}}");
    provider.modelDevice(TEST_REGISTRY, TEST_DEVICE, clearGuidModify, null);
    assertNull(store.get("r/test-reg/d/test-dev:guid"));
  }

  @Test
  void testMetadataKeyBytesDoesNotOverwriteAuthKey() {
    String existingPublicKey = "-----BEGIN PUBLIC KEY-----\nTEST_PUB_KEY\n-----END PUBLIC KEY-----";
    store.put("r/test-reg/d/test-dev:auth_key", existingPublicKey);
    store.put("r/test-reg/d/test-dev:auth_type", "RS256");

    CloudModel updateModel = new CloudModel();
    updateModel.operation = ModelOperation.UPDATE;
    updateModel.metadata = Map.of("key_bytes", "BASE64_PRIVATE_KEY_PKCS8_BYTES");
    updateModel.credentials = List.of();

    provider.modelDevice(TEST_REGISTRY, TEST_DEVICE, updateModel, null);

    assertEquals(existingPublicKey, store.get("r/test-reg/d/test-dev:auth_key"));

    CloudModel createModel = new CloudModel();
    createModel.operation = ModelOperation.CREATE;
    createModel.metadata = Map.of("key_bytes", "BASE64_PRIVATE_KEY_PKCS8_BYTES");
    createModel.credentials = List.of();

    provider.modelDevice(TEST_REGISTRY, "other-dev", createModel, null);

    assertNull(store.get("r/test-reg/d/other-dev:auth_key"));
  }

  @Test
  void testEventualConsistencyDesyncAndSync() {
    store.put(":registries", "REG-C");
    store.put("r/REG-B/d/dev-1:last_state", "{}");
    store.put("r/REG-A/d/dev-2:last_state", "{}");
    store.put("r/UDMI-REFLECT/d/REG-B:last_config", "{}");

    assertEquals(Set.of("REG-C"), provider.getRegistries());

    provider.syncRegistries();

    assertEquals(
        Set.of("REG-A", "REG-B", "REG-C", "UDMI-REFLECT"),
        provider.getRegistries());
    assertEquals(
        "REG-A,REG-B,REG-C,UDMI-REFLECT",
        store.get(":registries"));
  }

  @Test
  void testModelEmptyRegistryPersistsAndPreservesCreatedAt() {
    CloudModel createModel = new CloudModel();
    createModel.operation = ModelOperation.CREATE;

    provider.modelRegistry("EMPTY-REG", null, createModel);

    assertTrue(provider.getRegistries().contains("EMPTY-REG"));
    String initialCreatedAt = store.get("r/EMPTY-REG:created_at");
    assertNotNull(initialCreatedAt);

    store.put("r/EMPTY-REG:created_at", "2025-01-01T00:00:00Z");
    CloudModel updateModel = new CloudModel();
    updateModel.operation = ModelOperation.UPDATE;
    provider.modelRegistry("EMPTY-REG", null, updateModel);
    assertEquals("2025-01-01T00:00:00Z", store.get("r/EMPTY-REG:created_at"));

    CloudModel updateNewModel = new CloudModel();
    updateNewModel.operation = ModelOperation.UPDATE;
    provider.modelRegistry("EMPTY-UPDATE-REG", null, updateNewModel);
    assertTrue(provider.getRegistries().contains("EMPTY-UPDATE-REG"));
    assertNotNull(store.get("r/EMPTY-UPDATE-REG:created_at"));
  }

  @Test
  void testSaveStateAndUpdateConfigDoNotTrackRegistries() {
    provider.saveState("STATE-REG", "dev-1", "{\"timestamp\":\"2026-08-28T05:15:00Z\"}");
    assertFalse(provider.getRegistries().contains("STATE-REG"));

    Envelope configEnv = new Envelope();
    configEnv.deviceRegistryId = "CFG-REG";
    configEnv.deviceId = "dev-2";
    provider.updateConfig(configEnv, "{}", null);
    assertFalse(provider.getRegistries().contains("CFG-REG"));
  }

  @Test
  void testAddRegistryToDatabaseFailsFastOnError() {
    when(mockDatabase.ref())
        .thenThrow(new RuntimeException("Simulated etcd timeout"))
        .thenAnswer(inv -> new FakeDataRef(store));

    CloudModel cloudModel = new CloudModel();
    cloudModel.operation = ModelOperation.CREATE;

    assertThrows(RuntimeException.class,
        () -> provider.modelDevice("FAIL-REG", TEST_DEVICE, cloudModel, null));
    assertFalse(store.containsKey("r/FAIL-REG/c/active:" + TEST_DEVICE));
  }

  @Test
  void testAddRegistryToDatabaseRetriesOnCasContention() {
    AtomicInteger casCalls = new AtomicInteger();
    when(mockDatabase.ref()).thenAnswer(inv -> new FakeDataRef(store) {
      @Override
      public boolean updateIfMatch(String key, String expected, Map<String, String> puts,
          Set<String> deletes) {
        if ("registries".equals(key) && casCalls.getAndIncrement() == 0) {
          store.put(":registries", "CONCURRENT-REG");
          return false;
        }
        return super.updateIfMatch(key, expected, puts, deletes);
      }
    });

    CloudModel cloudModel = new CloudModel();
    cloudModel.operation = ModelOperation.CREATE;
    provider.modelRegistry("NEW-REG", null, cloudModel);

    assertEquals(2, casCalls.get());
    assertEquals(Set.of("CONCURRENT-REG", "NEW-REG"), provider.getRegistries());
    assertEquals("CONCURRENT-REG,NEW-REG", store.get(":registries"));
  }

  @Test
  void testSyncRegistriesRetriesOnCasContention() {
    store.put(":registries", "REG-A");
    store.put("r/REG-B:created_at", "2026-08-28T00:00:00Z");

    AtomicInteger casCalls = new AtomicInteger();
    when(mockDatabase.ref()).thenAnswer(inv -> new FakeDataRef(store) {
      @Override
      public boolean updateIfMatch(String key, String expected, Map<String, String> puts,
          Set<String> deletes) {
        if ("registries".equals(key) && casCalls.getAndIncrement() == 0) {
          store.put(":registries", "REG-A,REG-CONCURRENT");
          return false;
        }
        return super.updateIfMatch(key, expected, puts, deletes);
      }
    });

    provider.syncRegistries();

    assertEquals(2, casCalls.get());
    assertEquals(Set.of("REG-A", "REG-B", "REG-CONCURRENT"), provider.getRegistries());
    assertEquals("REG-A,REG-B,REG-CONCURRENT", store.get(":registries"));
  }

  @Test
  void testSyncRegistriesFailsWhenCasRetriesExhausted() {
    store.put("r/REG-B:created_at", "2026-08-28T00:00:00Z");

    when(mockDatabase.ref()).thenAnswer(inv -> new FakeDataRef(store) {
      @Override
      public boolean updateIfMatch(String key, String expected, Map<String, String> puts,
          Set<String> deletes) {
        if ("registries".equals(key)) {
          return false;
        }
        return super.updateIfMatch(key, expected, puts, deletes);
      }
    });

    RuntimeException ex = assertThrows(RuntimeException.class, () -> provider.syncRegistries());
    assertTrue(ex.getCause() instanceof ConcurrentModificationException);
  }

  @Test
  void testSyncRegistriesPropagatesListFailureAndRecovers() {
    store.put("r/RECOVER-REG:created_at", "2026-08-28T00:00:00Z");
    when(mockDatabase.listRegistries())
        .thenThrow(new RuntimeException("Transient etcd outage"))
        .thenReturn(Set.of("RECOVER-REG"));

    assertThrows(RuntimeException.class, () -> provider.syncRegistries());
    assertTrue(provider.getRegistries().isEmpty());

    provider.syncRegistries();
    assertEquals(Set.of("RECOVER-REG"), provider.getRegistries());
  }

  @Test
  void testSyncRegistriesIsNoOpWhenAlreadySynced() {
    store.put(":registries", "REG-A,REG-B");
    store.put("r/REG-A:created_at", "2026-08-28T00:00:00Z");
    store.put("r/REG-B:created_at", "2026-08-28T00:00:00Z");

    AtomicInteger casCalls = new AtomicInteger();
    when(mockDatabase.ref()).thenAnswer(inv -> new FakeDataRef(store) {
      @Override
      public boolean updateIfMatch(String key, String expected, Map<String, String> puts,
          Set<String> deletes) {
        casCalls.incrementAndGet();
        return super.updateIfMatch(key, expected, puts, deletes);
      }
    });

    provider.syncRegistries();
    assertEquals(0, casCalls.get());
  }

  @Test
  void testSyncRegistriesRepairsExternalResetDespiteKnownCache() {
    CloudModel cloudModel = new CloudModel();
    cloudModel.operation = ModelOperation.CREATE;
    provider.modelRegistry("CACHED-REG", null, cloudModel);
    assertEquals(Set.of("CACHED-REG"), provider.getRegistries());

    store.remove(":registries");
    assertTrue(provider.getRegistries().isEmpty());

    provider.syncRegistries();
    assertEquals(Set.of("CACHED-REG"), provider.getRegistries());
    assertEquals("CACHED-REG", store.get(":registries"));
  }

  @Test
  void testFetchAbsentDeviceReturnsNull() {
    assertNull(provider.fetchDevice(TEST_REGISTRY, "MISSING-99"),
        "fetchDevice must return null when device has no stored properties");
  }

  @Test
  void testUpdateConfigFirstWriteAssertsKeyAbsence() {
    Envelope env = new Envelope();
    env.deviceRegistryId = TEST_REGISTRY;
    env.deviceId = TEST_DEVICE;

    // First write with prevVersion == null succeeds when key is absent -> version becomes 1
    provider.updateConfig(env, "{\"version\":\"1.5.7\"}", null);
    assertEquals("1", store.get("r/test-reg/d/test-dev:config_ver"));

    // Concurrent first write with prevVersion == null must fail CAS when version 1 already exists
    RuntimeException ex = assertThrows(RuntimeException.class,
        () -> provider.updateConfig(env, "{\"version\":\"1.5.7\",\"stale\":true}", null));
    assertTrue(ex.getCause() instanceof ConcurrentModificationException,
        "Expected ConcurrentModificationException cause, got: " + ex.getCause());
  }

  private ZanzaraIotAccessProvider createLogCapturingProvider(List<Entry<Level, String>> logs) {
    IotAccess iotAccess = new IotAccess();
    iotAccess.options = "enable, use_password=" + TEST_PASSWORD + ", disable_logging=true";
    ZanzaraIotAccessProvider capturingProvider = new ZanzaraIotAccessProvider(iotAccess) {
      @Override
      public void output(Level level, String message) {
        logs.add(new SimpleEntry<>(level, message));
        super.output(level, message);
      }
    };
    capturingProvider.configUpdateBackoffMs = 0;
    capturingProvider.activate();
    return capturingProvider;
  }

  private Envelope makeTestConfigEnvelope() {
    Envelope envelope = new Envelope();
    envelope.deviceRegistryId = TEST_REGISTRY;
    envelope.deviceId = TEST_DEVICE;
    return envelope;
  }

  @Test
  void testModifyConfigLogsReasonOnTransientLowLevelError() {
    List<Entry<Level, String>> logs = new ArrayList<>();
    ZanzaraIotAccessProvider capturingProvider = createLogCapturingProvider(logs);
    try {
      AtomicInteger attempts = new AtomicInteger();
      when(mockDatabase.ref()).thenAnswer(inv -> new FakeDataRef(store) {
        @Override
        public boolean updateIfMatch(String matchKey, String expectedValue,
            Map<String, String> puts, Set<String> deletes) {
          if (attempts.getAndIncrement() == 0) {
            throw new IllegalStateException("Simulated etcd leader election");
          }
          return super.updateIfMatch(matchKey, expectedValue, puts, deletes);
        }
      });

      String result = capturingProvider.modifyConfig(
          makeTestConfigEnvelope(), prev -> "{\"version\":1}");

      assertEquals("{\"version\":1}", result);
      assertEquals(2, attempts.get());
      List<String> warnings = logs.stream()
          .filter(e -> e.getKey() == Level.WARNING)
          .map(Entry::getValue)
          .toList();
      assertEquals(1, warnings.size());
      assertTrue(warnings.get(0).contains("Error modifying config for test-reg/test-dev"));
      assertTrue(warnings.get(0).contains("remaining retries 9"));
      assertTrue(warnings.get(0).contains("Simulated etcd leader election"));
      assertTrue(logs.stream().noneMatch(e -> e.getKey() == Level.ERROR));
    } finally {
      capturingProvider.shutdown();
    }
  }

  @Test
  void testModifyConfigLogsReasonOnPersistentLowLevelError() {
    List<Entry<Level, String>> logs = new ArrayList<>();
    ZanzaraIotAccessProvider capturingProvider = createLogCapturingProvider(logs);
    try {
      when(mockDatabase.ref()).thenAnswer(inv -> new FakeDataRef(store) {
        @Override
        public boolean updateIfMatch(String matchKey, String expectedValue,
            Map<String, String> puts, Set<String> deletes) {
          throw new IllegalStateException("Simulated etcd storage quota exceeded");
        }
      });

      RuntimeException ex = assertThrows(RuntimeException.class,
          () -> capturingProvider.modifyConfig(makeTestConfigEnvelope(), prev -> "{}"));

      assertTrue(ex.getMessage().contains("Maximum config retry count exceeded"));
      assertNotNull(ex.getCause());
      assertNotNull(ex.getCause().getCause());
      assertEquals("Simulated etcd storage quota exceeded", ex.getCause().getCause().getMessage());

      List<String> warnings = logs.stream()
          .filter(e -> e.getKey() == Level.WARNING)
          .map(Entry::getValue)
          .toList();
      assertEquals(10, warnings.size());
      assertTrue(warnings.stream().allMatch(
          msg -> msg.contains("Error modifying config for test-reg/test-dev")
              && msg.contains("Simulated etcd storage quota exceeded")));

      List<String> errors = logs.stream()
          .filter(e -> e.getKey() == Level.ERROR)
          .map(Entry::getValue)
          .toList();
      assertEquals(1, errors.size());
      assertTrue(errors.get(0).contains("Failed modifying config for test-reg/test-dev"));
      assertTrue(errors.get(0).contains("Simulated etcd storage quota exceeded"));
    } finally {
      capturingProvider.shutdown();
    }
  }

  @Test
  void testModifyConfigLogsReasonOnCasConflictAndFetchError() {
    List<Entry<Level, String>> logs = new ArrayList<>();
    ZanzaraIotAccessProvider capturingProvider = createLogCapturingProvider(logs);
    try {
      AtomicInteger fetchAttempts = new AtomicInteger();
      AtomicInteger casAttempts = new AtomicInteger();
      when(mockDatabase.ref()).thenAnswer(inv -> new FakeDataRef(store) {
        @Override
        public Map<String, String> entries() {
          if (fetchAttempts.getAndIncrement() == 0) {
            throw new IllegalStateException("Simulated etcd connection refused");
          }
          return super.entries();
        }

        @Override
        public boolean updateIfMatch(String matchKey, String expectedValue,
            Map<String, String> puts, Set<String> deletes) {
          if (casAttempts.getAndIncrement() == 0) {
            return false;
          }
          return super.updateIfMatch(matchKey, expectedValue, puts, deletes);
        }
      });

      String result = capturingProvider.modifyConfig(
          makeTestConfigEnvelope(), prev -> "{\"ok\":true}");

      assertEquals("{\"ok\":true}", result);
      List<String> warnings = logs.stream()
          .filter(e -> e.getKey() == Level.WARNING)
          .map(Entry::getValue)
          .toList();
      assertEquals(2, warnings.size());
      assertTrue(warnings.get(0).contains("While handling fetchConfig test-reg/test-dev"));
      assertTrue(warnings.get(0).contains("Simulated etcd connection refused"));
      assertTrue(warnings.get(1).contains("Concurrent modification of config version"));
    } finally {
      capturingProvider.shutdown();
    }
  }

  @Test
  void testGatewayFetchUsesPartialBoundDeviceLookupsWithoutParsingMetadata() {
    String gwId = "test-gateway";
    store.put("r/test-reg/d/" + gwId + ":resource_type", "GATEWAY");
    store.put("r/test-reg/d/" + gwId + "/c/bound_devices:" + TEST_DEVICE, "bound");
    store.put("r/test-reg/d/" + TEST_DEVICE + ":bound_to", gwId);
    store.put("r/test-reg/d/" + TEST_DEVICE + ":bind_status", "bound");
    store.put("r/test-reg/d/" + TEST_DEVICE + ":resource_type", "PROXIED");
    // Unparseable metadata_str would fail full fetchDevice(), proving listBoundDevices uses
    // fetchDevicePartial() and does not deserialize bound device metadata blobs.
    store.put("r/test-reg/d/" + TEST_DEVICE + ":metadata_str", "NOT_VALID_JSON");

    CloudModel gateway = provider.fetchDevice(TEST_REGISTRY, gwId);

    assertNotNull(gateway.gateway);
    assertEquals(List.of(TEST_DEVICE), gateway.gateway.proxy_ids);
  }

  @Test
  void testGatewayFetchStillRejectsBoundGatewayDevice() {
    String gwId = "test-gateway";
    String nestedGwId = "nested-gateway";
    store.put("r/test-reg/d/" + gwId + ":resource_type", "GATEWAY");
    store.put("r/test-reg/d/" + gwId + "/c/bound_devices:" + nestedGwId, "bound");
    store.put("r/test-reg/d/" + nestedGwId + ":bound_to", gwId);
    store.put("r/test-reg/d/" + nestedGwId + ":bind_status", "bound");
    store.put("r/test-reg/d/" + nestedGwId + ":resource_type", "GATEWAY");

    IllegalStateException err = assertThrows(IllegalStateException.class,
        () -> provider.fetchDevice(TEST_REGISTRY, gwId));
    assertTrue(err.getMessage().contains("Gateways found in gateway lookup of " + gwId));
  }

  @Test
  void testListDevicesSkipsDeviceWithEmptyPropertiesMap() {
    store.put("r/test-reg/c/active:" + TEST_DEVICE, "2026-08-03T10:00:00Z");
    store.put("r/test-reg/d/" + TEST_DEVICE + ":resource_type", "DIRECT");
    // Listed in active collection, but has no stored device properties (entries() returns {}).
    store.put("r/test-reg/c/active:MISSING-DEV", "2026-08-03T10:00:00Z");

    CloudModel listModel = provider.listDevices(TEST_REGISTRY, null);

    assertNotNull(listModel.device_ids);
    assertTrue(listModel.device_ids.containsKey(TEST_DEVICE));
    assertFalse(listModel.device_ids.containsKey("MISSING-DEV"),
        "fetchDevicePartial must return null for empty properties map");
  }

  @Test
  void testPartialAndBoundDeviceLookupsUseTargetedGetEntriesWithoutLoadingBlobs() {
    String gwId = "test-gateway";
    store.put("r/test-reg/c/active:" + TEST_DEVICE, "2026-08-03T10:00:00Z");
    store.put("r/test-reg/d/" + gwId + ":resource_type", "GATEWAY");
    store.put("r/test-reg/d/" + gwId + "/c/bound_devices:" + TEST_DEVICE, "bound");
    store.put("r/test-reg/d/" + TEST_DEVICE + ":bound_to", gwId);
    store.put("r/test-reg/d/" + TEST_DEVICE + ":bind_status", "bound");
    store.put("r/test-reg/d/" + TEST_DEVICE + ":resource_type", "PROXIED");
    store.put("r/test-reg/d/" + TEST_DEVICE + ":metadata_str", "NOT_VALID_JSON");
    store.put("r/test-reg/d/" + TEST_DEVICE + ":last_config", "{\"huge\":true}");
    store.put("r/test-reg/d/" + TEST_DEVICE + ":last_state", "{\"huge\":true}");

    List<String> fullEntriesCalls = new ArrayList<>();
    List<Collection<String>> targetedKeyBatches = new ArrayList<>();
    when(mockDatabase.ref()).thenAnswer(inv -> new FakeDataRef(store) {
      @Override
      public Map<String, String> entries() {
        if (TEST_DEVICE.equals(deviceId) && collection == null) {
          fullEntriesCalls.add(deviceId);
        }
        return super.entries();
      }

      @Override
      public Map<String, String> getEntries(Collection<String> keys) {
        if (TEST_DEVICE.equals(deviceId) && collection == null) {
          targetedKeyBatches.add(List.copyOf(keys));
        }
        return super.getEntries(keys);
      }
    });

    CloudModel listModel = provider.listDevices(TEST_REGISTRY, null);
    assertNotNull(listModel.device_ids.get(TEST_DEVICE));
    assertEquals(1, targetedKeyBatches.size(),
        "listDevices should perform one targeted getEntries call per device");

    CloudModel gateway = provider.fetchDevice(TEST_REGISTRY, gwId);
    assertNotNull(gateway.gateway);
    assertEquals(List.of(TEST_DEVICE), gateway.gateway.proxy_ids);
    assertEquals(2, targetedKeyBatches.size(),
        "listBoundDevices should perform one targeted getEntries call per bound candidate");
    assertTrue(fullEntriesCalls.isEmpty(),
        "partial and bound device lookups must not call full entries() on device ref");
    for (Collection<String> keys : targetedKeyBatches) {
      assertFalse(keys.contains("metadata_str"), "must not fetch metadata_str");
      assertFalse(keys.contains("last_config"), "must not fetch last_config");
      assertFalse(keys.contains("last_state"), "must not fetch last_state");
    }
  }

  class FakeDataRef extends DataRef {
    private final Map<String, String> data;

    public FakeDataRef(Map<String, String> data) {
      this.data = data;
    }

    private String getKeyPath(String key) {
      return (registryId != null ? "r/" + registryId : "")
          + (deviceId != null ? "/d/" + deviceId : "")
          + (collection != null ? "/c/" + collection : "")
          + ":"
          + key;
    }

    @Override
    public void delete(String key) {
      data.remove(getKeyPath(key));
    }

    @Override
    public Map<String, String> entries() {
      String prefix = getKeyPath("");
      Map<String, String> res = new HashMap<>();
      for (Map.Entry<String, String> entry : data.entrySet()) {
        if (entry.getKey().startsWith(prefix)) {
          res.put(entry.getKey().substring(prefix.length()), entry.getValue());
        }
      }
      return res;
    }

    @Override
    public String get(String key) {
      return data.get(getKeyPath(key));
    }

    @Override
    public AutoCloseable lock() {
      return () -> {};
    }

    @Override
    public void put(String key, String value) {
      data.put(getKeyPath(key), value);
    }

    @Override
    public void update(Map<String, String> puts, Set<String> deletes) {
      if (puts != null) {
        puts.forEach(this::put);
      }
      if (deletes != null) {
        deletes.forEach(this::delete);
      }
    }

    @Override
    public boolean updateIfMatch(String matchKey, String expectedValue, Map<String, String> puts,
        Set<String> deletes) {
      String current = get(matchKey);
      if ((expectedValue == null && current == null)
          || (expectedValue != null && expectedValue.equals(current))) {
        update(puts, deletes);
        return true;
      }
      return false;
    }
  }
}
