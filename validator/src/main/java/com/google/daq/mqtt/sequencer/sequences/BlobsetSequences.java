package com.google.daq.mqtt.sequencer.sequences;

import static com.google.common.base.Strings.isNullOrEmpty;
import static com.google.daq.mqtt.sequencer.sequences.BlobsetSequences.ExpectedLog.expectLog;
import static com.google.daq.mqtt.util.TimePeriodConstants.THREE_MINUTES_MS;
import static com.google.daq.mqtt.util.TimePeriodConstants.TWO_MINUTES_MS;
import static com.google.udmi.util.GeneralUtils.catchToNull;
import static com.google.udmi.util.GeneralUtils.encodeBase64;
import static com.google.udmi.util.GeneralUtils.ifNotNullGet;
import static com.google.udmi.util.GeneralUtils.ifTrueGet;
import static com.google.udmi.util.GeneralUtils.sha256;
import static com.google.udmi.util.JsonUtil.getNowInstant;
import static com.google.udmi.util.JsonUtil.isoConvert;
import static com.google.udmi.util.JsonUtil.stringify;
import static java.lang.String.format;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static udmi.schema.Bucket.ENDPOINT_CONFIG;
import static udmi.schema.Bucket.SYSTEM_MODE;
import static udmi.schema.Bucket.SYSTEM_SOFTWARE_UPDATES;
import static udmi.schema.Category.BLOBSET_BLOB_APPLY;
import static udmi.schema.Category.BLOBSET_BLOB_FETCH;
import static udmi.schema.Category.BLOBSET_BLOB_PARSE;
import static udmi.schema.Category.BLOBSET_BLOB_RECEIVE;
import static udmi.schema.FeatureDiscovery.FeatureStage.PREVIEW;

import com.google.daq.mqtt.sequencer.DefaultLogLevel;
import com.google.daq.mqtt.sequencer.Feature;
import com.google.daq.mqtt.sequencer.SequenceBase;
import com.google.daq.mqtt.sequencer.Summary;
import com.google.daq.mqtt.sequencer.ValidateSchema;
import com.google.daq.mqtt.sequencer.semantic.SemanticDate;
import com.google.daq.mqtt.sequencer.semantic.SemanticValue;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.junit.Before;
import org.junit.Test;
import udmi.schema.Auth_provider;
import udmi.schema.Basic;
import udmi.schema.BlobBlobsetConfig;
import udmi.schema.BlobBlobsetConfig.BlobPhase;
import udmi.schema.BlobBlobsetState;
import udmi.schema.BlobUpdateTestingModel;
import udmi.schema.BlobsetConfig;
import udmi.schema.BlobsetConfig.SystemBlobsets;
import udmi.schema.EndpointConfiguration;
import udmi.schema.EndpointConfiguration.Protocol;
import udmi.schema.EndpointConfiguration.Transport;
import udmi.schema.Entry;
import udmi.schema.Envelope.SubFolder;
import udmi.schema.IotAccess.IotProvider;
import udmi.schema.Level;
import udmi.schema.Operation.SystemMode;

/**
 * Validation tests for instances that involve blobset config messages.
 */
public class BlobsetSequences extends SequenceBase {



  public static final String JSON_MIME_TYPE = "application/json";
  public static final String DATA_URL_FORMAT = "data:%s;base64,%s";
  public static final String IOT_BLOB_KEY = SystemBlobsets.IOT_ENDPOINT_CONFIG.value();
  private static final String IOT_CORE_CLIENT_ID_FMT =
      "projects/%s/locations/%s/registries/%s/devices/%s";
  private static final String LOCAL_CLIENT_ID_FMT = "/r/%s/d/%s";
  private static final String BOGUS_ENDPOINT_HOSTNAME = "twiddily.fiddily.fog";
  public static final String BOGUS_REGISTRY = "BOGUS_REGISTRY";
  private static final Duration INVALID_REDIRECT_QUIET_PERIOD = Duration.ofSeconds(10);

  private static boolean isMqttProvider() {
    return exeConfig.iot_provider == IotProvider.MQTT;
  }

  @Override
  public void setUp() {
    ifTrueSkipTest(catchToFalse(() -> !isNullOrEmpty(deviceMetadata.gateway.gateway_id)),
        "No blobset check for proxy device");
    super.setUp();
  }

