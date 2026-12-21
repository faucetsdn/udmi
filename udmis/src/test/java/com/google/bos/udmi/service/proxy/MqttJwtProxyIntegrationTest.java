package com.google.bos.udmi.service.proxy;

import static com.google.bos.udmi.service.proxy.JwtAuthenticatorTest.generateEcKeyPair;
import static com.google.bos.udmi.service.proxy.JwtAuthenticatorTest.generateRsaKeyPair;
import static com.google.bos.udmi.service.proxy.JwtAuthenticatorTest.selfSignCert;
import static com.google.bos.udmi.service.proxy.JwtAuthenticatorTest.signCert;
import static com.google.bos.udmi.service.proxy.JwtAuthenticatorTest.signJwt;
import static com.google.bos.udmi.service.proxy.JwtAuthenticatorTest.signRawJwt;
import static com.google.bos.udmi.service.proxy.JwtAuthenticatorTest.toPem;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.bos.udmi.service.proxy.DeviceAuthProvider.AuthLookupException;
import com.google.bos.udmi.service.proxy.DeviceAuthProvider.DeviceAuthRecord;
import com.google.udmi.util.CertManager;
import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.embedded.EmbeddedChannel;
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
import io.netty.handler.ssl.SslHandler;
import java.io.FileNotFoundException;
import java.io.StringWriter;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.SSLException;
import org.bouncycastle.asn1.sec.SECObjectIdentifiers;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.openssl.jcajce.JcaPEMWriter;
import org.bouncycastle.openssl.jcajce.JcaPKCS8Generator;
import org.bouncycastle.util.io.pem.PemObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * End-to-end TLS integration tests for {@link MqttJwtProxy} against an in-process mTLS mock broker.
 */
class MqttJwtProxyIntegrationTest {

  private static final String PROJECT = "test-project";
  private static final String REGION = "us-central1";
  private static final String REGISTRY = "ZZ-TRI-FECTA";

  @TempDir
  Path tempDir;

  private Path certPath;
  private Path keyPath;
  private X509Certificate serverCert;
  private KeyPair rsaDeviceKp;
  private KeyPair ecDeviceKp;

  private Map<String, DeviceAuthRecord> deviceAuthRecords;
  private AtomicReference<CountDownLatch> slowAuthGate;
  private AtomicReference<CountDownLatch> slowAuthStarted;

  private EventLoopGroup testGroup;
  private Channel mockBrokerChannel;
  private final BlockingQueue<MqttMessage> brokerReceived = new LinkedBlockingQueue<>();
  private final AtomicReference<Channel> brokerActiveClient = new AtomicReference<>();

  private MqttJwtProxy proxy;
  private InetSocketAddress proxyAddr;

