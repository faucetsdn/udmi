package com.google.bos.udmi.service.support;

import static java.util.concurrent.CompletableFuture.completedFuture;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.etcd.jetcd.ByteSequence;
import io.etcd.jetcd.Client;
import io.etcd.jetcd.KV;
import io.etcd.jetcd.KeyValue;
import io.etcd.jetcd.Lease;
import io.etcd.jetcd.Lock;
import io.etcd.jetcd.Txn;
import io.etcd.jetcd.kv.GetResponse;
import io.etcd.jetcd.kv.TxnResponse;
import io.etcd.jetcd.lease.LeaseGrantResponse;
import io.etcd.jetcd.lease.LeaseRevokeResponse;
import io.etcd.jetcd.lock.LockResponse;
import io.etcd.jetcd.lock.UnlockResponse;
import io.etcd.jetcd.op.Op;
import io.etcd.jetcd.options.GetOption;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import udmi.schema.IotAccess;
import udmi.schema.IotAccess.IotProvider;

class EtcdDataProviderTest {

  @Test
  void testDefaultMaxInboundMessageSize() {
    IotAccess iotAccess = new IotAccess();
    iotAccess.provider = IotProvider.ETCD;
    iotAccess.options = "enabled=false";
    EtcdDataProvider provider = new EtcdDataProvider(iotAccess);
    assertEquals(Integer.MAX_VALUE, provider.getMaxInboundMessageSize());
  }

  @Test
  void testCustomMaxInboundMessageSize() {
    IotAccess iotAccess = new IotAccess();
    iotAccess.provider = IotProvider.ETCD;
    iotAccess.options = "enabled=false,max_inbound_message_size=10485760";
    EtcdDataProvider provider = new EtcdDataProvider(iotAccess);
    assertEquals(10485760, provider.getMaxInboundMessageSize());
  }

  @Test
  void testInvalidMaxInboundMessageSize() {
    IotAccess iotAccess = new IotAccess();
    iotAccess.provider = IotProvider.ETCD;
    iotAccess.options = "enabled=false,max_inbound_message_size=not_a_number";
    EtcdDataProvider provider = new EtcdDataProvider(iotAccess);
    assertEquals(Integer.MAX_VALUE, provider.getMaxInboundMessageSize());
  }

  @Test
  void testQueryTimeoutHeadroomForSlowFdatasync() throws Exception {
    KV mockKv = mock(KV.class);
    GetResponse mockResponse = mock(GetResponse.class);
    KeyValue mockKeyValue = mock(KeyValue.class);
    when(mockKeyValue.getValue()).thenReturn(
        ByteSequence.from("2026-10-23T05:04:20Z".getBytes(StandardCharsets.UTF_8)));
    when(mockResponse.getCount()).thenReturn(1L);
    when(mockResponse.getKvs()).thenReturn(List.of(mockKeyValue));

    CompletableFuture<GetResponse> delayedFuture = new CompletableFuture<>() {
      @Override
      public GetResponse get(long timeout, TimeUnit unit) throws TimeoutException {
        if (unit.toSeconds(timeout) < 15) {
          throw new TimeoutException("Simulated 14.6s etcd slow fdatasync stall");
        }
        return mockResponse;
      }
    };
    when(mockKv.get(any(ByteSequence.class))).thenReturn(delayedFuture);

    IotAccess iotAccess = new IotAccess();
    iotAccess.provider = IotProvider.ETCD;
    iotAccess.options = "enabled=false";
    EtcdDataProvider provider = new EtcdDataProvider(iotAccess);
    Field kvField = EtcdDataProvider.class.getDeclaredField("kvClient");
    kvField.setAccessible(true);
    kvField.set(provider, mockKv);

    assertEquals("2026-10-23T05:04:20Z",
        provider.getEntry("/r/ZZ-TRI-FECTA_1/d/AHU-1:last_state_time"));
  }