  @Before
  public void setupExpectedParameters() {
    allowDeviceStateChange("blobset");
  }

  private static String generateEndpointConfigClientId(String registryId) {
    return isMqttProvider() ? format(LOCAL_CLIENT_ID_FMT, registryId, getDeviceId())
        : format(IOT_CORE_CLIENT_ID_FMT, projectId, cloudRegion, registryId, getDeviceId());
  }

  private static String endpointConfigPayload(String hostname, String registryId) {
    EndpointConfiguration endpointConfiguration = new EndpointConfiguration();
    endpointConfiguration.protocol = Protocol.MQTT;
    endpointConfiguration.hostname = hostname;
    endpointConfiguration.port = getAlternateEndpointPort();
    endpointConfiguration.client_id = generateEndpointConfigClientId(registryId);
    if (isMqttProvider()) {
      endpointConfiguration.topic_prefix = endpointConfiguration.client_id;
      endpointConfiguration.transport = Transport.SSL;
      Auth_provider authProvider = new Auth_provider();
      endpointConfiguration.auth_provider = authProvider;
      authProvider.basic = new Basic();
      authProvider.basic.username = endpointConfiguration.client_id;
      authProvider.basic.password = siteModel.getDevicePassword(getDeviceId());
    }
    return stringify(endpointConfiguration);
  }

  private void untilClearedRedirect() {
    deviceConfig.blobset.blobs.remove(IOT_BLOB_KEY);
    untilTrue("endpoint config blobset state not defined",
        () -> deviceState.blobset == null || deviceState.blobset.blobs.get(IOT_BLOB_KEY) == null);
  }

  private void untilSuccessfulRedirect(BlobPhase blobPhase) {
    untilCompletedRedirect(blobPhase, false);
  }

  void untilCompletedRedirect(BlobPhase blobPhase, boolean expectFailure) {
    // This case is tracking the initial apply of a redirect, so it sets up the mirror config.
    if (blobPhase == BlobPhase.APPLY) {
      mirrorToOtherConfig();
    }
    String prefix = ifTrueGet(expectFailure, "not ", "");
    untilTrue(format("blobset phase is %s and stateStatus is %snull", blobPhase, prefix), () -> {
      BlobBlobsetState blobBlobsetState = deviceState.blobset.blobs.get(IOT_BLOB_KEY);
      BlobBlobsetConfig blobBlobsetConfig = deviceConfig.blobset.blobs.get(IOT_BLOB_KEY);
      // Successful reconnect sends a state message with empty Entry, error will have status.
      boolean statusError = blobBlobsetState.status != null;
      return blobPhase.equals(blobBlobsetState.phase)
          && blobBlobsetConfig.generation.equals(blobBlobsetState.generation)
          && statusError == expectFailure;
    });

    // Clear out the Non-Selected config only on an observed, error-free completion reported by the
    // Selected registry itself. Caller intent (expectFailure) is deliberately not used here, so no
    // failure (expected or not) and no state from the Non-Selected registry can wipe a live config.
    if (blobPhase == BlobPhase.FINAL) {
      String outcome = format("state from registry %s (selected %s), error status present %s",
          deviceStateRegistryId, isDeviceStateFromSelectedRegistry(),
          ifNotNullGet(redirectBlobState(), blobState -> blobState.status != null));
      if (isRedirectCompletedOnSelectedRegistry()) {
        debug("Redirect completed, clearing Non-Selected config: " + outcome);
        clearOtherConfig();
      } else {
        debug("Redirect not completed, skipping Non-Selected config clear: " + outcome);
      }
    }
  }

  private BlobBlobsetState redirectBlobState() {
    return ifNotNullGet(catchToNull(() -> deviceState.blobset.blobs),
        blobs -> blobs.get(IOT_BLOB_KEY));
  }

  /**
   * Checks that the current endpoint redirect was observed to complete successfully: the accepted
   * device state is at FINAL phase for the current config generation, has no error status, and was
   * received from the Selected registry (not marked as from the fallback registry).
   */
  boolean isRedirectCompletedOnSelectedRegistry() {
    BlobBlobsetState finalState = redirectBlobState();
    BlobBlobsetConfig finalConfig = ifNotNullGet(catchToNull(() -> deviceConfig.blobset.blobs),
        blobs -> blobs.get(IOT_BLOB_KEY));
    return finalState != null
        && finalConfig != null
        && BlobPhase.FINAL.equals(finalState.phase)
        && finalState.status == null
        && Objects.equals(finalConfig.generation, finalState.generation)
        && isDeviceStateFromSelectedRegistry();
  }

