/*
 * Copyright 2026 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.bos.udmi.bridgehead.proxy;

import static com.google.bos.udmi.bridgehead.proxy.JwtAuthenticatorTest.generateEcKeyPair;
import static com.google.bos.udmi.bridgehead.proxy.JwtAuthenticatorTest.generateRsaKeyPair;
import static com.google.bos.udmi.bridgehead.proxy.JwtAuthenticatorTest.selfSignCert;
import static com.google.bos.udmi.bridgehead.proxy.JwtAuthenticatorTest.signJwt;
import static com.google.bos.udmi.bridgehead.proxy.JwtAuthenticatorTest.toPem;
import static com.google.bos.udmi.bridgehead.proxy.JwtAuthenticatorTest.writeDevice;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.mqtt.MqttConnAckMessage;
import io.netty.handler.codec.mqtt.MqttConnAckVariableHeader;
import io.netty.handler.codec.mqtt.MqttConnectMessage;
import io.netty.handler.codec.mqtt.MqttConnectPayload;
import io.netty.handler.codec.mqtt.MqttConnectReturnCode;
import io.netty.handler.codec.mqtt.MqttConnectVariableHeader;
import io.netty.handler.codec.mqtt.MqttDecoder;
import io.netty.handler.codec.mqtt.MqttEncoder;
import io.netty.handler.codec.mqtt.MqttFixedHeader;
import io.netty.handler.codec.mqtt.MqttMessage;
import io.netty.handler.codec.mqtt.MqttMessageIdVariableHeader;
import io.netty.handler.codec.mqtt.MqttMessageType;
import io.netty.handler.codec.mqtt.MqttPubAckMessage;
import io.netty.handler.codec.mqtt.MqttPublishMessage;
import io.netty.handler.codec.mqtt.MqttPublishVariableHeader;
import io.netty.handler.codec.mqtt.MqttQoS;
import io.netty.handler.codec.mqtt.MqttSubAckMessage;
import io.netty.handler.codec.mqtt.MqttSubAckPayload;
import io.netty.handler.codec.mqtt.MqttSubscribeMessage;
import io.netty.handler.codec.mqtt.MqttSubscribePayload;
import io.netty.handler.codec.mqtt.MqttTopicSubscription;
import io.netty.handler.codec.mqtt.MqttVersion;
import io.netty.handler.ssl.ClientAuth;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * End-to-end TLS integration tests for {@link MqttJwtProxy} against an in-process mTLS mock broker.
 */
class MqttJwtProxyIntegrationTest {

  private static final String PROJECT = "test-project";
  private static final String REGISTRY = "ZZ-TRI-FECTA";

  @TempDir
  Path tempDir;

  private Path siteDir;
  private Path certPath;
  private Path keyPath;
  private X509Certificate serverCert;
  private KeyPair rsaDeviceKp;
  private KeyPair ecDeviceKp;

  private EventLoopGroup testGroup;
  private Channel mockBrokerChannel;
  private final BlockingQueue<MqttMessage> brokerReceived = new LinkedBlockingQueue<>();
  private final AtomicReference<Channel> brokerActiveClient = new AtomicReference<>();

  private MqttJwtProxy proxy;
  private InetSocketAddress proxyAddr;