  @Test
  void testLockLeaseAndOperationsUseQueryTimeout() throws Exception {
    Client mockClient = mock(Client.class);
    Lease mockLease = mock(Lease.class);
    Lock mockLock = mock(Lock.class);
    when(mockClient.getLeaseClient()).thenReturn(mockLease);
    when(mockClient.getLockClient()).thenReturn(mockLock);

    LeaseGrantResponse grantResponse = mock(LeaseGrantResponse.class);
    when(grantResponse.getID()).thenReturn(42L);
    CompletableFuture<LeaseGrantResponse> grantFuture = new CompletableFuture<>() {
      @Override
      public LeaseGrantResponse get(long timeout, TimeUnit unit) throws TimeoutException {
        if (unit.toSeconds(timeout) < 15) {
          throw new TimeoutException("Grant timeout too short");
        }
        return grantResponse;
      }
    };
    when(mockLease.grant(eq(30L))).thenReturn(grantFuture);

    ByteSequence lockKey = ByteSequence.from("lock-key".getBytes(StandardCharsets.UTF_8));
    LockResponse lockResponse = mock(LockResponse.class);
    when(lockResponse.getKey()).thenReturn(lockKey);
    CompletableFuture<LockResponse> lockFuture = new CompletableFuture<>() {
      @Override
      public LockResponse get(long timeout, TimeUnit unit) throws TimeoutException {
        if (unit.toSeconds(timeout) < 15) {
          throw new TimeoutException("Lock timeout too short");
        }
        return lockResponse;
      }
    };
    when(mockLock.lock(any(ByteSequence.class), eq(42L))).thenReturn(lockFuture);

    UnlockResponse unlockResponse = mock(UnlockResponse.class);
    CompletableFuture<UnlockResponse> unlockFuture = new CompletableFuture<>() {
      @Override
      public UnlockResponse get(long timeout, TimeUnit unit) throws TimeoutException {
        if (unit.toSeconds(timeout) < 15) {
          throw new TimeoutException("Unlock timeout too short");
        }
        return unlockResponse;
      }
    };
    when(mockLock.unlock(eq(lockKey))).thenReturn(unlockFuture);

    LeaseRevokeResponse revokeResponse = mock(LeaseRevokeResponse.class);
    CompletableFuture<LeaseRevokeResponse> revokeFuture = new CompletableFuture<>() {
      @Override
      public LeaseRevokeResponse get(long timeout, TimeUnit unit) throws TimeoutException {
        if (unit.toSeconds(timeout) < 15) {
          throw new TimeoutException("Revoke timeout too short");
        }
        return revokeResponse;
      }
    };
    when(mockLease.revoke(eq(42L))).thenReturn(revokeFuture);

    IotAccess iotAccess = new IotAccess();
    iotAccess.provider = IotProvider.ETCD;
    iotAccess.options = "enabled=false";
    EtcdDataProvider provider = new EtcdDataProvider(iotAccess);

    Field clientField = EtcdDataProvider.class.getDeclaredField("client");
    clientField.setAccessible(true);
    clientField.set(provider, mockClient);

    Field lockField = EtcdDataProvider.class.getDeclaredField("lockClient");
    lockField.setAccessible(true);
    lockField.set(provider, mockLock);

    try (AutoCloseable ignored = provider.ref().registry("REG-1").device("DEV-1").lock()) {
      verify(mockLease).grant(30L);
    }
    verify(mockLock).unlock(lockKey);
    verify(mockLease).revoke(42L);
  }

