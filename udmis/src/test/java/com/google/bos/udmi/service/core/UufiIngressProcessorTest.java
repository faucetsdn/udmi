package com.google.bos.udmi.service.core;

import static com.google.bos.udmi.service.pod.UdmiServicePod.UDMI_VERSION;
import static com.google.udmi.util.JsonUtil.stringify;
import static com.google.udmi.util.JsonUtil.toMap;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.bos.udmi.service.access.IotAccessProvider.ConfigUpdateResult;
import com.google.bos.udmi.service.core.UufiAuthenticator.JwksResponse;
import com.google.bos.udmi.service.messaging.MessageDispatcher;
import com.google.bos.udmi.service.messaging.impl.LocalMessagePipe;
import com.google.bos.udmi.service.messaging.impl.MessageBase.Bundle;
import com.google.bos.udmi.service.messaging.impl.MessageDispatcherImpl;
import com.google.bos.udmi.service.pod.ContainerBase;
import com.google.bos.udmi.service.pod.UdmiServicePod;
import com.google.udmi.util.JsonUtil;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.AbstractMap.SimpleEntry;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import udmi.schema.Category;
import udmi.schema.CloudModel;
import udmi.schema.EndpointConfiguration;
import udmi.schema.EndpointConfiguration.Protocol;
import udmi.schema.Envelope;
import udmi.schema.Envelope.SubFolder;
import udmi.schema.Envelope.SubType;
import udmi.schema.Level;

/**
 * Unit tests for {@link UufiIngressProcessor} covering the locked v3 UUFI wire contract.
 */
public class UufiIngressProcessorTest extends ProcessorTestBase {

  private static final String REG = "ZZ-TRI-FECTA";
  private static final String DEV = "AHU-1";
  private static final String TS = "2026-12-05T10:00:00Z";
  private static final String CLIENT_PRINCIPAL = "client_1";
  private static final String PS_PRINCIPAL = "app-ctrl@proj.iam.gserviceaccount.com";
  private static final String TEST_AUDIENCE = "uufi://test";
  private static final String TEST_KID = "test-kid-1";
  private static final Instant TEST_NOW = Instant.parse("2026-12-05T10:00:00Z");
  private static final KeyPair TEST_KEY_PAIR = generateTestKeyPair();
  private static final UufiAuthenticator TEST_AUTH = createTestAuthenticator();

