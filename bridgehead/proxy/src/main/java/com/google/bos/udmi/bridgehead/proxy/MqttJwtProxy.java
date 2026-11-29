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

import com.google.bos.udmi.bridgehead.proxy.SiteModelKeyLoader.KeyLoadException;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.mqtt.MqttDecoder;
import io.netty.handler.codec.mqtt.MqttEncoder;
import io.netty.handler.ssl.ClientAuth;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.timeout.ReadTimeoutHandler;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Lightweight Netty MQTT 1-way TLS + RS256/ES256 JWT ingress proxy for UDMI Bridgehead.
 *
 * <p>Authenticates device JWTs directly against public keys/certificates in the mounted UDMI site
 * model and proxies rewritten MQTT traffic over mTLS to Bridgehead's internal Mosquitto listener.
 */
public final class MqttJwtProxy implements AutoCloseable {

  private static final int PRE_AUTH_CONNECT_TIMEOUT_SECONDS = 10;
  private static final long POLL_INTERVAL_MS = 500L;
  private static final String[] TLS_PROTOCOLS = {"TLSv1.2", "TLSv1.3"};
  private static final Logger LOG = LoggerFactory.getLogger(MqttJwtProxy.class);

  private final ProxyConfig config;
  private final JwtAuthenticator authenticator;
  private final Clock clock;

  private EventLoopGroup bossGroup;
  private EventLoopGroup workerGroup;
  private Channel serverChannel;

  /**
   * Creates a proxy instance using the system UTC clock and site model key loader.
   */
  public MqttJwtProxy(ProxyConfig config) {
    this(config, new JwtAuthenticator(new SiteModelKeyLoader(config.siteModelPath())),
        Clock.systemUTC());
  }

  /**
   * Creates a proxy instance with injectable authenticator and clock (for testing).
   */
  public MqttJwtProxy(ProxyConfig config, JwtAuthenticator authenticator, Clock clock) {
    this.config = config;
    this.authenticator = authenticator;
    this.clock = clock;
  }

  /**
   * Waits for required Mosquitto readiness/certificate files, initializes TLS contexts, and binds
   * the proxy listener.
   *
   * @return the bound socket address
   */
  public InetSocketAddress start() throws InterruptedException, KeyLoadException, SSLException {
    waitForPrerequisites();

    SslContext serverSslContext = buildServerSslContext();
    SslContext backendSslContext = config.brokerTls() ? buildBackendSslContext() : null;

    bossGroup = new NioEventLoopGroup(1);
    workerGroup = new NioEventLoopGroup();

    try {
      ServerBootstrap bootstrap = new ServerBootstrap()
          .group(bossGroup, workerGroup)
          .channel(NioServerSocketChannel.class)
          .childOption(ChannelOption.TCP_NODELAY, true)
          .childOption(ChannelOption.SO_KEEPALIVE, true)
          .childHandler(new ChannelInitializer<SocketChannel>() {
            @Override
            protected void initChannel(SocketChannel ch) {
              ch.pipeline().addLast("frontendTls", serverSslContext.newHandler(ch.alloc()));
              ch.pipeline().addLast(
                  MqttProxySessionHandler.PRE_AUTH_TIMEOUT_HANDLER,
                  new ReadTimeoutHandler(PRE_AUTH_CONNECT_TIMEOUT_SECONDS));
              ch.pipeline().addLast(
                  "frontendDecoder",
                  new MqttDecoder(
                      MqttProxySessionHandler.MAX_MQTT_PACKET_BYTES,
                      TopicRewriter.MAX_CLIENT_ID_LENGTH));
              ch.pipeline().addLast("frontendEncoder", MqttEncoder.INSTANCE);
              ch.pipeline().addLast(
                  "sessionHandler",
                  new MqttProxySessionHandler(config, authenticator, backendSslContext, clock));
            }
          });

      serverChannel = bootstrap.bind(config.listenHost(), config.tlsPort()).sync().channel();
      InetSocketAddress boundAddress = (InetSocketAddress) serverChannel.localAddress();
      LOG.info("Bridgehead MQTT JWT proxy listening on {}:{} (TLS 1-way) -> {}:{} (mTLS={})",
          boundAddress.getHostString(), boundAddress.getPort(),
          config.brokerHost(), config.brokerPort(), config.brokerTls());
      return boundAddress;
    } catch (Exception e) {
      close();
      throw e;
    }
  }