  private void untilErrorReported() {
    untilTrue("blobset entry config status is error", () -> {
      BlobBlobsetState blobBlobsetState = deviceState.blobset.blobs.get(IOT_BLOB_KEY);
      BlobBlobsetConfig blobBlobsetConfig = deviceConfig.blobset.blobs.get(IOT_BLOB_KEY);
      return blobBlobsetConfig.generation.equals(blobBlobsetState.generation)
          && blobBlobsetState.phase.equals(BlobPhase.FINAL)
          && blobBlobsetState.status.category.equals(BLOBSET_BLOB_APPLY)
          && blobBlobsetState.status.level == Level.ERROR.value();
    });
  }

  private void setDeviceConfigEndpointBlob(String hostname, String registryId, boolean badHash) {
    deviceConfig.blobset = getEndpointRedirectBlobset(hostname, registryId, badHash);
    debug("blobset config", stringify(deviceConfig.blobset));
  }

  public static BlobsetConfig getEndpointReturnBlobset() {
    return getEndpointRedirectBlobset(getAlternateEndpointHostname(), registryId, false);
  }

  private static BlobsetConfig getEndpointRedirectBlobset(String hostname, String registryId,
      boolean badHash) {
    String payload = endpointConfigPayload(hostname, registryId);
    BlobBlobsetConfig config = makeEndpointConfigBlob(payload, badHash);
    BlobsetConfig blobset = new BlobsetConfig();
    blobset.blobs = new HashMap<>();
    blobset.blobs.put(IOT_BLOB_KEY, config);
    return blobset;
  }

  private static BlobBlobsetConfig makeEndpointConfigBlob(String payload, boolean badHash) {
    BlobBlobsetConfig config = new BlobBlobsetConfig();
    config.url = SemanticValue.describe("endpoint data", generateEndpointConfigDataUrl(payload));
    config.phase = BlobPhase.FINAL;
    config.generation = SemanticDate.describe("blob generation", new Date());
    String description = badHash ? "invalid blob data hash" : "blob data hash";
    config.sha256 = SemanticValue.describe(description,
        badHash ? sha256(payload + "X") : sha256(payload));
    return config;
  }

  private static String generateEndpointConfigDataUrl(String payload) {
    return format(DATA_URL_FORMAT, JSON_MIME_TYPE, encodeBase64(payload));
  }

  @Feature(stage = PREVIEW, bucket = ENDPOINT_CONFIG)
  @Summary("Push endpoint config message to device that results in a connection error.")
  @Test(timeout = TWO_MINUTES_MS) // TODO Is this enough? Does a client try X times?
  public void endpoint_connection_error() {
    setDeviceConfigEndpointBlob(BOGUS_ENDPOINT_HOSTNAME, registryId, false);
    untilErrorReported();
    untilClearedRedirect();
  }

  @Feature(stage = PREVIEW, bucket = ENDPOINT_CONFIG)
  @Summary("Check repeated endpoint with same information gets retried.")
  @Test(timeout = TWO_MINUTES_MS)
  public void endpoint_connection_retry() {
    setDeviceConfigEndpointBlob(BOGUS_ENDPOINT_HOSTNAME, registryId, false);
    final Date savedGeneration = deviceConfig.blobset.blobs.get(IOT_BLOB_KEY).generation;
    untilErrorReported();
    setDeviceConfigEndpointBlob(BOGUS_ENDPOINT_HOSTNAME, registryId, false);
    // Semantically this is a different date; manually update for change-detection purposes.
    deviceConfig.blobset.blobs.get(IOT_BLOB_KEY).generation = SemanticDate.describe(
        "new generation", new Date());
    assertNotEquals("config generation", savedGeneration,
        deviceConfig.blobset.blobs.get(IOT_BLOB_KEY).generation);
    untilErrorReported();
    untilClearedRedirect();
  }