  @BeforeEach
  void setUp() throws Exception {
    siteDir = tempDir.resolve("site_model");
    Files.createDirectories(siteDir);
    Files.writeString(
        siteDir.resolve("cloud_iot_config.json"),
        "{\"registry_id\": \"" + REGISTRY + "\", \"cloud_region\": \"us-central1\"}");

    KeyPair brokerKp = generateRsaKeyPair();
    serverCert = selfSignCert(brokerKp, "SHA256withRSA", "CN=localhost");
    certPath = tempDir.resolve("server.crt");
    keyPath = tempDir.resolve("server.key");
    Files.writeString(certPath, toPem(serverCert));
    Files.writeString(keyPath, toPem(brokerKp.getPrivate()));

    rsaDeviceKp = generateRsaKeyPair();
    writeDevice(siteDir, "AHU-1", "RS256", "rsa_public.pem", toPem(rsaDeviceKp.getPublic()));

    ecDeviceKp = generateEcKeyPair();
    writeDevice(siteDir, "GAT-123", "ES256", "ec_public.pem", toPem(ecDeviceKp.getPublic()));

    testGroup = new NioEventLoopGroup(2);
    SslContext brokerSsl = SslContextBuilder.forServer(brokerKp.getPrivate(), serverCert)
        .clientAuth(ClientAuth.REQUIRE)
        .trustManager(serverCert)
        .build();

    ServerBootstrap brokerBootstrap = new ServerBootstrap()
        .group(testGroup)
        .channel(NioServerSocketChannel.class)
        .childHandler(new ChannelInitializer<SocketChannel>() {
          @Override
          protected void initChannel(SocketChannel ch) {
            ch.pipeline().addLast(brokerSsl.newHandler(ch.alloc()));
            ch.pipeline().addLast(new MqttDecoder(1024 * 1024));
            ch.pipeline().addLast(MqttEncoder.INSTANCE);
            ch.pipeline().addLast(new SimpleChannelInboundHandler<MqttMessage>() {
              @Override
              protected void channelRead0(ChannelHandlerContext ctx, MqttMessage msg) {
                brokerActiveClient.set(ctx.channel());
                if (msg instanceof MqttPublishMessage pub) {
                  brokerReceived.add(new MqttPublishMessage(
                      pub.fixedHeader(),
                      pub.variableHeader(),
                      pub.payload().retainedDuplicate()));
                  if (pub.fixedHeader().qosLevel() == MqttQoS.AT_LEAST_ONCE) {
                    ctx.writeAndFlush(new MqttPubAckMessage(
                        new MqttFixedHeader(
                            MqttMessageType.PUBACK, false, MqttQoS.AT_MOST_ONCE, false, 0),
                        MqttMessageIdVariableHeader.from(pub.variableHeader().packetId())));
                  }
                  return;
                }
                brokerReceived.add(msg);
                if (msg instanceof MqttConnectMessage) {
                  ctx.writeAndFlush(new MqttConnAckMessage(
                      new MqttFixedHeader(
                          MqttMessageType.CONNACK, false, MqttQoS.AT_MOST_ONCE, false, 0),
                      new MqttConnAckVariableHeader(
                          MqttConnectReturnCode.CONNECTION_ACCEPTED, false)));
                } else if (msg instanceof MqttSubscribeMessage sub) {
                  int[] qos = sub.payload().topicSubscriptions().stream()
                      .mapToInt(s -> s.qualityOfService().value()).toArray();
                  ctx.writeAndFlush(new MqttSubAckMessage(
                      new MqttFixedHeader(
                          MqttMessageType.SUBACK, false, MqttQoS.AT_MOST_ONCE, false, 0),
                      MqttMessageIdVariableHeader.from(sub.variableHeader().messageId()),
                      new MqttSubAckPayload(qos)));
                }
              }
            });
          }
        });
    mockBrokerChannel = brokerBootstrap.bind("127.0.0.1", 0).sync().channel();
    int brokerPort = ((InetSocketAddress) mockBrokerChannel.localAddress()).getPort();

    ProxyConfig config = new ProxyConfig(
        "127.0.0.1",
        0,
        certPath,
        keyPath,
        "127.0.0.1",
        brokerPort,
        true,
        certPath,
        certPath,
        keyPath,
        siteDir,
        null,
        5,
        1800);
    proxy = new MqttJwtProxy(config);
    proxyAddr = proxy.start();
  }

  @AfterEach
  void tearDown() {
    if (proxy != null) {
      proxy.close();
    }
    if (mockBrokerChannel != null) {
      mockBrokerChannel.close().syncUninterruptibly();
    }
    if (testGroup != null) {
      testGroup.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
    }
  }

