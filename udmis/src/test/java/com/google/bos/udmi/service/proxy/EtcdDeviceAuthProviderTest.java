package com.google.bos.udmi.service.proxy;

import static com.google.bos.udmi.service.proxy.JwtAuthenticatorTest.generateEcKeyPair;
import static com.google.bos.udmi.service.proxy.JwtAuthenticatorTest.generateRsaKeyPair;
import static com.google.bos.udmi.service.proxy.JwtAuthenticatorTest.selfSignCert;
import static com.google.bos.udmi.service.proxy.JwtAuthenticatorTest.signJwt;
import static com.google.bos.udmi.service.proxy.JwtAuthenticatorTest.toPem;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.bos.udmi.service.pod.ContainerBase;
import com.google.bos.udmi.service.proxy.DeviceAuthProvider.AuthLookupException;
import com.google.bos.udmi.service.proxy.DeviceAuthProvider.DeviceAuthRecord;
import com.google.bos.udmi.service.proxy.TopicRewriter.ClientIdentity;
import com.google.bos.udmi.service.support.DataRef;
import com.google.bos.udmi.service.support.IotDataProvider;
import java.security.KeyPair;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link EtcdDeviceAuthProvider} and UDMI PEM credential validation.
 */
class EtcdDeviceAuthProviderTest {

  private static final String REGISTRY = "ZZ-TRI-FECTA";

  private InMemoryDataProvider store;
  private EtcdDeviceAuthProvider provider;

  @BeforeEach
  void setUp() {
    store = new InMemoryDataProvider();
    provider = new EtcdDeviceAuthProvider(store, false);
  }

  @Test
  void loadsRs256AndEs256PublicKeysAndX509CertsFromEtcd() throws Exception {
    final KeyPair rsaKp = generateRsaKeyPair();
    final X509Certificate rsaCert = selfSignCert(rsaKp, "SHA256withRSA", "CN=AHU-CERT");
    final KeyPair ecKp = generateEcKeyPair();
    final X509Certificate ecCert = selfSignCert(ecKp, "SHA256withECDSA", "CN=EC-CERT");

    putDevice("AHU-1", "RS256", toPem(rsaKp.getPublic()), "proxy-secret-1", "false");
    putDevice("AHU-CERT", "RS256_X509", toPem(rsaCert), "proxy-secret-2", "false");
    store.putDeviceProps(REGISTRY, "GAT-123", Map.of(
        "auth_type", "ES256",
        "auth_key", toPem(ecKp.getPublic()),
        "auth_pass", "proxy-secret-3",
        "blocked", "false",
        "resource_type", "GATEWAY"));
    putDevice("EC-CERT", "ES256_X509", toPem(ecCert), "proxy-secret-4", "false");

    DeviceAuthRecord r1 = provider.loadDeviceAuth(REGISTRY, "AHU-1");
    assertFalse(r1.blocked());
    assertFalse(r1.gateway());
    assertEquals("proxy-secret-1", r1.brokerPassword());
    assertEquals(1, r1.publicKeys().size());
    assertEquals(rsaKp.getPublic(), r1.publicKeys().get(0));

    DeviceAuthRecord r2 = provider.loadDeviceAuth(REGISTRY, "AHU-CERT");
    assertEquals(rsaKp.getPublic(), r2.publicKeys().get(0));
    assertEquals("proxy-secret-2", r2.brokerPassword());

    DeviceAuthRecord r3 = provider.loadDeviceAuth(REGISTRY, "GAT-123");
    assertTrue(r3.gateway());
    assertEquals(ecKp.getPublic(), r3.publicKeys().get(0));

    DeviceAuthRecord r4 = provider.loadDeviceAuth(REGISTRY, "EC-CERT");
    assertEquals(ecKp.getPublic(), r4.publicKeys().get(0));

    // Verify keys parsed via CertManager work end-to-end with JDK JCA JWT signature verification
    // (including ES256 SHA256withECDSAinP1363Format when BouncyCastleProvider is registered).
    JwtAuthenticator authenticator =
        new JwtAuthenticator(provider, "test-project", "us-central1", Clock.systemUTC());
    Instant now = Instant.now();
    Instant exp = now.plusSeconds(3600);
    assertEquals("proxy-secret-1", authenticator.authenticate(
        signJwt("RS256", rsaKp.getPrivate(), "test-project", now, exp),
        new ClientIdentity("c1", "test-project", "us-central1", REGISTRY, "AHU-1"))
        .brokerPassword());
    assertEquals("proxy-secret-2", authenticator.authenticate(
        signJwt("RS256", rsaKp.getPrivate(), "test-project", now, exp),
        new ClientIdentity("c2", "test-project", "us-central1", REGISTRY, "AHU-CERT"))
        .brokerPassword());
    assertEquals("proxy-secret-3", authenticator.authenticate(
        signJwt("ES256", ecKp.getPrivate(), "test-project", now, exp),
        new ClientIdentity("c3", "test-project", "us-central1", REGISTRY, "GAT-123"))
        .brokerPassword());
    assertEquals("proxy-secret-4", authenticator.authenticate(
        signJwt("ES256", ecKp.getPrivate(), "test-project", now, exp),
        new ClientIdentity("c4", "test-project", "us-central1", REGISTRY, "EC-CERT"))
        .brokerPassword());
  }

