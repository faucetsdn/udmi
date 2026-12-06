package com.google.bos.udmi.service.messaging.impl;

import static com.google.udmi.util.JsonUtil.fromString;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.api.core.ApiFutures;
import com.google.bos.udmi.service.messaging.impl.MessageBase.Bundle;
import com.google.bos.udmi.service.pod.UdmiServicePod;
import com.google.cloud.pubsub.v1.AckReplyConsumer;
import com.google.cloud.pubsub.v1.Publisher;
import com.google.cloud.pubsub.v1.Subscriber;
import com.google.common.base.Strings;
import com.google.protobuf.ByteString;
import com.google.protobuf.Timestamp;
import com.google.pubsub.v1.PubsubMessage;
import com.google.udmi.util.MessageValidator;
import java.util.Date;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import udmi.schema.Category;
import udmi.schema.EndpointConfiguration;
import udmi.schema.EndpointConfiguration.Protocol;
import udmi.schema.Envelope;
import udmi.schema.Envelope.Plane;
import udmi.schema.Envelope.SubFolder;
import udmi.schema.Envelope.SubType;
import udmi.schema.UdmiConfig;
import udmi.schema.UufiControl;
import udmi.schema.UufiControlBlock;
import udmi.schema.UufiControlBlock.Action;
import udmi.schema.UufiControlBlock.Result;

/**
 * Tests for PubSub message pipe including UUFI verbatim attribute parity.
 */
public class PubSubPipeTest extends MessagePipeTestBase {

  @Override
  protected void augmentConfig(EndpointConfiguration configuration, boolean reversed) {
    configuration.protocol = Protocol.PUBSUB;
  }

  protected boolean environmentIsEnabled() {
    boolean environmentEnabled = !Strings.isNullOrEmpty(PubSubPipe.EMULATOR_HOST);
    if (!environmentEnabled) {
      debug("Skipping test because no emulator defined in " + PubSubPipe.EMULATOR_HOST_ENV);
    }
    return environmentEnabled;
  }

