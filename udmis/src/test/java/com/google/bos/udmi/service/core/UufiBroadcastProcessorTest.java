package com.google.bos.udmi.service.core;

import static com.google.udmi.util.JsonUtil.toMap;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.google.bos.udmi.service.messaging.ModelUpdate;
import com.google.bos.udmi.service.messaging.StateUpdate;
import com.google.bos.udmi.service.messaging.impl.MessageBase.Bundle;
import com.google.bos.udmi.service.pod.ContainerBase;
import com.google.bos.udmi.service.pod.UdmiServicePod;
import com.google.udmi.util.JsonUtil;
import java.util.AbstractMap.SimpleEntry;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import udmi.schema.CloudModel;
import udmi.schema.Envelope;
import udmi.schema.Envelope.Plane;
import udmi.schema.Envelope.SubFolder;
import udmi.schema.Envelope.SubType;
import udmi.schema.PointsetEvents;
import udmi.schema.PointsetState;
import udmi.schema.SystemModel;
import udmi.schema.SystemState;

/**
 * Unit tests for {@link UufiBroadcastProcessor}.
 */
public class UufiBroadcastProcessorTest extends ProcessorTestBase {

  private static final String REG = "ZZ-TRI-FECTA";
  private static final String DEV = "AHU-1";
  private static final String TS = "2026-12-05T10:00:00Z";
  private static final String GUID = "12345678-1234-1234-1234-123456789abc";

  /**
   * Initialize test broadcast processor before each test.
   */
  @BeforeEach
  public void setUp() {
    captured.clear();
    capturedEnvelopes.clear();
    writeVersionDeployFile();
    UufiBroadcastProcessor processor = initializeTestInstance(UufiBroadcastProcessor.class);
    UdmiServicePod.putComponent(
        ContainerBase.getName(UufiBroadcastProcessor.class), () -> processor);
  }

  private void activeTestInstance(Runnable action) {
    action.run();
    terminateAndWait();
  }

  private static Envelope env(SubType type, SubFolder folder, String dev, String principal) {
    Envelope e = new Envelope();
    e.deviceRegistryId = REG;
    e.deviceId = dev;
    e.subType = type;
    e.subFolder = folder;
    e.principal = principal;
    e.transactionId = "TXN-1";
    e.publishTime = JsonUtil.getDate(TS);
    return e;
  }