  @Test
  void rs256ConnectRewritesIdentityAndGatewayAttachPubAckedLocally() throws Exception {
    BlockingQueue<MqttMessage> clientInbox = new LinkedBlockingQueue<>();
    Channel client = connectOneWayTlsClient(clientInbox);
    try {
      String jwt = signJwt("RS256", rsaDeviceKp.getPrivate(), PROJECT,
          Instant.now(), Instant.now().plusSeconds(3600));
      client.writeAndFlush(buildConnect(
          MqttVersion.MQTT_3_1_1,
          "projects/" + PROJECT + "/locations/us-central1/registries/"
              + REGISTRY + "/devices/AHU-1",
          jwt));

      MqttConnAckMessage connAck = (MqttConnAckMessage) poll(clientInbox);
      assertEquals(MqttConnectReturnCode.CONNECTION_ACCEPTED,
          connAck.variableHeader().connectReturnCode());

      MqttConnectMessage upstreamConnect = (MqttConnectMessage) poll(brokerReceived);
      assertEquals("/r/" + REGISTRY + "/d/AHU-1", upstreamConnect.payload().clientIdentifier());
      assertEquals("/r/" + REGISTRY + "/d/AHU-1", upstreamConnect.payload().userName());
      assertEquals("unused",
          new String(upstreamConnect.payload().passwordInBytes(), StandardCharsets.UTF_8));
      assertTrue(upstreamConnect.variableHeader().isCleanSession());
      assertFalse(upstreamConnect.variableHeader().isWillFlag());

      // Gateway /attach QoS 1 must be PUBACKed locally without forwarding to Mosquitto.
      client.writeAndFlush(buildPublish("/devices/SNS-4/attach", MqttQoS.AT_LEAST_ONCE, 7, "{}"));
      MqttPubAckMessage attachAck = (MqttPubAckMessage) poll(clientInbox);
      assertEquals(7, attachAck.variableHeader().messageId());
      assertNull(brokerReceived.poll(200, TimeUnit.MILLISECONDS));
    } finally {
      client.close().sync();
    }
  }

  @Test
  void es256BidirectionalTopicRewriteAndMqtt31Support() throws Exception {
    BlockingQueue<MqttMessage> clientInbox = new LinkedBlockingQueue<>();
    Channel client = connectOneWayTlsClient(clientInbox);
    try {
      String jwt = signJwt("ES256", ecDeviceKp.getPrivate(), PROJECT,
          Instant.now(), Instant.now().plusSeconds(3600));
      String clientId = "projects/" + PROJECT + "/locations/us-central1/registries/"
          + REGISTRY + "/devices/GAT-123";
      // Send raw MQTT 3.1 (MQIsdp, level 3) CONNECT with >23-char legacy UDMI clientId.
      client.writeAndFlush(buildRawMqtt31Connect(clientId, "unused", jwt)).sync();

      MqttConnAckMessage connAck = (MqttConnAckMessage) poll(clientInbox);
      assertEquals(MqttConnectReturnCode.CONNECTION_ACCEPTED,
          connAck.variableHeader().connectReturnCode());

      MqttConnectMessage upstreamConnect = (MqttConnectMessage) poll(brokerReceived);
      assertEquals(MqttVersion.MQTT_3_1_1.protocolLevel(),
          upstreamConnect.variableHeader().version());
      assertEquals("/r/" + REGISTRY + "/d/GAT-123", upstreamConnect.payload().clientIdentifier());

      // Subscribe /devices/GAT-123/config -> /r/ZZ-TRI-FECTA/d/GAT-123/config
      client.writeAndFlush(new MqttSubscribeMessage(
          new MqttFixedHeader(MqttMessageType.SUBSCRIBE, false, MqttQoS.AT_LEAST_ONCE, false, 0),
          MqttMessageIdVariableHeader.from(11),
          new MqttSubscribePayload(List.of(
              new MqttTopicSubscription("/devices/GAT-123/config", MqttQoS.AT_LEAST_ONCE)))))
          .sync();
      MqttSubscribeMessage brokerSub = (MqttSubscribeMessage) poll(brokerReceived);
      assertEquals("/r/" + REGISTRY + "/d/GAT-123/config",
          brokerSub.payload().topicSubscriptions().get(0).topicFilter());
      assertTrue(poll(clientInbox) instanceof MqttSubAckMessage);

      // Client -> Broker publish
      client.writeAndFlush(buildPublish(
          "/devices/GAT-123/events/pointset", MqttQoS.AT_LEAST_ONCE, 12, "{\"temp\":21.5}"))
          .sync();
      MqttPublishMessage brokerPub = (MqttPublishMessage) poll(brokerReceived);
      try {
        assertEquals("/r/" + REGISTRY + "/d/GAT-123/events/pointset",
            brokerPub.variableHeader().topicName());
        assertEquals("{\"temp\":21.5}", brokerPub.payload().toString(StandardCharsets.UTF_8));
      } finally {
        brokerPub.release();
      }
      assertEquals(12, ((MqttPubAckMessage) poll(clientInbox)).variableHeader().messageId());

      // Broker -> Client config publish
      brokerActiveClient.get().writeAndFlush(buildPublish(
          "/r/" + REGISTRY + "/d/GAT-123/config",
          MqttQoS.AT_MOST_ONCE, 0, "{\"version\":\"1.5.7\"}")).sync();
      MqttPublishMessage clientPub = (MqttPublishMessage) poll(clientInbox);
      try {
        assertEquals("/devices/GAT-123/config", clientPub.variableHeader().topicName());
        assertEquals("{\"version\":\"1.5.7\"}",
            clientPub.payload().toString(StandardCharsets.UTF_8));
      } finally {
        clientPub.release();
      }
    } finally {
      client.close().sync();
    }
  }

