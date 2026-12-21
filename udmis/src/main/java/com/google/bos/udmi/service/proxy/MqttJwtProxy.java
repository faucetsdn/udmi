package com.google.bos.udmi.service.proxy;

import com.google.udmi.util.CertManager;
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
import java.io.FileNotFoundException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.PrivateKey;
import java.security.cert.CertificateParsingException;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.SSLException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Lightweight Netty MQTT 1-way TLS + RS256/ES256 JWT ingress proxy co-located in UDMIS.
 *
 * <p>Authenticates device JWTs against {@code etcd} ({@code ZanzaraIotAccessProvider} schema) on
 * a bounded executor off Netty's I/O event loop and proxies fail-closed rewritten MQTT traffic
 * upstream to Mosquitto's {@code dynsec}-enforced listener.
 */
public final class MqttJwtProxy implements AutoCloseable {

  private static final int PRE_AUTH_CONNECT_TIMEOUT_SECONDS = 10;
  private static final int AUTH_QUEUE_CAPACITY = 256;
  private static final long POLL_INTERVAL_MS = 500L;
  private static final int MAX_INITIAL_TLS_LOAD_ATTEMPTS = 5;
  private static final Duration CERT_EXPIRY_WARN_WINDOW = Duration.ofDays(14);
  private static final Duration CERT_EXPIRY_WARN_INTERVAL = Duration.ofHours(24);
  private static final int SAN_DNS_NAME = 2;
  private static final int SAN_IP_ADDRESS = 7;
  private static final long DEFAULT_TLS_RELOAD_INTERVAL_MS = 2_000L;
  private static final String[] TLS_PROTOCOLS = {"TLSv1.2", "TLSv1.3"};
  private static final Logger LOG = LoggerFactory.getLogger(MqttJwtProxy.class);

  private final ProxyConfig config;
  private final Clock clock;
  private final JwtAuthenticator injectedAuthenticator;
  private final long tlsReloadIntervalMs;

  private DeviceAuthProvider managedAuthProvider;
  private JwtAuthenticator authenticator;
  private ExecutorService authExecutor;
  private ScheduledExecutorService tlsReloadExecutor;
  private volatile SslContext serverSslContext;
  private volatile SslContext backendSslContext;
  private volatile byte[] lastFrontendTlsFingerprint;
  private volatile byte[] lastFailedFrontendFingerprint;
  private volatile Instant serverLeafNotAfter;
  private volatile Instant lastExpiryWarnAt;
  private volatile byte[] lastBackendTlsFingerprint;
  private volatile byte[] lastFailedBackendFingerprint;
  private EventLoopGroup bossGroup;
  private EventLoopGroup workerGroup;
  private Channel serverChannel;

  /**
   * Creates a proxy instance backed by {@code etcd} and the system UTC clock.
   */
  public MqttJwtProxy(ProxyConfig config) {
    this(config, null, Clock.systemUTC(), DEFAULT_TLS_RELOAD_INTERVAL_MS);
  }

  /**
   * Creates a proxy instance with an injectable authenticator and clock (for testing).
   */
  public MqttJwtProxy(ProxyConfig config, JwtAuthenticator authenticator, Clock clock) {
    this(config, authenticator, clock, DEFAULT_TLS_RELOAD_INTERVAL_MS);
  }

  MqttJwtProxy(
      ProxyConfig config,
      JwtAuthenticator authenticator,
      Clock clock,
      long tlsReloadIntervalMs) {
    this.config = config;
    this.injectedAuthenticator = authenticator;
    this.clock = clock;
    this.tlsReloadIntervalMs = tlsReloadIntervalMs;
  }