  @Test
  void rejectsX509FallbackToRawPublicKeyAndKeyTypeMismatch() throws Exception {
    final KeyPair rsaKp = generateRsaKeyPair();
    final X509Certificate rsaCert = selfSignCert(rsaKp, "SHA256withRSA", "CN=AHU-1");
    final KeyPair ecKp = generateEcKeyPair();

    // Matches LocalDevice.java strictness: RS256_X509 must not accept a raw PUBLIC KEY block.
    putDevice("X509-WITH-PUB", "RS256_X509", toPem(rsaKp.getPublic()), "secret", "false");
    assertThrows(AuthLookupException.class,
        () -> provider.loadDeviceAuth(REGISTRY, "X509-WITH-PUB"));

    // RS256 must not accept a CERTIFICATE block.
    putDevice("PUB-WITH-CERT", "RS256", toPem(rsaCert), "secret", "false");
    assertThrows(AuthLookupException.class,
        () -> provider.loadDeviceAuth(REGISTRY, "PUB-WITH-CERT"));

    // Algorithm/key-family mismatch must be rejected.
    putDevice("RSA-WITH-EC", "RS256", toPem(ecKp.getPublic()), "secret", "false");
    assertThrows(AuthLookupException.class,
        () -> provider.loadDeviceAuth(REGISTRY, "RSA-WITH-EC"));

    putDevice("EC-WITH-RSA", "ES256", toPem(rsaKp.getPublic()), "secret", "false");
    assertThrows(AuthLookupException.class,
        () -> provider.loadDeviceAuth(REGISTRY, "EC-WITH-RSA"));
  }

  @Test
  void enforcesUnregisteredBlockedAndMissingPasswordStates() throws Exception {
    // Unregistered device (or cleared by bridgehead/bin/reset) fails lookup.
    assertThrows(AuthLookupException.class,
        () -> provider.loadDeviceAuth(REGISTRY, "UNKNOWN-1"));

    // Blocked device returns blocked=true even if key/password are absent.
    store.putDeviceProps(REGISTRY, "BLOCKED-1", Map.of("blocked", "true"));
    DeviceAuthRecord blocked = provider.loadDeviceAuth(REGISTRY, "BLOCKED-1");
    assertTrue(blocked.blocked());

    // Missing auth_pass fails fast (prevents authenticating without Mosquitto dynsec credential).
    KeyPair rsaKp = generateRsaKeyPair();
    store.putDeviceProps(REGISTRY, "NO-PASS", Map.of(
        "auth_type", "RS256",
        "auth_key", toPem(rsaKp.getPublic()),
        "blocked", "false"));
    assertThrows(AuthLookupException.class,
        () -> provider.loadDeviceAuth(REGISTRY, "NO-PASS"));
  }

  @Test
  void queriesOnlyTargetedAuthKeysAndMarksBackendFailuresTransient() throws Exception {
    KeyPair rsaKp = generateRsaKeyPair();
    putDevice("AHU-1", "RS256", toPem(rsaKp.getPublic()), "secret-1", "false");
    store.ref().registry(REGISTRY).device("AHU-1").put("last_config", "HUGE_BLOB");
    store.ref().registry(REGISTRY).device("AHU-1").put("last_state", "HUGE_BLOB");
    store.ref().registry(REGISTRY).device("AHU-1").put("metadata_str", "HUGE_BLOB");

    store.forbidFullEntriesScan = true;
    DeviceAuthRecord record = provider.loadDeviceAuth(REGISTRY, "AHU-1");
    assertEquals("secret-1", record.brokerPassword());
    assertEquals(rsaKp.getPublic(), record.publicKeys().get(0));

    // Unregistered device is a non-transient lookup failure.
    AuthLookupException notFound = assertThrows(AuthLookupException.class,
        () -> provider.loadDeviceAuth(REGISTRY, "MISSING-1"));
    assertFalse(notFound.isTransientError());

    // Backend etcd runtime exception is marked transient (maps to SERVER_UNAVAILABLE).
    store.failReads = true;
    AuthLookupException backendErr = assertThrows(AuthLookupException.class,
        () -> provider.loadDeviceAuth(REGISTRY, "AHU-1"));
    assertTrue(backendErr.isTransientError());
  }