  @Feature(stage = PREVIEW, bucket = ENDPOINT_CONFIG)
  @Summary("Check a successful reconnect to the same endpoint.")
  @Test(timeout = TWO_MINUTES_MS)
  public void endpoint_connection_success_reconnect() {
    setDeviceConfigEndpointBlob(getAlternateEndpointHostname(), registryId, false);
    untilSuccessfulRedirect(BlobPhase.FINAL);
    untilClearedRedirect();
  }

  @Feature(stage = PREVIEW, bucket = ENDPOINT_CONFIG)
  @Summary("Failed connection because of bad hash.")
  @ValidateSchema(SubFolder.BLOBSET)
  @Test(timeout = TWO_MINUTES_MS)
  public void endpoint_connection_bad_hash() {
    setDeviceConfigEndpointBlob(getAlternateEndpointHostname(), registryId, true);
    untilTrue("blobset status is ERROR", () -> {
      BlobBlobsetState blobBlobsetState = deviceState.blobset.blobs.get(IOT_BLOB_KEY);
      BlobBlobsetConfig blobBlobsetConfig = deviceConfig.blobset.blobs.get(IOT_BLOB_KEY);
      // Successful reconnect sends a state message with empty Entry.
      Entry blobStateStatus = blobBlobsetState.status;
      return BlobPhase.FINAL.equals(blobBlobsetState.phase)
          && blobBlobsetConfig.generation.equals(blobBlobsetState.generation)
          && blobStateStatus.category.equals(BLOBSET_BLOB_APPLY)
          && blobStateStatus.level == Level.ERROR.value();
    });
  }

  boolean hasBackupStateUpdate(
      Map<String, ? extends Map<String, List<Map<String, Object>>>> captureMaps) {
    List<Map<String, Object>> stateUpdates = ifNotNullGet(
        ifNotNullGet(captureMaps, maps -> maps.get(getDeviceId())),
        map -> map.get(STATE_UPDATE_MESSAGE_TYPE));
    return ifNotNullGet(stateUpdates, updates -> updates.stream().anyMatch(this::isBackupSource),
        false);
  }

  @Feature(stage = PREVIEW, bucket = ENDPOINT_CONFIG)
  @Summary("Failed connection never uses alternate registry.")
  @ValidateSchema(SubFolder.BLOBSET)
  @Test(timeout = TWO_MINUTES_MS)
  public void endpoint_connection_bad_alternate() {
    HashMap<String, CaptureMap> capture = check_endpoint_connection_success(false, true);
    assertFalse("found alternate state update", hasBackupStateUpdate(capture));
  }

  @Test(timeout = TWO_MINUTES_MS)
  @Feature(stage = PREVIEW, bucket = ENDPOINT_CONFIG)
  @Summary("Check connection to an alternate project.")
  public void endpoint_connection_success_alternate() {
    HashMap<String, CaptureMap> capture = check_endpoint_connection_success(false, false);
    assertFalse("found backup state update", hasBackupStateUpdate(capture));
  }

  @Test(timeout = THREE_MINUTES_MS)
  @Feature(stage = PREVIEW, bucket = ENDPOINT_CONFIG)
  public void endpoint_redirect_and_restart() {
    check_endpoint_connection_success(true, false);
  }

  @Test(timeout = TWO_MINUTES_MS)
  @Feature(stage = PREVIEW, bucket = ENDPOINT_CONFIG)
  public void endpoint_failure_and_restart() {
    setDeviceConfigEndpointBlob(BOGUS_ENDPOINT_HOSTNAME, registryId, false);
    untilErrorReported();
    check_system_restart();
    untilClearedRedirect();
  }