  @Test
  @SuppressWarnings("unchecked")
  public void broadcastsEventsShardedStateAndShardedModelSystemAndDropsNonBroadcasts() {
    activeTestInstance(() -> {
      // 1. Raw state (subFolder == null) and monolithic state/update are dropped
      StateUpdate st = new StateUpdate();
      st.version = "1.5.7";
      st.timestamp = JsonUtil.getDate(TS);
      st.system = new SystemState();
      st.pointset = new PointsetState();
      getReverseDispatcher().publishBundle(new Bundle(env(SubType.STATE, null, DEV,
          "caller@"), st));
      getReverseDispatcher().publishBundle(new Bundle(env(SubType.STATE, SubFolder.UPDATE, DEV,
          "caller@"), st));

      // 2. Already-sharded state/system and state/pointset are forwarded once (no principal)
      SystemState sysState = new SystemState();
      sysState.version = "1.5.7";
      sysState.timestamp = JsonUtil.getDate(TS);
      getReverseDispatcher().publishBundle(new Bundle(env(SubType.STATE, SubFolder.SYSTEM, DEV,
          "caller@"), sysState));
      PointsetState ptState = new PointsetState();
      ptState.version = "1.5.7";
      ptState.timestamp = JsonUtil.getDate(TS);
      getReverseDispatcher().publishBundle(new Bundle(env(SubType.STATE, SubFolder.POINTSET, DEV,
          "caller@"), ptState));

      // 3. Device ModelUpdate sharded into model/system with guid and cleared principal
      ModelUpdate mu = new ModelUpdate();
      mu.version = "1.5.7";
      mu.timestamp = JsonUtil.getDate(TS);
      mu.system = new SystemModel();
      mu.system.guid = GUID;
      mu.system.software = Map.of("system", "2.1.0");
      getReverseDispatcher().publishBundle(new Bundle(env(SubType.MODEL, SubFolder.UPDATE, DEV,
          "registrar@"), mu));

      // 4. Registry-level model/update (no deviceId) and system-less model/update dropped
      getReverseDispatcher().publishBundle(new Bundle(env(SubType.MODEL, SubFolder.UPDATE, null,
          "registrar@"), mu));
      getReverseDispatcher().publishBundle(new Bundle(env(SubType.MODEL, SubFolder.UPDATE, DEV,
          "registrar@"), new ModelUpdate()));

      // 5. Events forwarded with plane=data, source=udmis, principal=null
      PointsetEvents ev = new PointsetEvents();
      ev.version = "1.5.7";
      ev.timestamp = JsonUtil.getDate(TS);
      getReverseDispatcher().publishBundle(new Bundle(env(SubType.EVENTS, SubFolder.POINTSET, DEV,
          "caller@"), ev));

      // 6. Disallowed state/events subfolders are dropped
      getReverseDispatcher().publishBundle(new Bundle(env(SubType.STATE, SubFolder.UDMI, DEV,
          null), Map.of("version", "1.5.7")));
      getReverseDispatcher().publishBundle(new Bundle(env(SubType.STATE, SubFolder.INVALID, DEV,
          null), Map.of("version", "1.5.7")));
      getReverseDispatcher().publishBundle(new Bundle(env(SubType.EVENTS, SubFolder.UDMI, DEV,
          null), Map.of("version", "1.5.7")));
      getReverseDispatcher().publishBundle(new Bundle(env(SubType.EVENTS, SubFolder.INVALID, DEV,
          null), Map.of("version", "1.5.7")));

      // 7. model/cloud, config/*, events/error, and errors/* are dropped
      getReverseDispatcher().publishBundle(new Bundle(env(SubType.MODEL, SubFolder.CLOUD, DEV,
          null), new CloudModel()));
      getReverseDispatcher().publishBundle(new Bundle(env(SubType.CONFIG, SubFolder.POINTSET, DEV,
          null), Map.of("version", "1.5.7")));
      getReverseDispatcher().publishBundle(new Bundle(env(SubType.EVENTS, SubFolder.ERROR, DEV,
          null), Map.of("error", "boom")));
      getReverseDispatcher().publishBundle(new Bundle(env(SubType.ERRORS, SubFolder.SYSTEM, DEV,
          null), Map.of("error", "boom")));
    });

    List<Entry<Envelope, Map<String, Object>>> broadcasts = new ArrayList<>();
    for (int i = 0; i < capturedEnvelopes.size(); i++) {
      broadcasts.add(new SimpleEntry<>(capturedEnvelopes.get(i), toMap(captured.get(i))));
    }

    List<String> actualChannels = broadcasts.stream()
        .map(b -> b.getKey().subType + "/" + b.getKey().subFolder)
        .sorted()
        .toList();
    assertEquals(
        List.of("events/pointset", "model/system", "state/pointset", "state/system"),
        actualChannels,
        "Expected state/system, state/pointset, model/system, and events/pointset once each");
    for (Entry<Envelope, Map<String, Object>> entry : broadcasts) {
      assertEquals(Plane.DATA, entry.getKey().plane);
      assertEquals("udmis", entry.getKey().source);
      assertNull(entry.getKey().principal, "Broadcasts must never leak principal");
      assertFalse(entry.getValue().containsKey("principal"));
      assertFalse(entry.getValue().containsKey("payload"));
      assertEquals("data", entry.getValue().get("plane"));
    }

    Entry<Envelope, Map<String, Object>> modelSys = broadcasts.stream()
        .filter(b -> b.getKey().subType == SubType.MODEL && b.getKey().subFolder == SubFolder.SYSTEM
        )
        .findFirst().orElseThrow();
    assertEquals(GUID, modelSys.getKey().deviceGuid);
    Map<String, Object> sysContent = (Map<String, Object>) modelSys.getValue().get("content");
    assertEquals(Map.of("system", "2.1.0"), sysContent.get("software"));
    assertEquals("1.5.7", sysContent.get("version"));
  }
}
