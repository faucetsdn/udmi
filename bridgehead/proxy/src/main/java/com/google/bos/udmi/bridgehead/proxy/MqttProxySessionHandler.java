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

import com.google.bos.udmi.bridgehead.proxy.JwtAuthenticator.AuthResult;
import com.google.bos.udmi.bridgehead.proxy.JwtAuthenticator.AuthenticationException;
import com.google.bos.udmi.bridgehead.proxy.TopicRewriter.ClientIdentity;
import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.socket.SocketChannel;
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
import io.netty.handler.codec.mqtt.MqttSubscribeMessage;
import io.netty.handler.codec.mqtt.MqttSubscribePayload;
import io.netty.handler.codec.mqtt.MqttTopicSubscription;
import io.netty.handler.codec.mqtt.MqttUnsubscribeMessage;
import io.netty.handler.codec.mqtt.MqttUnsubscribePayload;
import io.netty.handler.codec.mqtt.MqttVersion;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.timeout.IdleState;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.handler.timeout.IdleStateHandler;
import io.netty.util.concurrent.ScheduledFuture;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Per-connection Netty handler bridging an external JWT-authenticated MQTT device session to
 * Bridgehead's internal Mosquitto mTLS listener.
 */
final class MqttProxySessionHandler extends SimpleChannelInboundHandler<MqttMessage> {

  static final String PRE_AUTH_TIMEOUT_HANDLER = "preAuthTimeout";
  static final int MAX_MQTT_PACKET_BYTES = 10 * 1024 * 1024;
  private static final int BACKEND_CONNECT_TIMEOUT_MS = 10_000;
  private static final int MIN_IDLE_TIMEOUT_SECONDS = 15;
  private static final byte[] UNUSED_PASSWORD = "unused".getBytes(StandardCharsets.UTF_8);
  private static final Logger LOG = LoggerFactory.getLogger(MqttProxySessionHandler.class);

  private final ProxyConfig config;
  private final JwtAuthenticator authenticator;
  private final SslContext backendSslContext;
  private final Clock clock;

  private ClientIdentity identity;
  private AuthResult sessionAuthResult;
  private Channel backendChannel;
  private ScheduledFuture<?> expiryFuture;
  private boolean authenticated;

  MqttProxySessionHandler(
      ProxyConfig config,
      JwtAuthenticator authenticator,
      SslContext backendSslContext,
      Clock clock) {
    this.config = config;
    this.authenticator = authenticator;
    this.backendSslContext = backendSslContext;
    this.clock = clock;
  }

  @Override
  protected void channelRead0(ChannelHandlerContext ctx, MqttMessage msg) {
    if (msg.decoderResult().isFailure()) {
      LOG.warn("Closing {}: malformed MQTT packet: {}",
          ctx.channel().remoteAddress(), msg.decoderResult().cause().getMessage());
      closeBoth(ctx.channel());
      return;
    }

    MqttMessageType type = msg.fixedHeader().messageType();
    if (!authenticated) {
      if (type != MqttMessageType.CONNECT) {
        LOG.warn("Closing {}: first MQTT packet was {} instead of CONNECT",
            ctx.channel().remoteAddress(), type);
        ctx.close();
        return;
      }
      handleConnect(ctx, (MqttConnectMessage) msg);
      return;
    }

    if (type == MqttMessageType.CONNECT) {
      LOG.warn("{}: duplicate CONNECT packet; closing session", identity.rawClientId());
      closeBoth(ctx.channel());
      return;
    }

    if (backendChannel == null || !backendChannel.isActive()) {
      ctx.close();
      return;
    }

    switch (type) {
      case PUBLISH:
        handleClientPublish(ctx, (MqttPublishMessage) msg);
        break;
      case SUBSCRIBE:
        handleClientSubscribe((MqttSubscribeMessage) msg);
        break;
      case UNSUBSCRIBE:
        handleClientUnsubscribe((MqttUnsubscribeMessage) msg);
        break;
      case DISCONNECT:
        backendChannel.writeAndFlush(msg).addListener(ChannelFutureListener.CLOSE);
        ctx.close();
        break;
      default:
        backendChannel.writeAndFlush(msg);
        break;
    }
  }