  private HashMap<String, CaptureMap> check_endpoint_connection_success(boolean doRestart,
      boolean useInvalidRegistry) {
    // Phase one: initiate connection to alternate registry.
    waitUntil("initial last_config matches config timestamp", this::lastConfigUpdated);

    String useRegistry = useInvalidRegistry ? BOGUS_REGISTRY : altRegistry;
    setDeviceConfigEndpointBlob(getAlternateEndpointHostname(), useRegistry, false);

    BlobPhase endPhase = useInvalidRegistry ? BlobPhase.FINAL : BlobPhase.APPLY;
    untilCompletedRedirect(endPhase, useInvalidRegistry);

    // Flush now to only preserve messages during the following observation interval.
    flushCapturedMessages();

    final HashMap<String, CaptureMap> messages;
    if (useInvalidRegistry) {
      // Phase two (negative): the redirect failed and the device stays on Primary, so Sequencer
      // stays focused on Primary (never switching to the alternate client). Any state traffic
      // seen on the Alternate registry during this window is captured as stray (backup).
      waitDuration("invalid redirect quiet period", INVALID_REDIRECT_QUIET_PERIOD);
      messages = flushCapturedMessages();
      // Phase three (negative): explicitly redirect back to the Primary registry to restore.
      setDeviceConfigEndpointBlob(getAlternateEndpointHostname(), registryId, false);
    } else {
      withAlternateClient(() -> verifyAlternateRedirect(doRestart));
      messages = flushCapturedMessages();
    }

    // Phase four: verify restoration of initial registry connection.
    whileDoing("restoring main connection", () -> {
      untilSuccessfulRedirect(BlobPhase.FINAL);
      waitUntil("restored last_config matches config timestamp", this::lastConfigUpdated);
      untilClearedRedirect();
    });

    return messages;
  }

  private void verifyAlternateRedirect(boolean doRestart) {
    // Phase two: verify connection to alternate registry.
    untilSuccessfulRedirect(BlobPhase.FINAL);

    waitUntil("alternate last_config matches config timestamp", this::lastConfigUpdated);
    untilClearedRedirect();

    if (doRestart) {
      // Phase two.five: restart the system to make sure the change sticks.
      check_system_restart();
    }

    // Phase three: initiate connection back to initial registry.
    // Phase 3/4 test the same thing as phase 1/2, included to restore system to initial state.
    setDeviceConfigEndpointBlob(getAlternateEndpointHostname(), registryId, false);
    untilSuccessfulRedirect(BlobPhase.APPLY);
  }

  private void waitDuration(String reason, Duration duration) {
    Instant endTime = getNowInstant().plus(duration);
    String waitingMessage = "waiting until " + isoConvert(endTime);
    waitUntil(reason, () -> ifTrueGet(getNowInstant().isBefore(endTime), waitingMessage));
  }

  @Test
  @Summary("Restart and connect to same endpoint and expect it returns.")
  @Feature(stage = PREVIEW, bucket = SYSTEM_MODE)
  public void system_mode_restart() {
    check_system_restart();
  }

  private void check_system_restart() {
    allowDeviceStateChange("system.operation.");

    // Prepare for the restart.
    final Date dateZero = new Date(0);
    untilTrue("last_start is not zero",
        () -> deviceState.system.operation.last_start.after(dateZero));

    final Integer initialCount = deviceState.system.operation.restart_count;
    checkThat("initial count is greater than 0", () -> initialCount > 0);

    deviceConfig.system.operation.mode = SystemMode.ACTIVE;

    untilTrue("system mode is ACTIVE",
        () -> deviceState.system.operation.mode.equals(SystemMode.ACTIVE));

    final Date last_config = deviceState.system.last_config;
    final Date last_start = deviceConfig.system.operation.last_start;

    // Send the restart mode.
    deviceConfig.system.operation.mode = SystemMode.RESTART;

    // Wait for the device to go through the correct states as it restarts.
    untilTrue("system mode is INITIAL",
        () -> deviceState.system.operation.mode.equals(SystemMode.INITIAL));

    checkThat("restart count increased by one",
        () -> deviceState.system.operation.restart_count == initialCount + 1);

    deviceConfig.system.operation.mode = SystemMode.ACTIVE;

    untilTrue("system mode is ACTIVE",
        () -> deviceState.system.operation.mode.equals(SystemMode.ACTIVE));

    // Capture error from last_start unexpectedly changing due to restart condition.
    try {
      untilTrue("last_config is newer than previous last_config before abort",
          () -> deviceState.system.last_config.after(last_config));
    } catch (AbortMessageLoop e) {
      info("Squelching aborted message loop: " + e.getMessage());
    }

    untilTrue("last_config is newer than previous last_config after abort",
        () -> deviceState.system.last_config.after(last_config));

    untilTrue("last_start is newer than previous last_start",
        () -> deviceConfig.system.operation.last_start.after(last_start));
  }

