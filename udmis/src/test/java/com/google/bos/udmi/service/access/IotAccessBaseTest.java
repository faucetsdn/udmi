package com.google.bos.udmi.service.access;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.bos.udmi.service.access.IotAccessBase.AbortLoopException;
import com.google.bos.udmi.service.access.IotAccessBase.ConfigConflictException;
import com.google.bos.udmi.service.access.IotAccessProvider.ConfigUpdateResult;
import com.google.common.collect.ImmutableMap;
import java.util.AbstractMap.SimpleEntry;
import java.util.ArrayList;
import java.util.ConcurrentModificationException;
import java.util.List;
import java.util.Map.Entry;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import udmi.schema.Envelope;
import udmi.schema.IotAccess;

class IotAccessBaseTest {

  @Test
  public void emptyOptions() {
    IotAccess access = new IotAccess();
    LocalIotAccessProvider localIotAccessProvider = new LocalIotAccessProvider(access);
    assertEquals(ImmutableMap.of(), localIotAccessProvider.options, "empty options");
  }

  @Test
  public void optionsParser() {
    IotAccess access = new IotAccess();
    access.options = "enable, foo=bar, x=";
    LocalIotAccessProvider localIotAccessProvider = new LocalIotAccessProvider(access);
    ImmutableMap<String, String> expected =
        ImmutableMap.of("enable", "true", "foo", "bar", "x", "");
    assertEquals(expected, localIotAccessProvider.options, "parsed options object");
  }