  @Test
  void rejectsInvalidJwtWithConnAckBadUserPass() throws Exception {
    BlockingQueue<MqttMessage> clientInbox = new LinkedBlockingQueue<>();
    Channel client = connectOneWayTlsClient(clientInbox);
    try {
      KeyPair wrongKp = generateRsaKeyPair();
      String badJwt = signJwt("RS256", wrongKp.getPrivate(), PROJECT,
          Instant.now(), Instant.now().plusSeconds(3600));
      client.writeAndFlush(buildConnect(
          MqttVersion.MQTT_3_1_1,
          "projects/" + PROJECT + "/locations/us-central1/registries/"
              + REGISTRY + "/devices/AHU-1",
          badJwt));

      MqttConnAckMessage connAck = (MqttConnAckMessage) poll(clientInbox);
      assertEquals(MqttConnectReturnCode.CONNECTION_REFUSED_BAD_USER_NAME_OR_PASSWORD,
          connAck.variableHeader().connectReturnCode());
      assertNull(brokerReceived.poll(200, TimeUnit.MILLISECONDS));
    } finally {
      client.close().sync();
    }
  }

  @Test
  void jwtExpiryClosesSession() throws Exception {
    BlockingQueue<MqttMessage> clientInbox = new LinkedBlockingQueue<>();
    Channel client = connectOneWayTlsClient(clientInbox);
    try {
      Instant nowSec = Instant.now().truncatedTo(ChronoUnit.SECONDS);
      String shortLivedJwt = signJwt("RS256", rsaDeviceKp.getPrivate(), PROJECT,
          nowSec.minusSeconds(1), nowSec.plusSeconds(3));
      client.writeAndFlush(buildConnect(
          MqttVersion.MQTT_3_1_1,
          "projects/" + PROJECT + "/locations/us-central1/registries/"
              + REGISTRY + "/devices/AHU-1",
          shortLivedJwt)).sync();

      MqttConnAckMessage connAck = (MqttConnAckMessage) poll(clientInbox);
      assertEquals(MqttConnectReturnCode.CONNECTION_ACCEPTED,
          connAck.variableHeader().connectReturnCode());

      assertTrue(client.closeFuture().await(6, TimeUnit.SECONDS),
          "Expected proxy to disconnect client when JWT expires");
    } finally {
      if (client.isActive()) {
        client.close().sync();
      }
    }
  }