  private BlobUpdateTestingModel getUpdateTarget(String targetType) {
    ifTrueSkipTest(
        deviceMetadata.testing == null || deviceMetadata.testing.blob_update_targets == null,
        "No blob update targets defined in metadata");
    BlobUpdateTestingModel target = deviceMetadata.testing.blob_update_targets.get(targetType);
    ifNullSkipTest(target, "No blob update target defined for type '" + targetType + "'");
    return target;
  }

  private void setDeviceConfigSoftwareBlob(String blobName, String url, String sha256) {
    BlobBlobsetConfig config = new BlobBlobsetConfig();
    config.url = SemanticValue.describe("software data", url);
    config.phase = BlobPhase.FINAL;
    config.generation = SemanticDate.describe("blob generation", new Date());
    config.sha256 = SemanticValue.describe("blob data hash", sha256);

    BlobsetConfig blobset = new BlobsetConfig();
    blobset.blobs = new HashMap<>();
    blobset.blobs.put(blobName, config);
    deviceConfig.blobset = blobset;
  }

  private String executeBlobUpdate(BlobUpdateTestingModel target, ExpectedLog... expectedLogs) {
    String blobName = target.blob_name;
    String url = target.url;
    String sha256 = target.sha256;

    setDeviceConfigSoftwareBlob(blobName, url, sha256);
    updateConfig("trigger blob update for " + blobName);

    for (ExpectedLog expectation : expectedLogs) {
      expectation.level().ifPresentOrElse(
          level -> waitForLog(expectation.category(), level),
          ()  -> waitForLog(expectation.category())
      );
    }

    untilTrue(blobName + " phase transitions", () -> {
      BlobBlobsetState blobBlobsetState = deviceState.blobset.blobs.get(blobName);
      return blobBlobsetState != null && (BlobPhase.APPLY.equals(blobBlobsetState.phase)
          || BlobPhase.FINAL.equals(blobBlobsetState.phase));
    });

    untilTrue(blobName + " phase is FINAL", () -> {
      BlobBlobsetState blobBlobsetState = deviceState.blobset.blobs.get(blobName);
      return blobBlobsetState != null && BlobPhase.FINAL.equals(blobBlobsetState.phase);
    });

    return blobName;
  }

  /**
   * Expected log category with (optional) level.
   */
  public record ExpectedLog(String category, Optional<Level> level) {

    public static ExpectedLog expectLog(String category) {
      return new ExpectedLog(category, Optional.empty());
    }

    public static ExpectedLog expectLog(String category, Level level) {
      return new ExpectedLog(category, Optional.of(level));
    }
  }

  private void verifyBlobUpdateSequence(BlobUpdateTestingModel target, boolean expectSuccess,
      ExpectedLog... expectedLogs) {
    info(format("Testing blob update for blob key %s, version %s", target.blob_name,
        target.version));

    String blobName = executeBlobUpdate(target, expectedLogs);

    BlobBlobsetState blobBlobsetState = deviceState.blobset.blobs.get(blobName);

    if (expectSuccess) {
      checkThat(blobName + " state is success", () -> blobBlobsetState.status == null);
      checkThat(blobName + " software version reflects update", () -> {
        String softwareVersion = deviceState.system.software.get(blobName);
        return target.version.equals(softwareVersion);
      });
    } else {
      checkThat(blobName + " state indicates error", () ->
          blobBlobsetState.status != null && blobBlobsetState.status.level >= Level.ERROR.value());
    }
  }

  private void verifyBlobUpdateSequence(String targetType, boolean expectSuccess,
      ExpectedLog... expectedLogs) {
    verifyBlobUpdateSequence(getUpdateTarget(targetType), expectSuccess, expectedLogs);
  }

  @Test(timeout = TWO_MINUTES_MS)
  @Feature(stage = PREVIEW, bucket = SYSTEM_SOFTWARE_UPDATES)
  @Summary("Validates a successful blob update where the device fetches, applies, "
      + "and reports the new version.")
  @DefaultLogLevel(Level.DEBUG)
  public void blob_update_success() {
    verifyBlobUpdateSequence("success", true,
        expectLog(BLOBSET_BLOB_RECEIVE),
        expectLog(BLOBSET_BLOB_FETCH),
        expectLog(BLOBSET_BLOB_APPLY));
  }

