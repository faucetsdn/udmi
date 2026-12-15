package com.google.daq.mqtt.sequencer.sequences;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.google.daq.mqtt.TestCommon;
import com.google.daq.mqtt.sequencer.SequenceBase;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import udmi.schema.BlobBlobsetConfig;
import udmi.schema.BlobBlobsetConfig.BlobPhase;
import udmi.schema.BlobBlobsetState;
import udmi.schema.BlobsetConfig;
import udmi.schema.BlobsetState;
import udmi.schema.Config;
import udmi.schema.Entry;
import udmi.schema.ExecutionConfiguration;
import udmi.schema.State;

/**
 * Unit tests for {@link BlobsetSequences} redirect completion cleanup and fallback probe behavior.
 */
public class BlobsetSequencesTest {

  private ExecutionConfiguration savedExeConfig;

  /**
   * Saves and initializes static sequencer execution config for unit tests.
   */
  @Before
  public void setUpExeConfig() {
    savedExeConfig = SequenceBase.exeConfig;
    SequenceBase.exeConfig = TestCommon.testConfiguration();
    SequenceBase.exeConfig.device_id = TestCommon.DEVICE_ID;
  }

  /**
   * Restores static sequencer execution config after each unit test.
   */
  @After
  public void tearDownExeConfig() {
    SequenceBase.exeConfig = savedExeConfig;
  }

  @Test
  public void untilCompletedRedirectSkipsClearOtherConfigOnExpectedFailure() {
    RedirectHarness harness = new RedirectHarness();
    harness.setupRedirectState(BlobPhase.FINAL, new Entry());

    harness.sequences.untilCompletedRedirect(BlobPhase.FINAL, true);

    assertEquals(1, harness.untilTrueCalls);
    assertTrue(harness.lastPredicateResult);
    assertEquals(0, harness.mirrorCalls);
    assertEquals(0, harness.clearCalls);
  }

  @Test
  public void untilCompletedRedirectClearsOtherConfigOnFinalSuccess() {
    RedirectHarness harness = new RedirectHarness();
    harness.setupRedirectState(BlobPhase.FINAL, null);

    harness.sequences.untilCompletedRedirect(BlobPhase.FINAL, false);

    assertEquals(1, harness.untilTrueCalls);
    assertTrue(harness.lastPredicateResult);
    assertEquals(0, harness.mirrorCalls);
    assertEquals(1, harness.clearCalls);
  }

  @Test
  public void untilCompletedRedirectMirrorsWithoutClearingOnApply() {
    RedirectHarness harness = new RedirectHarness();
    harness.setupRedirectState(BlobPhase.APPLY, null);

    harness.sequences.untilCompletedRedirect(BlobPhase.APPLY, false);

    assertEquals(1, harness.untilTrueCalls);
    assertTrue(harness.lastPredicateResult);
    assertEquals(1, harness.mirrorCalls);
    assertEquals(0, harness.clearCalls);
  }

  @Test
  public void untilCompletedRedirectPredicateRejectsStatusMismatch() {
    RedirectHarness harness = new RedirectHarness();
    harness.setupRedirectState(BlobPhase.FINAL, null);

    harness.sequences.untilCompletedRedirect(BlobPhase.FINAL, true);

    assertEquals(1, harness.untilTrueCalls);
    assertFalse(harness.lastPredicateResult);
    assertEquals(0, harness.clearCalls);
  }

  @Test
  public void probeFailedAlternateRedirectMirrorsPrimaryBeforeDelay() {
    RedirectHarness harness = new RedirectHarness();

    harness.sequences.probeFailedAlternateRedirect();

    assertEquals(1, harness.mirrorCalls);
    assertEquals(0, harness.clearCalls);
    assertEquals(List.of("mirrorToOtherConfig", "waitUntil:alternate client connect delay"),
        harness.callLog);
  }

  @Test
  public void hasBackupStateUpdateMatchesOnlyFallbackStateUpdates() {
    RedirectHarness harness = new RedirectHarness();
    Map<String, Map<String, List<Map<String, Object>>>> captures = new HashMap<>();

    assertFalse(harness.sequences.hasBackupStateUpdate(null));
    assertFalse(harness.sequences.hasBackupStateUpdate(captures));

    Map<String, List<Map<String, Object>>> deviceCaptures = new HashMap<>();
    captures.put(TestCommon.DEVICE_ID, deviceCaptures);
    deviceCaptures.put("events_pointset",
        List.of(Map.of("message_envelope_source_key", "from-fallback-registry")));
    deviceCaptures.put(SequenceBase.STATE_UPDATE_MESSAGE_TYPE, List.of(new HashMap<>()));
    assertFalse(harness.sequences.hasBackupStateUpdate(captures));

    deviceCaptures.put(SequenceBase.STATE_UPDATE_MESSAGE_TYPE,
        List.of(Map.of("message_envelope_source_key", "from-fallback-registry")));
    assertTrue(harness.sequences.hasBackupStateUpdate(captures));
  }

  private static class RedirectHarness {

    int untilTrueCalls;
    int mirrorCalls;
    int clearCalls;
    boolean lastPredicateResult;
    final List<String> callLog = new ArrayList<>();
    final Config config = new Config();
    final State state = new State();

    final BlobsetSequences sequences = new BlobsetSequences() {
      {
        deviceConfig = config;
        deviceState = state;
      }

      @Override
      protected void untilTrue(String description, Supplier<Boolean> evaluator) {
        untilTrueCalls++;
        lastPredicateResult = Boolean.TRUE.equals(evaluator.get());
        callLog.add("untilTrue:" + description);
      }

      @Override
      protected void waitUntil(String description, Supplier<String> evaluator) {
        callLog.add("waitUntil:" + description);
      }

      @Override
      protected void mirrorToOtherConfig() {
        mirrorCalls++;
        callLog.add("mirrorToOtherConfig");
      }

      @Override
      protected void clearOtherConfig() {
        clearCalls++;
        callLog.add("clearOtherConfig");
      }
    };

    void setupRedirectState(BlobPhase phase, Entry status) {
      Date generation = new Date(1760699357000L);

      BlobBlobsetConfig blobConfig = new BlobBlobsetConfig();
      blobConfig.generation = generation;
      blobConfig.phase = phase;
      config.blobset = new BlobsetConfig();
      config.blobset.blobs = new HashMap<>();
      config.blobset.blobs.put(BlobsetSequences.IOT_BLOB_KEY, blobConfig);

      BlobBlobsetState blobState = new BlobBlobsetState();
      blobState.generation = generation;
      blobState.phase = phase;
      blobState.status = status;
      state.blobset = new BlobsetState();
      state.blobset.blobs = new HashMap<>();
      state.blobset.blobs.put(BlobsetSequences.IOT_BLOB_KEY, blobState);
    }
  }
}