  private void handleConnect(ChannelHandlerContext ctx, MqttConnectMessage connect) {
    MqttConnectVariableHeader vh = connect.variableHeader();
    if (!isSupportedMqttVersion(vh.name(), vh.version())) {
      LOG.warn("Rejecting {}: unsupported MQTT protocol ({}, level {})",
          ctx.channel().remoteAddress(), vh.name(), vh.version());
      rejectConnect(ctx, MqttConnectReturnCode.CONNECTION_REFUSED_UNACCEPTABLE_PROTOCOL_VERSION);
      return;
    }

    int keepAlive = vh.keepAliveTimeSeconds();
    if (config.maxKeepAliveSeconds() > 0 && keepAlive > config.maxKeepAliveSeconds()) {
      LOG.warn("Rejecting {}: keepAlive {}s exceeds max {}s",
          ctx.channel().remoteAddress(), keepAlive, config.maxKeepAliveSeconds());
      rejectConnect(ctx, MqttConnectReturnCode.CONNECTION_REFUSED_IDENTIFIER_REJECTED);
      return;
    }

    MqttConnectPayload payload = connect.payload();
    ClientIdentity parsedId;
    try {
      parsedId = TopicRewriter.parseClientId(payload.clientIdentifier());
    } catch (IllegalArgumentException e) {
      LOG.warn("Rejecting {}: invalid clientId: {}",
          ctx.channel().remoteAddress(), e.getMessage());
      rejectConnect(ctx, MqttConnectReturnCode.CONNECTION_REFUSED_IDENTIFIER_REJECTED);
      return;
    }

    byte[] passwordBytes = payload.passwordInBytes();
    String jwtToken = passwordBytes == null
        ? null : new String(passwordBytes, StandardCharsets.UTF_8);

    AuthResult authResult;
    try {
      authResult = authenticator.authenticate(
          jwtToken, parsedId.projectId(), parsedId.registryId(), parsedId.deviceId());
    } catch (AuthenticationException e) {
      LOG.warn("{}: authentication rejected: {}", parsedId.rawClientId(), e.getMessage());
      rejectConnect(ctx, MqttConnectReturnCode.CONNECTION_REFUSED_BAD_USER_NAME_OR_PASSWORD);
      return;
    }

    this.identity = parsedId;
    this.sessionAuthResult = authResult;
    this.authenticated = true;
    LOG.info("{}: JWT authentication succeeded (expiresAt={})",
        identity.rawClientId(), authResult.expiresAt());

    if (ctx.pipeline().get(PRE_AUTH_TIMEOUT_HANDLER) != null) {
      ctx.pipeline().remove(PRE_AUTH_TIMEOUT_HANDLER);
    }
    if (keepAlive > 0) {
      int idleSeconds = Math.max(MIN_IDLE_TIMEOUT_SECONDS, (int) Math.ceil(keepAlive * 1.5));
      ctx.pipeline().addFirst("clientIdle", new IdleStateHandler(idleSeconds, 0, 0));
    }

    // Pause client reads until backend completes CONNACK so pipelined packets stay ordered.
    ctx.channel().config().setAutoRead(false);
    MqttConnectMessage upstreamConnect = buildUpstreamConnect(parsedId, keepAlive);
    dialBackend(ctx, upstreamConnect);
  }

  private void scheduleTokenExpiry(Channel clientChannel, AuthResult authResult) {
    long delayMillis = Math.max(0L, Duration.between(clock.instant(), authResult.expiresAt())
        .toMillis());
    expiryFuture = clientChannel.eventLoop().schedule(() -> {
      LOG.info("{}: JWT expired; closing session", identity.rawClientId());
      closeBoth(clientChannel);
    }, delayMillis, TimeUnit.MILLISECONDS);
  }

  private void dialBackend(ChannelHandlerContext frontendCtx, MqttConnectMessage upstreamConnect) {
    Channel clientChannel = frontendCtx.channel();
    Bootstrap bootstrap = new Bootstrap()
        .group(clientChannel.eventLoop())
        .channel(clientChannel.getClass())
        .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, BACKEND_CONNECT_TIMEOUT_MS)
        .option(ChannelOption.TCP_NODELAY, true)
        .handler(new ChannelInitializer<SocketChannel>() {
          @Override
          protected void initChannel(SocketChannel ch) {
            if (backendSslContext != null) {
              ch.pipeline().addLast(
                  "backendTls",
                  backendSslContext.newHandler(
                      ch.alloc(), config.brokerHost(), config.brokerPort()));
            }
            ch.pipeline().addLast(
                "backendDecoder",
                new MqttDecoder(MAX_MQTT_PACKET_BYTES, TopicRewriter.MAX_CLIENT_ID_LENGTH));
            ch.pipeline().addLast("backendEncoder", MqttEncoder.INSTANCE);
            ch.pipeline().addLast("backendHandler", new BackendHandler(clientChannel));
          }
        });