  @Test
  void configParsingFailsFastOnUnknownOrMissingFlags() {
    assertThrows(IllegalArgumentException.class,
        () -> ProxyConfig.fromArgs(new String[] {"--unknown_flag=1"}));
    assertThrows(IllegalArgumentException.class,
        () -> ProxyConfig.fromArgs(new String[] {"--tls_port=8883"}));
  }

  private Channel connectOneWayTlsClient(BlockingQueue<MqttMessage> inbox) throws Exception {
    SslContext clientSsl = SslContextBuilder.forClient()
        .trustManager(serverCert)
        .build();
    Bootstrap b = new Bootstrap()
        .group(testGroup)
        .channel(NioSocketChannel.class)
        .handler(new ChannelInitializer<SocketChannel>() {
          @Override
          protected void initChannel(SocketChannel ch) {
            ch.pipeline().addLast(clientSsl.newHandler(
                ch.alloc(), proxyAddr.getHostString(), proxyAddr.getPort()));
            ch.pipeline().addLast(new MqttDecoder(1024 * 1024));
            ch.pipeline().addLast(MqttEncoder.INSTANCE);
            ch.pipeline().addLast(new SimpleChannelInboundHandler<MqttMessage>() {
              @Override
              protected void channelRead0(ChannelHandlerContext ctx, MqttMessage msg) {
                if (msg instanceof MqttPublishMessage pub) {
                  inbox.add(new MqttPublishMessage(
                      pub.fixedHeader(),
                      pub.variableHeader(),
                      pub.payload().retainedDuplicate()));
                  return;
                }
                inbox.add(msg);
              }
            });
          }
        });
    return b.connect(proxyAddr).sync().channel();
  }

  private static ByteBuf buildRawMqtt31Connect(String clientId, String username, String password) {
    ByteBuf body = Unpooled.buffer();
    writeMqttString(body, "MQIsdp".getBytes(StandardCharsets.UTF_8));
    body.writeByte(3); // MQTT 3.1 protocol level
    body.writeByte(0xC2); // username + password + cleanSession
    body.writeShort(60); // keepAlive
    writeMqttString(body, clientId.getBytes(StandardCharsets.UTF_8));
    writeMqttString(body, username.getBytes(StandardCharsets.UTF_8));
    writeMqttString(body, password.getBytes(StandardCharsets.UTF_8));

    ByteBuf packet = Unpooled.buffer();
    packet.writeByte(0x10); // CONNECT fixed header
    int remaining = body.readableBytes();
    do {
      int digit = remaining % 128;
      remaining /= 128;
      if (remaining > 0) {
        digit |= 0x80;
      }
      packet.writeByte(digit);
    } while (remaining > 0);
    packet.writeBytes(body);
    body.release();
    return packet;
  }

  private static void writeMqttString(ByteBuf buf, byte[] bytes) {
    buf.writeShort(bytes.length);
    buf.writeBytes(bytes);
  }

  private static MqttConnectMessage buildConnect(
      MqttVersion version, String clientId, String password) {
    return new MqttConnectMessage(
        new MqttFixedHeader(MqttMessageType.CONNECT, false, MqttQoS.AT_MOST_ONCE, false, 0),
        new MqttConnectVariableHeader(
            version.protocolName(), version.protocolLevel(),
            true, true, false, 0, false, true, 60),
        new MqttConnectPayload(
            clientId, null, null, "unused", password.getBytes(StandardCharsets.UTF_8)));
  }

  private static MqttPublishMessage buildPublish(
      String topic, MqttQoS qos, int packetId, String body) {
    return new MqttPublishMessage(
        new MqttFixedHeader(MqttMessageType.PUBLISH, false, qos, false, 0),
        new MqttPublishVariableHeader(topic, packetId),
        Unpooled.copiedBuffer(body, StandardCharsets.UTF_8));
  }

  private static MqttMessage poll(BlockingQueue<MqttMessage> queue) throws InterruptedException {
    MqttMessage msg = queue.poll(5, TimeUnit.SECONDS);
    assertNotNull(msg, "Timed out waiting for MQTT packet");
    return msg;
  }
}
