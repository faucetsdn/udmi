package com.google.bos.udmi.service.proxy;

import com.google.bos.udmi.service.proxy.JwtAuthenticator.AuthResult;
import com.google.bos.udmi.service.proxy.JwtAuthenticator.AuthenticationException;
import com.google.bos.udmi.service.proxy.TopicRewriter.ClientIdentity;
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
import io.netty.handler.codec.mqtt.MqttMessageType;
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
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.ScheduledFuture;
import java.nio.channels.ClosedChannelException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Per-connection Netty handler bridging an external JWT-authenticated MQTT device session to
 * Mosquitto's {@code dynsec}-enforced listener.
 *
 * <p>Authentication I/O and signature verification are offloaded from the Netty I/O event loop
 * onto a bounded executor, and topic translation fails closed on unrecognized topics.
 */
final class MqttProxySessionHandler extends SimpleChannelInboundHandler<MqttMessage> {

  static final String PRE_AUTH_TIMEOUT_HANDLER = "preAuthTimeout";
  static final String FRONTEND_DECODER_HANDLER = "frontendDecoder";
  static final int PRE_AUTH_MAX_MQTT_PACKET_BYTES = 64 * 1024;
  static final int MAX_MQTT_PACKET_BYTES = 10 * 1024 * 1024;
  static final int MAX_PENDING_PRE_CONNACK_PACKETS = 16;
  private static final int AUTH_CONNECT_TIMEOUT_SECONDS = 10;
  private static final int BACKEND_CONNECT_TIMEOUT_MS = 10_000;
  private static final int MIN_IDLE_TIMEOUT_SECONDS = 15;
  private static final Logger LOG = LoggerFactory.getLogger(MqttProxySessionHandler.class);

  private enum SessionState {
    AWAITING_CONNECT,
    AUTHENTICATING,
    ACTIVE
  }

  private final ProxyConfig config;
  private final JwtAuthenticator authenticator;
  private final Supplier<SslContext> backendSslContextSupplier;
  private final Executor authExecutor;
  private final Clock clock;

  private final Deque<MqttMessage> pendingPreConnAck = new ArrayDeque<>();
  private SessionState state = SessionState.AWAITING_CONNECT;
  private boolean closing;
  private boolean clientMqtt31;
  private ClientIdentity identity;
  private AuthResult sessionAuthResult;
  private Channel backendChannel;
  private ScheduledFuture<?> authTimeoutFuture;
  private ScheduledFuture<?> expiryFuture;

  MqttProxySessionHandler(
      ProxyConfig config,
      JwtAuthenticator authenticator,
      Supplier<SslContext> backendSslContextSupplier,
      Executor authExecutor,
      Clock clock) {
    this.config = config;
    this.authenticator = authenticator;
    this.backendSslContextSupplier = backendSslContextSupplier;
    this.authExecutor = authExecutor;
    this.clock = clock;
  }

  @Override
  protected void channelRead0(ChannelHandlerContext ctx, MqttMessage msg) {
    if (closing) {
      return;
    }
    if (msg.decoderResult().isFailure()) {
      LOG.warn("Closing {}: malformed MQTT packet: {}",
          ctx.channel().remoteAddress(), msg.decoderResult().cause().getMessage());
      closeBoth(ctx.channel());
      return;
    }

    MqttMessageType type = msg.fixedHeader().messageType();
    if (state == SessionState.AWAITING_CONNECT) {
      if (type != MqttMessageType.CONNECT) {
        LOG.warn("Closing {}: first MQTT packet was {} instead of CONNECT",
            ctx.channel().remoteAddress(), type);
        closing = true;
        ctx.close();
        return;
      }
      handleConnect(ctx, (MqttConnectMessage) msg);
      return;
    }

    if (state == SessionState.AUTHENTICATING) {
      if (type == MqttMessageType.CONNECT) {
        LOG.warn("Closing {}: duplicate CONNECT packet while authenticating",
            ctx.channel().remoteAddress());
        closeBoth(ctx.channel());
        return;
      }
      if (pendingPreConnAck.size() >= MAX_PENDING_PRE_CONNACK_PACKETS) {
        LOG.warn("Closing {}: exceeded max pre-CONNACK pipelined packets ({})",
            ctx.channel().remoteAddress(), MAX_PENDING_PRE_CONNACK_PACKETS);
        closeBoth(ctx.channel());
        return;
      }
      pendingPreConnAck.addLast(ReferenceCountUtil.retain(msg));
      return;
    }

    dispatchActivePacket(ctx.channel(), msg);
  }