  @Test
  void testListRegistriesKeyJumpHandlesPrefixCollisionsAndReflect() {
    NavigableMap<String, String> etcdKeys = new TreeMap<>();
    etcdKeys.put(":registries", "SITE-1");
    etcdKeys.put("/r/EMPTY-REG:created_at", "2026-08-28T00:00:00Z");
    etcdKeys.put("/r/SITE-1/c/active:dev-1", "2026-08-28T00:00:00Z");
    etcdKeys.put("/r/SITE-1/d/dev-1:last_state", "{}");
    etcdKeys.put("/r/SITE-1/d/dev-2:last_state", "{}");
    etcdKeys.put("/r/SITE-1:created_at", "2026-08-28T00:00:00Z");
    etcdKeys.put("/r/SITE-1015/d/dev-1:last_state", "{}");
    etcdKeys.put("/r/SITE-1015:created_at", "2026-08-28T00:00:00Z");
    etcdKeys.put("/r/UDMI-REFLECT/d/SITE-1:last_config", "{}");

    KV mockKv = mock(KV.class);
    when(mockKv.get(any(ByteSequence.class), any(GetOption.class))).thenAnswer(inv -> {
      ByteSequence startSeq = inv.getArgument(0);
      GetOption opt = inv.getArgument(1);
      String startKey = new String(startSeq.getBytes(), StandardCharsets.UTF_8);
      String endKey = new String(opt.getEndKey().get().getBytes(), StandardCharsets.UTF_8);
      String match = etcdKeys.subMap(startKey, true, endKey, false).keySet().stream()
          .findFirst()
          .orElse(null);
      GetResponse response = mock(GetResponse.class);
      if (match == null) {
        when(response.getKvs()).thenReturn(List.of());
      } else {
        KeyValue kv = mock(KeyValue.class);
        when(kv.getKey()).thenReturn(
            ByteSequence.from(match.getBytes(StandardCharsets.UTF_8)));
        when(response.getKvs()).thenReturn(List.of(kv));
      }
      return completedFuture(response);
    });

    IotAccess iotAccess = new IotAccess();
    iotAccess.provider = IotProvider.ETCD;
    iotAccess.options = "enabled=false";
    EtcdDataProvider provider = new EtcdDataProvider(iotAccess, mockKv);

    Set<String> registries = provider.listRegistries();
    assertEquals(Set.of("EMPTY-REG", "SITE-1", "SITE-1015", "UDMI-REFLECT"), registries);

    ArgumentCaptor<ByteSequence> keyCaptor = ArgumentCaptor.forClass(ByteSequence.class);
    verify(mockKv, times(7)).get(keyCaptor.capture(), any(GetOption.class));
    List<String> queriedKeys = keyCaptor.getAllValues().stream()
        .map(bs -> new String(bs.getBytes(), StandardCharsets.UTF_8))
        .toList();
    assertEquals(
        List.of(
            "/r/",
            "/r/EMPTY-REG;",
            "/r/SITE-10",
            "/r/SITE-10150",
            "/r/SITE-1015;",
            "/r/SITE-1;",
            "/r/UDMI-REFLECT0"),
        queriedKeys);
  }

  @Test
  void testListRegistriesEmptyAndMalformedKeys() {
    NavigableMap<String, String> etcdKeys = new TreeMap<>();
    etcdKeys.put("/r//orphan", "v");
    etcdKeys.put("/r/:orphan", "v");
    etcdKeys.put("/r/MALFORMED", "v");
    etcdKeys.put("/r/VALID-REG:created_at", "2026-08-28T00:00:00Z");

    KV mockKv = mock(KV.class);
    when(mockKv.get(any(ByteSequence.class), any(GetOption.class))).thenAnswer(inv -> {
      ByteSequence startSeq = inv.getArgument(0);
      GetOption opt = inv.getArgument(1);
      String startKey = new String(startSeq.getBytes(), StandardCharsets.UTF_8);
      String endKey = new String(opt.getEndKey().get().getBytes(), StandardCharsets.UTF_8);
      String match = etcdKeys.subMap(startKey, true, endKey, false).keySet().stream()
          .findFirst()
          .orElse(null);
      GetResponse response = mock(GetResponse.class);
      if (match == null) {
        when(response.getKvs()).thenReturn(List.of());
      } else {
        KeyValue kv = mock(KeyValue.class);
        when(kv.getKey()).thenReturn(
            ByteSequence.from(match.getBytes(StandardCharsets.UTF_8)));
        when(response.getKvs()).thenReturn(List.of(kv));
      }
      return completedFuture(response);
    });

    IotAccess iotAccess = new IotAccess();
    iotAccess.provider = IotProvider.ETCD;
    iotAccess.options = "enabled=false";
    EtcdDataProvider provider = new EtcdDataProvider(iotAccess, mockKv);

    assertEquals(Set.of("VALID-REG"), provider.listRegistries());

    etcdKeys.clear();
    assertTrue(provider.listRegistries().isEmpty());
  }

