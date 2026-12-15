package com.google.daq.mqtt.sequencer.sequences;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Date;
import java.util.HashMap;
import java.util.function.Supplier;
import org.junit.Test;
import udmi.schema.BlobBlobsetConfig;
import udmi.schema.BlobBlobsetConfig.BlobPhase;
import udmi.schema.BlobBlobsetState;
import udmi.schema.BlobsetConfig;
import udmi.schema.BlobsetState;
import udmi.schema.Config;
import udmi.schema.Entry;
import udmi.schema.State;

/**
 * Unit tests for {@link BlobsetSequences} redirect completion cleanup behavior.
 */
public class BlobsetSequencesTest {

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

  private static class RedirectHarness {

    int untilTrueCalls;
    int mirrorCalls;
    int clearCalls;
    boolean lastPredicateResult;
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
      }

      @Override
      protected void mirrorToOtherConfig() {
        mirrorCalls++;
      }

      @Override
      protected void clearOtherConfig() {
        clearCalls++;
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