  private void dispatchActivePacket(Channel clientChannel, MqttMessage msg) {
    MqttMessageType type = msg.fixedHeader().messageType();
    if (type == MqttMessageType.CONNECT) {
      LOG.warn("{}: duplicate CONNECT packet; closing session", identity.rawClientId());
      closeBoth(clientChannel);
      return;
    }

    if (backendChannel == null || !backendChannel.isActive()) {
      closeBoth(clientChannel);
      return;
    }

    switch (type) {
      case PUBLISH:
        handleClientPublish(clientChannel, (MqttPublishMessage) msg);
        break;
      case SUBSCRIBE:
        handleClientSubscribe(clientChannel, (MqttSubscribeMessage) msg);
        break;
      case UNSUBSCRIBE:
        handleClientUnsubscribe(clientChannel, (MqttUnsubscribeMessage) msg);
        break;
      case DISCONNECT:
        closing = true;
        cancelExpiry();
        clearPendingPreConnAck();
        backendChannel.writeAndFlush(msg).addListener(ChannelFutureListener.CLOSE);
        clientChannel.close();
        break;
      case PUBACK:
      case PUBREC:
      case PUBREL:
      case PUBCOMP:
      case PINGREQ:
        backendChannel.writeAndFlush(msg);
        break;
      default:
        LOG.warn("{}: closing session due to unexpected client packet type {}",
            identity.rawClientId(), type);
        closeBoth(clientChannel);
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
    boolean cleanSession = vh.isCleanSession();
    if (vh.isWillFlag()) {
      LOG.debug("{}: stripping client LWT (willFlag) on upstream broker CONNECT",
          parsedId.rawClientId());
    }

    this.clientMqtt31 = MqttVersion.MQTT_3_1.protocolLevel() == vh.version();
    this.state = SessionState.AUTHENTICATING;
    if (ctx.pipeline().get(PRE_AUTH_TIMEOUT_HANDLER) != null) {
      ctx.pipeline().remove(PRE_AUTH_TIMEOUT_HANDLER);
    }
    // Pause further socket reads until CONNACK; packets already in this read loop are buffered.
    ctx.channel().config().setAutoRead(false);
    authTimeoutFuture = ctx.channel().eventLoop().schedule(() -> {
      if (!closing && state == SessionState.AUTHENTICATING && ctx.channel().isActive()) {
        LOG.warn("{}: authentication/broker connect timed out after {}s",
            parsedId.rawClientId(), AUTH_CONNECT_TIMEOUT_SECONDS);
        rejectConnect(ctx, MqttConnectReturnCode.CONNECTION_REFUSED_SERVER_UNAVAILABLE);
      }
    }, AUTH_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS);

    try {
      authExecutor.execute(() -> runAuthentication(ctx, parsedId, jwtToken, cleanSession,
          keepAlive));
    } catch (RejectedExecutionException e) {
      LOG.error("{}: auth executor saturated; rejecting connection", parsedId.rawClientId());
      rejectConnect(ctx, MqttConnectReturnCode.CONNECTION_REFUSED_SERVER_UNAVAILABLE);
    }
  }

  private void runAuthentication(
      ChannelHandlerContext ctx,
      ClientIdentity parsedId,
      String jwtToken,
      boolean cleanSession,
      int keepAlive) {
    AuthResult result;
    AuthenticationException failure = null;
    try {
      result = authenticator.authenticate(jwtToken, parsedId);
    } catch (AuthenticationException e) {
      result = null;
      failure = e;
    } catch (RuntimeException e) {
      result = null;
      failure = new AuthenticationException("Unexpected auth error: " + e.getMessage(), e, true);
    }

    final AuthResult finalResult = result;
    final AuthenticationException finalFailure = failure;
    ctx.channel().eventLoop().execute(() -> {
      if (closing || !ctx.channel().isActive()) {
        clearPendingPreConnAck();
        return;
      }
      if (finalFailure != null) {
        MqttConnectReturnCode returnCode = finalFailure.isTransientError()
            ? MqttConnectReturnCode.CONNECTION_REFUSED_SERVER_UNAVAILABLE
            : MqttConnectReturnCode.CONNECTION_REFUSED_BAD_USER_NAME_OR_PASSWORD;
        LOG.warn("{}: authentication rejected: {} ({})",
            parsedId.rawClientId(), finalFailure.getMessage(), returnCode);
        rejectConnect(ctx, returnCode);
        return;
      }

      this.identity = parsedId;
      this.sessionAuthResult = finalResult;
      LOG.info("{}: JWT authentication succeeded (expiresAt={})",
          identity.rawClientId(), finalResult.expiresAt());

      if (keepAlive > 0) {
        int idleSeconds = Math.max(MIN_IDLE_TIMEOUT_SECONDS, (int) Math.ceil(keepAlive * 1.5));
        ctx.pipeline().addFirst("clientIdle", new IdleStateHandler(idleSeconds, 0, 0));
      }

      MqttConnectMessage upstreamConnect = buildUpstreamConnect(
          parsedId, finalResult.brokerPassword(), cleanSession, keepAlive);
      dialBackend(ctx, upstreamConnect);
    });
  }

  private void scheduleTokenExpiry(Channel clientChannel, AuthResult authResult) {
    Instant effectiveExpiry = authResult.expiresAt().plus(JwtAuthenticator.CLOCK_SKEW);
    long delayMillis = Math.max(0L, Duration.between(clock.instant(), effectiveExpiry).toMillis());
    expiryFuture = clientChannel.eventLoop().schedule(() -> {
      LOG.info("{}: JWT expired (exp={}, skew={}); closing session",
          identity.rawClientId(), authResult.expiresAt(), JwtAuthenticator.CLOCK_SKEW);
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
            SslContext backendSslContext = backendSslContextSupplier.get();
            if (backendSslContext != null) {
              ch.pipeline().addLast(
                  "backendTls",
                  backendSslContext.newHandler(
                      ch.alloc(), config.brokerHost(), config.brokerPort()));
            }
            ch.pipeline().addLast(
                "backendDecoder",
                new MqttDecoder(MAX_MQTT_PACKET_BYTES));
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
          if (closing || !clientChannel.isActive()) {
            clearPendingPreConnAck();
            backendChannel.close();
            return;
          }
          backendChannel.writeAndFlush(upstreamConnect);
        });
  }

  private void handleClientPublish(Channel clientChannel, MqttPublishMessage pub) {
    String clientTopic = pub.variableHeader().topicName();
    Optional<String> brokerTopic = rewriteAuthorizedClientTopic(clientTopic, "publish");
    if (brokerTopic.isEmpty()) {
      closeBoth(clientChannel);
      return;
    }

    MqttPublishMessage rewritten = new MqttPublishMessage(
        pub.fixedHeader(),
        new MqttPublishVariableHeader(brokerTopic.get(), pub.variableHeader().packetId()),
        pub.payload().retainedDuplicate());
    backendChannel.writeAndFlush(rewritten);
  }

  private void handleClientSubscribe(Channel clientChannel, MqttSubscribeMessage sub) {
    List<MqttTopicSubscription> rewrittenSubs = new ArrayList<>(
        sub.payload().topicSubscriptions().size());
    for (MqttTopicSubscription topicSub : sub.payload().topicSubscriptions()) {
      Optional<String> brokerFilter =
          rewriteAuthorizedClientTopic(topicSub.topicName(), "subscribe");
      if (brokerFilter.isEmpty()) {
        closeBoth(clientChannel);
        return;
      }
      rewrittenSubs.add(new MqttTopicSubscription(brokerFilter.get(), topicSub.qualityOfService()));
    }
    MqttSubscribeMessage rewritten = new MqttSubscribeMessage(
        sub.fixedHeader(),
        sub.variableHeader(),
        new MqttSubscribePayload(rewrittenSubs));
    backendChannel.writeAndFlush(rewritten);
  }

  private void handleClientUnsubscribe(Channel clientChannel, MqttUnsubscribeMessage unsub) {
    List<String> rewrittenTopics = new ArrayList<>(unsub.payload().topics().size());
    for (String topic : unsub.payload().topics()) {
      Optional<String> brokerTopic = rewriteAuthorizedClientTopic(topic, "unsubscribe");
      if (brokerTopic.isEmpty()) {
        closeBoth(clientChannel);
        return;
      }
      rewrittenTopics.add(brokerTopic.get());
    }
    MqttUnsubscribeMessage rewritten = new MqttUnsubscribeMessage(
        unsub.fixedHeader(),
        unsub.variableHeader(),
        new MqttUnsubscribePayload(rewrittenTopics));
    backendChannel.writeAndFlush(rewritten);
  }

  private Optional<String> rewriteAuthorizedClientTopic(String clientTopic, String operation) {
    Optional<String> targetDevice = TopicRewriter.extractClientTopicDeviceId(clientTopic);
    Optional<String> brokerTopic =
        TopicRewriter.rewriteClientToBroker(clientTopic, identity.registryId());
    if (targetDevice.isEmpty() || brokerTopic.isEmpty()) {
      LOG.warn("{}: closing session due to disallowed {} topic '{}'",
          identity.rawClientId(), operation, clientTopic);
      return Optional.empty();
    }
    if (!sessionAuthResult.gateway() && !identity.deviceId().equals(targetDevice.get())) {
      LOG.warn("{}: closing session due to cross-device {} to '{}' by non-gateway device",
          identity.rawClientId(), operation, clientTopic);
      return Optional.empty();
    }
    return brokerTopic;
  }

  private static MqttConnectMessage buildUpstreamConnect(
      ClientIdentity id, String brokerPassword, boolean cleanSession, int keepAliveSeconds) {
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
        cleanSession,
        keepAliveSeconds);
    MqttConnectPayload payload = new MqttConnectPayload(
        modernId, null, null, modernId, brokerPassword.getBytes(StandardCharsets.UTF_8));
    return new MqttConnectMessage(fixedHeader, variableHeader, payload);
  }