  @Test
  void connectFailsFastWhenDisabledOrWritableAndAppendsReadOnlyOptions() {
    assertThrows(IllegalArgumentException.class,
        () -> EtcdDeviceAuthProvider.connect("http://127.0.0.1:2379", "enabled=false"));
    assertThrows(IllegalArgumentException.class,
        () -> EtcdDeviceAuthProvider.connect("http://127.0.0.1:2379", "read_only=false"));
    assertEquals("query_timeout_sec=8,read_only=true",
        EtcdDeviceAuthProvider.buildReadOnlyAuthOptions(null));
    assertEquals("ca_file=/ca.crt,query_timeout_sec=8,read_only=true",
        EtcdDeviceAuthProvider.buildReadOnlyAuthOptions("ca_file=/ca.crt"));
    assertEquals("ca_file=/ca.crt,query_timeout_sec=5,read_only=true",
        EtcdDeviceAuthProvider.buildReadOnlyAuthOptions("ca_file=/ca.crt,query_timeout_sec=5"));
    assertEquals("ca_file=/ca.crt,read_only=true,query_timeout_sec=8",
        EtcdDeviceAuthProvider.buildReadOnlyAuthOptions("ca_file=/ca.crt,read_only=true"));
  }

  private void putDevice(
      String deviceId, String authType, String authKeyPem, String authPass, String blocked) {
    store.putDeviceProps(REGISTRY, deviceId, Map.of(
        "auth_type", authType,
        "auth_key", authKeyPem,
        "auth_pass", authPass,
        "blocked", blocked));
  }

  private static final class InMemoryDataProvider extends ContainerBase implements IotDataProvider {
    private final Map<String, Map<String, String>> data = new ConcurrentHashMap<>();
    private boolean forbidFullEntriesScan;
    private boolean failReads;

    void putDeviceProps(String registryId, String deviceId, Map<String, String> props) {
      data.put(registryId + "/" + deviceId, new HashMap<>(props));
    }

    @Override
    public DataRef ref() {
      return new DataRef() {
        @Override
        public String get(String key) {
          if (failReads) {
            throw new RuntimeException("Simulated etcd timeout");
          }
          Map<String, String> map = data.get(registryId + "/" + deviceId);
          return map == null ? null : map.get(key);
        }

        @Override
        public void put(String key, String value) {
          data.computeIfAbsent(registryId + "/" + deviceId, k -> new HashMap<>()).put(key, value);
        }

        @Override
        public void delete(String key) {
          Map<String, String> map = data.get(registryId + "/" + deviceId);
          if (map != null) {
            map.remove(key);
          }
        }

        @Override
        public Map<String, String> entries() {
          if (forbidFullEntriesScan) {
            throw new AssertionError("Full prefix entries() scan must not be used for auth");
          }
          Map<String, String> map = data.get(registryId + "/" + deviceId);
          return map == null ? Map.of() : Map.copyOf(map);
        }

        @Override
        public AutoCloseable lock() {
          return () -> {};
        }

        @Override
        public void update(Map<String, String> puts, Set<String> deletes) {
          Map<String, String> map =
              data.computeIfAbsent(registryId + "/" + deviceId, k -> new HashMap<>());
          if (puts != null) {
            map.putAll(puts);
          }
          if (deletes != null) {
            deletes.forEach(map::remove);
          }
        }

        @Override
        public boolean updateIfMatch(
            String matchKey, String expectedValue, Map<String, String> puts, Set<String> deletes) {
          update(puts, deletes);
          return true;
        }
      };
    }

    @Override
    public Set<String> listRegistries() {
      return Set.of(REGISTRY);
    }

    @Override
    public void shutdown() {}
  }
}