  @Test
  public void publishAndReceiveUufiVerbatimAttributesAndRejectNonObjects() {
    Publisher mockPublisher = mock(Publisher.class);
    when(mockPublisher.getTopicNameString()).thenReturn("projects/test-proj/topics/udmi_uufi");
    when(mockPublisher.publish(any(PubsubMessage.class)))
        .thenReturn(ApiFutures.immediateFuture("msg-1"));

    EndpointConfiguration config = new EndpointConfiguration();
    config.name = "uufi";
    config.protocol = Protocol.PUBSUB;
    config.hostname = "test-proj";
    config.send_id = "udmi_uufi";

    PubSubPipe pipe = new PubSubPipe(config) {
      @Override
      Publisher getPublisher(String topicName) {
        return mockPublisher;
      }
    };

    try {
      Envelope uufiEnv = new Envelope();
      uufiEnv.plane = Plane.CONTROL;
      uufiEnv.subType = SubType.STATE;
      uufiEnv.subFolder = SubFolder.POINTSET;
      uufiEnv.deviceRegistryId = "ZZ-TRI-FECTA";
      uufiEnv.deviceId = "AHU-1";
      uufiEnv.transactionId = "UUFI:txn-1";
      uufiEnv.principal = "app@";

      UufiControl queryControl = new UufiControl();
      queryControl.version = "1.5.7";
      queryControl.timestamp = new Date();
      queryControl.control = new UufiControlBlock();
      queryControl.control.action = Action.QUERY;
      pipe.publish(new Bundle(uufiEnv, queryControl));

      Envelope controlEnv = new Envelope();
      controlEnv.plane = Plane.CONTROL;
      controlEnv.subType = SubType.CONFIG;
      controlEnv.subFolder = SubFolder.POINTSET;
      controlEnv.transactionId = "UUFI:txn-2";
      controlEnv.updateFrom = "7";
      controlEnv.gatewayId = "GAT-1";

      UufiControl missingControl = new UufiControl();
      missingControl.version = "1.5.7";
      missingControl.timestamp = new Date();
      missingControl.control = new UufiControlBlock();
      missingControl.control.result = Result.MISSING;
      pipe.publish(new Bundle(controlEnv, missingControl));

      ArgumentCaptor<PubsubMessage> captor = ArgumentCaptor.forClass(PubsubMessage.class);
      verify(mockPublisher, org.mockito.Mockito.times(3)).publish(captor.capture());

      PubsubMessage queryMsg = captor.getAllValues().get(1);
      assertEquals("control", queryMsg.getAttributesMap().get("plane"));
      assertFalse(queryMsg.getAttributesMap().containsKey("content"));
      assertEquals("UUFI:txn-1", queryMsg.getAttributesMap().get("transactionId"));
      assertEquals("app@", queryMsg.getAttributesMap().get("principal"));
      UufiControl decodedQuery =
          fromString(UufiControl.class, queryMsg.getData().toStringUtf8());
      assertEquals(Action.QUERY, decodedQuery.control.action);

      PubsubMessage controlMsg = captor.getAllValues().get(2);
      assertEquals("7", controlMsg.getAttributesMap().get("updateFrom"));
      assertEquals("GAT-1", controlMsg.getAttributesMap().get("gatewayId"));
      UufiControl decodedControl =
          fromString(UufiControl.class, controlMsg.getData().toStringUtf8());
      assertEquals(Result.MISSING, decodedControl.control.result);

      // Receive wire "null" and bare string -> error bundle preserving subFolder, no duplicate
      AckReplyConsumer ack = mock(AckReplyConsumer.class);
      PubsubMessage inboundNull = PubsubMessage.newBuilder()
          .setMessageId("100")
          .setPublishTime(Timestamp.newBuilder().setSeconds(1700000000L).build())
          .putAttributes("plane", "data")
          .putAttributes("subType", "state")
          .putAttributes("subFolder", "pointset")
          .putAttributes("source", "client-a")
          .putAttributes("principal", "app@")
          .setData(ByteString.copyFromUtf8("null"))
          .build();
      pipe.receiveMessage(inboundNull, ack);
      Bundle polledNull = pipe.poll();
      assertNotNull(polledNull.message);
      assertEquals("null", polledNull.payload);
      assertEquals("pointset", polledNull.attributesMap.get("subFolder"));
      // No pubsub+ source rewriting and no synthesized publishTime/transactionId on UUFI pipe
      assertEquals("client-a", polledNull.attributesMap.get("source"));
      assertNull(polledNull.attributesMap.get("publishTime"));
      assertNull(polledNull.attributesMap.get("transactionId"));
      assertNull(pipe.poll());

      // Valid JSON object with whitespace preserves exact raw string payload & verbatim attributes
      PubsubMessage inboundValid = PubsubMessage.newBuilder()
          .setMessageId("101b")
          .setPublishTime(Timestamp.newBuilder().setSeconds(1700000001L).build())
          .putAttributes("plane", "data")
          .putAttributes("subType", "config")
          .putAttributes("subFolder", "pointset")
          .putAttributes("source", "udmis")
          .putAttributes("principal", "client-a@")
          .putAttributes("transactionId", "UUFI:raw-1")
          .putAttributes("publishTime", "2026-12-05T10:00:00Z")
          .setData(ByteString.copyFromUtf8("\n  {\"set_value\": 22.5, \"units\": null}  "))
          .build();
      pipe.receiveMessage(inboundValid, ack);
      Bundle polledValid = pipe.poll();
      assertNull(polledValid.message, "Valid raw object bundle carries text in payload only");
      assertEquals("\n  {\"set_value\": 22.5, \"units\": null}  ", polledValid.payload);
      assertEquals("udmis", polledValid.envelope.source,
          "UUFI PubSub pipe must not rewrite source with 'pubsub+'");
      assertEquals(Plane.DATA, polledValid.envelope.plane);

      // Non-UTC publishTime offset rejected before Date conversion erases offset
      PubsubMessage inboundNonUtc = PubsubMessage.newBuilder()
          .setMessageId("101d")
          .setPublishTime(Timestamp.newBuilder().setSeconds(1700000001L).build())
          .putAttributes("plane", "data")
          .putAttributes("subType", "config")
          .putAttributes("subFolder", "pointset")
          .putAttributes("source", "client-a")
          .putAttributes("principal", "client-a@")
          .putAttributes("transactionId", "UUFI:raw-2")
          .putAttributes("publishTime", "2026-12-05T10:00:00+02:00")
          .setData(ByteString.copyFromUtf8("{\"set_value\": 22.5}"))
          .build();
      pipe.receiveMessage(inboundNonUtc, ack);
      Bundle polledNonUtc = pipe.poll();
      assertNotNull(polledNonUtc.message, "Non-UTC publishTime must emit error bundle");

      // Trailing tokens rejected
      PubsubMessage inboundTrailing = PubsubMessage.newBuilder()
          .setMessageId("101c")
          .setPublishTime(Timestamp.newBuilder().setSeconds(1700000001L).build())
          .putAttributes("plane", "data")
          .putAttributes("subType", "config")
          .putAttributes("subFolder", "pointset")
          .putAttributes("source", "client-a")
          .putAttributes("principal", "client-a@")
          .setData(ByteString.copyFromUtf8("{\"set_value\": 22.5} garbage"))
          .build();
      pipe.receiveMessage(inboundTrailing, ack);
      Bundle polledTrailing = pipe.poll();
      assertNotNull(polledTrailing.payload);
      assertNotNull(polledTrailing.message);

      // Non-UUFI pipe retains legacy source rewriting, synthesized attrs, and raw empty string
      EndpointConfiguration targetConfig = new EndpointConfiguration();
      targetConfig.name = "target";
      targetConfig.protocol = Protocol.PUBSUB;
      targetConfig.hostname = "test-proj";
      PubSubPipe targetPipe = new PubSubPipe(targetConfig) {
        @Override
        Publisher getPublisher(String topicName) {
          return null;
        }
      };
      try {
        PubsubMessage deviceEmpty = PubsubMessage.newBuilder()
            .setMessageId("102")
            .setPublishTime(Timestamp.newBuilder().setSeconds(1700000002L).build())
            .putAttributes("subType", "events")
            .putAttributes("subFolder", "blobset")
            .putAttributes("source", "implicit")
            .setData(ByteString.copyFromUtf8("\"\""))
            .build();
        targetPipe.receiveMessage(deviceEmpty, ack);
        Bundle polledTarget = targetPipe.poll();
        assertEquals("\"\"", polledTarget.message);
        assertEquals("pubsub+implicit", polledTarget.envelope.source);
        assertEquals("PS:102", polledTarget.envelope.transactionId);
        assertNotNull(polledTarget.envelope.publishTime);
      } finally {
        targetPipe.shutdown();
      }
    } finally {
      pipe.shutdown();
    }
  }