  @Test
  public void concurrentModifyConfigSerializesPerDevice() throws Exception {
    IotAccess access = new IotAccess();
    AtomicReference<Entry<Long, String>> storedConfig =
        new AtomicReference<>(new SimpleEntry<>(1L, ""));
    AtomicInteger casFailures = new AtomicInteger();

    LocalIotAccessProvider provider = new LocalIotAccessProvider(access) {
      @Override
      public Entry<Long, String> fetchConfig(String registryId, String deviceId) {
        try {
          Thread.sleep(20);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        return storedConfig.get();
      }

      @Override
      public ConfigUpdateResult updateConfig(Envelope envelope, String config, Long version) {
        Entry<Long, String> current = storedConfig.get();
        long nextVersion = version + 1;
        if (!current.getKey().equals(version)
            || !storedConfig.compareAndSet(current, new SimpleEntry<>(nextVersion, config))) {
          casFailures.incrementAndGet();
          throw new ConcurrentModificationException("CAS conflict at version " + version);
        }
        return new ConfigUpdateResult(config, nextVersion);
      }
    };

    int threadCount = 4;
    ExecutorService executor = Executors.newFixedThreadPool(threadCount);
    CountDownLatch startLatch = new CountDownLatch(1);
    List<Future<String>> futures = new ArrayList<>();

    for (int i = 0; i < threadCount; i++) {
      final int idx = i;
      futures.add(executor.submit(() -> {
        startLatch.await(5, TimeUnit.SECONDS);
        Envelope env = new Envelope();
        env.deviceRegistryId = "ZZ-TRI-FECTA";
        env.deviceId = "AHU-1";
        return provider.modifyConfig(env, prev -> prev.getValue() + "[" + idx + "]");
      }));
    }

    startLatch.countDown();
    for (Future<String> future : futures) {
      future.get(10, TimeUnit.SECONDS);
    }
    executor.shutdownNow();

    assertEquals(0, casFailures.get(), "Expected zero CAS conflicts for same-device updates");
    assertEquals(1L + threadCount, storedConfig.get().getKey(), "Final config version");
  }

  @Test
  public void idleDeviceConfigLocksAreEvictedOnGc() throws Exception {
    IotAccess access = new IotAccess();
    LocalIotAccessProvider provider = new LocalIotAccessProvider(access) {
      @Override
      public Entry<Long, String> fetchConfig(String registryId, String deviceId) {
        return new SimpleEntry<>(1L, "{}");
      }

      @Override
      public ConfigUpdateResult updateConfig(Envelope envelope, String config, Long version) {
        return new ConfigUpdateResult(config, version == null ? 1L : version + 1);
      }
    };

    for (int i = 0; i < 10; i++) {
      Envelope env = new Envelope();
      env.deviceRegistryId = "ZZ-TRI-FECTA";
      env.deviceId = "EPHEMERAL-" + i;
      provider.modifyConfig(env, prev -> prev.getValue());
    }

    for (int attempt = 0; attempt < 10
        && provider.configLocks.values().iterator().hasNext(); attempt++) {
      System.gc();
      Thread.sleep(20);
    }

    assertEquals(false, provider.configLocks.values().iterator().hasNext(),
        "Idle per-device config locks should be garbage-collected");
  }

  @Test
  public void modifyConfigPropagatesMungerExceptionsInsteadOfReturningNull() {
    IotAccess access = new IotAccess();
    LocalIotAccessProvider provider = new LocalIotAccessProvider(access) {
      @Override
      public Entry<Long, String> fetchConfig(String registryId, String deviceId) {
        return new SimpleEntry<>(3L, "{}");
      }

      @Override
      public ConfigUpdateResult updateConfig(Envelope envelope, String config, Long version) {
        return new ConfigUpdateResult(config, version == null ? 1L : version + 1);
      }
    };

    Envelope env = new Envelope();
    env.deviceRegistryId = "ZZ-TRI-FECTA";
    env.deviceId = "AHU-1";

    // Returning null intentionally remains a no-op (e.g. absent entry on DELETE)
    assertNull(provider.modifyConfig(env, prev -> null));

    // Runtime exception inside munger must propagate as AbortLoopException, not null
    AbortLoopException thrown = assertThrows(AbortLoopException.class,
        () -> provider.modifyConfig(env, prev -> {
          throw new IllegalStateException("corrupt stored config");
        }));
    assertEquals(IllegalStateException.class, thrown.getCause().getClass());

    // ConfigConflictException propagates directly without wrapping
    assertThrows(ConfigConflictException.class,
        () -> provider.modifyConfig(env, prev -> {
          throw new ConfigConflictException("version mismatch", 3L);
        }));
  }

  @Test
  public void modifyConfigWithVersionFailsFastOnCasRaceWithActualVersion() {
    IotAccess access = new IotAccess();
    AtomicInteger fetchCount = new AtomicInteger();
    LocalIotAccessProvider provider = new LocalIotAccessProvider(access) {
      @Override
      public Entry<Long, String> fetchConfig(String registryId, String deviceId) {
        long ver = fetchCount.getAndIncrement() == 0 ? 4L : 9L;
        return new SimpleEntry<>(ver, "{}");
      }

      @Override
      public ConfigUpdateResult updateConfig(Envelope envelope, String config, Long version) {
        throw new ConcurrentModificationException("raced");
      }
    };

    Envelope env = new Envelope();
    env.deviceRegistryId = "ZZ-TRI-FECTA";
    env.deviceId = "AHU-1";
    long startMs = System.currentTimeMillis();
    ConfigConflictException thrown = assertThrows(ConfigConflictException.class,
        () -> provider.modifyConfigWithVersion(env, 4L, prev -> "{\"updated\":true}"));
    long elapsedMs = System.currentTimeMillis() - startMs;
    assertEquals(9L, thrown.getActualVersion());
    assertEquals(true, elapsedMs < 800,
        "Expected fast-fail without 1s retry sleep, elapsed=" + elapsedMs + "ms");
  }

  @Test
  public void localProviderUpdateConfigThrowsConcurrentModificationOnCasMismatchAndCreateRace() {
    LocalIotAccessProvider provider = new LocalIotAccessProvider(new IotAccess());
    Envelope env = new Envelope();
    env.deviceRegistryId = "ZZ-TRI-FECTA";
    env.deviceId = "LOCAL-CAS-CREATE-1";

    // Initial write with null version creates version 1
    ConfigUpdateResult first = provider.updateConfig(env, "{\"v\":1}", null);
    assertEquals(1L, first.version());

    // Stale explicit version must throw ConcurrentModificationException (not IllegalStateException)
    assertThrows(ConcurrentModificationException.class,
        () -> provider.updateConfig(env, "{\"v\":2}", 99L));

    // Initial-create race (version == null when entry already exists) must also throw
    assertThrows(ConcurrentModificationException.class,
        () -> provider.updateConfig(env, "{\"stale_create\":true}", null));

    // Existing entry must remain intact at version 1
    assertEquals(1L, provider.fetchConfig(env.deviceRegistryId, env.deviceId).getKey());
    assertEquals("{\"v\":1}", provider.fetchConfig(env.deviceRegistryId, env.deviceId).getValue());
  }

  @Test
  public void localProviderModifyConfigWithVersionFailsFastOnMidFlightCasRace() {
    LocalIotAccessProvider provider = new LocalIotAccessProvider(new IotAccess());
    Envelope env = new Envelope();
    env.deviceRegistryId = "ZZ-TRI-FECTA";
    env.deviceId = "LOCAL-CAS-RACE-1";

    provider.updateConfig(env, "{\"v\":1}", null);

    AtomicInteger mungerCalls = new AtomicInteger();
    long startMs = System.currentTimeMillis();
    ConfigConflictException thrown = assertThrows(ConfigConflictException.class,
        () -> provider.modifyConfigWithVersion(env, 1L, prev -> {
          if (mungerCalls.incrementAndGet() == 1) {
            // Simulate concurrent writer advancing version from 1 -> 2 before checkedUpdate runs
            provider.updateConfig(env, "{\"concurrent\":true}", 1L);
          }
          return "{\"mine\":true}";
        }));
    long elapsedMs = System.currentTimeMillis() - startMs;

    assertEquals(2L, thrown.getActualVersion());
    assertEquals(1, mungerCalls.get(), "Expected zero retry iterations on CAS conflict");
    assertEquals(true, elapsedMs < 800,
        "Expected fast-fail without 1s retry sleep, elapsed=" + elapsedMs + "ms");
  }

  @Test
  public void localProviderModifyConfigWithVersionFailsFastOnInitialCreateRace() {
    LocalIotAccessProvider provider = new LocalIotAccessProvider(new IotAccess());
    Envelope env = new Envelope();
    env.deviceRegistryId = "ZZ-TRI-FECTA";
    env.deviceId = "LOCAL-CREATE-RACE-1";

    AtomicInteger mungerCalls = new AtomicInteger();
    long startMs = System.currentTimeMillis();
    ConfigConflictException thrown = assertThrows(ConfigConflictException.class,
        () -> provider.modifyConfigWithVersion(env, 0L, prev -> {
          if (mungerCalls.incrementAndGet() == 1) {
            // Simulate concurrent initial create advancing null -> 1 before checkedUpdate runs
            provider.updateConfig(env, "{\"first_writer\":true}", null);
          }
          return "{\"second_writer\":true}";
        }));
    long elapsedMs = System.currentTimeMillis() - startMs;

    assertEquals(1L, thrown.getActualVersion());
    assertEquals(1, mungerCalls.get(), "Expected zero retry iterations on initial-create conflict");
    assertEquals(true, elapsedMs < 800,
        "Expected fast-fail without 1s retry sleep, elapsed=" + elapsedMs + "ms");
    assertEquals("{\"first_writer\":true}",
        provider.fetchConfig(env.deviceRegistryId, env.deviceId).getValue());
  }
}
