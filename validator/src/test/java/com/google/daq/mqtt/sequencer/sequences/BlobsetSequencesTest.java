package com.google.daq.mqtt.sequencer.sequences;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.google.bos.iot.core.proxy.IotReflectorClient;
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
import org.mockito.Mockito;
import udmi.schema.BlobBlobsetConfig;
import udmi.schema.BlobBlobsetConfig.BlobPhase;
import udmi.schema.BlobBlobsetState;
import udmi.schema.BlobsetConfig;
import udmi.schema.BlobsetState;
import udmi.schema.Config;
import udmi.schema.Entry;
import udmi.schema.ExecutionConfiguration;
import udmi.schema.State;
import udmi.schema.SystemConfig;
import udmi.schema.TestingSystemConfig;

/**
 * Unit tests for {@link BlobsetSequences} redirect completion cleanup gating.
 */
public class BlobsetSequencesTest {

  private static final String PRIMARY_REGISTRY = TestCommon.REGISTRY_ID;
  private static final String ALTERNATE_REGISTRY = TestCommon.ALT_REGISTRY;
  private static final Date GENERATION = new Date(1760699357000L);
  private static final Date OTHER_GENERATION = new Date(1760699358000L);

  private ExecutionConfiguration savedExeConfig;
  private String savedRegistryId;

  /**
   * Saves and initializes static sequencer state for unit tests.
   */
  @Before
  public void setUpExeConfig() {
    savedExeConfig = SequenceBase.exeConfig;
    SequenceBase.exeConfig = TestCommon.testConfiguration();
    SequenceBase.exeConfig.device_id = TestCommon.DEVICE_ID;
    savedRegistryId = RegistryAccess.getRegistryId();
    RegistryAccess.setRegistryId(PRIMARY_REGISTRY);
  }

  /**
   * Restores static sequencer state after each unit test.
   */
  @After
  public void tearDownExeConfig() {
    SequenceBase.exeConfig = savedExeConfig;
    RegistryAccess.setRegistryId(savedRegistryId);
  }

  @Test
  public void clearsOtherConfigOnErrorFreeFinalFromSelectedRegistry() {
    RedirectHarness harness = new RedirectHarness();
    harness.setupRedirectState(BlobPhase.FINAL, null, PRIMARY_REGISTRY);

    harness.sequences.untilCompletedRedirect(BlobPhase.FINAL, false);

    assertEquals(1, harness.untilTrueCalls);
    assertTrue(harness.lastPredicateResult);
    assertEquals(0, harness.mirrorCalls);
    assertEquals(1, harness.clearCalls);
  }

  @Test
  public void skipsClearOtherConfigOnFinalErrorStatus() {
    RedirectHarness harness = new RedirectHarness();
    harness.setupRedirectState(BlobPhase.FINAL, new Entry(), PRIMARY_REGISTRY);

    harness.sequences.untilCompletedRedirect(BlobPhase.FINAL, true);

    assertEquals(1, harness.untilTrueCalls);
    assertTrue(harness.lastPredicateResult);
    assertEquals(0, harness.clearCalls);
  }

  @Test
  public void skipsClearOtherConfigOnErrorStatusRegardlessOfCallerIntent() {
    // Even if a caller (incorrectly) does not expect failure, an observed error never clears.
    RedirectHarness harness = new RedirectHarness();
    harness.setupRedirectState(BlobPhase.FINAL, new Entry(), PRIMARY_REGISTRY);

    harness.sequences.untilCompletedRedirect(BlobPhase.FINAL, false);

    assertFalse(harness.lastPredicateResult);
    assertEquals(0, harness.clearCalls);
  }

  @Test
  public void skipsClearOtherConfigOnStateFromFallbackRegistry() {
    // Focus is on Primary, so an error-free FINAL state from Alternate is fallback (stray).
    RedirectHarness harness = new RedirectHarness();
    harness.setupRedirectState(BlobPhase.FINAL, null, ALTERNATE_REGISTRY);

    harness.sequences.untilCompletedRedirect(BlobPhase.FINAL, false);

    assertTrue(harness.lastPredicateResult);
    assertFalse(harness.sequences.isDeviceStateFromSelectedRegistryForTest());
    assertEquals(0, harness.clearCalls);
  }