  @Test
  void testListRegistriesPropagatesEtcdFailure() {
    KV mockKv = mock(KV.class);
    CompletableFuture<GetResponse> failedFuture = new CompletableFuture<>();
    failedFuture.completeExceptionally(new RuntimeException("Simulated etcd failure"));
    when(mockKv.get(any(ByteSequence.class), any(GetOption.class))).thenReturn(failedFuture);

    IotAccess iotAccess = new IotAccess();
    iotAccess.provider = IotProvider.ETCD;
    iotAccess.options = "enabled=false";
    EtcdDataProvider provider = new EtcdDataProvider(iotAccess, mockKv);

    assertThrows(RuntimeException.class, provider::listRegistries);
  }

  @Test
  void testTargetedGetEntriesUsesSingleTxnAndCustomQueryTimeout() throws Exception {
    KV mockKv = mock(KV.class);
    Txn mockTxn = mock(Txn.class);
    when(mockKv.txn()).thenReturn(mockTxn);
    when(mockTxn.Then(any(Op[].class))).thenReturn(mockTxn);

    GetResponse authKeyResp = mock(GetResponse.class);
    KeyValue authKeyKv = mock(KeyValue.class);
    when(authKeyKv.getValue()).thenReturn(
        ByteSequence.from("PEM-KEY".getBytes(StandardCharsets.UTF_8)));
    when(authKeyResp.getCount()).thenReturn(1L);
    when(authKeyResp.getKvs()).thenReturn(List.of(authKeyKv));

    GetResponse missingResp = mock(GetResponse.class);
    when(missingResp.getCount()).thenReturn(0L);
    when(missingResp.getKvs()).thenReturn(List.of());

    TxnResponse txnResp = mock(TxnResponse.class);
    when(txnResp.getGetResponses()).thenReturn(List.of(authKeyResp, missingResp));

    long[] observedTimeoutSec = new long[1];
    CompletableFuture<TxnResponse> future = new CompletableFuture<>() {
      @Override
      public TxnResponse get(long timeout, TimeUnit unit) {
        observedTimeoutSec[0] = unit.toSeconds(timeout);
        return txnResp;
      }
    };
    when(mockTxn.commit()).thenReturn(future);

    IotAccess iotAccess = new IotAccess();
    iotAccess.provider = IotProvider.ETCD;
    iotAccess.options = "enabled=false,query_timeout_sec=8";
    EtcdDataProvider provider = new EtcdDataProvider(iotAccess, mockKv);

    assertEquals(8L, provider.getQueryTimeoutSec());
    Map<String, String> entries = provider.ref().registry("REG-1").device("DEV-1")
        .getEntries(List.of("auth_key", "blocked"));
    assertEquals(Map.of("auth_key", "PEM-KEY"), entries);
    assertEquals(8L, observedTimeoutSec[0]);
    verify(mockKv, times(1)).txn();
  }

  @Test
  void testReadOnlyModeRejectsWritesAndSkipsHeartbeatScheduler() throws Exception {
    KV mockKv = mock(KV.class);
    IotAccess iotAccess = new IotAccess();
    iotAccess.provider = IotProvider.ETCD;
    iotAccess.options = "enabled=false,read_only=true,query_timeout_sec=8";
    EtcdDataProvider provider = new EtcdDataProvider(iotAccess, mockKv);

    assertTrue(provider.isReadOnly());
    assertEquals(8L, provider.getQueryTimeoutSec());

    DataRef ref = provider.ref().registry("REG-1").device("DEV-1");
    assertThrows(UnsupportedOperationException.class, () -> ref.put("k", "v"));
    assertThrows(UnsupportedOperationException.class, () -> ref.delete("k"));
    assertThrows(UnsupportedOperationException.class, ref::lock);
    assertThrows(UnsupportedOperationException.class, () -> ref.update(Map.of("k", "v"), Set.of()));
    assertThrows(UnsupportedOperationException.class,
        () -> ref.updateIfMatch("k", null, Map.of("k", "v"), Set.of()));

    Field enabledField = EtcdDataProvider.class.getDeclaredField("enabled");
    enabledField.setAccessible(true);
    enabledField.setBoolean(provider, true);
    provider.activate();
    Field schedulerField = EtcdDataProvider.class.getDeclaredField("scheduledExecutorService");
    schedulerField.setAccessible(true);
    assertEquals(null, schedulerField.get(provider));
  }
}
