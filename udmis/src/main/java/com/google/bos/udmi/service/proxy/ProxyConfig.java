package com.google.bos.udmi.service.proxy;

import java.nio.file.Path;

/**
 * Immutable runtime configuration for {@link MqttJwtProxy}.
 */
public record ProxyConfig(
    String listenHost,
    int tlsPort,
    Path tlsCertPath,
    Path tlsKeyPath,
    String brokerHost,
    int brokerPort,
    boolean brokerTls,
    Path brokerCaPath,
    Path brokerCertPath,
    Path brokerKeyPath,
    String etcdTarget,
    String etcdOptions,
    String projectId,
    String cloudRegion,
    Path readyFilePath,
    int startupWaitSeconds,
    int maxKeepAliveSeconds,
    int authThreads) {

  private static final String DEFAULT_LISTEN_HOST = "0.0.0.0";
  private static final int DEFAULT_TLS_PORT = 8883;
  private static final String DEFAULT_BROKER_HOST = "mosquitto";
  private static final int DEFAULT_BROKER_PORT = 8883;
  private static final String DEFAULT_ETCD_TARGET = "http://etcd:2379";
  private static final int DEFAULT_STARTUP_WAIT_SECONDS = 60;
  private static final int DEFAULT_MAX_KEEP_ALIVE_SECONDS = 1800;
  private static final int DEFAULT_AUTH_THREADS = 8;

  /**
   * Validates required fields and port bounds immediately on construction.
   */
  public ProxyConfig {
    requireNonBlank(listenHost, "--listen_host");
    validatePort(tlsPort, "--tls_port", true);
    requirePath(tlsCertPath, "--tls_cert_path");
    requirePath(tlsKeyPath, "--tls_key_path");
    requireNonBlank(brokerHost, "--broker_host");
    validatePort(brokerPort, "--broker_port", false);
    if (brokerTls) {
      requirePath(brokerCaPath, "--broker_ca_path");
      requirePath(brokerCertPath, "--broker_cert_path");
      requirePath(brokerKeyPath, "--broker_key_path");
    }
    requireNonBlank(etcdTarget, "--etcd_target");
    requireNonBlank(projectId, "--project_id");
    requireNonBlank(cloudRegion, "--cloud_region");
    if (startupWaitSeconds < 0) {
      throw new IllegalArgumentException("--startup_wait_seconds must be >= 0");
    }
    if (maxKeepAliveSeconds < 0) {
      throw new IllegalArgumentException("--max_keep_alive_seconds must be >= 0");
    }
    if (authThreads < 1) {
      throw new IllegalArgumentException("--auth_threads must be >= 1");
    }
  }

  /**
   * Parses canonical {@code --flag=value} CLI arguments and fails fast on unknown or missing
   * options.
   */
  public static ProxyConfig fromArgs(String[] args) {
    String listenHost = DEFAULT_LISTEN_HOST;
    int tlsPort = DEFAULT_TLS_PORT;
    Path tlsCertPath = null;
    Path tlsKeyPath = null;
    String brokerHost = DEFAULT_BROKER_HOST;
    int brokerPort = DEFAULT_BROKER_PORT;
    boolean brokerTls = true;
    Path brokerCaPath = null;
    Path brokerCertPath = null;
    Path brokerKeyPath = null;
    String etcdTarget = DEFAULT_ETCD_TARGET;
    String etcdOptions = null;
    String projectId = null;
    String cloudRegion = null;
    Path readyFilePath = null;
    int startupWaitSeconds = DEFAULT_STARTUP_WAIT_SECONDS;
    int maxKeepAliveSeconds = DEFAULT_MAX_KEEP_ALIVE_SECONDS;
    int authThreads = DEFAULT_AUTH_THREADS;

    for (String arg : args) {
      int eq = arg.indexOf('=');
      if (!arg.startsWith("--") || eq <= 2) {
        throw new IllegalArgumentException(
            "Invalid argument '" + arg + "'. Expected canonical --flag=value syntax.");
      }
      String flag = arg.substring(0, eq);
      String value = arg.substring(eq + 1);
      switch (flag) {
        case "--listen_host":
          listenHost = value;
          break;
        case "--tls_port":
          tlsPort = parseInt(flag, value);
          break;
        case "--tls_cert_path":
          tlsCertPath = Path.of(value);
          break;
        case "--tls_key_path":
          tlsKeyPath = Path.of(value);
          break;
        case "--broker_host":
          brokerHost = value;
          break;
        case "--broker_port":
          brokerPort = parseInt(flag, value);
          break;
        case "--broker_tls":
          brokerTls = parseBooleanStrict(flag, value);
          break;
        case "--broker_ca_path":
          brokerCaPath = Path.of(value);
          break;
        case "--broker_cert_path":
          brokerCertPath = Path.of(value);
          break;
        case "--broker_key_path":
          brokerKeyPath = Path.of(value);
          break;
        case "--etcd_target":
          etcdTarget = value;
          break;
        case "--etcd_options":
          etcdOptions = value.isEmpty() ? null : value;
          break;
        case "--project_id":
          projectId = value;
          break;
        case "--cloud_region":
          cloudRegion = value;
          break;
        case "--ready_file_path":
          readyFilePath = value.isEmpty() ? null : Path.of(value);
          break;
        case "--startup_wait_seconds":
          startupWaitSeconds = parseInt(flag, value);
          break;
        case "--max_keep_alive_seconds":
          maxKeepAliveSeconds = parseInt(flag, value);
          break;
        case "--auth_threads":
          authThreads = parseInt(flag, value);
          break;
        default:
          throw new IllegalArgumentException("Unknown flag: " + flag);
      }
    }

    return new ProxyConfig(
        listenHost,
        tlsPort,
        tlsCertPath,
        tlsKeyPath,
        brokerHost,
        brokerPort,
        brokerTls,
        brokerCaPath,
        brokerCertPath,
        brokerKeyPath,
        etcdTarget,
        etcdOptions,
        projectId,
        cloudRegion,
        readyFilePath,
        startupWaitSeconds,
        maxKeepAliveSeconds,
        authThreads);
  }

  private static int parseInt(String flag, String value) {
    try {
      return Integer.parseInt(value);
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("Invalid integer for " + flag + ": " + value, e);
    }
  }

  private static boolean parseBooleanStrict(String flag, String value) {
    if ("true".equals(value)) {
      return true;
    }
    if ("false".equals(value)) {
      return false;
    }
    throw new IllegalArgumentException(
        "Invalid boolean for " + flag + " (expected 'true' or 'false'): " + value);
  }

  private static void requireNonBlank(String value, String flag) {
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException("Required flag " + flag + " is missing or blank.");
    }
  }

  private static void requirePath(Path value, String flag) {
    if (value == null || value.toString().isBlank()) {
      throw new IllegalArgumentException("Required flag " + flag + " is missing.");
    }
  }

  private static void validatePort(int port, String flag, boolean allowEphemeral) {
    int minPort = allowEphemeral ? 0 : 1;
    if (port < minPort || port > 65535) {
      throw new IllegalArgumentException(
          "Port for " + flag + " out of range (" + minPort + "-65535): " + port);
    }
  }
}