  @Test
  public void skipsClearOtherConfigOnStateFromUnknownRegistry() {
    RedirectHarness harness = new RedirectHarness();
    harness.setupRedirectState(BlobPhase.FINAL, null, null);

    harness.sequences.untilCompletedRedirect(BlobPhase.FINAL, false);

    assertEquals(0, harness.clearCalls);
  }

  @Test
  public void redirectCompletionRequiresFinalPhaseAndCurrentGeneration() {
    RedirectHarness harness = new RedirectHarness();

    harness.setupRedirectState(BlobPhase.FINAL, null, PRIMARY_REGISTRY);
    assertTrue(harness.sequences.isRedirectCompletedOnSelectedRegistry());

    harness.setupRedirectState(BlobPhase.APPLY, null, PRIMARY_REGISTRY);
    assertFalse(harness.sequences.isRedirectCompletedOnSelectedRegistry());

    harness.setupRedirectState(BlobPhase.FINAL, null, PRIMARY_REGISTRY);
    harness.state.blobset.blobs.get(BlobsetSequences.IOT_BLOB_KEY).generation = OTHER_GENERATION;
    assertFalse(harness.sequences.isRedirectCompletedOnSelectedRegistry());

    harness.state.blobset = null;
    assertFalse(harness.sequences.isRedirectCompletedOnSelectedRegistry());
  }

  @Test
  public void selectedRegistryFollowsFocusWithoutChangingStateSource() {
    RedirectHarness harness = new RedirectHarness();
    harness.setupRedirectState(BlobPhase.FINAL, null, PRIMARY_REGISTRY);

    assertTrue(harness.sequences.isDeviceStateFromSelectedRegistryForTest());
    harness.sequences.withAlternateFocus(() ->
        assertFalse(harness.sequences.isDeviceStateFromSelectedRegistryForTest()));
    assertTrue(harness.sequences.isDeviceStateFromSelectedRegistryForTest());
  }

  @Test
  public void skipsClearOtherConfigUnderAlternateFocusForPrimaryState() {
    // The failure-mode on master: focus flipped to Alternate while the device stayed on Primary.
    RedirectHarness harness = new RedirectHarness();
    harness.setupRedirectState(BlobPhase.FINAL, null, PRIMARY_REGISTRY);

    harness.sequences.withAlternateFocus(
        () -> harness.sequences.untilCompletedRedirect(BlobPhase.FINAL, false));

    assertTrue(harness.lastPredicateResult);
    assertEquals(0, harness.clearCalls);
    assertTrue(harness.callLog.contains("debug:Redirect not completed, skipping Non-Selected "
        + "config clear: state from registry " + PRIMARY_REGISTRY
        + " (selected false), error status present false"));
  }

  @Test
  public void clearsOtherConfigUnderAlternateFocusForAlternateState() {
    // Positive redirect: error-free FINAL observed from Alternate while focused on Alternate.
    RedirectHarness harness = new RedirectHarness();
    harness.setupRedirectState(BlobPhase.FINAL, null, ALTERNATE_REGISTRY);

    harness.sequences.withAlternateFocus(
        () -> harness.sequences.untilCompletedRedirect(BlobPhase.FINAL, false));

    assertTrue(harness.lastPredicateResult);
    assertEquals(1, harness.clearCalls);
    assertTrue(harness.callLog.contains("debug:Redirect completed, clearing Non-Selected "
        + "config: state from registry " + ALTERNATE_REGISTRY
        + " (selected true), error status present false"));
  }

  @Test
  public void mirrorsWithoutClearingOnApply() {
    RedirectHarness harness = new RedirectHarness();
    harness.setupRedirectState(BlobPhase.APPLY, null, PRIMARY_REGISTRY);

    harness.sequences.untilCompletedRedirect(BlobPhase.APPLY, false);

    assertEquals(1, harness.untilTrueCalls);
    assertTrue(harness.lastPredicateResult);
    assertEquals(1, harness.mirrorCalls);
    assertEquals(0, harness.clearCalls);
  }