  /**
   * Waits for required readiness/certificate files and {@code etcd} connectivity, initializes TLS
   * contexts, and binds the proxy listener.
   *
   * @return the bound socket address
   */
  public InetSocketAddress start() throws InterruptedException, SSLException {
    Instant deadline = Instant.now().plus(Duration.ofSeconds(config.startupWaitSeconds()));
    waitForPrerequisites(deadline);

    try {
      if (injectedAuthenticator != null) {
        authenticator = injectedAuthenticator;
      } else {
        managedAuthProvider = connectEtcdWithRetry(deadline);
        authenticator = new JwtAuthenticator(
            managedAuthProvider, config.projectId(), config.cloudRegion(), clock);
      }

      TlsSnapshot<ServerTlsBundle> initialFrontend = loadConsistentTlsSnapshot(
          this::computeFrontendTlsFingerprintChecked,
          this::buildServerTlsBundle,
          MAX_INITIAL_TLS_LOAD_ATTEMPTS,
          POLL_INTERVAL_MS);
      this.serverSslContext = initialFrontend.value().sslContext();
      this.serverLeafNotAfter = initialFrontend.value().leafNotAfter();
      this.lastFrontendTlsFingerprint = initialFrontend.fingerprint();
      this.lastFailedFrontendFingerprint = null;
      this.lastExpiryWarnAt = null;
      warnIfServerCertExpiringSoon();

      if (config.brokerTls()) {
        TlsSnapshot<SslContext> initialBackend = loadConsistentTlsSnapshot(
            this::computeBackendTlsFingerprintChecked,
            this::buildBackendSslContext,
            MAX_INITIAL_TLS_LOAD_ATTEMPTS,
            POLL_INTERVAL_MS);
        this.backendSslContext = initialBackend.value();
        this.lastBackendTlsFingerprint = initialBackend.fingerprint();
        this.lastFailedBackendFingerprint = null;
      } else {
        this.backendSslContext = null;
        this.lastBackendTlsFingerprint = null;
        this.lastFailedBackendFingerprint = null;
      }

      if (tlsReloadIntervalMs > 0) {
        tlsReloadExecutor = Executors.newSingleThreadScheduledExecutor(runnable -> {
          Thread thread = new Thread(runnable, "proxy-tls-reload");
          thread.setDaemon(true);
          return thread;
        });
        tlsReloadExecutor.scheduleWithFixedDelay(
            this::reloadSslContextsIfChanged,
            tlsReloadIntervalMs,
            tlsReloadIntervalMs,
            TimeUnit.MILLISECONDS);
      }

      AtomicInteger authThreadCounter = new AtomicInteger(1);
      authExecutor = new ThreadPoolExecutor(
          config.authThreads(),
          config.authThreads(),
          0L,
          TimeUnit.MILLISECONDS,
          new ArrayBlockingQueue<>(AUTH_QUEUE_CAPACITY),
          runnable -> {
            Thread thread = new Thread(
                runnable, "proxy-auth-" + authThreadCounter.getAndIncrement());
            thread.setDaemon(true);
            return thread;
          },
          new ThreadPoolExecutor.AbortPolicy());

      bossGroup = new NioEventLoopGroup(1);
      workerGroup = new NioEventLoopGroup();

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
                  MqttProxySessionHandler.FRONTEND_DECODER_HANDLER,
                  new MqttDecoder(
                      MqttProxySessionHandler.PRE_AUTH_MAX_MQTT_PACKET_BYTES,
                      TopicRewriter.MAX_CLIENT_ID_LENGTH));
              ch.pipeline().addLast("frontendEncoder", MqttEncoder.INSTANCE);
              ch.pipeline().addLast(
                  "sessionHandler",
                  new MqttProxySessionHandler(
                      config, authenticator, () -> backendSslContext, authExecutor, clock));
            }
          });

      serverChannel = bootstrap.bind(config.listenHost(), config.tlsPort()).sync().channel();
      InetSocketAddress boundAddress = (InetSocketAddress) serverChannel.localAddress();
      LOG.info("UDMI MQTT JWT proxy listening on {}:{} (TLS 1-way, project={}, region={}) "
              + "-> {}:{} (mTLS={}, etcd={})",
          boundAddress.getHostString(), boundAddress.getPort(),
          config.projectId(), config.cloudRegion(),
          config.brokerHost(), config.brokerPort(), config.brokerTls(), config.etcdTarget());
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
    if (tlsReloadExecutor != null) {
      tlsReloadExecutor.shutdownNow();
      tlsReloadExecutor = null;
    }
    if (authExecutor != null) {
      authExecutor.shutdownNow();
      authExecutor = null;
    }
    if (managedAuthProvider != null) {
      try {
        managedAuthProvider.close();
      } catch (Exception e) {
        LOG.warn("Error closing etcd auth provider: {}", e.getMessage());
      }
      managedAuthProvider = null;
    }
  }

  private void waitForPrerequisites(Instant deadline) throws InterruptedException {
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

  private EtcdDeviceAuthProvider connectEtcdWithRetry(Instant deadline)
      throws InterruptedException {
    while (true) {
      try {
        return EtcdDeviceAuthProvider.connect(config.etcdTarget(), config.etcdOptions());
      } catch (IllegalArgumentException e) {
        throw e;
      } catch (RuntimeException e) {
        if (!Instant.now().isBefore(deadline)) {
          throw new IllegalStateException(
              "Timed out after " + config.startupWaitSeconds()
                  + "s connecting to etcd at " + config.etcdTarget() + ": " + e.getMessage(), e);
        }
        LOG.info("Waiting for etcd at {}: {}", config.etcdTarget(), e.getMessage());
        Thread.sleep(POLL_INTERVAL_MS);
      }
    }
  }

  @FunctionalInterface
  interface TlsSupplier<T> {
    T get() throws SSLException;
  }

  record ServerTlsBundle(SslContext sslContext, Instant leafNotAfter) {}

  record TlsSnapshot<T>(T value, byte[] fingerprint) {}

  static <T> TlsSnapshot<T> loadConsistentTlsSnapshot(
      TlsSupplier<byte[]> fingerprinter,
      TlsSupplier<T> loader,
      int maxAttempts,
      long retryDelayMs)
      throws SSLException, InterruptedException {
    for (int attempt = 1; attempt <= maxAttempts; attempt++) {
      byte[] beforeFingerprint;
      try {
        beforeFingerprint = fingerprinter.get();
      } catch (SSLException e) {
        if (isTransientMissingFile(e) && attempt < maxAttempts) {
          LOG.warn(
              "TLS credential file transiently missing before load (attempt {}/{}): {}; retrying",
              attempt, maxAttempts, e.getMessage());
          sleepIfPositive(retryDelayMs);
          continue;
        }
        throw e;
      }

      T loaded;
      try {
        loaded = loader.get();
      } catch (SSLException e) {
        byte[] afterFailureFingerprint;
        try {
          afterFailureFingerprint = fingerprinter.get();
        } catch (SSLException fpErr) {
          if (isTransientMissingFile(fpErr) && attempt < maxAttempts) {
            LOG.warn(
                "TLS credential file transiently missing during load (attempt {}/{}): {}; retrying",
                attempt, maxAttempts, fpErr.getMessage());
            sleepIfPositive(retryDelayMs);
            continue;
          }
          e.addSuppressed(fpErr);
          throw e;
        }
        if ((!Arrays.equals(beforeFingerprint, afterFailureFingerprint)
            || isTransientMissingFile(e)) && attempt < maxAttempts) {
          LOG.warn(
              "TLS credentials changed while loading (attempt {}/{}): {}; retrying",
              attempt, maxAttempts, e.getMessage());
          sleepIfPositive(retryDelayMs);
          continue;
        }
        throw e;
      }

      byte[] afterFingerprint;
      try {
        afterFingerprint = fingerprinter.get();
      } catch (SSLException e) {
        if (isTransientMissingFile(e) && attempt < maxAttempts) {
          LOG.warn(
              "TLS credential file transiently missing after load (attempt {}/{}): {}; retrying",
              attempt, maxAttempts, e.getMessage());
          sleepIfPositive(retryDelayMs);
          continue;
        }
        throw e;
      }
      if (Arrays.equals(beforeFingerprint, afterFingerprint)) {
        return new TlsSnapshot<>(loaded, afterFingerprint);
      }
      LOG.warn(
          "TLS credentials changed during startup load (attempt {}/{}); retrying",
          attempt, maxAttempts);
      if (attempt < maxAttempts) {
        sleepIfPositive(retryDelayMs);
      }
    }
    throw new SSLException(
        "TLS credentials changed across " + maxAttempts + " consecutive load attempts");
  }

  private static boolean isTransientMissingFile(Throwable error) {
    for (Throwable t = error; t != null; t = t.getCause()) {
      if (t instanceof NoSuchFileException || t instanceof FileNotFoundException) {
        return true;
      }
    }
    return false;
  }

  private static void sleepIfPositive(long delayMs) throws InterruptedException {
    if (delayMs > 0) {
      Thread.sleep(delayMs);
    }
  }

  private byte[] computeFrontendTlsFingerprintChecked() throws SSLException {
    try {
      return computeTlsFingerprint(frontendTlsFiles());
    } catch (IOException e) {
      throw new SSLException(
          "Failed to fingerprint frontend TLS credentials: " + e.getMessage(), e);
    }
  }

  private byte[] computeBackendTlsFingerprintChecked() throws SSLException {
    try {
      return computeTlsFingerprint(backendTlsFiles());
    } catch (IOException e) {
      throw new SSLException(
          "Failed to fingerprint backend TLS credentials: " + e.getMessage(), e);
    }
  }

  private List<Path> frontendTlsFiles() {
    return List.of(config.tlsCertPath(), config.tlsKeyPath());
  }

  private List<Path> backendTlsFiles() {
    return List.of(config.brokerCaPath(), config.brokerCertPath(), config.brokerKeyPath());
  }

  private void reloadSslContextsIfChanged() {
    reloadFrontendSslContextIfChanged();
    if (config.brokerTls()) {
      reloadBackendSslContextIfChanged();
    }
    warnIfServerCertExpiringSoon();
  }

  private void reloadFrontendSslContextIfChanged() {
    byte[] beforeFingerprint = null;
    try {
      beforeFingerprint = computeTlsFingerprint(frontendTlsFiles());
      if (Arrays.equals(beforeFingerprint, lastFrontendTlsFingerprint)) {
        this.lastFailedFrontendFingerprint = null;
        return;
      }
      ServerTlsBundle nextBundle = buildServerTlsBundle();
      byte[] afterFingerprint = computeTlsFingerprint(frontendTlsFiles());
      if (!Arrays.equals(beforeFingerprint, afterFingerprint)) {
        LOG.debug("Frontend TLS files changed while reloading; deferring reload to next poll");
        return;
      }
      this.serverSslContext = nextBundle.sslContext();
      this.serverLeafNotAfter = nextBundle.leafNotAfter();
      this.lastFrontendTlsFingerprint = afterFingerprint;
      this.lastFailedFrontendFingerprint = null;
      this.lastExpiryWarnAt = null;
      LOG.info("Reloaded frontend TLS credentials from disk");
    } catch (Exception e) {
      if (beforeFingerprint == null
          || !Arrays.equals(beforeFingerprint, lastFailedFrontendFingerprint)) {
        LOG.warn("Failed to reload frontend TLS credentials (retaining previous SSL context): {}",
            e.getMessage());
        this.lastFailedFrontendFingerprint = beforeFingerprint;
      }
    }
  }

  private void reloadBackendSslContextIfChanged() {
    byte[] beforeFingerprint = null;
    try {
      beforeFingerprint = computeTlsFingerprint(backendTlsFiles());
      if (Arrays.equals(beforeFingerprint, lastBackendTlsFingerprint)) {
        this.lastFailedBackendFingerprint = null;
        return;
      }
      SslContext nextBackendSsl = buildBackendSslContext();
      byte[] afterFingerprint = computeTlsFingerprint(backendTlsFiles());
      if (!Arrays.equals(beforeFingerprint, afterFingerprint)) {
        LOG.debug("Backend TLS files changed while reloading; deferring reload to next poll");
        return;
      }
      this.backendSslContext = nextBackendSsl;
      this.lastBackendTlsFingerprint = afterFingerprint;
      this.lastFailedBackendFingerprint = null;
      LOG.info("Reloaded backend mTLS credentials from disk");
    } catch (Exception e) {
      if (beforeFingerprint == null
          || !Arrays.equals(beforeFingerprint, lastFailedBackendFingerprint)) {
        LOG.warn("Failed to reload backend mTLS credentials (retaining previous SSL context): {}",
            e.getMessage());
        this.lastFailedBackendFingerprint = beforeFingerprint;
      }
    }
  }

  private void warnIfServerCertExpiringSoon() {
    Instant notAfter = this.serverLeafNotAfter;
    if (notAfter == null) {
      return;
    }
    Instant now = clock.instant();
    Duration remaining = Duration.between(now, notAfter);
    if (remaining.compareTo(CERT_EXPIRY_WARN_WINDOW) >= 0) {
      return;
    }
    Instant lastWarn = this.lastExpiryWarnAt;
    if (lastWarn != null
        && Duration.between(lastWarn, now).compareTo(CERT_EXPIRY_WARN_INTERVAL) < 0) {
      return;
    }
    if (!notAfter.isAfter(now)) {
      LOG.warn("Active frontend TLS leaf certificate {} expired at {}",
          config.tlsCertPath(), notAfter);
    } else {
      LOG.warn("TLS leaf certificate {} expires soon (in {}d, notAfter={})",
          config.tlsCertPath(), remaining.toDays(), notAfter);
    }
    this.lastExpiryWarnAt = now;
  }

  private static byte[] computeTlsFingerprint(List<Path> tlsFiles) throws IOException {
    MessageDigest digest;
    try {
      digest = MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
    for (Path path : tlsFiles) {
      digest.update(Files.readAllBytes(path));
      digest.update((byte) 0);
    }
    return digest.digest();
  }

  private ServerTlsBundle buildServerTlsBundle() throws SSLException {
    try {
      X509Certificate[] certChain = CertManager.loadCertificateChain(config.tlsCertPath().toFile());
      PrivateKey serverKey = CertManager.loadPrivateKey(config.tlsKeyPath().toFile());
      X509Certificate leaf = certChain[0];
      CertManager.validateLeafMatchesPrivateKey(
          leaf, serverKey, config.tlsCertPath().toString(), config.tlsKeyPath().toString());

      Instant now = clock.instant();
      Instant notBefore = leaf.getNotBefore().toInstant();
      Instant notAfter = leaf.getNotAfter().toInstant();
      if (now.isBefore(notBefore)) {
        throw new SSLException(
            "TLS leaf certificate " + config.tlsCertPath() + " is not valid until " + notBefore);
      }
      if (!notAfter.isAfter(now)) {
        throw new SSLException(
            "TLS leaf certificate " + config.tlsCertPath() + " expired at " + notAfter);
      }
      LOG.info(
          "Loaded frontend TLS certificate chain ({} cert(s), subject={}, notAfter={}, SANs={})",
          certChain.length, leaf.getSubjectX500Principal().getName(), notAfter, formatSans(leaf));

      SslContext sslContext = SslContextBuilder.forServer(serverKey, certChain)
          .protocols(TLS_PROTOCOLS)
          .clientAuth(ClientAuth.NONE)
          .build();
      return new ServerTlsBundle(sslContext, notAfter);
    } catch (SSLException e) {
      throw e;
    } catch (Exception e) {
      throw new SSLException("Failed to load server TLS credentials: " + e.getMessage(), e);
    }
  }

  private static List<String> formatSans(X509Certificate cert) {
    List<String> sans = new ArrayList<>();
    try {
      Collection<List<?>> altNames = cert.getSubjectAlternativeNames();
      if (altNames == null) {
        return sans;
      }
      for (List<?> entry : altNames) {
        if (entry.size() < 2 || !(entry.get(0) instanceof Integer type)) {
          continue;
        }
        if (type == SAN_DNS_NAME) {
          sans.add("DNS:" + entry.get(1));
        } else if (type == SAN_IP_ADDRESS) {
          sans.add("IP:" + entry.get(1));
        }
      }
    } catch (CertificateParsingException e) {
      LOG.debug("Unable to parse SANs from leaf certificate: {}", e.getMessage());
    }
    return sans;
  }

  private SslContext buildBackendSslContext() throws SSLException {
    try {
      X509Certificate caCert = CertManager.loadCertificate(config.brokerCaPath().toFile());
      X509Certificate clientCert = CertManager.loadCertificate(config.brokerCertPath().toFile());
      PrivateKey clientKey = CertManager.loadPrivateKey(config.brokerKeyPath().toFile());
      return SslContextBuilder.forClient()
          .protocols(TLS_PROTOCOLS)
          .endpointIdentificationAlgorithm("HTTPS")
          .trustManager(caCert)
          .keyManager(clientKey, clientCert)
          .build();
    } catch (SSLException e) {
      throw e;
    } catch (Exception e) {
      throw new SSLException("Failed to load backend mTLS credentials: " + e.getMessage(), e);
    }
  }

  /**
   * CLI entrypoint for the UDMI MQTT JWT ingress proxy.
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
      LOG.info("Shutdown signal received; stopping UDMI MQTT JWT proxy");
      proxy.close();
    }, "proxy-shutdown"));

    try {
      proxy.start();
      proxy.awaitClose();
    } catch (Exception e) {
      LOG.error("UDMI MQTT JWT proxy failed: {}", e.getMessage(), e);
      proxy.close();
      System.exit(1);
    }
  }
}