  private static boolean isSupportedMqttVersion(String protocolName, int protocolLevel) {
    return (MqttVersion.MQTT_3_1_1.protocolName().equals(protocolName)
        && protocolLevel == MqttVersion.MQTT_3_1_1.protocolLevel())
        || (MqttVersion.MQTT_3_1.protocolName().equals(protocolName)
        && protocolLevel == MqttVersion.MQTT_3_1.protocolLevel());
  }

  private void rejectConnect(ChannelHandlerContext ctx, MqttConnectReturnCode code) {
    closing = true;
    cancelExpiry();
    clearPendingPreConnAck();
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
    closing = true;
    cancelExpiry();
    clearPendingPreConnAck();
    closeOnFlush(backendChannel);
  }

  @Override
  public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
    String label = identity != null
        ? identity.rawClientId() : String.valueOf(ctx.channel().remoteAddress());
    if (state == SessionState.AWAITING_CONNECT && isClosedChannel(cause)) {
      LOG.debug("{}: closed before CONNECT: {}", label, cause.getMessage());
    } else {
      LOG.warn("{}: frontend error: {}", label, cause.getMessage());
    }
    closeBoth(ctx.channel());
  }

  private static boolean isClosedChannel(Throwable cause) {
    for (Throwable t = cause; t != null; t = t.getCause()) {
      if (t instanceof ClosedChannelException) {
        return true;
      }
    }
    return false;
  }

  private void closeBoth(Channel clientChannel) {
    closing = true;
    cancelExpiry();
    clearPendingPreConnAck();
    closeOnFlush(backendChannel);
    closeOnFlush(clientChannel);
  }

  private void drainPendingPreConnAck(Channel clientChannel) {
    while (!pendingPreConnAck.isEmpty()) {
      MqttMessage queued = pendingPreConnAck.pollFirst();
      try {
        if (closing || !clientChannel.isActive()
            || backendChannel == null || !backendChannel.isActive()) {
          continue;
        }
        dispatchActivePacket(clientChannel, queued);
      } finally {
        ReferenceCountUtil.release(queued);
      }
    }
  }

  private void clearPendingPreConnAck() {
    while (!pendingPreConnAck.isEmpty()) {
      ReferenceCountUtil.release(pendingPreConnAck.pollFirst());
    }
  }

  private void cancelExpiry() {
    if (authTimeoutFuture != null) {
      authTimeoutFuture.cancel(false);
      authTimeoutFuture = null;
    }
    if (expiryFuture != null) {
      expiryFuture.cancel(false);
      expiryFuture = null;
    }
  }

  private void cancelAuthTimeout() {
    if (authTimeoutFuture != null) {
      authTimeoutFuture.cancel(false);
      authTimeoutFuture = null;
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
      if (state != SessionState.ACTIVE) {
        if (type != MqttMessageType.CONNACK) {
          LOG.warn("{}: closing session due to unexpected broker packet type {} before CONNACK",
              identity.rawClientId(), type);
          closeBoth(clientChannel);
          return;
        }
        cancelAuthTimeout();
        MqttConnAckMessage connAck = (MqttConnAckMessage) msg;
        MqttConnectReturnCode returnCode = connAck.variableHeader().connectReturnCode();
        if (returnCode == MqttConnectReturnCode.CONNECTION_ACCEPTED) {
          state = SessionState.ACTIVE;
          MqttConnAckMessage outboundConnAck =
              clientMqtt31 && connAck.variableHeader().isSessionPresent()
                  ? new MqttConnAckMessage(
                      connAck.fixedHeader(),
                      new MqttConnAckVariableHeader(returnCode, false))
                  : connAck;
          clientChannel.writeAndFlush(outboundConnAck);
          drainPendingPreConnAck(clientChannel);
          if (!closing && clientChannel.isActive()) {
            if (clientChannel.pipeline().get(FRONTEND_DECODER_HANDLER) != null) {
              clientChannel.pipeline().replace(
                  FRONTEND_DECODER_HANDLER,
                  FRONTEND_DECODER_HANDLER,
                  new MqttDecoder(MAX_MQTT_PACKET_BYTES, TopicRewriter.MAX_CLIENT_ID_LENGTH));
            }
            clientChannel.config().setAutoRead(true);
            scheduleTokenExpiry(clientChannel, sessionAuthResult);
          }
        } else {
          LOG.warn("{}: upstream broker rejected CONNECT with {}",
              identity.rawClientId(), returnCode);
          closing = true;
          clearPendingPreConnAck();
          clientChannel.writeAndFlush(connAck).addListener(ChannelFutureListener.CLOSE);
          ctx.close();
        }
        return;
      }

      switch (type) {
        case PUBLISH:
          MqttPublishMessage pub = (MqttPublishMessage) msg;
          String brokerTopic = pub.variableHeader().topicName();
          Optional<String> clientTopic =
              TopicRewriter.rewriteBrokerToClient(brokerTopic, identity.registryId());
          if (clientTopic.isEmpty()) {
            LOG.warn("{}: dropping unexpected downstream broker topic '{}'",
                identity.rawClientId(), brokerTopic);
            return;
          }
          MqttPublishMessage rewritten = new MqttPublishMessage(
              pub.fixedHeader(),
              new MqttPublishVariableHeader(clientTopic.get(), pub.variableHeader().packetId()),
              pub.payload().retainedDuplicate());
          clientChannel.writeAndFlush(rewritten);
          return;
        case PUBACK:
        case PUBREC:
        case PUBREL:
        case PUBCOMP:
        case SUBACK:
        case UNSUBACK:
        case PINGRESP:
          clientChannel.writeAndFlush(msg);
          return;
        default:
          LOG.warn("{}: closing session due to unexpected broker packet type {}",
              identity.rawClientId(), type);
          closeBoth(clientChannel);
          return;
      }
    }

    @Override
    public void channelWritabilityChanged(ChannelHandlerContext ctx) {
      if (!closing && state == SessionState.ACTIVE && clientChannel.isActive()) {
        clientChannel.config().setAutoRead(ctx.channel().isWritable());
      }
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) {
      closing = true;
      cancelExpiry();
      clearPendingPreConnAck();
      closeOnFlush(clientChannel);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
      LOG.warn("{}: backend error: {}", identity.rawClientId(), cause.getMessage());
      closeBoth(clientChannel);
    }
  }
}