  private static KeyPair generateTestKeyPair() {
    try {
      KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
      gen.initialize(2048);
      return gen.generateKeyPair();
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  private static UufiAuthenticator createTestAuthenticator() {
    try {
      String jwks = UufiAuthenticatorTest.toJwksJson(List.of(
          UufiAuthenticatorTest.toPublicJwk(TEST_KID, (RSAPublicKey) TEST_KEY_PAIR.getPublic())));
      Path jwksDir = Files.createTempDirectory("uufi_ingress_test_jwks");
      jwksDir.toFile().deleteOnExit();
      Path clientFile = jwksDir.resolve(CLIENT_PRINCIPAL + ".jwks.json");
      Files.writeString(clientFile, jwks);
      clientFile.toFile().deleteOnExit();
      return UufiAuthenticator.fromConfig(
          Map.of(
              UufiAuthenticator.AUDIENCE_ENV, TEST_AUDIENCE,
              UufiAuthenticator.ALLOWED_PRINCIPALS_ENV, PS_PRINCIPAL,
              UufiAuthenticator.JWKS_DIR_ENV, jwksDir.toString()),
          false,
          Clock.fixed(TEST_NOW, ZoneOffset.UTC),
          uri -> new JwksResponse(jwks, "public, max-age=600"));
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  private static String mintTestToken(String principal) {
    return mintTestToken(principal, TEST_AUDIENCE, TEST_NOW.getEpochSecond(), 300);
  }

  private static String mintTestToken(String principal, String audience, long iat, long ttlSec) {
    return UufiAuthenticatorTest.signJwt(
        TEST_KEY_PAIR.getPrivate(), TEST_KID, principal, audience, iat, iat + ttlSec);
  }

  @Override
  protected ProcessorBase getProcessor(EndpointConfiguration config,
      Class<? extends ProcessorBase> clazz) {
    return new UufiIngressProcessor(config, UufiAuthorizer.DEFAULT, TEST_AUTH);
  }

  /**
   * Initialize test processor instance before each test.
   */
  @BeforeEach
  public void setUp() {
    captured.clear();
    capturedEnvelopes.clear();
    writeVersionDeployFile();
    UufiIngressProcessor processor = initializeTestInstance(UufiIngressProcessor.class);
    UdmiServicePod.putComponent(ContainerBase.getName(UufiIngressProcessor.class), () -> processor);
    when(provider.supportsStickyConfig(any())).thenReturn(true);
  }

  private void activeTestInstance(Runnable action) {
    action.run();
    terminateAndWait();
  }

  private void sendAndAwait(Envelope topic, String rawJson, String txn) {
    sendRawMqtt(topic, rawJson);
    long deadline = System.currentTimeMillis() + 5000L;
    while (System.currentTimeMillis() < deadline) {
      synchronized (capturedEnvelopes) {
        if (capturedEnvelopes.stream().anyMatch(e -> txn.equals(e.transactionId))) {
          return;
        }
      }
      JsonUtil.safeSleep(5);
    }
    throw new AssertionError("Timed out awaiting reply for " + txn);
  }

  private static Envelope topicEnv(SubType type, SubFolder folder, String reg, String dev,
      String subSetKey) {
    return topicEnv(type, folder, reg, dev, subSetKey, CLIENT_PRINCIPAL);
  }

  private static Envelope topicEnv(SubType type, SubFolder folder, String reg, String dev,
      String subSetKey, String topicPrincipal) {
    Envelope env = new Envelope();
    env.subType = type;
    env.subFolder = folder;
    env.deviceRegistryId = reg;
    env.deviceId = dev;
    env.subSetKey = subSetKey;
    env.principal = topicPrincipal;
    return env;
  }

  private static Map<String, Object> mqttFrame(String plane, String type, String folder,
      String reg, String dev, String subSetKey, String txn, String principal, String source,
      Object content) {
    Map<String, Object> frame = new HashMap<>();
    if (plane != null) {
      frame.put("plane", plane);
    }
    if (type != null) {
      frame.put("subType", type);
    }
    if (folder != null) {
      frame.put("subFolder", folder);
    }
    if (reg != null) {
      frame.put("deviceRegistryId", reg);
    }
    if (dev != null) {
      frame.put("deviceId", dev);
    }
    if (subSetKey != null) {
      frame.put("subSetKey", subSetKey);
    }
    if (txn != null) {
      frame.put("transactionId", txn);
    }
    if (principal != null) {
      frame.put("principal", principal);
      if (!"udmis".equals(source) && UufiAuthenticator.isCanonicalPrincipal(principal)) {
        frame.put("authToken", mintTestToken(principal));
      }
    }
    if (source != null) {
      frame.put("source", source);
    }
    frame.put("publishTime", TS);
    if (content != null) {
      frame.put("content", content);
    }
    return frame;
  }

  private static Map<String, Object> controlAction(String action) {
    return Map.of("version", "1.5.7", "timestamp", TS, "control", Map.of("action", action));
  }

  private void sendRawMqtt(Envelope topic, String rawJson) {
    Bundle bundle = new Bundle(topic, MessageDispatcher.rawString(rawJson));
    getReverseDispatcher().publishBundle(bundle);
  }

  private Map<String, Entry<Envelope, Map<String, Object>>> repliesByTxn() {
    Map<String, Entry<Envelope, Map<String, Object>>> map = new HashMap<>();
    for (int i = 0; i < capturedEnvelopes.size(); i++) {
      Envelope env = capturedEnvelopes.get(i);
      map.put(env.transactionId, new SimpleEntry<>(env, toMap(captured.get(i))));
    }
    return map;
  }

  @SuppressWarnings("unchecked")
  private AtomicLong wireStickyConfigStore(AtomicReference<String> storedJson, long initialVer) {
    AtomicLong version = new AtomicLong(initialVer);
    when(provider.fetchConfig(REG, DEV)).thenAnswer(inv -> {
      String val = storedJson.get();
      return val == null ? null : new SimpleEntry<>(version.get(), val);
    });
    when(provider.modifyConfigWithVersion(any(Envelope.class), any(), any(Function.class)))
        .thenAnswer(inv -> {
          Function<Entry<Long, String>, String> munger = inv.getArgument(2);
          String current = storedJson.get();
          Entry<Long, String> prev = current == null
              ? new SimpleEntry<>(0L, "") : new SimpleEntry<>(version.get(), current);
          String updated = munger.apply(prev);
          if (updated == null) {
            return null;
          }
          storedJson.set(updated);
          long next = version.incrementAndGet();
          return new ConfigUpdateResult(updated, next);
        });
    return version;
  }

  @Test
  @SuppressWarnings("unchecked")
  public void singleChannelSessionQueryAndLegacyHandshakeRejected() {
    activeTestInstance(() -> {
      // Valid single-channel session query (no projectId, no deviceRegistryId)
      sendRawMqtt(topicEnv(SubType.CONFIG, SubFolder.UDMI, null, null, null),
          stringify(mqttFrame("control", "config", "udmi", null, null, null,
              "UUFI:sess-1", CLIENT_PRINCIPAL, "client-1", controlAction("query"))));

      // Session query carrying deviceRegistryId rejected
      sendRawMqtt(topicEnv(SubType.CONFIG, SubFolder.UDMI, REG, null, null),
          stringify(mqttFrame("control", "config", "udmi", REG, null, null,
              "UUFI:sess-bad-reg", CLIENT_PRINCIPAL, "client-1", controlAction("query"))));

      // Missing principal dropped without reply (no principal -> source fallback)
      sendRawMqtt(topicEnv(SubType.CONFIG, SubFolder.UDMI, null, null, null),
          stringify(mqttFrame("control", "config", "udmi", null, null, null,
              "UUFI:sess-no-prin", null, "client-1", controlAction("query"))));

      // Legacy state/udmi handshake is now denied as unauthorized state write
      sendRawMqtt(topicEnv(SubType.STATE, SubFolder.UDMI, null, null, null),
          stringify(mqttFrame("data", "state", "udmi", null, null, null,
              "UUFI:legacy-hs", CLIENT_PRINCIPAL, "client-1",
              Map.of("version", "1.5.7", "timestamp", TS, "setup", Map.of("functions_ver", 9)))));

      // System loopback dropped
      sendRawMqtt(topicEnv(SubType.CONFIG, SubFolder.UDMI, null, null, null),
          stringify(mqttFrame("data", "config", "udmi", null, null, null,
              "UUFI:loopback", CLIENT_PRINCIPAL, "udmis",
              Map.of("version", "1.5.7", "timestamp", TS))));
    });

    Map<String, Entry<Envelope, Map<String, Object>>> replies = repliesByTxn();
    assertEquals(3, replies.size(), "Expected replies only for sess-1, sess-bad-reg, legacy-hs");
    assertFalse(replies.containsKey("UUFI:sess-no-prin"));
    assertFalse(replies.containsKey("UUFI:loopback"));

    Entry<Envelope, Map<String, Object>> ok = replies.get("UUFI:sess-1");
    assertEquals("data", ok.getKey().plane);
    assertEquals("udmis", ok.getKey().source);
    assertEquals(CLIENT_PRINCIPAL, ok.getKey().principal);
    assertNull(ok.getValue().get("payload"));
    Map<String, Object> body = (Map<String, Object>) ok.getValue().get("content");
    assertEquals(UDMI_VERSION, body.get("version"));
    assertFalse(body.containsKey("uufi_version"));
    assertFalse(body.containsKey("reply"));
    assertFalse(body.containsKey("last_state"));
    Map<String, Object> setup = (Map<String, Object>) body.get("setup");
    assertNotNull(setup);
    assertEquals(ContainerBase.FUNCTIONS_VERSION_MIN, setup.get("functions_min"));
    assertEquals(ContainerBase.FUNCTIONS_VERSION_MAX, setup.get("functions_max"));
    assertFalse(setup.containsKey("hostname"));
    assertFalse(setup.containsKey("deployed_by"));
    assertNotNull(body.get("timestamp"));
    assertNull(ok.getKey().authToken);
    assertFalse(ok.getValue().containsKey("authToken"));
    assertFalse(body.containsKey("auth"), "Session query reply must not include auth block");

    Map<String, Object> badRegCtrl =
        (Map<String, Object>) ((Map<String, Object>) replies.get("UUFI:sess-bad-reg")
            .getValue().get("content")).get("control");
    assertEquals("error", badRegCtrl.get("result"));

    Map<String, Object> legacyCtrl =
        (Map<String, Object>) ((Map<String, Object>) replies.get("UUFI:legacy-hs")
            .getValue().get("content")).get("control");
    assertEquals("error", legacyCtrl.get("result"));
  }

  @Test
  @SuppressWarnings("unchecked")
  public void scopedConfigCrudConflictNullStrippingAndReflectedSanitization() {
    AtomicReference<String> stored = new AtomicReference<>(null);
    wireStickyConfigStore(stored, 0L);

    activeTestInstance(() -> {
      // 1. Query on empty device -> plane=control, result=missing, updateFrom="0"
      sendAndAwait(topicEnv(SubType.CONFIG, SubFolder.POINTSET, REG, DEV, "zone_temp"),
          stringify(mqttFrame("control", "config", "pointset", REG, DEV, "zone_temp",
              "UUFI:q0", CLIENT_PRINCIPAL, "c1", controlAction("query"))), "UUFI:q0");

      // 2. Sub-block seed write with explicit updateFrom="0"
      sendAndAwait(topicEnv(SubType.CONFIG, SubFolder.POINTSET, REG, DEV, null),
          stringify(mqttFrame("data", "config", "pointset", REG, DEV, null,
              "UUFI:w1", CLIENT_PRINCIPAL, "c1",
              Map.of("version", "1.5.7", "timestamp", TS,
                  "points", Map.of("other_pt", Map.of("set_value", 10))))), "UUFI:w1");

      // 3. Scoped subSetKey entry replace (bare fragment, no version/timestamp) with updateFrom="1"
      Map<String, Object> scopedReq = mqttFrame("data", "config", "pointset", REG, DEV, "zone_temp",
          "UUFI:w2", CLIENT_PRINCIPAL, "c1", Map.of("units", "C", "set_value", 22.5));
      scopedReq.put("updateFrom", "1");
      sendAndAwait(topicEnv(SubType.CONFIG, SubFolder.POINTSET, REG, DEV, "zone_temp"),
          stringify(scopedReq), "UUFI:w2");

      // 4. Stale updateFrom="1" -> plane=control, result=conflict, level=400, updateFrom="2"
      Map<String, Object> staleReq = mqttFrame("data", "config", "pointset", REG, DEV, "zone_temp",
          "UUFI:w3-stale", CLIENT_PRINCIPAL, "c1", Map.of("set_value", 99));
      staleReq.put("updateFrom", "1");
      sendAndAwait(topicEnv(SubType.CONFIG, SubFolder.POINTSET, REG, DEV, "zone_temp"),
          stringify(staleReq), "UUFI:w3-stale");

      // 5. Explicit JSON null stripped inside scoped entry (clears set_value to {})
      sendAndAwait(topicEnv(SubType.CONFIG, SubFolder.POINTSET, REG, DEV, "zone_temp"),
          "{\"plane\":\"data\",\"subType\":\"config\",\"subFolder\":\"pointset\","
              + "\"deviceRegistryId\":\"ZZ-TRI-FECTA\",\"deviceId\":\"AHU-1\","
              + "\"subSetKey\":\"zone_temp\",\"transactionId\":\"UUFI:w4-null\","
              + "\"principal\":\"" + CLIENT_PRINCIPAL + "\",\"source\":\"c1\","
              + "\"authToken\":\"" + mintTestToken(CLIENT_PRINCIPAL) + "\","
              + "\"publishTime\":\"" + TS + "\",\"content\":{\"set_value\":null}}",
          "UUFI:w4-null");

      // 6. Scoped entry delete -> deleted (updateFrom="4"), second delete -> missing ("4")
      sendAndAwait(topicEnv(SubType.CONFIG, SubFolder.POINTSET, REG, DEV, "zone_temp"),
          stringify(mqttFrame("control", "config", "pointset", REG, DEV, "zone_temp",
              "UUFI:d1", CLIENT_PRINCIPAL, "c1", controlAction("delete"))), "UUFI:d1");
      sendAndAwait(topicEnv(SubType.CONFIG, SubFolder.POINTSET, REG, DEV, "zone_temp"),
          stringify(mqttFrame("control", "config", "pointset", REG, DEV, "zone_temp",
              "UUFI:d2", CLIENT_PRINCIPAL, "c1", controlAction("delete"))), "UUFI:d2");

      // 7. Whole sub-block delete -> deleted (updateFrom="5"), config/update delete -> error
      sendAndAwait(topicEnv(SubType.CONFIG, SubFolder.POINTSET, REG, DEV, null),
          stringify(mqttFrame("control", "config", "pointset", REG, DEV, null,
              "UUFI:d-block", CLIENT_PRINCIPAL, "c1", controlAction("delete"))), "UUFI:d-block");
      sendAndAwait(topicEnv(SubType.CONFIG, SubFolder.UPDATE, REG, DEV, null),
          stringify(mqttFrame("control", "config", "update", REG, DEV, null,
              "UUFI:d-update", CLIENT_PRINCIPAL, "c1", controlAction("delete"))), "UUFI:d-update");
    });

    Map<String, Entry<Envelope, Map<String, Object>>> r = repliesByTxn();
    assertEquals("control", r.get("UUFI:q0").getKey().plane);
    assertEquals("0", r.get("UUFI:q0").getKey().updateFrom);

    Entry<Envelope, Map<String, Object>> w2 = r.get("UUFI:w2");
    assertEquals("data", w2.getKey().plane);
    assertEquals("2", w2.getKey().updateFrom);
    assertFalse(w2.getValue().containsKey("schemaVersion"));
    assertFalse(w2.getValue().containsKey("configVersion"));
    Map<String, Object> w2Content = (Map<String, Object>) w2.getValue().get("content");
    assertEquals(22.5, w2Content.get("set_value"));
    assertFalse(w2Content.containsKey("version"));
    assertFalse(w2Content.containsKey("timestamp"));

    Entry<Envelope, Map<String, Object>> stale = r.get("UUFI:w3-stale");
    assertEquals("control", stale.getKey().plane);
    assertEquals("2", stale.getKey().updateFrom);
    Map<String, Object> staleCtrl =
        (Map<String, Object>) ((Map<String, Object>) stale.getValue().get("content"))
            .get("control");
    assertEquals("conflict", staleCtrl.get("result"));
    assertEquals(Level.WARNING.value(), ((Map<String, Object>) staleCtrl.get("status")).get("level")
    );

    assertEquals(Map.of(), r.get("UUFI:w4-null").getValue().get("content"));
    assertEquals("3", r.get("UUFI:w4-null").getKey().updateFrom);

    assertEquals("deleted",
        ((Map<String, Object>) ((Map<String, Object>) r.get("UUFI:d1").getValue().get("content"))
            .get("control")).get("result"));
    assertEquals("4", r.get("UUFI:d1").getKey().updateFrom);
    assertEquals("missing",
        ((Map<String, Object>) ((Map<String, Object>) r.get("UUFI:d2").getValue().get("content"))
            .get("control")).get("result"));
    assertEquals("4", r.get("UUFI:d2").getKey().updateFrom);

    assertEquals("deleted",
        ((Map<String, Object>) ((Map<String, Object>) r.get("UUFI:d-block").getValue()
            .get("content")).get("control")).get("result"));
    assertEquals("5", r.get("UUFI:d-block").getKey().updateFrom);
    assertEquals("error",
        ((Map<String, Object>) ((Map<String, Object>) r.get("UUFI:d-update").getValue()
            .get("content")).get("control")).get("result"));

    // Reflected config/update to legacy Reflector strips plane, updateFrom, content, and subSetKey
    ArgumentCaptor<String> reflected = ArgumentCaptor.forClass(String.class);
    verify(provider, atLeastOnce()).sendCommand(any(Envelope.class), eq(SubFolder.UDMI),
        reflected.capture());
    for (String cmd : reflected.getAllValues()) {
      Map<String, Object> envMap = toMap(cmd);
      assertFalse(envMap.containsKey("plane"));
      assertFalse(envMap.containsKey("updateFrom"));
      assertFalse(envMap.containsKey("content"));
      assertFalse(envMap.containsKey("subSetKey"));
      assertFalse(envMap.containsKey("authToken"));
    }
  }

  @Test
  @SuppressWarnings("unchecked")
  public void strictValidationRejectsPayloadKeyStringNumberNonUtcControlOnDataAndNonSticky() {
    activeTestInstance(() -> {
      // Legacy 'payload' wrapper rejected on MQTT
      Map<String, Object> legacyWrapper = mqttFrame("data", "config", "system", REG, DEV, null,
          "UUFI:legacy-pay", CLIENT_PRINCIPAL, "c1", null);
      legacyWrapper.put("payload", Map.of("version", "1.5.7", "timestamp", TS));
      sendRawMqtt(topicEnv(SubType.CONFIG, SubFolder.SYSTEM, REG, DEV, null),
          stringify(legacyWrapper));

      // String-for-number rejected (no POJO coercion, no IGNORE_LIST)
      sendRawMqtt(topicEnv(SubType.CONFIG, SubFolder.SYSTEM, REG, DEV, null),
          stringify(mqttFrame("data", "config", "system", REG, DEV, null,
              "UUFI:str-num", CLIENT_PRINCIPAL, "c1",
              Map.of("version", "1.5.7", "timestamp", TS, "min_loglevel", "300"))));

      // Non-UTC publishTime rejected
      Map<String, Object> nonUtc = mqttFrame("control", "config", "system", REG, DEV, null,
          "UUFI:non-utc", CLIENT_PRINCIPAL, "c1", controlAction("query"));
      nonUtc.put("publishTime", "2026-12-05T10:00:00+02:00");
      sendRawMqtt(topicEnv(SubType.CONFIG, SubFolder.SYSTEM, REG, DEV, null), stringify(nonUtc));

      // Data-plane message containing root 'control' rejected
      sendRawMqtt(topicEnv(SubType.CONFIG, SubFolder.SYSTEM, REG, DEV, null),
          stringify(mqttFrame("data", "config", "system", REG, DEV, null,
              "UUFI:ctrl-on-data", CLIENT_PRINCIPAL, "c1", controlAction("query"))));

      // Client-originated control response dropped without reply
      sendRawMqtt(topicEnv(SubType.CONFIG, SubFolder.SYSTEM, REG, DEV, null),
          stringify(mqttFrame("control", "config", "system", REG, DEV, null,
              "UUFI:spoof-reply", CLIENT_PRINCIPAL, "c1",
              Map.of("version", "1.5.7", "timestamp", TS,
                  "control", Map.of("result", "deleted")))));

      // Invalid principal characters dropped without reply
      sendRawMqtt(topicEnv(SubType.CONFIG, SubFolder.SYSTEM, REG, DEV, null),
          stringify(mqttFrame("control", "config", "system", REG, DEV, null,
              "UUFI:bad-prin", "bad+principal#", "c1", controlAction("query"))));

      // Default authorizer rejects inbound events/* write
      sendRawMqtt(topicEnv(SubType.EVENTS, SubFolder.POINTSET, REG, DEV, null),
          stringify(mqttFrame("data", "events", "pointset", REG, DEV, null,
              "UUFI:ev-denied", CLIENT_PRINCIPAL, "c1",
              Map.of("version", "1.5.7", "timestamp", TS, "points", Map.of()))));

      // Non-sticky provider fails fast on config query
      when(provider.supportsStickyConfig(any())).thenReturn(false);
      sendRawMqtt(topicEnv(SubType.CONFIG, SubFolder.POINTSET, REG, DEV, null),
          stringify(mqttFrame("control", "config", "pointset", REG, DEV, null,
              "UUFI:non-sticky", CLIENT_PRINCIPAL, "c1", controlAction("query"))));
    });

    Map<String, Entry<Envelope, Map<String, Object>>> r = repliesByTxn();
    assertFalse(r.containsKey("UUFI:spoof-reply"));
    assertFalse(r.containsKey("UUFI:bad-prin"));

    for (String txn : List.of("UUFI:legacy-pay", "UUFI:str-num", "UUFI:non-utc",
        "UUFI:ctrl-on-data", "UUFI:ev-denied", "UUFI:non-sticky")) {
      Entry<Envelope, Map<String, Object>> entry = r.get(txn);
      assertNotNull(entry, "Expected control error reply for " + txn);
      assertEquals("control", entry.getKey().plane);
      Map<String, Object> ctrl =
          (Map<String, Object>) ((Map<String, Object>) entry.getValue().get("content"))
              .get("control");
      assertEquals("error", ctrl.get("result"));
      assertEquals(Level.ERROR.value(), ((Map<String, Object>) ctrl.get("status")).get("level"));
    }

    Map<String, Object> strNumStatus = (Map<String, Object>) ((Map<String, Object>)
        ((Map<String, Object>) r.get("UUFI:str-num").getValue().get("content"))
            .get("control")).get("status");
    assertEquals(Category.VALIDATION_DEVICE_SCHEMA, strNumStatus.get("category"));
  }

  @Test
  @SuppressWarnings("unchecked")
  public void scopedStateQueryModelQueriesAndCustomAuthorizerEventWrite() {
    when(provider.fetchState(REG, DEV)).thenReturn(stringify(Map.of(
        "version", "1.5.7",
        "timestamp", TS,
        "pointset", Map.of("points", Map.of("zone_temp", Map.of("value_state", "applied"))))));

    CloudModel cloud = new CloudModel();
    cloud.version = "1.5.7";
    cloud.metadata = Map.of("udmi_metadata",
        "{\"system\":{\"guid\":\"12345678-1234-1234-1234-123456789abc\"}}");
    cloud.credentials = List.of();
    when(provider.fetchDevice(REG, DEV)).thenReturn(cloud);

    activeTestInstance(() -> {
      sendRawMqtt(topicEnv(SubType.STATE, SubFolder.POINTSET, REG, DEV, "zone_temp"),
          stringify(mqttFrame("control", "state", "pointset", REG, DEV, "zone_temp",
              "UUFI:st-hit", CLIENT_PRINCIPAL, "c1", controlAction("query"))));
      sendRawMqtt(topicEnv(SubType.STATE, SubFolder.POINTSET, REG, DEV, "absent_pt"),
          stringify(mqttFrame("control", "state", "pointset", REG, DEV, "absent_pt",
              "UUFI:st-miss", CLIENT_PRINCIPAL, "c1", controlAction("query"))));
      sendRawMqtt(topicEnv(SubType.MODEL, SubFolder.SYSTEM, REG, DEV, null),
          stringify(mqttFrame("control", "model", "system", REG, DEV, null,
              "UUFI:mdl-sys", CLIENT_PRINCIPAL, "c1", controlAction("query"))));
      sendRawMqtt(topicEnv(SubType.MODEL, SubFolder.CLOUD, REG, DEV, null),
          stringify(mqttFrame("control", "model", "cloud", REG, DEV, null,
              "UUFI:mdl-cloud", CLIENT_PRINCIPAL, "c1", controlAction("query"))));
    });

    Map<String, Entry<Envelope, Map<String, Object>>> r = repliesByTxn();
    assertEquals("data", r.get("UUFI:st-hit").getKey().plane);
    assertEquals(Map.of("value_state", "applied"), r.get("UUFI:st-hit").getValue().get("content"));
    assertEquals("control", r.get("UUFI:st-miss").getKey().plane);
    assertEquals("12345678-1234-1234-1234-123456789abc", r.get("UUFI:mdl-sys").getKey().deviceGuid);
    Map<String, Object> cloudBody = (Map<String, Object>) r.get("UUFI:mdl-cloud").getValue()
        .get("content");
    assertFalse(cloudBody.containsKey("credentials"));
    assertFalse(cloudBody.containsKey("password"));

    // Custom UufiAuthorizer granting events/pointset write validates and sends same-channel Ack
    LocalMessagePipe.resetForTestStatic();
    final String inTopic = "ps_auth_in";
    final String busTopic = "ps_auth_bus";
    final String sideTopic = "ps_auth_side";
    EndpointConfiguration cfg = new EndpointConfiguration();
    cfg.name = "uufi";
    cfg.protocol = Protocol.LOCAL;
    cfg.hostname = TEST_NAMESPACE;
    cfg.recv_id = inTopic;
    cfg.send_id = busTopic;
    cfg.side_id = sideTopic;
    UufiIngressProcessor psProc =
        new UufiIngressProcessor(cfg, (principal, env, action) -> { }, TEST_AUTH);
    psProc.setPubSubProtocolForTest(true);

    EndpointConfiguration busCfg = new EndpointConfiguration();
    busCfg.protocol = Protocol.LOCAL;
    busCfg.hostname = TEST_NAMESPACE;
    busCfg.recv_id = busTopic;
    final MessageDispatcherImpl busSub = new MessageDispatcherImpl(busCfg);

    EndpointConfiguration sideCfg = new EndpointConfiguration();
    sideCfg.protocol = Protocol.LOCAL;
    sideCfg.hostname = TEST_NAMESPACE;
    sideCfg.recv_id = sideTopic;
    final MessageDispatcherImpl sideSub = new MessageDispatcherImpl(sideCfg);

    EndpointConfiguration pubCfg = new EndpointConfiguration();
    pubCfg.protocol = Protocol.LOCAL;
    pubCfg.hostname = TEST_NAMESPACE;
    pubCfg.send_id = inTopic;
    MessageDispatcherImpl clientPub = new MessageDispatcherImpl(pubCfg);

    List<Envelope> busEnvs = Collections.synchronizedList(new ArrayList<>());
    List<Envelope> sideEnvs = Collections.synchronizedList(new ArrayList<>());
    busSub.registerHandler(Object.class, m -> busEnvs.add(busSub.getContinuation(m).getEnvelope()));
    sideSub.registerHandler(Object.class,
        m -> sideEnvs.add(sideSub.getContinuation(m).getEnvelope()));

    psProc.activate();
    busSub.activate();
    sideSub.activate();
    try {
      Envelope evEnv = new Envelope();
      evEnv.plane = "data";
      evEnv.subType = SubType.EVENTS;
      evEnv.subFolder = SubFolder.POINTSET;
      evEnv.deviceRegistryId = REG;
      evEnv.deviceId = DEV;
      evEnv.principal = PS_PRINCIPAL;
      evEnv.authToken = mintTestToken(PS_PRINCIPAL);
      evEnv.source = "app-ctrl";
      evEnv.transactionId = "UUFI:ps-ev-1";
      evEnv.publishTime = JsonUtil.getDate(TS);
      clientPub.publishBundle(new Bundle(evEnv, MessageDispatcher.rawString(
          "{\"version\":\"1.5.7\",\"timestamp\":\"" + TS + "\",\"points\":{}}")));

      // Missing required publishTime on PubSub rejected (still requires authToken)
      Envelope missingTs = new Envelope();
      missingTs.plane = "control";
      missingTs.subType = SubType.CONFIG;
      missingTs.subFolder = SubFolder.UDMI;
      missingTs.principal = PS_PRINCIPAL;
      missingTs.authToken = mintTestToken(PS_PRINCIPAL);
      missingTs.source = "app-ctrl";
      missingTs.transactionId = "UUFI:ps-no-ts";
      clientPub.publishBundle(new Bundle(missingTs,
          MessageDispatcher.rawString(stringify(controlAction("query")))));

      // snake_case principal is rejected (silently dropped) on Pub/Sub
      Envelope snakeEnv = new Envelope();
      snakeEnv.plane = "control";
      snakeEnv.subType = SubType.CONFIG;
      snakeEnv.subFolder = SubFolder.UDMI;
      snakeEnv.principal = CLIENT_PRINCIPAL;
      snakeEnv.authToken = mintTestToken(CLIENT_PRINCIPAL);
      snakeEnv.source = "client-1";
      snakeEnv.transactionId = "UUFI:ps-snake";
      snakeEnv.publishTime = JsonUtil.getDate(TS);
      clientPub.publishBundle(new Bundle(snakeEnv,
          MessageDispatcher.rawString(stringify(controlAction("query")))));
    } finally {
      psProc.shutdown();
      busSub.shutdown();
      sideSub.shutdown();
      clientPub.shutdown();
    }

    assertEquals(1, busEnvs.size());
    assertNull(busEnvs.get(0).plane, "Internal bus event must not carry UUFI plane");
    assertNull(busEnvs.get(0).authToken, "Internal bus event must strip authToken");
    assertEquals(2, sideEnvs.size());
    Envelope ackEnv = sideEnvs.stream()
        .filter(e -> "UUFI:ps-ev-1".equals(e.transactionId)).findFirst().orElseThrow();
    assertEquals("data", ackEnv.plane);
    assertEquals("udmis", ackEnv.source);
    assertEquals(PS_PRINCIPAL, ackEnv.principal);
    assertNull(ackEnv.authToken, "Outbound PubSub reply must never include authToken");

    Envelope noTsErr = sideEnvs.stream()
        .filter(e -> "UUFI:ps-no-ts".equals(e.transactionId)).findFirst().orElseThrow();
    assertEquals("control", noTsErr.plane);
  }

  @Test
  @SuppressWarnings("unchecked")
  public void unknownPlaneAndActionStringsParseCleanlyAndFailRuntimeValidation() {
    // Unknown plane/action/result strings deserialize without brittle Jackson enum failures.
    Envelope parsedEnv = JsonUtil.fromString(Envelope.class,
        "{\"deviceRegistryId\":\"" + REG + "\",\"plane\":\"future_plane\"}");
    assertEquals("future_plane", parsedEnv.plane);
    udmi.schema.UufiControl parsedCtrl = JsonUtil.fromString(udmi.schema.UufiControl.class,
        "{\"version\":\"1.5.7\",\"timestamp\":\"" + TS
            + "\",\"control\":{\"action\":\"future_action\",\"result\":\"future_result\"}}");
    assertEquals("future_action", parsedCtrl.control.action);
    assertEquals("future_result", parsedCtrl.control.result);

    activeTestInstance(() -> {
      sendRawMqtt(topicEnv(SubType.CONFIG, SubFolder.POINTSET, REG, DEV, null),
          stringify(mqttFrame("future_plane", "config", "pointset", REG, DEV, null,
              "UUFI:bad-plane", CLIENT_PRINCIPAL, "c1", controlAction("query"))));
      sendRawMqtt(topicEnv(SubType.CONFIG, SubFolder.POINTSET, REG, DEV, null),
          stringify(mqttFrame("control", "config", "pointset", REG, DEV, null,
              "UUFI:bad-action", CLIENT_PRINCIPAL, "c1", controlAction("future_action"))));
    });

    Map<String, Entry<Envelope, Map<String, Object>>> r = repliesByTxn();
    for (String txn : List.of("UUFI:bad-plane", "UUFI:bad-action")) {
      Entry<Envelope, Map<String, Object>> entry = r.get(txn);
      assertNotNull(entry, "Expected control error reply for " + txn);
      assertEquals("control", entry.getKey().plane);
      Map<String, Object> ctrl =
          (Map<String, Object>) ((Map<String, Object>) entry.getValue().get("content"))
              .get("control");
      assertEquals("error", ctrl.get("result"));
      Map<String, Object> status = (Map<String, Object>) ctrl.get("status");
      assertEquals(Category.VALIDATION_DEVICE_SCHEMA, status.get("category"));
      assertEquals(Level.ERROR.value(), status.get("level"));
    }
  }

  @Test
  @SuppressWarnings("unchecked")
  public void transactionPartsAllowsEmptyOrOneAndRejectsMultiPart() {
    assertDoesNotThrow(() -> UufiIngressProcessor.verifyTransactionParts(null));
    assertDoesNotThrow(() -> UufiIngressProcessor.verifyTransactionParts(""));
    assertDoesNotThrow(() -> UufiIngressProcessor.verifyTransactionParts("1"));
    UnsupportedOperationException ex = assertThrows(UnsupportedOperationException.class,
        () -> UufiIngressProcessor.verifyTransactionParts("2"));
    assertTrue(ex.getMessage().contains("Not yet implemented"), ex.getMessage());

    Map<String, Object> onePart = new HashMap<>(mqttFrame("control", "config", "udmi",
        null, null, null, "UUFI:parts-1", CLIENT_PRINCIPAL, "c1", controlAction("query")));
    onePart.put("transactionParts", "1");

    Map<String, Object> twoParts = new HashMap<>(mqttFrame("control", "config", "udmi",
        null, null, null, "UUFI:parts-2", CLIENT_PRINCIPAL, "c1", controlAction("query")));
    twoParts.put("transactionParts", "2");

    Map<String, Object> zeroParts = new HashMap<>(mqttFrame("control", "config", "udmi",
        null, null, null, "UUFI:parts-0", CLIENT_PRINCIPAL, "c1", controlAction("query")));
    zeroParts.put("transactionParts", "0");

    activeTestInstance(() -> {
      sendRawMqtt(topicEnv(SubType.CONFIG, SubFolder.UDMI, null, null, null), stringify(onePart));
      sendRawMqtt(topicEnv(SubType.CONFIG, SubFolder.UDMI, null, null, null), stringify(twoParts));
      sendRawMqtt(topicEnv(SubType.CONFIG, SubFolder.UDMI, null, null, null), stringify(zeroParts));
    });

    Map<String, Entry<Envelope, Map<String, Object>>> r = repliesByTxn();
    Entry<Envelope, Map<String, Object>> okReply = r.get("UUFI:parts-1");
    assertNotNull(okReply, "Expected data reply for transactionParts=1");
    assertEquals("data", okReply.getKey().plane);

    Entry<Envelope, Map<String, Object>> multiReply = r.get("UUFI:parts-2");
    assertNotNull(multiReply, "Expected control error reply for transactionParts=2");
    assertEquals("control", multiReply.getKey().plane);
    Map<String, Object> multiCtrl =
        (Map<String, Object>) ((Map<String, Object>) multiReply.getValue().get("content"))
            .get("control");
    assertEquals("error", multiCtrl.get("result"));
    Map<String, Object> multiStatus = (Map<String, Object>) multiCtrl.get("status");
    assertEquals(Level.ERROR.value(), multiStatus.get("level"));
    assertTrue(String.valueOf(multiStatus.get("message")).contains("Not yet implemented"),
        "Unexpected error message: " + multiStatus.get("message"));

    Entry<Envelope, Map<String, Object>> zeroReply = r.get("UUFI:parts-0");
    assertNotNull(zeroReply, "Expected schema error reply for transactionParts=0");
    assertEquals("control", zeroReply.getKey().plane);
    Map<String, Object> zeroCtrl =
        (Map<String, Object>) ((Map<String, Object>) zeroReply.getValue().get("content"))
            .get("control");
    assertEquals("error", zeroCtrl.get("result"));
    Map<String, Object> zeroStatus = (Map<String, Object>) zeroCtrl.get("status");
    assertEquals(Category.VALIDATION_DEVICE_SCHEMA, zeroStatus.get("category"));
  }

  @Test
  @SuppressWarnings("unchecked")
  public void authTokenEnforcementSilentDropsAndExpiredReply() {
    AtomicReference<String> stored = new AtomicReference<>(null);
    wireStickyConfigStore(stored, 0L);

    final String expiredToken = mintTestToken(
        CLIENT_PRINCIPAL, TEST_AUDIENCE, TEST_NOW.getEpochSecond() - 600, 300);
    final String otherPrincipalToken = mintTestToken("other_client");
    final String wrongAudToken = mintTestToken(
        CLIENT_PRINCIPAL, "uufi://wrong", TEST_NOW.getEpochSecond(), 300);

    Map<String, Object> unauthSession = mqttFrame("control", "config", "udmi", null, null, null,
        "UUFI:auth-sess-missing", CLIENT_PRINCIPAL, "c1", controlAction("query"));
    unauthSession.remove("authToken");

    Map<String, Object> missingTok = mqttFrame("control", "config", "pointset", REG, DEV, null,
        "UUFI:auth-missing", CLIENT_PRINCIPAL, "c1", controlAction("query"));
    missingTok.remove("authToken");

    Map<String, Object> forgedTok = mqttFrame("control", "config", "pointset", REG, DEV, null,
        "UUFI:auth-forged", CLIENT_PRINCIPAL, "c1", controlAction("query"));
    forgedTok.put("authToken", "forged.token.value");

    Map<String, Object> wrongSub = mqttFrame("control", "config", "pointset", REG, DEV, null,
        "UUFI:auth-wrong-sub", CLIENT_PRINCIPAL, "c1", controlAction("query"));
    wrongSub.put("authToken", otherPrincipalToken);

    Map<String, Object> wrongAud = mqttFrame("control", "config", "pointset", REG, DEV, null,
        "UUFI:auth-wrong-aud", CLIENT_PRINCIPAL, "c1", controlAction("query"));
    wrongAud.put("authToken", wrongAudToken);

    Map<String, Object> unallowlisted = mqttFrame("control", "config", "udmi", null, null, null,
        "UUFI:auth-unallowlisted", "other_client", "c1", controlAction("query"));

    Map<String, Object> expired = mqttFrame("control", "config", "pointset", REG, DEV, null,
        "UUFI:auth-expired", CLIENT_PRINCIPAL, "c1", controlAction("query"));
    expired.put("authToken", expiredToken);

    Map<String, Object> valid = mqttFrame("control", "config", "pointset", REG, DEV, null,
        "UUFI:auth-ok", CLIENT_PRINCIPAL, "c1", controlAction("query"));

    // Non-canonical principal (legacy slash path) and shared-topic / mismatched-slug MQTT frames
    Map<String, Object> nonCanonical = mqttFrame("control", "config", "udmi", null, null, null,
        "UUFI:auth-noncanon", "/org/ZZ-TRI-FECTA/client_1", "c1", controlAction("query"));
    Map<String, Object> sharedTopic = mqttFrame("control", "config", "udmi", null, null, null,
        "UUFI:auth-shared", CLIENT_PRINCIPAL, "c1", controlAction("query"));
    Map<String, Object> slugMismatch = mqttFrame("control", "config", "udmi", null, null, null,
        "UUFI:auth-mismatch", CLIENT_PRINCIPAL, "c1", controlAction("query"));

    activeTestInstance(() -> {
      sendRawMqtt(topicEnv(SubType.CONFIG, SubFolder.UDMI, null, null, null),
          stringify(unauthSession));
      sendRawMqtt(topicEnv(SubType.CONFIG, SubFolder.POINTSET, REG, DEV, null),
          stringify(missingTok));
      sendRawMqtt(topicEnv(SubType.CONFIG, SubFolder.POINTSET, REG, DEV, null),
          stringify(forgedTok));
      sendRawMqtt(topicEnv(SubType.CONFIG, SubFolder.POINTSET, REG, DEV, null),
          stringify(wrongSub));
      sendRawMqtt(topicEnv(SubType.CONFIG, SubFolder.POINTSET, REG, DEV, null),
          stringify(wrongAud));
      sendRawMqtt(topicEnv(SubType.CONFIG, SubFolder.UDMI, null, null, null, "other_client"),
          stringify(unallowlisted));
      sendRawMqtt(topicEnv(SubType.CONFIG, SubFolder.POINTSET, REG, DEV, null),
          stringify(expired));
      sendRawMqtt(topicEnv(SubType.CONFIG, SubFolder.UDMI, null, null, null, null),
          stringify(sharedTopic));
      sendRawMqtt(topicEnv(SubType.CONFIG, SubFolder.UDMI, null, null, null, "other_client"),
          stringify(slugMismatch));
      sendRawMqtt(topicEnv(SubType.CONFIG, SubFolder.UDMI, null, null, null, CLIENT_PRINCIPAL),
          stringify(nonCanonical));
      sendRawMqtt(topicEnv(SubType.CONFIG, SubFolder.POINTSET, REG, DEV, null),
          stringify(valid));
    });

    Map<String, Entry<Envelope, Map<String, Object>>> r = repliesByTxn();
    assertFalse(r.containsKey("UUFI:auth-sess-missing"));
    assertFalse(r.containsKey("UUFI:auth-missing"));
    assertFalse(r.containsKey("UUFI:auth-forged"));
    assertFalse(r.containsKey("UUFI:auth-wrong-sub"));
    assertFalse(r.containsKey("UUFI:auth-wrong-aud"));
    assertFalse(r.containsKey("UUFI:auth-unallowlisted"));
    assertFalse(r.containsKey("UUFI:auth-shared"));
    assertFalse(r.containsKey("UUFI:auth-mismatch"));
    assertFalse(r.containsKey("UUFI:auth-noncanon"));

    Entry<Envelope, Map<String, Object>> expReply = r.get("UUFI:auth-expired");
    assertNotNull(expReply, "Expired authentic token must receive system.auth.fail reply");
    assertEquals("control", expReply.getKey().plane);
    assertNull(expReply.getKey().authToken);
    assertFalse(expReply.getValue().containsKey("authToken"));
    Map<String, Object> expCtrl =
        (Map<String, Object>) ((Map<String, Object>) expReply.getValue().get("content"))
            .get("control");
    assertEquals("error", expCtrl.get("result"));
    Map<String, Object> expStatus = (Map<String, Object>) expCtrl.get("status");
    assertEquals(Category.SYSTEM_AUTH_FAIL, expStatus.get("category"));
    assertEquals(Level.ERROR.value(), expStatus.get("level"));

    Entry<Envelope, Map<String, Object>> okReply = r.get("UUFI:auth-ok");
    assertNotNull(okReply, "Valid token must receive reply");
    assertNull(okReply.getKey().authToken);
    assertFalse(okReply.getValue().containsKey("authToken"));
  }

  @Test
  public void disabledProcessorDoesNotRequireAuthConfig() {
    for (String enabled : List.of("false", "")) {
      EndpointConfiguration disabled = new EndpointConfiguration();
      disabled.name = "uufi";
      disabled.enabled = enabled;
      UufiIngressProcessor proc = assertDoesNotThrow(() -> new UufiIngressProcessor(disabled));
      assertFalse(proc.isEnabled());
    }
    if (System.getenv(UufiAuthenticator.AUDIENCE_ENV) == null) {
      EndpointConfiguration enabled = new EndpointConfiguration();
      enabled.name = "uufi";
      enabled.enabled = "true";
      enabled.protocol = Protocol.LOCAL;
      enabled.hostname = "test-project";
      assertThrows(IllegalStateException.class, () -> new UufiIngressProcessor(enabled));
    }
  }
}