  @Test
  public void predicateRejectsStatusMismatch() {
    RedirectHarness harness = new RedirectHarness();
    harness.setupRedirectState(BlobPhase.FINAL, null, PRIMARY_REGISTRY);

    harness.sequences.untilCompletedRedirect(BlobPhase.FINAL, true);

    assertEquals(1, harness.untilTrueCalls);
    assertFalse(harness.lastPredicateResult);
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

  /**
   * Accessor for protected static sequencer state that is otherwise set during test setup.
   * Abstract so that the test runner does not try to execute the inherited sequence tests.
   */
  private abstract static class RegistryAccess extends BlobsetSequences {

    static String getRegistryId() {
      return registryId;
    }

    static void setRegistryId(String newRegistryId) {
      registryId = newRegistryId;
    }
  }

  /**
   * Test subclass that records cleanup calls instead of publishing configs. Abstract (instantiated
   * anonymously) so that the test runner does not try to execute the inherited sequence tests.
   */
  private abstract static class TestSequences extends BlobsetSequences {

    private final RedirectHarness harness;

    TestSequences(RedirectHarness harness) {
      this.harness = harness;
      deviceConfig = harness.config;
      deviceState = harness.state;
    }

    void setStateRegistry(String sourceRegistry) {
      deviceStateRegistryId = sourceRegistry;
    }

    boolean isDeviceStateFromSelectedRegistryForTest() {
      return isDeviceStateFromSelectedRegistry();
    }

    /**
     * Runs the action through the real withAlternateClient focus switch, using a mock client.
     */
    void withAlternateFocus(Runnable action) {
      IotReflectorClient savedAltClient = altClient;
      try {
        altClient = Mockito.mock(IotReflectorClient.class);
        deviceConfig.system = new SystemConfig();
        deviceConfig.system.testing = new TestingSystemConfig();
        withAlternateClient(action);
      } finally {
        altClient = savedAltClient;
      }
    }

    @Override
    protected void debug(String message) {
      harness.callLog.add("debug:" + message);
    }

    @Override
    protected void trace(String message) {
      harness.callLog.add("trace:" + message);
    }

    @Override
    protected void info(String message) {
      harness.callLog.add("info:" + message);
    }

    @Override
    protected void warning(String message) {
      harness.callLog.add("warning:" + message);
    }

    @Override
    protected void untilTrue(String description, Supplier<Boolean> evaluator) {
      harness.untilTrueCalls++;
      harness.lastPredicateResult = Boolean.TRUE.equals(evaluator.get());
      harness.callLog.add("untilTrue:" + description);
    }

    @Override
    protected void waitUntil(String description, Supplier<String> evaluator) {
      harness.callLog.add("waitUntil:" + description);
    }

    @Override
    protected void mirrorToOtherConfig() {
      harness.mirrorCalls++;
      harness.callLog.add("mirrorToOtherConfig");
    }

    @Override
    protected void clearOtherConfig() {
      harness.clearCalls++;
      harness.callLog.add("clearOtherConfig");
    }
  }

  private static class RedirectHarness {

    int untilTrueCalls;
    int mirrorCalls;
    int clearCalls;
    boolean lastPredicateResult;
    final List<String> callLog = new ArrayList<>();
    final Config config = new Config();
    final State state = new State();
    final TestSequences sequences = new TestSequences(this) { };

    void setupRedirectState(BlobPhase phase, Entry status, String sourceRegistry) {
      BlobBlobsetConfig blobConfig = new BlobBlobsetConfig();
      blobConfig.generation = GENERATION;
      blobConfig.phase = phase;
      config.blobset = new BlobsetConfig();
      config.blobset.blobs = new HashMap<>();
      config.blobset.blobs.put(BlobsetSequences.IOT_BLOB_KEY, blobConfig);

      BlobBlobsetState blobState = new BlobBlobsetState();
      blobState.generation = GENERATION;
      blobState.phase = phase;
      blobState.status = status;
      state.blobset = new BlobsetState();
      state.blobset.blobs = new HashMap<>();
      state.blobset.blobs.put(BlobsetSequences.IOT_BLOB_KEY, blobState);

      sequences.setStateRegistry(sourceRegistry);
    }
  }
}