    bootstrap.connect(config.brokerHost(), config.brokerPort())
        .addListener((ChannelFutureListener) future -> {
          if (!future.isSuccess()) {
            LOG.error("{}: failed to connect to upstream broker {}:{}: {}",
                identity.rawClientId(), config.brokerHost(), config.brokerPort(),
                future.cause().getMessage());
            rejectConnect(
                frontendCtx, MqttConnectReturnCode.CONNECTION_REFUSED_SERVER_UNAVAILABLE);
            return;
          }
          backendChannel = future.channel();
          if (!clientChannel.isActive()) {
            backendChannel.close();
            return;
          }
          backendChannel.writeAndFlush(upstreamConnect);
        });
  }

  private void handleClientPublish(ChannelHandlerContext ctx, MqttPublishMessage pub) {
    String clientTopic = pub.variableHeader().topicName();
    if (TopicRewriter.isGatewayControlTopic(clientTopic)) {
      LOG.info("{}: intercepted gateway control publish {}", identity.rawClientId(), clientTopic);
      if (pub.fixedHeader().qosLevel() == MqttQoS.AT_LEAST_ONCE) {
        MqttPubAckMessage pubAck = new MqttPubAckMessage(
            new MqttFixedHeader(MqttMessageType.PUBACK, false, MqttQoS.AT_MOST_ONCE, false, 0),
            MqttMessageIdVariableHeader.from(pub.variableHeader().packetId()));
        ctx.writeAndFlush(pubAck);
      }
      return;
    }

    String brokerTopic = TopicRewriter.rewriteClientToBroker(clientTopic, identity.registryId());
    MqttPublishMessage rewritten = new MqttPublishMessage(
        pub.fixedHeader(),
        new MqttPublishVariableHeader(brokerTopic, pub.variableHeader().packetId()),
        pub.payload().retainedDuplicate());
    backendChannel.writeAndFlush(rewritten);
  }

  private void handleClientSubscribe(MqttSubscribeMessage sub) {
    List<MqttTopicSubscription> rewrittenSubs = new ArrayList<>(
        sub.payload().topicSubscriptions().size());
    for (MqttTopicSubscription topicSub : sub.payload().topicSubscriptions()) {
      String brokerFilter = TopicRewriter.rewriteClientToBroker(
          topicSub.topicFilter(), identity.registryId());
      rewrittenSubs.add(new MqttTopicSubscription(brokerFilter, topicSub.option()));
    }
    MqttSubscribeMessage rewritten = new MqttSubscribeMessage(
        sub.fixedHeader(),
        sub.variableHeader(),
        new MqttSubscribePayload(rewrittenSubs));
    backendChannel.writeAndFlush(rewritten);
  }

  private void handleClientUnsubscribe(MqttUnsubscribeMessage unsub) {
    List<String> rewrittenTopics = new ArrayList<>(unsub.payload().topics().size());
    for (String topic : unsub.payload().topics()) {
      rewrittenTopics.add(TopicRewriter.rewriteClientToBroker(topic, identity.registryId()));
    }
    MqttUnsubscribeMessage rewritten = new MqttUnsubscribeMessage(
        unsub.fixedHeader(),
        unsub.variableHeader(),
        new MqttUnsubscribePayload(rewrittenTopics));
    backendChannel.writeAndFlush(rewritten);
  }

  private static MqttConnectMessage buildUpstreamConnect(ClientIdentity id, int keepAliveSeconds) {
    String modernId = TopicRewriter.modernClientId(id.registryId(), id.deviceId());
    MqttFixedHeader fixedHeader = new MqttFixedHeader(
        MqttMessageType.CONNECT, false, MqttQoS.AT_MOST_ONCE, false, 0);
    MqttConnectVariableHeader variableHeader = new MqttConnectVariableHeader(
        MqttVersion.MQTT_3_1_1.protocolName(),
        MqttVersion.MQTT_3_1_1.protocolLevel(),
        true,
        true,
        false,
        0,
        false,
        true,
        keepAliveSeconds);
    MqttConnectPayload payload = new MqttConnectPayload(
        modernId, null, null, modernId, UNUSED_PASSWORD);
    return new MqttConnectMessage(fixedHeader, variableHeader, payload);
  }

  private static boolean isSupportedMqttVersion(String protocolName, int protocolLevel) {
    return (MqttVersion.MQTT_3_1_1.protocolName().equals(protocolName)
        && protocolLevel == MqttVersion.MQTT_3_1_1.protocolLevel())
        || (MqttVersion.MQTT_3_1.protocolName().equals(protocolName)
        && protocolLevel == MqttVersion.MQTT_3_1.protocolLevel());
  }

  private static void rejectConnect(ChannelHandlerContext ctx, MqttConnectReturnCode code) {
    MqttConnAckMessage connAck = new MqttConnAckMessage(
        new MqttFixedHeader(MqttMessageType.CONNACK, false, MqttQoS.AT_MOST_ONCE, false, 0),
        new MqttConnAckVariableHeader(code, false));
    ctx.writeAndFlush(connAck).addListener(ChannelFutureListener.CLOSE);
  }

  @Override
  public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
    if (evt instanceof IdleStateEvent idle && idle.state() == IdleState.READER_IDLE) {
      String label = identity != null
          ? identity.rawClientId() : String.valueOf(ctx.channel().remoteAddress());
      LOG.info("{}: client idle timeout exceeded; closing session", label);
      closeBoth(ctx.channel());
      return;
    }
    super.userEventTriggered(ctx, evt);
  }

  @Override
  public void channelWritabilityChanged(ChannelHandlerContext ctx) {
    if (backendChannel != null) {
      backendChannel.config().setAutoRead(ctx.channel().isWritable());
    }
  }

  @Override
  public void channelInactive(ChannelHandlerContext ctx) {
    cancelExpiry();
    closeOnFlush(backendChannel);
  }

  @Override
  public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
    String label = identity != null
        ? identity.rawClientId() : String.valueOf(ctx.channel().remoteAddress());
    LOG.warn("{}: frontend error: {}", label, cause.getMessage());
    closeBoth(ctx.channel());
  }

  private void closeBoth(Channel clientChannel) {
    cancelExpiry();
    closeOnFlush(backendChannel);
    closeOnFlush(clientChannel);
  }

  private void cancelExpiry() {
    if (expiryFuture != null) {
      expiryFuture.cancel(false);
      expiryFuture = null;
    }
  }

  private static void closeOnFlush(Channel ch) {
    if (ch != null && ch.isActive()) {
      ch.writeAndFlush(Unpooled.EMPTY_BUFFER).addListener(ChannelFutureListener.CLOSE);
    }
  }

  private final class BackendHandler extends SimpleChannelInboundHandler<MqttMessage> {

    private final Channel clientChannel;

    BackendHandler(Channel clientChannel) {
      this.clientChannel = clientChannel;
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, MqttMessage msg) {
      if (msg.decoderResult().isFailure()) {
        LOG.warn("{}: malformed broker MQTT packet: {}",
            identity.rawClientId(), msg.decoderResult().cause().getMessage());
        closeBoth(clientChannel);
        return;
      }

      MqttMessageType type = msg.fixedHeader().messageType();
      if (type == MqttMessageType.CONNACK) {
        MqttConnAckMessage connAck = (MqttConnAckMessage) msg;
        MqttConnectReturnCode returnCode = connAck.variableHeader().connectReturnCode();
        if (returnCode == MqttConnectReturnCode.CONNECTION_ACCEPTED) {
          clientChannel.writeAndFlush(connAck);
          clientChannel.config().setAutoRead(true);
          scheduleTokenExpiry(clientChannel, sessionAuthResult);
        } else {
          LOG.warn("{}: upstream broker rejected CONNECT with {}",
              identity.rawClientId(), returnCode);
          clientChannel.writeAndFlush(connAck).addListener(ChannelFutureListener.CLOSE);
          ctx.close();
        }
        return;
      }

      if (type == MqttMessageType.PUBLISH) {
        MqttPublishMessage pub = (MqttPublishMessage) msg;
        String brokerTopic = pub.variableHeader().topicName();
        String clientTopic = TopicRewriter.rewriteBrokerToClient(brokerTopic);
        MqttPublishMessage rewritten = new MqttPublishMessage(
            pub.fixedHeader(),
            new MqttPublishVariableHeader(clientTopic, pub.variableHeader().packetId()),
            pub.payload().retainedDuplicate());
        clientChannel.writeAndFlush(rewritten);
        return;
      }

      clientChannel.writeAndFlush(msg);
    }

    @Override
    public void channelWritabilityChanged(ChannelHandlerContext ctx) {
      if (clientChannel.isActive()) {
        clientChannel.config().setAutoRead(ctx.channel().isWritable());
      }
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) {
      cancelExpiry();
      closeOnFlush(clientChannel);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
      LOG.warn("{}: backend error: {}", identity.rawClientId(), cause.getMessage());
      closeBoth(clientChannel);
    }
  }
}