  @Test(timeout = TWO_MINUTES_MS)
  @Feature(stage = PREVIEW, bucket = SYSTEM_SOFTWARE_UPDATES)
  @Summary("Validates tamper protection by providing a valid URL but an incorrect SHA-256 hash.")
  @DefaultLogLevel(Level.DEBUG)
  public void blob_update_invalid_hash() {
    verifyBlobUpdateSequence("fail_hash", false,
        expectLog(BLOBSET_BLOB_RECEIVE),
        expectLog(BLOBSET_BLOB_FETCH),
        expectLog(BLOBSET_BLOB_PARSE, Level.ERROR));
  }

  @Test(timeout = TWO_MINUTES_MS)
  @Feature(stage = PREVIEW, bucket = SYSTEM_SOFTWARE_UPDATES)
  @Summary("Validates network resilience by providing an unreachable or 404 URL.")
  @DefaultLogLevel(Level.DEBUG)
  public void blob_update_unreachable_url() {
    verifyBlobUpdateSequence("fail_fetch", false,
        expectLog(BLOBSET_BLOB_RECEIVE),
        expectLog(BLOBSET_BLOB_FETCH),
        expectLog(BLOBSET_BLOB_FETCH, Level.ERROR));
  }

  @Test(timeout = TWO_MINUTES_MS)
  @Feature(stage = PREVIEW, bucket = SYSTEM_SOFTWARE_UPDATES)
  @Summary("Validates format and signature checking by providing a dummy payload.")
  @DefaultLogLevel(Level.DEBUG)
  public void blob_update_invalid_payload() {
    verifyBlobUpdateSequence("fail_parse", false,
        expectLog(BLOBSET_BLOB_RECEIVE),
        expectLog(BLOBSET_BLOB_FETCH),
        expectLog(BLOBSET_BLOB_PARSE, Level.ERROR));
  }

  @Test(timeout = TWO_MINUTES_MS)
  @Feature(stage = PREVIEW, bucket = SYSTEM_SOFTWARE_UPDATES)
  @Summary("Validates reporting of incompatibility for a blob update.")
  @DefaultLogLevel(Level.DEBUG)
  public void blob_update_incompatible() {
    verifyBlobUpdateSequence("fail_incompatible", false,
        expectLog(BLOBSET_BLOB_RECEIVE),
        expectLog(BLOBSET_BLOB_FETCH),
        expectLog(BLOBSET_BLOB_PARSE, Level.ERROR));
  }

  @Test(timeout = TWO_MINUTES_MS)
  @Feature(stage = PREVIEW, bucket = SYSTEM_SOFTWARE_UPDATES)
  @Summary("Validates reporting of an oversized payload fetch failure.")
  @DefaultLogLevel(Level.DEBUG)
  public void blob_update_oversize() {
    verifyBlobUpdateSequence("fail_oversize", false,
        expectLog(BLOBSET_BLOB_RECEIVE),
        expectLog(BLOBSET_BLOB_FETCH),
        expectLog(BLOBSET_BLOB_FETCH, Level.ERROR));
  }


  @Test(timeout = TWO_MINUTES_MS)
  @Feature(stage = PREVIEW, bucket = SYSTEM_SOFTWARE_UPDATES)
  @Summary("Validates that a previously applied blob config is not reapplied.")
  @DefaultLogLevel(Level.DEBUG)
  public void blob_update_idempotency() {
    // Standard successful update
    verifyBlobUpdateSequence("success", true,
        expectLog(BLOBSET_BLOB_RECEIVE),
        expectLog(BLOBSET_BLOB_FETCH),
        expectLog(BLOBSET_BLOB_APPLY)
    );

    // Resend the exact same config
    final BlobUpdateTestingModel target = getUpdateTarget("success");
    updateConfig("trigger redundant update to check for idempotency");

    sleepFor("waiting for device to process update", Duration.ofSeconds(10));

    // No new lifecycle logs should have been emitted
    checkWasNotLogged(BLOBSET_BLOB_RECEIVE, Level.DEBUG);
    checkWasNotLogged(BLOBSET_BLOB_FETCH, Level.DEBUG);
    checkWasNotLogged(BLOBSET_BLOB_APPLY, Level.INFO);

    untilTrue(target.blob_name + " phase is FINAL", () -> {
      BlobBlobsetState blobState = deviceState.blobset.blobs.get(target.blob_name);
      return blobState != null && BlobPhase.FINAL.equals(blobState.phase);
    });
  }

}
