package com.google.bos.udmi.service.messaging.impl;

import static com.google.bos.udmi.service.messaging.impl.MessagePipeTestBase.TEST_DESTINATION;
import static com.google.bos.udmi.service.messaging.impl.MessagePipeTestBase.TEST_NAMESPACE;
import static com.google.bos.udmi.service.messaging.impl.MessagePipeTestBase.TEST_SOURCE;
import static com.google.bos.udmi.service.messaging.impl.MessagePipeTestBase.makeTestEnvelope;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.bos.udmi.service.core.ProcessorTestBase;
import com.google.bos.udmi.service.messaging.MessageDispatcher;
import com.google.udmi.util.JsonUtil;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import udmi.schema.DiscoveryConfig;
import udmi.schema.EndpointConfiguration;
import udmi.schema.EndpointConfiguration.Protocol;
import udmi.schema.Envelope;
import udmi.schema.Envelope.SubFolder;
import udmi.schema.Envelope.SubType;
import udmi.schema.GatewayConfig;
import udmi.schema.LocalnetModel;
import udmi.schema.PointsetEvents;

/**
 * Basic unit tests for the message dispatcher.
 */
public class MessageDispatcherImplTest {

  public static final long GET_TIMEOUT_SEC = 1;

  List<Object> devNullCapture = Collections.synchronizedList(new ArrayList<>());

  private EndpointConfiguration getConfiguration(boolean reversed) {
    EndpointConfiguration config = new EndpointConfiguration();
    config.protocol = Protocol.LOCAL;
    config.hostname = TEST_NAMESPACE;
    config.recv_id = reversed ? TEST_DESTINATION : TEST_SOURCE;
    config.send_id = reversed ? TEST_SOURCE : TEST_DESTINATION;
    return config;
  }

  private MessageDispatcher getReversedDispatcher() {
    MessageDispatcherImpl messageDispatcher = new MessageDispatcherImpl(getConfiguration(true));
    messageDispatcher.setThreadEnvelope(makeTestEnvelope(false));
    return messageDispatcher;
  }

  @Test
  public void activation() {
    MessageDispatcher dispatcher = new TestingDispatcher();
    Assertions.assertFalse(dispatcher.isActive());
    dispatcher.activate();
    Assertions.assertTrue(dispatcher.isActive());
    assertThrows(Exception.class, dispatcher::activate);
    dispatcher.shutdown();
  }

  @Test
  public void publishMessages() throws Exception {
    MessageDispatcher dispatcher = new TestingDispatcher();
    CompletableFuture<GatewayConfig> future = new CompletableFuture<>();
    dispatcher.registerHandler(GatewayConfig.class, future::complete);
    dispatcher.registerHandler(DiscoveryConfig.class, message -> {
    });
    getReversedDispatcher().publish(new PointsetEvents());
    getReversedDispatcher().publish(new LocalnetModel());
    getReversedDispatcher().publish(new GatewayConfig());
    assertEquals(0, devNullCapture.size());
    assertThrows(TimeoutException.class, () -> future.get(GET_TIMEOUT_SEC, TimeUnit.SECONDS));
    assertEquals(0, dispatcher.getHandlerCount(LocalnetModel.class), "processed LocalnetModel");
    dispatcher.activate();
    JsonUtil.safeSleep(ProcessorTestBase.ASYNC_PROCESSING_DELAY_MS);
    assertNotNull(future.get(GET_TIMEOUT_SEC, TimeUnit.SECONDS));
    assertEquals(1, dispatcher.getHandlerCount(LocalnetModel.class), "processed LocalnetModel");
    assertEquals(1, dispatcher.getHandlerCount(GatewayConfig.class), "processed GatewayConfig");
    assertEquals(0, dispatcher.getHandlerCount(DiscoveryConfig.class), "processed DiscoveryConfig");
    assertEquals(2, devNullCapture.size());
    dispatcher.shutdown();
  }

  @Test
  public void registryScopedModelDiscoveryConfigDispatchesTypedHandler() throws Exception {
    MessageDispatcherImpl dispatcher = new TestingDispatcher();
    CompletableFuture<DiscoveryConfig> future = new CompletableFuture<>();
    CompletableFuture<Envelope> envFuture = new CompletableFuture<>();
    dispatcher.registerHandler(DiscoveryConfig.class, message -> {
      envFuture.complete(dispatcher.getContinuation(message).getEnvelope());
      future.complete(message);
    });
    dispatcher.activate();

    Envelope env = new Envelope();
    env.deviceRegistryId = MessagePipeTestBase.TEST_REGISTRY;
    env.deviceId = null;
    env.subType = SubType.CONFIG;
    env.subFolder = SubFolder.DISCOVERY;
    env.subSetKey = "model";

    MessageDispatcherImpl reversed = new MessageDispatcherImpl(getConfiguration(true));
    reversed.withEnvelope(env).publish(new DiscoveryConfig());

    DiscoveryConfig received = future.get(GET_TIMEOUT_SEC, TimeUnit.SECONDS);
    Envelope receivedEnv = envFuture.get(GET_TIMEOUT_SEC, TimeUnit.SECONDS);
    dispatcher.shutdown();
    assertNotNull(received);
    assertEquals("model", receivedEnv.subSetKey);
    assertEquals(null, receivedEnv.deviceId);
    assertEquals(1, dispatcher.getHandlerCount(DiscoveryConfig.class));
  }

  @Test
  public void explicitPlaneBypassesPojoCoercionAndPreservesChannelCoordinates() throws Exception {
    MessageDispatcherImpl dispatcher = new TestingDispatcher();
    CompletableFuture<Object> future = new CompletableFuture<>();
    dispatcher.registerHandler(Object.class, future::complete);
    dispatcher.activate();

    Envelope env = new Envelope();
    env.plane = "data";
    env.deviceRegistryId = MessagePipeTestBase.TEST_REGISTRY;
    env.deviceId = "AHU-1";
    env.subType = SubType.CONFIG;
    env.subFolder = SubFolder.SYSTEM;

    // String "300" must NOT be coerced to integer 300 by SystemConfig POJO binding.
    Map<String, Object> rawPayload = Map.of(
        "version", "1.5.7",
        "timestamp", "2026-12-05T10:00:00Z",
        "min_loglevel", "300");
    MessageDispatcherImpl reversed = new MessageDispatcherImpl(getConfiguration(true));
    reversed.withEnvelope(env).publish(rawPayload);

    Object received = future.get(GET_TIMEOUT_SEC, TimeUnit.SECONDS);
    dispatcher.shutdown();
    assertEquals(true, received instanceof Map, "Expected raw Map without POJO coercion");
    assertEquals("300", ((Map<?, ?>) received).get("min_loglevel"));
  }

  class TestingDispatcher extends MessageDispatcherImpl {

    public TestingDispatcher() {
      super(getConfiguration(false));
      setThreadEnvelope(makeTestEnvelope(false));
    }

    @Override
    protected void devNullHandler(Object message) {
      devNullCapture.add(message);
    }
  }

  @AfterEach
  void resetForTest() {
    LocalMessagePipe.resetForTestStatic();
  }
}
