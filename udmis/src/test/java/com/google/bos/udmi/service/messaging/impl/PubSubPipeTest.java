package com.google.bos.udmi.service.messaging.impl;

import static com.google.udmi.util.JsonUtil.fromString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.api.core.ApiFutures;
import com.google.bos.udmi.service.messaging.impl.MessageBase.Bundle;
import com.google.cloud.pubsub.v1.AckReplyConsumer;
import com.google.cloud.pubsub.v1.Publisher;
import com.google.common.base.Strings;
import com.google.protobuf.ByteString;
import com.google.protobuf.Timestamp;
import com.google.pubsub.v1.PubsubMessage;
import java.util.Date;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import udmi.schema.EndpointConfiguration;
import udmi.schema.EndpointConfiguration.Protocol;
import udmi.schema.Envelope;
import udmi.schema.Envelope.SubFolder;
import udmi.schema.Envelope.SubType;
import udmi.schema.UufiControl;
import udmi.schema.UufiControlBlock;
import udmi.schema.UufiControlBlock.Action;
import udmi.schema.UufiControlBlock.Result;

/**
 * Tests for PubSub message pipe.
 */
public class PubSubPipeTest extends MessagePipeTestBase {

  @Override
  protected void augmentConfig(EndpointConfiguration configuration, boolean reversed) {
    configuration.protocol = Protocol.PUBSUB;
  }

  protected boolean environmentIsEnabled() {
    boolean environmentEnabled = !Strings.isNullOrEmpty(PubSubPipe.EMULATOR_HOST);
    if (!environmentEnabled) {
      debug(
          "Skipping test because no emulator defined in " + PubSubPipe.EMULATOR_HOST_ENV);
    }
    return environmentEnabled;
  }