  @BeforeEach
  void setUp() throws Exception {
    KeyPair brokerKp = generateRsaKeyPair();
    serverCert = selfSignCert(
        brokerKp,
        "SHA256withRSA",
        "CN=localhost",
        new GeneralName(GeneralName.dNSName, "localhost"),
        new GeneralName(GeneralName.iPAddress, "127.0.0.1"));
    certPath = tempDir.resolve("server.crt");
    keyPath = tempDir.resolve("server.key");
    Files.writeString(certPath, toPem(serverCert));
    Files.writeString(keyPath, toPem(brokerKp.getPrivate()));

    rsaDeviceKp = generateRsaKeyPair();
    ecDeviceKp = generateEcKeyPair();

    deviceAuthRecords = new ConcurrentHashMap<>();
    deviceAuthRecords.put(REGISTRY + "/AHU-1",
        new DeviceAuthRecord(List.of(rsaDeviceKp.getPublic()), false, "etcd-pass-ahu1", false));
    deviceAuthRecords.put(REGISTRY + "/GAT-123",
        new DeviceAuthRecord(List.of(ecDeviceKp.getPublic()), false, "etcd-pass-gat123", true));
    deviceAuthRecords.put(REGISTRY + "/BLOCKED-1",
        new DeviceAuthRecord(List.of(rsaDeviceKp.getPublic()), true, "etcd-pass-blocked", false));

    slowAuthGate = new AtomicReference<>();
    slowAuthStarted = new AtomicReference<>();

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
                } else if (msg.fixedHeader().messageType() == MqttMessageType.PINGREQ) {
                  ctx.writeAndFlush(new MqttMessage(new MqttFixedHeader(
                      MqttMessageType.PINGRESP, false, MqttQoS.AT_MOST_ONCE, false, 0)));
                }
              }
            });
          }
        });
    mockBrokerChannel = brokerBootstrap.bind("127.0.0.1", 0).sync().channel();
    int brokerPort = ((InetSocketAddress) mockBrokerChannel.localAddress()).getPort();

    DeviceAuthProvider authProvider = (reg, dev) -> {
      CountDownLatch started = slowAuthStarted.get();
      CountDownLatch gate = slowAuthGate.get();
      if ("SLOW-1".equals(dev) && started != null && gate != null) {
        started.countDown();
        try {
          gate.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
      DeviceAuthRecord record = deviceAuthRecords.get(reg + "/" + dev);
      if (record == null) {
        throw new AuthLookupException("Unregistered device: " + reg + "/" + dev);
      }
      return record;
    };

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
        "http://127.0.0.1:2379",
        null,
        PROJECT,
        REGION,
        null,
        5,
        1800,
        4);
    JwtAuthenticator authenticator =
        new JwtAuthenticator(authProvider, PROJECT, REGION, Clock.systemUTC());
    proxy = new MqttJwtProxy(config, authenticator, Clock.systemUTC());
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
  void rs256ConnectForwardsEtcdPasswordPreservesCleanSessionAndForwardsAttach() throws Exception {
    BlockingQueue<MqttMessage> clientInbox = new LinkedBlockingQueue<>();
    Channel client = connectOneWayTlsClient(clientInbox);
    try {
      String jwt = signJwt("RS256", rsaDeviceKp.getPrivate(), PROJECT,
          Instant.now(), Instant.now().plusSeconds(3600));
      client.writeAndFlush(buildConnect(
          MqttVersion.MQTT_3_1_1,
          "projects/" + PROJECT + "/locations/" + REGION + "/registries/"
              + REGISTRY + "/devices/AHU-1",
          jwt,
          false));

      MqttConnAckMessage connAck = (MqttConnAckMessage) poll(clientInbox);
      assertEquals(MqttConnectReturnCode.CONNECTION_ACCEPTED,
          connAck.variableHeader().connectReturnCode());

      MqttConnectMessage upstreamConnect = (MqttConnectMessage) poll(brokerReceived);
      assertEquals("/r/" + REGISTRY + "/d/AHU-1", upstreamConnect.payload().clientIdentifier());
      assertEquals("/r/" + REGISTRY + "/d/AHU-1", upstreamConnect.payload().userName());
      assertEquals("etcd-pass-ahu1",
          new String(upstreamConnect.payload().passwordInBytes(), StandardCharsets.UTF_8));
      assertFalse(upstreamConnect.variableHeader().isCleanSession());
      assertFalse(upstreamConnect.variableHeader().isWillFlag());

      // Non-gateway device publishing to another device's topic must fail closed.
      client.writeAndFlush(buildPublish(
          "/devices/GAT-123/events/pointset", MqttQoS.AT_LEAST_ONCE, 7, "{\"spoof\":true}"));
      assertTrue(client.closeFuture().await(5, TimeUnit.SECONDS),
          "Expected proxy to disconnect non-gateway device attempting cross-device publish");
      assertNull(brokerReceived.poll(200, TimeUnit.MILLISECONDS));
    } finally {
      if (client.isActive()) {
        client.close().sync();
      }
    }
  }

  @Test
  void es256BidirectionalTopicRewriteAndMqtt31Support() throws Exception {
    BlockingQueue<MqttMessage> clientInbox = new LinkedBlockingQueue<>();
    Channel client = connectOneWayTlsClient(clientInbox);
    try {
      String jwt = signJwt("ES256", ecDeviceKp.getPrivate(), PROJECT,
          Instant.now(), Instant.now().plusSeconds(3600));
      String clientId = "projects/" + PROJECT + "/locations/" + REGION + "/registries/"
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
      assertEquals("etcd-pass-gat123",
          new String(upstreamConnect.payload().passwordInBytes(), StandardCharsets.UTF_8));
      assertTrue(upstreamConnect.variableHeader().isCleanSession());

      // Subscribe /devices/GAT-123/config -> /r/ZZ-TRI-FECTA/d/GAT-123/config
      client.writeAndFlush(new MqttSubscribeMessage(
          new MqttFixedHeader(MqttMessageType.SUBSCRIBE, false, MqttQoS.AT_LEAST_ONCE, false, 0),
          MqttMessageIdVariableHeader.from(11),
          new MqttSubscribePayload(List.of(
              new MqttTopicSubscription("/devices/GAT-123/config", MqttQoS.AT_LEAST_ONCE)))))
          .sync();
      MqttSubscribeMessage brokerSub = (MqttSubscribeMessage) poll(brokerReceived);
      assertEquals("/r/" + REGISTRY + "/d/GAT-123/config",
          brokerSub.payload().topicSubscriptions().get(0).topicName());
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

      // Gateway /attach for a sub-device is rewritten and forwarded to Mosquitto dynsec.
      client.writeAndFlush(buildPublish("/devices/SNS-4/attach", MqttQoS.AT_LEAST_ONCE, 13, "{}"))
          .sync();
      MqttPublishMessage brokerAttach = (MqttPublishMessage) poll(brokerReceived);
      try {
        assertEquals("/r/" + REGISTRY + "/d/SNS-4/attach",
            brokerAttach.variableHeader().topicName());
      } finally {
        brokerAttach.release();
      }
      assertEquals(13, ((MqttPubAckMessage) poll(clientInbox)).variableHeader().messageId());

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
  void failsClosedOnDisallowedControlOrReflectTopics() throws Exception {
    BlockingQueue<MqttMessage> clientInbox = new LinkedBlockingQueue<>();
    Channel client = connectOneWayTlsClient(clientInbox);
    try {
      String jwt = signJwt("RS256", rsaDeviceKp.getPrivate(), PROJECT,
          Instant.now(), Instant.now().plusSeconds(3600));
      client.writeAndFlush(buildConnect(
          MqttVersion.MQTT_3_1_1,
          "projects/" + PROJECT + "/locations/" + REGION + "/registries/"
              + REGISTRY + "/devices/AHU-1",
          jwt,
          true));

      assertEquals(MqttConnectReturnCode.CONNECTION_ACCEPTED,
          ((MqttConnAckMessage) poll(clientInbox)).variableHeader().connectReturnCode());
      assertNotNull(poll(brokerReceived)); // upstream CONNECT

      // Attempt to publish to Mosquitto dynamic-security control topic must close session.
      client.writeAndFlush(buildPublish(
          "$CONTROL/dynamic-security/v1", MqttQoS.AT_LEAST_ONCE, 99, "{\"commands\":[]}")).sync();
      assertTrue(client.closeFuture().await(5, TimeUnit.SECONDS),
          "Expected proxy to disconnect client on disallowed topic");
      assertNull(brokerReceived.poll(200, TimeUnit.MILLISECONDS));
    } finally {
      if (client.isActive()) {
        client.close().sync();
      }
    }
  }

  @Test
  void slowAuthenticationDoesNotBlockOtherSessions() throws Exception {
    deviceAuthRecords.put(REGISTRY + "/SLOW-1",
        new DeviceAuthRecord(List.of(rsaDeviceKp.getPublic()), false, "etcd-pass-slow"));
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch gate = new CountDownLatch(1);
    slowAuthStarted.set(started);
    slowAuthGate.set(gate);

    BlockingQueue<MqttMessage> activeInbox = new LinkedBlockingQueue<>();
    BlockingQueue<MqttMessage> slowInbox = new LinkedBlockingQueue<>();
    Channel activeClient = connectOneWayTlsClient(activeInbox);
    Channel slowClient = connectOneWayTlsClient(slowInbox);
    try {
      String jwt = signJwt("RS256", rsaDeviceKp.getPrivate(), PROJECT,
          Instant.now(), Instant.now().plusSeconds(3600));
      activeClient.writeAndFlush(buildConnect(
          MqttVersion.MQTT_3_1_1,
          "projects/" + PROJECT + "/locations/" + REGION + "/registries/"
              + REGISTRY + "/devices/AHU-1",
          jwt,
          true));
      assertEquals(MqttConnectReturnCode.CONNECTION_ACCEPTED,
          ((MqttConnAckMessage) poll(activeInbox)).variableHeader().connectReturnCode());
      assertNotNull(poll(brokerReceived)); // upstream CONNECT

      // Kick off a slow auth on another connection.
      slowClient.writeAndFlush(buildConnect(
          MqttVersion.MQTT_3_1_1,
          "projects/" + PROJECT + "/locations/" + REGION + "/registries/"
              + REGISTRY + "/devices/SLOW-1",
          jwt,
          true));
      assertTrue(started.await(5, TimeUnit.SECONDS), "Slow auth did not start");

      // Active session PINGREQ/PINGRESP must complete immediately while SLOW-1 auth is blocked.
      activeClient.writeAndFlush(new MqttMessage(new MqttFixedHeader(
          MqttMessageType.PINGREQ, false, MqttQoS.AT_MOST_ONCE, false, 0))).sync();
      MqttMessage resp = poll(activeInbox);
      assertEquals(MqttMessageType.PINGRESP, resp.fixedHeader().messageType());

      gate.countDown();
      assertEquals(MqttConnectReturnCode.CONNECTION_ACCEPTED,
          ((MqttConnAckMessage) poll(slowInbox)).variableHeader().connectReturnCode());
    } finally {
      gate.countDown();
      activeClient.close().sync();
      slowClient.close().sync();
    }
  }

  @Test
  void rejectsInvalidJwtBlockedDeviceAndWrongProjectWithConnAckBadUserPass() throws Exception {
    KeyPair wrongKp = generateRsaKeyPair();
    String badJwt = signJwt("RS256", wrongKp.getPrivate(), PROJECT,
        Instant.now(), Instant.now().plusSeconds(3600));
    assertRejectedConnect(
        "projects/" + PROJECT + "/locations/" + REGION + "/registries/"
            + REGISTRY + "/devices/AHU-1",
        badJwt);

    String blockedJwt = signJwt("RS256", rsaDeviceKp.getPrivate(), PROJECT,
        Instant.now(), Instant.now().plusSeconds(3600));
    assertRejectedConnect(
        "projects/" + PROJECT + "/locations/" + REGION + "/registries/"
            + REGISTRY + "/devices/BLOCKED-1",
        blockedJwt);

    String otherProjectJwt = signJwt("RS256", rsaDeviceKp.getPrivate(), "other-project",
        Instant.now(), Instant.now().plusSeconds(3600));
    assertRejectedConnect(
        "projects/other-project/locations/" + REGION + "/registries/"
            + REGISTRY + "/devices/AHU-1",
        otherProjectJwt);
  }

  @Test
  void jwtExpiryClosesSession() throws Exception {
    BlockingQueue<MqttMessage> clientInbox = new LinkedBlockingQueue<>();
    Channel client = connectOneWayTlsClient(clientInbox);
    try {
      Instant nowSec = Instant.now().truncatedTo(ChronoUnit.SECONDS);
      // Token exp is already past raw exp but still within CLOCK_SKEW grace window by 3s.
      Instant skewedExp = nowSec.minus(JwtAuthenticator.CLOCK_SKEW).plusSeconds(3);
      String skewedJwt = signJwt("RS256", rsaDeviceKp.getPrivate(), PROJECT,
          skewedExp.minusSeconds(60), skewedExp);
      client.writeAndFlush(buildConnect(
          MqttVersion.MQTT_3_1_1,
          "projects/" + PROJECT + "/locations/" + REGION + "/registries/"
              + REGISTRY + "/devices/AHU-1",
          skewedJwt,
          true)).sync();

      MqttConnAckMessage connAck = (MqttConnAckMessage) poll(clientInbox);
      assertEquals(MqttConnectReturnCode.CONNECTION_ACCEPTED,
          connAck.variableHeader().connectReturnCode());
      assertNotNull(poll(brokerReceived)); // upstream CONNECT

      // Session must remain alive past raw exp while inside CLOCK_SKEW grace window.
      client.writeAndFlush(new MqttMessage(new MqttFixedHeader(
          MqttMessageType.PINGREQ, false, MqttQoS.AT_MOST_ONCE, false, 0))).sync();
      MqttMessage pingResp = poll(clientInbox);
      assertEquals(MqttMessageType.PINGRESP, pingResp.fixedHeader().messageType());

      assertTrue(client.closeFuture().await(6, TimeUnit.SECONDS),
          "Expected proxy to disconnect client when JWT exp + CLOCK_SKEW elapses");
    } finally {
      if (client.isActive()) {
        client.close().sync();
      }
    }
  }

  @Test
  void pipelinedConnectAndPublishInSingleSegmentSucceeds() throws Exception {
    BlockingQueue<MqttMessage> clientInbox = new LinkedBlockingQueue<>();
    Channel client = connectOneWayTlsClient(clientInbox);
    try {
      String jwt = signJwt("RS256", rsaDeviceKp.getPrivate(), PROJECT,
          Instant.now(), Instant.now().plusSeconds(3600));
      MqttConnectMessage connect = buildConnect(
          MqttVersion.MQTT_3_1_1,
          "projects/" + PROJECT + "/locations/" + REGION + "/registries/"
              + REGISTRY + "/devices/AHU-1",
          jwt,
          true);
      MqttPublishMessage publish = buildPublish(
          "/devices/AHU-1/events/pointset", MqttQoS.AT_LEAST_ONCE, 42, "{\"pipelined\":true}");

      // Combine CONNECT + PUBLISH into a single TLS write so MqttDecoder emits both in one read.
      client.writeAndFlush(encodePacketsToSingleBuffer(connect, publish)).sync();

      MqttConnAckMessage connAck = (MqttConnAckMessage) poll(clientInbox);
      assertEquals(MqttConnectReturnCode.CONNECTION_ACCEPTED,
          connAck.variableHeader().connectReturnCode());
      assertNotNull(poll(brokerReceived)); // upstream CONNECT

      MqttPublishMessage brokerPub = (MqttPublishMessage) poll(brokerReceived);
      try {
        assertEquals("/r/" + REGISTRY + "/d/AHU-1/events/pointset",
            brokerPub.variableHeader().topicName());
        assertEquals("{\"pipelined\":true}",
            brokerPub.payload().toString(StandardCharsets.UTF_8));
      } finally {
        brokerPub.release();
      }
      assertEquals(42, ((MqttPubAckMessage) poll(clientInbox)).variableHeader().messageId());
    } finally {
      if (client.isActive()) {
        client.close().sync();
      }
    }
  }

  @Test
  void pipelinedPreConnAckOverflowClosesSession() throws Exception {
    BlockingQueue<MqttMessage> clientInbox = new LinkedBlockingQueue<>();
    Channel client = connectOneWayTlsClient(clientInbox);
    try {
      String jwt = signJwt("RS256", rsaDeviceKp.getPrivate(), PROJECT,
          Instant.now(), Instant.now().plusSeconds(3600));
      int total = 1 + MqttProxySessionHandler.MAX_PENDING_PRE_CONNACK_PACKETS + 1;
      MqttMessage[] packets = new MqttMessage[total];
      packets[0] = buildConnect(
          MqttVersion.MQTT_3_1_1,
          "projects/" + PROJECT + "/locations/" + REGION + "/registries/"
              + REGISTRY + "/devices/AHU-1",
          jwt,
          true);
      for (int i = 1; i < total; i++) {
        packets[i] = buildPublish(
            "/devices/AHU-1/events/pointset", MqttQoS.AT_LEAST_ONCE, i, "{\"n\":" + i + "}");
      }

      client.writeAndFlush(encodePacketsToSingleBuffer(packets)).sync();
      assertTrue(client.closeFuture().await(5, TimeUnit.SECONDS),
          "Expected proxy to fail closed when pre-CONNACK pipeline exceeds limit");
      assertNull(brokerReceived.poll(300, TimeUnit.MILLISECONDS));
    } finally {
      if (client.isActive()) {
        client.close().sync();
      }
    }
  }

  @Test
  void fullCertificateChainServedToRootOnlyClientAndHotReloadsAcrossSymlinks() throws Exception {
    Instant now = Instant.now();
    KeyPair rootKp = generateRsaKeyPair();
    KeyPair intermediateKp = generateRsaKeyPair();
    KeyPair leafKp1 = generateRsaKeyPair();
    KeyPair leafKp2 = generateEcKeyPair();

    X509Certificate rootCert = signCert(
        "CN=Test Public Root CA", rootKp.getPublic(),
        "CN=Test Public Root CA", rootKp.getPrivate(),
        "SHA256withRSA", now.minusSeconds(60), now.plusSeconds(86400 * 30), true);
    X509Certificate intermediateCert = signCert(
        "CN=Test Public Intermediate CA", intermediateKp.getPublic(),
        "CN=Test Public Root CA", rootKp.getPrivate(),
        "SHA256withRSA", now.minusSeconds(60), now.plusSeconds(86400 * 30), true);
    X509Certificate leafCert1 = signCert(
        "CN=127.0.0.1", leafKp1.getPublic(),
        "CN=Test Public Intermediate CA", intermediateKp.getPrivate(),
        "SHA256withRSA", now.minusSeconds(60), now.plusSeconds(86400 * 30), false);
    X509Certificate leafCert2 = signCert(
        "CN=127.0.0.1", leafKp2.getPublic(),
        "CN=Test Public Intermediate CA", intermediateKp.getPrivate(),
        "SHA256withRSA", now.minusSeconds(60), now.plusSeconds(86400 * 60), false);

    Path archiveDir = tempDir.resolve("archive");
    Path liveDir = tempDir.resolve("live");
    Files.createDirectories(archiveDir);
    Files.createDirectories(liveDir);
    Files.writeString(archiveDir.resolve("fullchain1.pem"),
        toPem(leafCert1) + toPem(intermediateCert));
    Files.writeString(archiveDir.resolve("privkey1.pem"), toPem(leafKp1.getPrivate()));
    Files.writeString(archiveDir.resolve("fullchain2.pem"),
        toPem(leafCert2) + toPem(intermediateCert));
    Files.writeString(archiveDir.resolve("privkey2.pem"),
        toPem(new JcaPKCS8Generator(leafKp2.getPrivate(), null).generate()));

    Path fullChainLink = liveDir.resolve("fullchain.pem");
    Path leafKeyLink = liveDir.resolve("privkey.pem");
    Files.createSymbolicLink(fullChainLink, Path.of("../archive/fullchain1.pem"));
    Files.createSymbolicLink(leafKeyLink, Path.of("../archive/privkey1.pem"));

    int brokerPort = ((InetSocketAddress) mockBrokerChannel.localAddress()).getPort();
    ProxyConfig chainConfig = new ProxyConfig(
        "127.0.0.1", 0, fullChainLink, leafKeyLink,
        "127.0.0.1", brokerPort, true, certPath, certPath, keyPath,
        "http://127.0.0.1:2379", null, PROJECT, REGION, null, 5, 1800, 4);

    DeviceAuthProvider authProvider = (reg, dev) -> {
      DeviceAuthRecord record = deviceAuthRecords.get(reg + "/" + dev);
      if (record == null) {
        throw new AuthLookupException("Unregistered device: " + reg + "/" + dev);
      }
      return record;
    };

    try (MqttJwtProxy chainProxy = new MqttJwtProxy(
        chainConfig,
        new JwtAuthenticator(authProvider, PROJECT, REGION, Clock.systemUTC()),
        Clock.systemUTC(),
        50L)) {
      InetSocketAddress chainAddr = chainProxy.start();
      BlockingQueue<MqttMessage> clientInbox = new LinkedBlockingQueue<>();
      // Client trusts ONLY the Root CA (no intermediate), matching Java cacerts behavior.
      Channel client = connectOneWayTlsClient(clientInbox, chainAddr, rootCert);
      try {
        String jwt = signJwt("RS256", rsaDeviceKp.getPrivate(), PROJECT,
            Instant.now(), Instant.now().plusSeconds(3600));
        client.writeAndFlush(buildConnect(
            MqttVersion.MQTT_3_1_1,
            "projects/" + PROJECT + "/locations/" + REGION + "/registries/"
                + REGISTRY + "/devices/AHU-1",
            jwt,
            true)).sync();

        MqttConnAckMessage connAck = (MqttConnAckMessage) poll(clientInbox);
        assertEquals(MqttConnectReturnCode.CONNECTION_ACCEPTED,
            connAck.variableHeader().connectReturnCode());
      } finally {
        if (client.isActive()) {
          client.close().sync();
        }
      }

      // Flip symlinks to renewed ECDSA leaf + intermediate chain; verify zero-restart hot-reload.
      Files.delete(fullChainLink);
      Files.createSymbolicLink(fullChainLink, Path.of("../archive/fullchain2.pem"));
      Files.delete(leafKeyLink);
      Files.createSymbolicLink(leafKeyLink, Path.of("../archive/privkey2.pem"));

      boolean servedRenewedLeaf = false;
      long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      while (System.nanoTime() < deadlineNanos && !servedRenewedLeaf) {
        BlockingQueue<MqttMessage> renewInbox = new LinkedBlockingQueue<>();
        Channel renewClient = connectOneWayTlsClient(renewInbox, chainAddr, rootCert);
        try {
          SslHandler sslHandler = renewClient.pipeline().get(SslHandler.class);
          sslHandler.handshakeFuture().sync();
          X509Certificate presented =
              (X509Certificate) sslHandler.engine().getSession().getPeerCertificates()[0];
          if (leafCert2.getSerialNumber().equals(presented.getSerialNumber())) {
            servedRenewedLeaf = true;
          }
        } finally {
          if (renewClient.isActive()) {
            renewClient.close().sync();
          }
        }
        if (!servedRenewedLeaf) {
          Thread.sleep(50);
        }
      }
      assertTrue(servedRenewedLeaf,
          "Expected proxy to hot-reload renewed ECDSA fullchain across symlink flip");
    }
  }

  @Test
  void startupRejectsMismatchedKeyAndExpiredLeafCert() throws Exception {
    Instant now = Instant.now();
    KeyPair rootKp = generateRsaKeyPair();
    KeyPair leafKp = generateRsaKeyPair();
    KeyPair wrongKp = generateRsaKeyPair();

    X509Certificate validLeaf = signCert(
        "CN=127.0.0.1", leafKp.getPublic(),
        "CN=Test Root", rootKp.getPrivate(),
        "SHA256withRSA", now.minusSeconds(60), now.plusSeconds(86400), false);
    X509Certificate expiredLeaf = signCert(
        "CN=127.0.0.1", leafKp.getPublic(),
        "CN=Test Root", rootKp.getPrivate(),
        "SHA256withRSA", now.minusSeconds(3600), now.minusSeconds(60), false);

    Path validLeafPath = tempDir.resolve("valid_leaf.pem");
    Path expiredLeafPath = tempDir.resolve("expired_leaf.pem");
    Path leafKeyPath = tempDir.resolve("leaf_key.pem");
    Path wrongKeyPath = tempDir.resolve("wrong_key.pem");
    Files.writeString(validLeafPath, toPem(validLeaf));
    Files.writeString(expiredLeafPath, toPem(expiredLeaf));
    Files.writeString(leafKeyPath, toPem(leafKp.getPrivate()));
    Files.writeString(wrongKeyPath, toPem(wrongKp.getPrivate()));

    int brokerPort = ((InetSocketAddress) mockBrokerChannel.localAddress()).getPort();
    JwtAuthenticator auth =
        new JwtAuthenticator((r, d) -> null, PROJECT, REGION, Clock.systemUTC());

    ProxyConfig mismatchCfg = new ProxyConfig(
        "127.0.0.1", 0, validLeafPath, wrongKeyPath,
        "127.0.0.1", brokerPort, false, null, null, null,
        "http://127.0.0.1:2379", null, PROJECT, REGION, null, 5, 1800, 2);
    try (MqttJwtProxy mismatchProxy = new MqttJwtProxy(mismatchCfg, auth, Clock.systemUTC())) {
      assertThrows(SSLException.class, mismatchProxy::start);
    }

    ProxyConfig expiredCfg = new ProxyConfig(
        "127.0.0.1", 0, expiredLeafPath, leafKeyPath,
        "127.0.0.1", brokerPort, false, null, null, null,
        "http://127.0.0.1:2379", null, PROJECT, REGION, null, 5, 1800, 2);
    try (MqttJwtProxy expiredProxy = new MqttJwtProxy(expiredCfg, auth, Clock.systemUTC())) {
      assertThrows(SSLException.class, expiredProxy::start);
    }

    // Future notBefore certificate must fail fast on startup.
    X509Certificate futureLeaf = signCert(
        "CN=127.0.0.1", leafKp.getPublic(),
        "CN=Test Root", rootKp.getPrivate(),
        "SHA256withRSA", now.plusSeconds(3600), now.plusSeconds(86400), false);
    Path futureLeafPath = tempDir.resolve("future_leaf.pem");
    Files.writeString(futureLeafPath, toPem(futureLeaf));
    ProxyConfig futureCfg = new ProxyConfig(
        "127.0.0.1", 0, futureLeafPath, leafKeyPath,
        "127.0.0.1", brokerPort, false, null, null, null,
        "http://127.0.0.1:2379", null, PROJECT, REGION, null, 5, 1800, 2);
    try (MqttJwtProxy futureProxy = new MqttJwtProxy(futureCfg, auth, Clock.systemUTC())) {
      SSLException futureErr = assertThrows(SSLException.class, futureProxy::start);
      assertTrue(futureErr.getMessage().contains("not valid until"),
          "Expected notBefore error, got: " + futureErr.getMessage());
    }

    // Reversed chain (intermediate before leaf) must fail key-match validation.
    KeyPair interKp = generateRsaKeyPair();
    X509Certificate interCert = signCert(
        "CN=Test Inter", interKp.getPublic(),
        "CN=Test Root", rootKp.getPrivate(),
        "SHA256withRSA", now.minusSeconds(60), now.plusSeconds(86400), true);
    X509Certificate chainedLeaf = signCert(
        "CN=127.0.0.1", leafKp.getPublic(),
        "CN=Test Inter", interKp.getPrivate(),
        "SHA256withRSA", now.minusSeconds(60), now.plusSeconds(86400), false);
    Path reversedChainPath = tempDir.resolve("reversed_chain.pem");
    Files.writeString(reversedChainPath, toPem(interCert) + toPem(chainedLeaf));
    ProxyConfig reversedCfg = new ProxyConfig(
        "127.0.0.1", 0, reversedChainPath, leafKeyPath,
        "127.0.0.1", brokerPort, false, null, null, null,
        "http://127.0.0.1:2379", null, PROJECT, REGION, null, 5, 1800, 2);
    try (MqttJwtProxy reversedProxy = new MqttJwtProxy(reversedCfg, auth, Clock.systemUTC())) {
      assertThrows(SSLException.class, reversedProxy::start);
    }

    // Empty chain file and non-certificate PEM blocks must fail fast.
    Path emptyChainPath = tempDir.resolve("empty_chain.pem");
    Files.writeString(emptyChainPath, "");
    assertThrows(CertificateException.class,
        () -> CertManager.loadCertificateChain(emptyChainPath.toFile()));

    Path nonCertChainPath = tempDir.resolve("non_cert_chain.pem");
    Files.writeString(nonCertChainPath, toPem(validLeaf) + toPem(leafKp.getPrivate()));
    assertThrows(CertificateException.class,
        () -> CertManager.loadCertificateChain(nonCertChainPath.toFile()));

    // SEC1 EC private key prefixed with an EC PARAMETERS block must load cleanly.
    KeyPair ecLeafKp = generateEcKeyPair();
    X509Certificate ecLeafCert = signCert(
        "CN=127.0.0.1", ecLeafKp.getPublic(),
        "CN=Test Root", rootKp.getPrivate(),
        "SHA256withRSA", now.minusSeconds(60), now.plusSeconds(86400), false);
    Path ecLeafCertPath = tempDir.resolve("ec_params_leaf.pem");
    Path ecParamsKeyPath = tempDir.resolve("ec_params_key.pem");
    StringWriter ecKeyWriter = new StringWriter();
    try (JcaPEMWriter pemWriter = new JcaPEMWriter(ecKeyWriter)) {
      pemWriter.writeObject(
          new PemObject("EC PARAMETERS", SECObjectIdentifiers.secp256r1.getEncoded()));
      pemWriter.writeObject(ecLeafKp.getPrivate());
    }
    Files.writeString(ecLeafCertPath, toPem(ecLeafCert));
    Files.writeString(ecParamsKeyPath, ecKeyWriter.toString());
    PrivateKey loadedEcKey = CertManager.loadPrivateKey(ecParamsKeyPath.toFile());
    CertManager.validateLeafMatchesPrivateKey(
        ecLeafCert, loadedEcKey, ecLeafCertPath.toString(), ecParamsKeyPath.toString());
    ProxyConfig ecParamsCfg = new ProxyConfig(
        "127.0.0.1", 0, ecLeafCertPath, ecParamsKeyPath,
        "127.0.0.1", brokerPort, false, null, null, null,
        "http://127.0.0.1:2379", null, PROJECT, REGION, null, 5, 1800, 2);
    try (MqttJwtProxy ecParamsProxy = new MqttJwtProxy(ecParamsCfg, auth, Clock.systemUTC())) {
      assertNotNull(ecParamsProxy.start());
    }
  }

  @Test
  void failedHotReloadRetainsPreviousCertificateAndRecoversOnValidUpdate() throws Exception {
    KeyPair initialKp = generateRsaKeyPair();
    X509Certificate initialCert = selfSignCert(
        initialKp, "SHA256withRSA", "CN=localhost",
        new GeneralName(GeneralName.iPAddress, "127.0.0.1"));
    Path frontendCertPath = tempDir.resolve("retain_frontend.crt");
    Path frontendKeyPath = tempDir.resolve("retain_frontend.key");
    Files.writeString(frontendCertPath, toPem(initialCert));
    Files.writeString(frontendKeyPath, toPem(initialKp.getPrivate()));

    int brokerPort = ((InetSocketAddress) mockBrokerChannel.localAddress()).getPort();
    DeviceAuthProvider authProvider = (reg, dev) -> {
      DeviceAuthRecord record = deviceAuthRecords.get(reg + "/" + dev);
      if (record == null) {
        throw new AuthLookupException("Unregistered device: " + reg + "/" + dev);
      }
      return record;
    };
    ProxyConfig rotConfig = new ProxyConfig(
        "127.0.0.1", 0, frontendCertPath, frontendKeyPath,
        "127.0.0.1", brokerPort, true, certPath, certPath, keyPath,
        "http://127.0.0.1:2379", null, PROJECT, REGION, null, 5, 1800, 4);

    try (MqttJwtProxy rotProxy = new MqttJwtProxy(
        rotConfig,
        new JwtAuthenticator(authProvider, PROJECT, REGION, Clock.systemUTC()),
        Clock.systemUTC(),
        50L)) {
      InetSocketAddress rotAddr = rotProxy.start();

      // Overwrite cert with a mismatched keypair's cert (invalid renewal).
      KeyPair badKp = generateRsaKeyPair();
      X509Certificate badCert = selfSignCert(badKp, "SHA256withRSA", "CN=bad");
      Files.writeString(frontendCertPath, toPem(badCert));

      // Wait across several 50ms reload cycles, then verify initialCert is still served.
      Thread.sleep(250);
      BlockingQueue<MqttMessage> inbox = new LinkedBlockingQueue<>();
      Channel client = connectOneWayTlsClient(inbox, rotAddr, initialCert);
      try {
        SslHandler sslHandler = client.pipeline().get(SslHandler.class);
        sslHandler.handshakeFuture().sync();
        X509Certificate presented =
            (X509Certificate) sslHandler.engine().getSession().getPeerCertificates()[0];
        assertEquals(initialCert.getSerialNumber(), presented.getSerialNumber(),
            "Failed hot-reload must retain previously active valid certificate");
        String jwt = signJwt("RS256", rsaDeviceKp.getPrivate(), PROJECT,
            Instant.now(), Instant.now().plusSeconds(3600));
        client.writeAndFlush(buildConnect(
            MqttVersion.MQTT_3_1_1,
            "projects/" + PROJECT + "/locations/" + REGION + "/registries/"
                + REGISTRY + "/devices/AHU-1",
            jwt,
            true));
        MqttConnAckMessage ack = (MqttConnAckMessage) poll(inbox);
        assertEquals(MqttConnectReturnCode.CONNECTION_ACCEPTED,
            ack.variableHeader().connectReturnCode());
        poll(brokerReceived);
      } finally {
        client.close().sync();
      }

      // Now write a brand-new valid cert/key pair and confirm proxy recovers and serves it.
      KeyPair recoveredKp = generateRsaKeyPair();
      X509Certificate recoveredCert = selfSignCert(
          recoveredKp, "SHA256withRSA", "CN=localhost",
          new GeneralName(GeneralName.iPAddress, "127.0.0.1"));
      Files.writeString(frontendCertPath, toPem(recoveredCert));
      Files.writeString(frontendKeyPath, toPem(recoveredKp.getPrivate()));

      boolean servedRecovered = false;
      long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      while (System.nanoTime() < deadlineNanos && !servedRecovered) {
        BlockingQueue<MqttMessage> recoverInbox = new LinkedBlockingQueue<>();
        Channel recoverClient = connectOneWayTlsClient(recoverInbox, rotAddr, recoveredCert);
        try {
          SslHandler recoverSsl = recoverClient.pipeline().get(SslHandler.class);
          recoverSsl.handshakeFuture().sync();
          X509Certificate presented =
              (X509Certificate) recoverSsl.engine().getSession().getPeerCertificates()[0];
          if (recoveredCert.getSerialNumber().equals(presented.getSerialNumber())) {
            String jwt = signJwt("RS256", rsaDeviceKp.getPrivate(), PROJECT,
                Instant.now(), Instant.now().plusSeconds(3600));
            recoverClient.writeAndFlush(buildConnect(
                MqttVersion.MQTT_3_1_1,
                "projects/" + PROJECT + "/locations/" + REGION + "/registries/"
                    + REGISTRY + "/devices/AHU-1",
                jwt,
                true));
            MqttMessage resp = recoverInbox.poll(500, TimeUnit.MILLISECONDS);
            if (resp instanceof MqttConnAckMessage ack
                && ack.variableHeader().connectReturnCode()
                    == MqttConnectReturnCode.CONNECTION_ACCEPTED) {
              servedRecovered = true;
              poll(brokerReceived);
            }
          }
        } catch (Exception ignored) {
          // Reload poll not yet observed; retry until deadline.
        } finally {
          if (recoverClient.isActive()) {
            recoverClient.close().sync();
          }
        }
        if (!servedRecovered) {
          Thread.sleep(50);
        }
      }
      assertTrue(servedRecovered,
          "Expected proxy to recover and serve valid certificate after prior failed reload");
    }
  }

  @Test
  void transientAuthBackendErrorReturnsServerUnavailable() throws Exception {
    DeviceAuthProvider failingProvider = (reg, dev) -> {
      throw new AuthLookupException("Simulated etcd RPC timeout", new RuntimeException("boom"),
          true);
    };
    int brokerPort = ((InetSocketAddress) mockBrokerChannel.localAddress()).getPort();
    ProxyConfig failConfig = new ProxyConfig(
        "127.0.0.1", 0, certPath, keyPath,
        "127.0.0.1", brokerPort, false, null, null, null,
        "http://127.0.0.1:2379", "", PROJECT, REGION, null, 5, 1800, 4);
    try (MqttJwtProxy transientProxy = new MqttJwtProxy(
        failConfig, new JwtAuthenticator(failingProvider, PROJECT, REGION), Clock.systemUTC())) {
      InetSocketAddress addr = transientProxy.start();
      BlockingQueue<MqttMessage> clientInbox = new LinkedBlockingQueue<>();
      Channel client = connectOneWayTlsClient(clientInbox, addr, serverCert);
      try {
        String jwt = signJwt("RS256", rsaDeviceKp.getPrivate(), PROJECT,
            Instant.now(), Instant.now().plusSeconds(3600));
        client.writeAndFlush(buildConnect(
            MqttVersion.MQTT_3_1_1,
            "projects/" + PROJECT + "/locations/" + REGION + "/registries/"
                + REGISTRY + "/devices/AHU-1",
            jwt,
            true));
        MqttConnAckMessage connAck = (MqttConnAckMessage) poll(clientInbox);
        assertEquals(MqttConnectReturnCode.CONNECTION_REFUSED_SERVER_UNAVAILABLE,
            connAck.variableHeader().connectReturnCode());
      } finally {
        client.close().sync();
      }
    }
  }

  @Test
  void enforcesPreAuthPacketCapAndUpgradesDecoderAfterConnAck() throws Exception {
    // 1. Oversized pre-auth CONNECT (>64 KB) must be rejected and close the socket.
    BlockingQueue<MqttMessage> oversizedInbox = new LinkedBlockingQueue<>();
    Channel oversizedClient = connectOneWayTlsClient(oversizedInbox);
    try {
      String halfPayload = "x".repeat(34 * 1024);
      MqttConnectMessage oversizedConnect = new MqttConnectMessage(
          new MqttFixedHeader(MqttMessageType.CONNECT, false, MqttQoS.AT_MOST_ONCE, false, 0),
          new MqttConnectVariableHeader(
              MqttVersion.MQTT_3_1_1.protocolName(), MqttVersion.MQTT_3_1_1.protocolLevel(),
              true, true, false, 0, false, true, 60),
          new MqttConnectPayload(
              "projects/" + PROJECT + "/locations/" + REGION + "/registries/"
                  + REGISTRY + "/devices/AHU-1",
              null, null, halfPayload, halfPayload.getBytes(StandardCharsets.UTF_8)));
      oversizedClient.writeAndFlush(oversizedConnect);
      assertTrue(oversizedClient.closeFuture().await(5, TimeUnit.SECONDS),
          "Expected proxy to close connection on oversized pre-auth CONNECT");
      assertNull(brokerReceived.poll(200, TimeUnit.MILLISECONDS));
    } finally {
      oversizedClient.close().sync();
    }

    // 2. Post-CONNACK publish larger than 64 KB must succeed after decoder upgrades to 10 MB.
    BlockingQueue<MqttMessage> clientInbox = new LinkedBlockingQueue<>();
    Channel client = connectOneWayTlsClient(clientInbox);
    try {
      String jwt = signJwt("RS256", rsaDeviceKp.getPrivate(), PROJECT,
          Instant.now(), Instant.now().plusSeconds(3600));
      client.writeAndFlush(buildConnect(
          MqttVersion.MQTT_3_1_1,
          "projects/" + PROJECT + "/locations/" + REGION + "/registries/"
              + REGISTRY + "/devices/AHU-1",
          jwt,
          true));
      MqttConnAckMessage connAck = (MqttConnAckMessage) poll(clientInbox);
      assertEquals(MqttConnectReturnCode.CONNECTION_ACCEPTED,
          connAck.variableHeader().connectReturnCode());
      poll(brokerReceived); // consume broker CONNECT

      String largePayload = "a".repeat(
          MqttProxySessionHandler.PRE_AUTH_MAX_MQTT_PACKET_BYTES + 16_384);
      client.writeAndFlush(buildPublish(
          "/devices/AHU-1/events/pointset", MqttQoS.AT_LEAST_ONCE, 42, largePayload));

      MqttPublishMessage brokerPub = (MqttPublishMessage) poll(brokerReceived);
      try {
        assertEquals("/r/" + REGISTRY + "/d/AHU-1/events/pointset",
            brokerPub.variableHeader().topicName());
        assertEquals(largePayload.length(), brokerPub.payload().readableBytes());
      } finally {
        brokerPub.release();
      }
      MqttPubAckMessage pubAck = (MqttPubAckMessage) poll(clientInbox);
      assertEquals(42, pubAck.variableHeader().messageId());
    } finally {
      client.close().sync();
    }
  }

  @Test
  void closesSessionOnUnexpectedClientOrBrokerPacketTypes() throws Exception {
    // 1. Whitelisted PINGREQ works, but unexpected client-sent SUBACK closes the session.
    BlockingQueue<MqttMessage> clientInbox = new LinkedBlockingQueue<>();
    Channel client = connectOneWayTlsClient(clientInbox);
    try {
      String jwt = signJwt("RS256", rsaDeviceKp.getPrivate(), PROJECT,
          Instant.now(), Instant.now().plusSeconds(3600));
      client.writeAndFlush(buildConnect(
          MqttVersion.MQTT_3_1_1,
          "projects/" + PROJECT + "/locations/" + REGION + "/registries/"
              + REGISTRY + "/devices/AHU-1",
          jwt,
          true));
      assertEquals(MqttConnectReturnCode.CONNECTION_ACCEPTED,
          ((MqttConnAckMessage) poll(clientInbox)).variableHeader().connectReturnCode());
      poll(brokerReceived); // CONNECT

      client.writeAndFlush(new MqttMessage(new MqttFixedHeader(
          MqttMessageType.PINGREQ, false, MqttQoS.AT_MOST_ONCE, false, 0)));
      assertEquals(MqttMessageType.PINGREQ, poll(brokerReceived).fixedHeader().messageType());
      assertEquals(MqttMessageType.PINGRESP, poll(clientInbox).fixedHeader().messageType());

      // Client sending SUBACK is disallowed client->broker; proxy must drop and close.
      client.writeAndFlush(new MqttSubAckMessage(
          new MqttFixedHeader(MqttMessageType.SUBACK, false, MqttQoS.AT_MOST_ONCE, false, 0),
          MqttMessageIdVariableHeader.from(7),
          new MqttSubAckPayload(0)));
      assertTrue(client.closeFuture().await(5, TimeUnit.SECONDS),
          "Expected proxy to close session on unexpected client SUBACK");
      assertNull(brokerReceived.poll(200, TimeUnit.MILLISECONDS));
    } finally {
      client.close().sync();
    }

    // 2. Unexpected broker-sent PINGREQ closes the session without reaching the client.
    BlockingQueue<MqttMessage> clientInbox2 = new LinkedBlockingQueue<>();
    Channel client2 = connectOneWayTlsClient(clientInbox2);
    try {
      String jwt = signJwt("RS256", rsaDeviceKp.getPrivate(), PROJECT,
          Instant.now(), Instant.now().plusSeconds(3600));
      client2.writeAndFlush(buildConnect(
          MqttVersion.MQTT_3_1_1,
          "projects/" + PROJECT + "/locations/" + REGION + "/registries/"
              + REGISTRY + "/devices/AHU-1",
          jwt,
          true));
      assertEquals(MqttConnectReturnCode.CONNECTION_ACCEPTED,
          ((MqttConnAckMessage) poll(clientInbox2)).variableHeader().connectReturnCode());
      poll(brokerReceived); // CONNECT

      Channel brokerSide = brokerActiveClient.get();
      assertNotNull(brokerSide);
      brokerSide.writeAndFlush(new MqttMessage(new MqttFixedHeader(
          MqttMessageType.PINGREQ, false, MqttQoS.AT_MOST_ONCE, false, 0)));
      assertTrue(client2.closeFuture().await(5, TimeUnit.SECONDS),
          "Expected proxy to close session on unexpected broker PINGREQ");
      assertNull(clientInbox2.poll(200, TimeUnit.MILLISECONDS));
    } finally {
      client2.close().sync();
    }
  }

  @Test
  void reloadsServerSslContextWhenCertificateRotatesOnDisk() throws Exception {
    KeyPair initialKp = generateRsaKeyPair();
    X509Certificate initialCert = selfSignCert(initialKp, "SHA256withRSA", "CN=localhost");
    Path frontendCertPath = tempDir.resolve("frontend.crt");
    Path frontendKeyPath = tempDir.resolve("frontend.key");
    Files.writeString(frontendCertPath, toPem(initialCert));
    Files.writeString(frontendKeyPath, toPem(initialKp.getPrivate()));

    int brokerPort = ((InetSocketAddress) mockBrokerChannel.localAddress()).getPort();
    DeviceAuthProvider authProvider = (reg, dev) -> {
      DeviceAuthRecord record = deviceAuthRecords.get(reg + "/" + dev);
      if (record == null) {
        throw new AuthLookupException("Unregistered device: " + reg + "/" + dev);
      }
      return record;
    };
    ProxyConfig rotConfig = new ProxyConfig(
        "127.0.0.1", 0, frontendCertPath, frontendKeyPath,
        "127.0.0.1", brokerPort, true, certPath, certPath, keyPath,
        "http://127.0.0.1:2379", null, PROJECT, REGION, null, 5, 1800, 4);

    try (MqttJwtProxy rotProxy = new MqttJwtProxy(
        rotConfig,
        new JwtAuthenticator(authProvider, PROJECT, REGION, Clock.systemUTC()),
        Clock.systemUTC(),
        50L)) {
      InetSocketAddress rotAddr = rotProxy.start();

      // 1. Rotate frontend cert/key on disk to a brand-new keypair without restarting proxy.
      KeyPair rotatedKp = generateRsaKeyPair();
      X509Certificate rotatedCert = selfSignCert(rotatedKp, "SHA256withRSA", "CN=localhost");
      Files.writeString(frontendCertPath, toPem(rotatedCert));
      Files.writeString(frontendKeyPath, toPem(rotatedKp.getPrivate()));

      // 2. Poll briefly until a client trusting ONLY rotatedCert completes TLS + MQTT CONNACK.
      SslContext rotatedClientSsl = SslContextBuilder.forClient()
          .trustManager(rotatedCert)
          .build();
      boolean connectedWithRotatedCert = false;
      long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      while (System.nanoTime() < deadlineNanos && !connectedWithRotatedCert) {
        BlockingQueue<MqttMessage> inbox = new LinkedBlockingQueue<>();
        Bootstrap b = new Bootstrap()
            .group(testGroup)
            .channel(NioSocketChannel.class)
            .handler(new ChannelInitializer<SocketChannel>() {
              @Override
              protected void initChannel(SocketChannel ch) {
                ch.pipeline().addLast(rotatedClientSsl.newHandler(
                    ch.alloc(), rotAddr.getHostString(), rotAddr.getPort()));
                ch.pipeline().addLast(new MqttDecoder(1024 * 1024));
                ch.pipeline().addLast(MqttEncoder.INSTANCE);
                ch.pipeline().addLast(new SimpleChannelInboundHandler<MqttMessage>() {
                  @Override
                  protected void channelRead0(ChannelHandlerContext ctx, MqttMessage msg) {
                    inbox.add(msg);
                  }
                });
              }
            });
        Channel client = b.connect(rotAddr).sync().channel();
        try {
          String jwt = signJwt("RS256", rsaDeviceKp.getPrivate(), PROJECT,
              Instant.now(), Instant.now().plusSeconds(3600));
          client.writeAndFlush(buildConnect(
              MqttVersion.MQTT_3_1_1,
              "projects/" + PROJECT + "/locations/" + REGION + "/registries/"
                  + REGISTRY + "/devices/AHU-1",
              jwt,
              true));
          MqttMessage resp = inbox.poll(300, TimeUnit.MILLISECONDS);
          if (resp instanceof MqttConnAckMessage ack
              && ack.variableHeader().connectReturnCode()
                  == MqttConnectReturnCode.CONNECTION_ACCEPTED) {
            connectedWithRotatedCert = true;
            poll(brokerReceived); // consume broker CONNECT
          }
        } finally {
          client.close().sync();
        }
        if (!connectedWithRotatedCert) {
          Thread.sleep(100);
        }
      }
      assertTrue(connectedWithRotatedCert,
          "Expected proxy to hot-reload rotated server certificate without restart");
    }
  }

  @Test
  void rejectsBackendBrokerCertificateWithMismatchedHostname() throws Exception {
    KeyPair caKp = generateRsaKeyPair();
    Instant now = Instant.now();
    X509Certificate siteCa = signCert(
        "CN=Site-Private-CA", caKp.getPublic(), "CN=Site-Private-CA", caKp.getPrivate(),
        "SHA256withRSA", now.minusSeconds(60), now.plusSeconds(86400), true);

    // Rogue certificate signed by the SAME trusted site CA, but issued for a device (no 127.0.0.1).
    KeyPair rogueKp = generateRsaKeyPair();
    X509Certificate rogueBrokerCert = signCert(
        "CN=device-1", rogueKp.getPublic(), "CN=Site-Private-CA", caKp.getPrivate(),
        "SHA256withRSA", now.minusSeconds(60), now.plusSeconds(86400), false,
        new GeneralName(GeneralName.dNSName, "device-1.local"));

    KeyPair proxyClientKp = generateRsaKeyPair();
    X509Certificate proxyClientCert = signCert(
        "CN=proxy", proxyClientKp.getPublic(), "CN=Site-Private-CA", caKp.getPrivate(),
        "SHA256withRSA", now.minusSeconds(60), now.plusSeconds(86400), false);

    Path caPath = tempDir.resolve("site-ca.crt");
    Path proxyClientCertPath = tempDir.resolve("proxy-client.crt");
    Path proxyClientKeyPath = tempDir.resolve("proxy-client.key");
    Files.writeString(caPath, toPem(siteCa));
    Files.writeString(proxyClientCertPath, toPem(proxyClientCert));
    Files.writeString(proxyClientKeyPath, toPem(proxyClientKp.getPrivate()));

    BlockingQueue<MqttMessage> rogueReceived = new LinkedBlockingQueue<>();
    SslContext rogueBrokerSsl = SslContextBuilder.forServer(rogueKp.getPrivate(), rogueBrokerCert)
        .clientAuth(ClientAuth.REQUIRE)
        .trustManager(siteCa)
        .build();
    Channel rogueChannel = new ServerBootstrap()
        .group(testGroup)
        .channel(NioServerSocketChannel.class)
        .childHandler(new ChannelInitializer<SocketChannel>() {
          @Override
          protected void initChannel(SocketChannel ch) {
            ch.pipeline().addLast(rogueBrokerSsl.newHandler(ch.alloc()));
            ch.pipeline().addLast(new MqttDecoder(1024 * 1024));
            ch.pipeline().addLast(MqttEncoder.INSTANCE);
            ch.pipeline().addLast(new SimpleChannelInboundHandler<MqttMessage>() {
              @Override
              protected void channelRead0(ChannelHandlerContext ctx, MqttMessage msg) {
                rogueReceived.add(msg);
                if (msg instanceof MqttConnectMessage) {
                  ctx.writeAndFlush(new MqttConnAckMessage(
                      new MqttFixedHeader(
                          MqttMessageType.CONNACK, false, MqttQoS.AT_MOST_ONCE, false, 0),
                      new MqttConnAckVariableHeader(
                          MqttConnectReturnCode.CONNECTION_ACCEPTED, false)));
                }
              }
            });
          }
        })
        .bind("127.0.0.1", 0)
        .sync()
        .channel();

    try {
      int roguePort = ((InetSocketAddress) rogueChannel.localAddress()).getPort();
      DeviceAuthProvider authProvider = (reg, dev) -> {
        DeviceAuthRecord record = deviceAuthRecords.get(reg + "/" + dev);
        if (record == null) {
          throw new AuthLookupException("Unregistered device: " + reg + "/" + dev);
        }
        return record;
      };
      ProxyConfig rogueProxyConfig = new ProxyConfig(
          "127.0.0.1", 0, certPath, keyPath,
          "127.0.0.1", roguePort, true, caPath, proxyClientCertPath, proxyClientKeyPath,
          "http://127.0.0.1:2379", null, PROJECT, REGION, null, 5, 1800, 4);

      try (MqttJwtProxy strictProxy = new MqttJwtProxy(
          rogueProxyConfig,
          new JwtAuthenticator(authProvider, PROJECT, REGION, Clock.systemUTC()),
          Clock.systemUTC())) {
        InetSocketAddress strictAddr = strictProxy.start();
        BlockingQueue<MqttMessage> clientInbox = new LinkedBlockingQueue<>();
        Channel client = connectOneWayTlsClient(clientInbox, strictAddr, serverCert);
        try {
          String jwt = signJwt("RS256", rsaDeviceKp.getPrivate(), PROJECT,
              Instant.now(), Instant.now().plusSeconds(3600));
          client.writeAndFlush(buildConnect(
              MqttVersion.MQTT_3_1_1,
              "projects/" + PROJECT + "/locations/" + REGION + "/registries/"
                  + REGISTRY + "/devices/AHU-1",
              jwt,
              true));
          assertTrue(client.closeFuture().await(5, TimeUnit.SECONDS),
              "Expected proxy to close client session when backend broker cert fails hostname "
                  + "verification");
          assertNull(clientInbox.poll(200, TimeUnit.MILLISECONDS),
              "Proxy must not accept session when backend broker cert SAN does not match "
                  + "127.0.0.1");
          assertNull(rogueReceived.poll(200, TimeUnit.MILLISECONDS),
              "Proxy must never forward CONNECT to a backend broker failing hostname verification");
        } finally {
          client.close().sync();
        }
      }
    } finally {
      rogueChannel.close().sync();
    }
  }

  @Test
  void rejectsOutOfRangeJwtTimestampsWithBadCredentialsNotServerUnavailable() throws Exception {
    long nowSec = Instant.now().getEpochSecond();
    String clientId = "projects/" + PROJECT + "/locations/" + REGION + "/registries/"
        + REGISTRY + "/devices/AHU-1";
    String hugeIatJwt = signRawJwt("RS256", rsaDeviceKp.getPrivate(),
        "{\"aud\":\"" + PROJECT + "\",\"iat\":1e30,\"exp\":" + (nowSec + 3600) + "}");
    String maxLongExpJwt = signRawJwt("RS256", rsaDeviceKp.getPrivate(),
        "{\"aud\":\"" + PROJECT + "\",\"iat\":" + nowSec + ",\"exp\":" + Long.MAX_VALUE + "}");

    assertRejectedConnect(clientId, hugeIatJwt);
    assertRejectedConnect(clientId, maxLongExpJwt);
  }

  @Test
  void startupTlsSnapshotRetriesOnConcurrentRotationAndFailsFastOnStaticError() throws Exception {
    KeyPair kp1 = generateRsaKeyPair();
    KeyPair kp2 = generateRsaKeyPair();
    X509Certificate cert1 = selfSignCert(kp1, "SHA256withRSA", "CN=v1");
    X509Certificate cert2 = selfSignCert(kp2, "SHA256withRSA", "CN=v2");
    SslContext ssl1 = SslContextBuilder.forServer(kp1.getPrivate(), cert1).build();
    SslContext ssl2 = SslContextBuilder.forServer(kp2.getPrivate(), cert2).build();

    byte[] fp1 = new byte[] {1, 2, 3};
    byte[] fp2 = new byte[] {4, 5, 6};

    // Case 1: Rotation happens right after attempt 1 loads ssl1 (before afterFingerprint).
    // Snapshot loader must NOT commit ssl1 under fp2; it must retry and return ssl2 with fp2.
    AtomicReference<byte[]> currentFp = new AtomicReference<>(fp1);
    AtomicInteger serverLoads = new AtomicInteger();
    MqttJwtProxy.TlsSnapshot<SslContext> rotated = MqttJwtProxy.loadConsistentTlsSnapshot(
        currentFp::get,
        () -> {
          int call = serverLoads.incrementAndGet();
          if (call == 1) {
            currentFp.set(fp2);
            return ssl1;
          }
          return ssl2;
        },
        5,
        0L);
    assertEquals(2, serverLoads.get(), "Expected retry when fingerprint changed during load");
    assertSame(ssl2, rotated.value());
    assertArrayEquals(fp2, rotated.fingerprint());

    // Case 2: Mid-write rotation causes transient SSLException on attempt 1, then settles to fp2.
    AtomicReference<byte[]> midWriteFp = new AtomicReference<>(fp1);
    AtomicInteger midWriteLoads = new AtomicInteger();
    MqttJwtProxy.TlsSnapshot<SslContext> recovered = MqttJwtProxy.loadConsistentTlsSnapshot(
        midWriteFp::get,
        () -> {
          int call = midWriteLoads.incrementAndGet();
          if (call == 1) {
            midWriteFp.set(fp2);
            throw new SSLException("mismatched mid-rotation key");
          }
          return ssl2;
        },
        5,
        0L);
    assertEquals(2, midWriteLoads.get());
    assertSame(ssl2, recovered.value());
    assertArrayEquals(fp2, recovered.fingerprint());

    // Case 3: Static invalid TLS credentials must fail fast on attempt 1 without retrying.
    AtomicInteger staticLoads = new AtomicInteger();
    assertThrows(SSLException.class, () -> MqttJwtProxy.loadConsistentTlsSnapshot(
        () -> fp1,
        () -> {
          staticLoads.incrementAndGet();
          throw new SSLException("expired certificate");
        },
        5,
        0L));
    assertEquals(1, staticLoads.get(), "Static TLS error must fail fast on first attempt");

    // Case 4: Transient NoSuchFileException during non-atomic symlink swap retries and succeeds.
    AtomicInteger missingFpCalls = new AtomicInteger();
    MqttJwtProxy.TlsSnapshot<SslContext> recoveredMissing = MqttJwtProxy.loadConsistentTlsSnapshot(
        () -> {
          if (missingFpCalls.incrementAndGet() == 1) {
            throw new SSLException("transient missing symlink",
                new NoSuchFileException("/tmp/fullchain.pem"));
          }
          return fp2;
        },
        () -> ssl2,
        5,
        0L);
    assertSame(ssl2, recoveredMissing.value());
    assertArrayEquals(fp2, recoveredMissing.fingerprint());

    // Case 4b: Transient FileNotFoundException from CertManager loader retries and succeeds.
    AtomicInteger fnfLoaderCalls = new AtomicInteger();
    MqttJwtProxy.TlsSnapshot<SslContext> recoveredFnf = MqttJwtProxy.loadConsistentTlsSnapshot(
        () -> fp2,
        () -> {
          if (fnfLoaderCalls.incrementAndGet() == 1) {
            throw new SSLException("transient FileReader miss",
                new FileNotFoundException("/tmp/fullchain.pem"));
          }
          return ssl2;
        },
        5,
        0L);
    assertEquals(2, fnfLoaderCalls.get());
    assertSame(ssl2, recoveredFnf.value());
    assertArrayEquals(fp2, recoveredFnf.fingerprint());

    // Case 5: Non-transient fingerprint error after loader failure preserves original root cause.
    AtomicInteger fpErrCalls = new AtomicInteger();
    SSLException preserved = assertThrows(SSLException.class,
        () -> MqttJwtProxy.loadConsistentTlsSnapshot(
            () -> {
              if (fpErrCalls.incrementAndGet() == 1) {
                return fp1;
              }
              throw new SSLException("permission denied reading cert");
            },
            () -> {
              throw new SSLException("corrupt PEM key");
            },
            5,
            0L));
    assertEquals("corrupt PEM key", preserved.getMessage());
    assertEquals(1, preserved.getSuppressed().length);
    assertTrue(preserved.getSuppressed()[0].getMessage().contains("permission denied"));

    // Case 6: Continuous rotation across all attempts fails fast with SSLException.
    AtomicInteger thrashCounter = new AtomicInteger();
    assertThrows(SSLException.class, () -> MqttJwtProxy.loadConsistentTlsSnapshot(
        () -> new byte[] {(byte) thrashCounter.incrementAndGet()},
        () -> ssl1,
        3,
        0L));
  }

  @Test
  void configParsingFailsFastOnUnknownOrMissingFlags() {
    assertThrows(IllegalArgumentException.class,
        () -> ProxyConfig.fromArgs(new String[] {"--unknown_flag=1"}));
    assertThrows(IllegalArgumentException.class,
        () -> ProxyConfig.fromArgs(new String[] {"--tls_port=8883"}));
    // Missing --project_id and --cloud_region must fail fast.
    assertThrows(IllegalArgumentException.class,
        () -> ProxyConfig.fromArgs(new String[] {
            "--tls_cert_path=/tmp/c.crt",
            "--tls_key_path=/tmp/k.pem",
            "--broker_tls=false",
            "--etcd_target=http://etcd:2379"
        }));
  }

  private void assertRejectedConnect(String clientId, String jwt) throws Exception {
    BlockingQueue<MqttMessage> clientInbox = new LinkedBlockingQueue<>();
    Channel client = connectOneWayTlsClient(clientInbox);
    try {
      client.writeAndFlush(buildConnect(MqttVersion.MQTT_3_1_1, clientId, jwt, true));
      MqttConnAckMessage connAck = (MqttConnAckMessage) poll(clientInbox);
      assertEquals(MqttConnectReturnCode.CONNECTION_REFUSED_BAD_USER_NAME_OR_PASSWORD,
          connAck.variableHeader().connectReturnCode());
      assertNull(brokerReceived.poll(200, TimeUnit.MILLISECONDS));
    } finally {
      client.close().sync();
    }
  }

  private Channel connectOneWayTlsClient(BlockingQueue<MqttMessage> inbox) throws Exception {
    return connectOneWayTlsClient(inbox, proxyAddr, serverCert);
  }

  private Channel connectOneWayTlsClient(
      BlockingQueue<MqttMessage> inbox, InetSocketAddress targetAddr, X509Certificate trustedRoot)
      throws Exception {
    SslContext clientSsl = SslContextBuilder.forClient()
        .trustManager(trustedRoot)
        .build();
    Bootstrap b = new Bootstrap()
        .group(testGroup)
        .channel(NioSocketChannel.class)
        .handler(new ChannelInitializer<SocketChannel>() {
          @Override
          protected void initChannel(SocketChannel ch) {
            ch.pipeline().addLast(clientSsl.newHandler(
                ch.alloc(), targetAddr.getHostString(), targetAddr.getPort()));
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
    return b.connect(targetAddr).sync().channel();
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
      MqttVersion version, String clientId, String password, boolean cleanSession) {
    return new MqttConnectMessage(
        new MqttFixedHeader(MqttMessageType.CONNECT, false, MqttQoS.AT_MOST_ONCE, false, 0),
        new MqttConnectVariableHeader(
            version.protocolName(), version.protocolLevel(),
            true, true, false, 0, false, cleanSession, 60),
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

  private static ByteBuf encodePacketsToSingleBuffer(MqttMessage... packets) {
    EmbeddedChannel encoder = new EmbeddedChannel(MqttEncoder.INSTANCE);
    ByteBuf combined = Unpooled.buffer();
    try {
      for (MqttMessage packet : packets) {
        encoder.writeOutbound(packet);
      }
      ByteBuf chunk;
      while ((chunk = encoder.readOutbound()) != null) {
        combined.writeBytes(chunk);
        chunk.release();
      }
      return combined;
    } finally {
      encoder.finishAndReleaseAll();
    }
  }

  private static MqttMessage poll(BlockingQueue<MqttMessage> queue) throws InterruptedException {
    MqttMessage msg = queue.poll(5, TimeUnit.SECONDS);
    assertNotNull(msg, "Timed out waiting for MQTT packet");
    return msg;
  }
}