  private PubsubMessage captureStartupMessage(String name, String recvId, String sendId) {
    Publisher mockPublisher = mock(Publisher.class);
    when(mockPublisher.getTopicNameString()).thenReturn("projects/test-proj/topics/" + sendId);
    when(mockPublisher.publish(any(PubsubMessage.class)))
        .thenReturn(ApiFutures.immediateFuture("hello-1"));

    Subscriber mockSubscriber = mock(Subscriber.class);
    if (recvId != null) {
      when(mockSubscriber.getSubscriptionNameString())
          .thenReturn("projects/test-proj/subscriptions/" + recvId);
      when(mockSubscriber.stopAsync()).thenReturn(mockSubscriber);
    }

    EndpointConfiguration config = new EndpointConfiguration();
    config.name = name;
    config.protocol = Protocol.PUBSUB;
    config.hostname = "test-proj";
    config.recv_id = recvId;
    config.send_id = sendId;

    PubSubPipe pipe = new PubSubPipe(config) {
      @Override
      Publisher getPublisher(String topicName) {
        return mockPublisher;
      }

      @Override
      Subscriber getSubscriber(String subName) {
        return mockSubscriber;
      }
    };
    try {
      ArgumentCaptor<PubsubMessage> captor = ArgumentCaptor.forClass(PubsubMessage.class);
      verify(mockPublisher, times(1)).publish(captor.capture());
      return captor.getValue();
    } finally {
      pipe.shutdown();
    }
  }