  @Test
  public void publishAndReceiveUufiControlPayloadsAndRejectNonObjects() {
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
      // 1. Publish UufiControl(action=query) with uufiChannel=true (no synthetic gatewayId)
      Envelope uufiEnv = new Envelope();
      uufiEnv.subType = SubType.STATE;
      uufiEnv.subFolder = SubFolder.POINTSET;
      uufiEnv.deviceRegistryId = "reg-1";
      uufiEnv.deviceId = "dev-1";
      uufiEnv.transactionId = "UUFI:txn-1";
      uufiEnv.principal = "app@";

      UufiControl queryControl = new UufiControl();
      queryControl.version = "1.5.7";
      queryControl.timestamp = new Date();
      queryControl.control = new UufiControlBlock();
      queryControl.control.action = Action.QUERY;

      Bundle queryBundle = new Bundle(uufiEnv, queryControl);
      queryBundle.uufiChannel = true;
      pipe.publish(queryBundle);

      // 2. Publish UufiControl(result=missing) -> JSON object with control.result="missing"
      Envelope controlEnv = new Envelope();
      controlEnv.subType = SubType.CONFIG;
      controlEnv.subFolder = SubFolder.POINTSET;
      controlEnv.transactionId = "UUFI:txn-2";
      controlEnv.gatewayId = "gw-real";

      UufiControl missingControl = new UufiControl();
      missingControl.version = "1.5.7";
      missingControl.timestamp = new Date();
      missingControl.control = new UufiControlBlock();
      missingControl.control.result = Result.MISSING;

      pipe.publish(new Bundle(controlEnv, missingControl));

      ArgumentCaptor<PubsubMessage> captor = ArgumentCaptor.forClass(PubsubMessage.class);
      // 1 hello bundle from constructor + 2 explicit publishes = 3 total
      verify(mockPublisher, org.mockito.Mockito.times(3)).publish(captor.capture());

      PubsubMessage queryMsg = captor.getAllValues().get(1);
      assertFalse(queryMsg.getAttributesMap().containsKey("gatewayId"),
          "Internal uufi gatewayId marker must be omitted from PubSub attributes");
      assertEquals("UUFI:txn-1", queryMsg.getAttributesMap().get("transactionId"));
      assertEquals("app@", queryMsg.getAttributesMap().get("principal"));
      UufiControl decodedQuery =
          fromString(UufiControl.class, queryMsg.getData().toStringUtf8());
      assertNotNull(decodedQuery.control);
      assertEquals(Action.QUERY, decodedQuery.control.action);

      PubsubMessage controlMsg = captor.getAllValues().get(2);
      assertEquals("gw-real", controlMsg.getAttributesMap().get("gatewayId"),
          "Non-uufi gatewayId must be preserved");
      UufiControl decodedControl =
          fromString(UufiControl.class, controlMsg.getData().toStringUtf8());
      assertNotNull(decodedControl.control);
      assertEquals(Result.MISSING, decodedControl.control.result);

      // 3. Receive wire "null" and bare JSON string "\"delete\"" (both rejected on UUFI pipe)
      AckReplyConsumer ack = mock(AckReplyConsumer.class);
      PubsubMessage inboundNull = PubsubMessage.newBuilder()
          .setMessageId("100")
          .setPublishTime(Timestamp.newBuilder().setSeconds(1700000000L).build())
          .putAttributes("subType", "state")
          .putAttributes("subFolder", "pointset")
          .putAttributes("source", "client-a")
          .putAttributes("principal", "app@")
          .setData(ByteString.copyFromUtf8("null"))
          .build();
      pipe.receiveMessage(inboundNull, ack);
      Bundle polledNull = pipe.poll();
      assertNotNull(polledNull.message, "null payload on UUFI pipe must produce an error bundle");
      assertEquals("null", polledNull.payload);
      assertEquals("pointset", polledNull.attributesMap.get("subFolder"),
          "UUFI error bundle must preserve originating subFolder");

      PubsubMessage inboundBareString = PubsubMessage.newBuilder()
          .setMessageId("101")
          .setPublishTime(Timestamp.newBuilder().setSeconds(1700000001L).build())
          .putAttributes("subType", "config")
          .putAttributes("subFolder", "pointset")
          .putAttributes("source", "client-a")
          .putAttributes("principal", "client-a@")
          .setData(ByteString.copyFromUtf8("\"delete\""))
          .build();
      pipe.receiveMessage(inboundBareString, ack);
      Bundle polledBareString = pipe.poll();
      assertNotNull(polledBareString.message,
          "Bare JSON string on UUFI pipe must produce an error bundle");
      assertEquals("\"delete\"", polledBareString.payload);
      assertEquals("pointset", polledBareString.attributesMap.get("subFolder"),
          "UUFI error bundle must preserve originating subFolder for control error reply");
      assertNull(pipe.poll(), "UUFI error path must not emit a duplicate RawString bundle");

      // 3b. Null message string on UUFI pipe still sets non-null payload for BundleException
      pipe.receiveMessage(new java.util.HashMap<>(java.util.Map.of(
          "subType", "config",
          "subFolder", "pointset",
          "source", "client-a",
          "principal", "client-a@")), (String) null);
      Bundle polledNullStr = pipe.poll();
      assertNotNull(polledNullStr.message, "Null messageString must produce an error bundle");
      assertEquals("", polledNullStr.payload,
          "receiveException must normalize null messageString to empty string");

      // 3c. Leading whitespace on valid JSON object succeeds; trailing tokens fail fast
      PubsubMessage inboundWhitespace = PubsubMessage.newBuilder()
          .setMessageId("101b")
          .setPublishTime(Timestamp.newBuilder().setSeconds(1700000001L).build())
          .putAttributes("subType", "config")
          .putAttributes("subFolder", "pointset")
          .putAttributes("source", "client-a")
          .putAttributes("principal", "client-a@")
          .setData(ByteString.copyFromUtf8("\n  {\"set_value\": 22.5}  "))
          .build();
      pipe.receiveMessage(inboundWhitespace, ack);
      Bundle polledWs = pipe.poll();
      assertNull(polledWs.payload, "Valid JSON with leading whitespace must not produce error");
      assertNotNull(polledWs.message);
      assertEquals(true, polledWs.uufiChannel);

      PubsubMessage inboundTrailing = PubsubMessage.newBuilder()
          .setMessageId("101c")
          .setPublishTime(Timestamp.newBuilder().setSeconds(1700000001L).build())
          .putAttributes("subType", "config")
          .putAttributes("subFolder", "pointset")
          .putAttributes("source", "client-a")
          .putAttributes("principal", "client-a@")
          .setData(ByteString.copyFromUtf8("{\"set_value\": 22.5} garbage"))
          .build();
      pipe.receiveMessage(inboundTrailing, ack);
      Bundle polledTrailing = pipe.poll();
      assertNotNull(polledTrailing.payload, "Trailing tokens after JSON object must fail");
      assertNotNull(polledTrailing.message);

      // 4. Non-UUFI pipe preserves raw empty JSON string as message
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
            .setData(ByteString.copyFromUtf8("\"\""))
            .build();
        targetPipe.receiveMessage(deviceEmpty, ack);
        Bundle polledTarget = targetPipe.poll();
        assertEquals("\"\"", polledTarget.message);
      } finally {
        targetPipe.shutdown();
      }
    } finally {
      pipe.shutdown();
    }
  }
}