  /**
   * Blocks until the bound server channel closes.
   */
  public void awaitClose() throws InterruptedException {
    if (serverChannel != null) {
      serverChannel.closeFuture().sync();
    }
  }

  @Override
  public void close() {
    if (serverChannel != null) {
      serverChannel.close().syncUninterruptibly();
      serverChannel = null;
    }
    if (bossGroup != null) {
      bossGroup.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
      bossGroup = null;
    }
    if (workerGroup != null) {
      workerGroup.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
      workerGroup = null;
    }
  }

  private void waitForPrerequisites() throws InterruptedException {
    List<Path> requiredFiles = new ArrayList<>();
    if (config.readyFilePath() != null) {
      requiredFiles.add(config.readyFilePath());
    }
    requiredFiles.add(config.tlsCertPath());
    requiredFiles.add(config.tlsKeyPath());
    if (config.brokerTls()) {
      requiredFiles.add(config.brokerCaPath());
      requiredFiles.add(config.brokerCertPath());
      requiredFiles.add(config.brokerKeyPath());
    }

    Instant deadline = Instant.now().plus(Duration.ofSeconds(config.startupWaitSeconds()));
    while (true) {
      List<Path> missing = requiredFiles.stream()
          .filter(path -> !Files.isRegularFile(path))
          .toList();
      if (missing.isEmpty()) {
        return;
      }
      if (!Instant.now().isBefore(deadline)) {
        throw new IllegalStateException(
            "Timed out after " + config.startupWaitSeconds()
                + "s waiting for required prerequisite files: " + missing);
      }
      LOG.info("Waiting for prerequisite files: {}", missing);
      Thread.sleep(POLL_INTERVAL_MS);
    }
  }

  private SslContext buildServerSslContext() throws KeyLoadException, SSLException {
    X509Certificate serverCert = SiteModelKeyLoader.loadCertificate(config.tlsCertPath());
    PrivateKey serverKey = SiteModelKeyLoader.loadPrivateKey(config.tlsKeyPath());
    return SslContextBuilder.forServer(serverKey, serverCert)
        .protocols(TLS_PROTOCOLS)
        .clientAuth(ClientAuth.NONE)
        .build();
  }

  private SslContext buildBackendSslContext() throws KeyLoadException, SSLException {
    X509Certificate caCert = SiteModelKeyLoader.loadCertificate(config.brokerCaPath());
    X509Certificate clientCert = SiteModelKeyLoader.loadCertificate(config.brokerCertPath());
    PrivateKey clientKey = SiteModelKeyLoader.loadPrivateKey(config.brokerKeyPath());
    return SslContextBuilder.forClient()
        .protocols(TLS_PROTOCOLS)
        .trustManager(caCert)
        .keyManager(clientKey, clientCert)
        .build();
  }

  /**
   * CLI entrypoint for the Bridgehead MQTT JWT proxy container.
   */
  public static void main(String[] args) {
    ProxyConfig config;
    try {
      config = ProxyConfig.fromArgs(args);
    } catch (IllegalArgumentException e) {
      System.err.println("error: " + e.getMessage());
      System.exit(1);
      return;
    }

    MqttJwtProxy proxy = new MqttJwtProxy(config);
    Runtime.getRuntime().addShutdownHook(new Thread(() -> {
      LOG.info("Shutdown signal received; stopping Bridgehead MQTT JWT proxy");
      proxy.close();
    }, "proxy-shutdown"));

    try {
      proxy.start();
      proxy.awaitClose();
    } catch (Exception e) {
      LOG.error("Bridgehead MQTT JWT proxy failed: {}", e.getMessage(), e);
      proxy.close();
      System.exit(1);
    }
  }
}