  private void assertUufiStartupBroadcast(MessageValidator validator, PubsubMessage msg,
      String expectedContainerId) {
    Map<String, String> attrs = msg.getAttributesMap();
    String body = msg.getData().toStringUtf8();
    List<String> envelopeErrors = validator.validateObject("envelope", attrs);
    List<String> bodyErrors = validator.validateMessage("control_uufi", body);

    assertAll("UUFI startup broadcast for " + expectedContainerId + " attrs=" + attrs,
        () -> assertEquals("control", attrs.get("plane")),
        () -> assertEquals("udmis", attrs.get("source")),
        () -> assertEquals("config", attrs.get("subType")),
        () -> assertEquals("udmi", attrs.get("subFolder")),
        () -> assertFalse(attrs.containsKey("principal")),
        () -> assertFalse(attrs.containsKey("deviceRegistryId")),
        () -> assertFalse(attrs.containsKey("deviceId")),
        () -> assertTrue(MessageValidator.isStrictUtcDateTime(attrs.get("publishTime")),
            "Expected strict UTC Z publishTime, got " + attrs.get("publishTime")),
        () -> assertEquals(List.of(), envelopeErrors, "Envelope validation errors"),
        () -> assertEquals(List.of(), bodyErrors, "control_uufi validation errors")
    );

    UufiControl decoded = fromString(UufiControl.class, body);
    assertEquals(UdmiServicePod.UDMI_VERSION, decoded.version);
    assertNotNull(decoded.timestamp);
    assertNotNull(decoded.control);
    assertNull(decoded.control.action);
    assertNull(decoded.control.result);
    assertNotNull(decoded.control.status);
    assertEquals(Category.SYSTEM_BASE_START, decoded.control.status.category);
    assertEquals(300, decoded.control.status.level);
    assertEquals("UUFI publisher started (" + expectedContainerId + ")",
        decoded.control.status.message);
    assertEquals(decoded.timestamp, decoded.control.status.timestamp);
  }

  private void assertLegacyStartupHello(PubsubMessage msg) {
    Map<String, String> attrs = msg.getAttributesMap();
    assertFalse(attrs.containsKey("plane"));
    assertFalse(attrs.containsKey("source"));
    assertEquals("config", attrs.get("subType"));
    assertEquals("udmi", attrs.get("subFolder"));
    assertNotNull(attrs.get("publishTime"));

    UdmiConfig decoded = fromString(UdmiConfig.class, msg.getData().toStringUtf8());
    assertNotNull(decoded.setup);
    assertEquals(UdmiServicePod.UDMI_VERSION, decoded.setup.udmi_version);
  }

  @Test
  public void uufiOutputPipesEmitControlBroadcastAndNonUufiEmitLegacyHello() {
    MessageValidator validator = MessageValidator.strictFromClasspath("schema");

    PubsubMessage uufiSidecar = captureStartupMessage("uufi", null, "udmi_uufi");
    PubsubMessage uufiEvents = captureStartupMessage("uufi_events", "udmi_target-uufi",
        "udmi_uufi");
    PubsubMessage uufiMain = captureStartupMessage("uufi", "udmi_uufi-udmis", "udmi_target");
    PubsubMessage statePipe = captureStartupMessage("state", "udmi_state-udmis", "udmi_target");

    assertAll(
        () -> assertUufiStartupBroadcast(validator, uufiSidecar, "uufi"),
        () -> assertUufiStartupBroadcast(validator, uufiEvents, "uufi_events"),
        () -> assertLegacyStartupHello(uufiMain),
        () -> assertLegacyStartupHello(statePipe)
    );
  }
}
