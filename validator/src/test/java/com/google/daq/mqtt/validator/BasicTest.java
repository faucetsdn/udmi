package com.google.daq.mqtt.validator;

import static com.google.udmi.util.Common.DEVICE_ID_KEY;
import static com.google.udmi.util.Common.TIMESTAMP_KEY;
import static com.google.udmi.util.JsonUtil.getInstant;
import static com.google.udmi.util.JsonUtil.isoConvert;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static udmi.schema.Level.INFO;

import com.google.common.collect.ImmutableList;
import com.google.daq.mqtt.TestCommon;
import com.google.daq.mqtt.validator.Validator.MessageBundle;
import com.google.udmi.util.SiteModel;
import java.time.Instant;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.Test;
import udmi.schema.Category;
import udmi.schema.CloudModel;
import udmi.schema.CloudModel.ModelOperation;
import udmi.schema.Config;
import udmi.schema.DeviceValidationEvents;
import udmi.schema.DiscoveryEvents;
import udmi.schema.Entry;
import udmi.schema.Level;
import udmi.schema.Metadata;
import udmi.schema.PointPointsetEvents;
import udmi.schema.PointsetEvents;
import udmi.schema.PointsetState;
import udmi.schema.PointsetSummary;
import udmi.schema.State;
import udmi.schema.SystemModel;
import udmi.schema.SystemState;
import udmi.schema.UufiControl;
import udmi.schema.UufiControlBlock;
import udmi.schema.ValidationEvents;
import udmi.schema.ValidationState;

/**
 * Unit test suite for the validator.
 */
public class BasicTest extends TestBase {

  private static final String EVENTS_SUBTYPE = "events";
  private static final String CONFIG_SUBTYPE = "config";
  private static final String STATE_SUBTYPE = "state";
  private static final String MODEL_SUBTYPE = "model";
  private static final String POINTSET_SUBFOLDER = "pointset";
  private static final String DISCOVERY_SUBFOLDER = "discovery";
  private static final String UPDATE_SUBFOLDER = "update";
  private static final List<String> TEST_ARGS = ImmutableList.of(
      "-n",
      "-p", SiteModel.MOCK_PROJECT,
      "-a", TestCommon.SCHEMA_SPEC,
      "-s", TestCommon.SITE_DIR);
  private static final String FLUX_READING = "FLUX_READING";
  private static final long TWO_SECONDS_MS = 1000 * 2;
  private final Validator validator = new Validator(TEST_ARGS).prepForMock();

  @Test
  public void emptySystemBlock() {
    Validator.MessageBundle bundle = getMessageBundle(EVENTS_SUBTYPE, POINTSET_SUBFOLDER,
        new PointsetEvents());
    bundle.message.remove("system");
    validator.validateMessage(bundle);
    ValidationState report = getValidationReport();
    assertEquals("One error summary", 1, report.summary.error_devices.size());
  }

  @Test
  public void emptyPointsetEvents() {
    MessageBundle bundle = getMessageBundle(EVENTS_SUBTYPE, POINTSET_SUBFOLDER,
        new PointsetEvents());
    validator.validateMessage(bundle);
    ValidationState report = getValidationReport();
    assertEquals("One error summary", 1, report.summary.error_devices.size());
  }

  @Test
  public void validPointsetEvents() {
    PointsetEvents messageObject = basePointsetEvents();
    MessageBundle bundle = getMessageBundle(EVENTS_SUBTYPE, POINTSET_SUBFOLDER, messageObject);
    validator.validateMessage(bundle);
    ValidationState report = getValidationReport();
    assertEquals("No error devices", 0, report.summary.error_devices.size());
    DeviceValidationEvents deviceValidationEvents = report.devices.get(TestCommon.DEVICE_ID);
    assertEquals("report status level", (Object) INFO.value(),
        deviceValidationEvents.status.level);
    String expected = isoConvert(messageObject.timestamp);
    String lastSeen = isoConvert(deviceValidationEvents.last_seen);
    assertEquals("status last_seen", expected, lastSeen);
  }

  @Test
  public void numericStringPointsetEvents() {
    PointsetEvents messageObject = basePointsetEvents();
    messageObject.points.get(FILTER_DIFFERENTIAL_PRESSURE_SETPOINT).present_value = "20.0";
    MessageBundle bundle = getMessageBundle(EVENTS_SUBTYPE, POINTSET_SUBFOLDER, messageObject);
    validator.validateMessage(bundle);
    ValidationState report = getValidationReport();
    assertEquals("One error devices", 1, report.summary.error_devices.size());
  }

  @Test
  public void invalidMultistatePointsetEvents() {
    PointsetEvents messageObject = basePointsetEvents();
    messageObject.points.get(SUPPLY_FAN_RUN_STATUS).present_value = "ON";
    MessageBundle bundle = getMessageBundle(EVENTS_SUBTYPE, POINTSET_SUBFOLDER, messageObject);
    validator.validateMessage(bundle);
    ValidationState report = getValidationReport();
    assertEquals("One error devices", 1, report.summary.error_devices.size());
  }

  @Test
  public void invalidBinaryPointsetEvents() {
    PointsetEvents messageObject = basePointsetEvents();
    messageObject.points.get(FILTER_ALARM_PRESSURE_STATUS).present_value = "true";
    MessageBundle bundle = getMessageBundle(EVENTS_SUBTYPE, POINTSET_SUBFOLDER, messageObject);
    validator.validateMessage(bundle);
    ValidationState report = getValidationReport();
    assertEquals("One error devices", 1, report.summary.error_devices.size());
  }

  @Test
  public void invalidStringPointsetEvents() {
    PointsetEvents messageObject = basePointsetEvents();
    messageObject.points.get(ACTIVE_FAULT_CODE).present_value = 404;
    MessageBundle bundle = getMessageBundle(EVENTS_SUBTYPE, POINTSET_SUBFOLDER, messageObject);
    validator.validateMessage(bundle);
    ValidationState report = getValidationReport();
    assertEquals("One error devices", 1, report.summary.error_devices.size());
  }

  @Test
  public void missingPointsetEvents() {
    PointsetEvents messageObject = basePointsetEvents();
    messageObject.points.remove(FILTER_ALARM_PRESSURE_STATUS);
    MessageBundle bundle = getMessageBundle(EVENTS_SUBTYPE, POINTSET_SUBFOLDER, messageObject);
    validator.validateMessage(bundle);
    ValidationState report = getValidationReport();
    assertEquals("One error devices", 1, report.summary.error_devices.size());
    ValidationEvents result = getValidationResult(TestCommon.DEVICE_ID, EVENTS_SUBTYPE,
        POINTSET_SUBFOLDER);
    PointsetSummary pointset = result.pointset;
    assertEquals("Missing one point", 1, pointset.missing.size());
    assertTrue("Missing correct point", pointset.missing.contains(FILTER_ALARM_PRESSURE_STATUS));
    assertEquals("No extra points", 0, pointset.extra.size());
  }

  @Test
  public void additionalPointsetEvents() {
    PointsetEvents messageObject = basePointsetEvents();
    messageObject.points.put(FLUX_READING, new PointPointsetEvents());
    MessageBundle bundle = getMessageBundle(EVENTS_SUBTYPE, POINTSET_SUBFOLDER, messageObject);
    validator.validateMessage(bundle);
    ValidationState report = getValidationReport();
    assertEquals("One error devices", 1, report.summary.error_devices.size());
    ValidationEvents result = getValidationResult(TestCommon.DEVICE_ID, EVENTS_SUBTYPE,
        POINTSET_SUBFOLDER);
    PointsetSummary points = result.pointset;
    assertEquals("No missing points", 0, points.missing.size());
    assertEquals("One extra point", 1, points.extra.size());
    assertTrue("Missing correct point", points.extra.contains(FLUX_READING));
  }

  @Test
  public void missingPointsetState() {
    PointsetState messageObject = basePointsetState();
    messageObject.points.remove(FILTER_ALARM_PRESSURE_STATUS);
    MessageBundle bundle = getMessageBundle(STATE_SUBTYPE, POINTSET_SUBFOLDER, messageObject);
    validator.validateMessage(bundle);
    ValidationState report = getValidationReport();
    assertEquals("One error devices", 1, report.summary.error_devices.size());
    ValidationEvents result = getValidationResult(TestCommon.DEVICE_ID, STATE_SUBTYPE,
        POINTSET_SUBFOLDER);
    List<String> missingPoints = result.pointset.missing;
    assertEquals("Missing one point", 1, missingPoints.size());
    assertTrue("Missing correct point", missingPoints.contains(FILTER_ALARM_PRESSURE_STATUS));
  }

  @Test
  public void lastSeenUpdate() {
    Validator.MessageBundle eventBundle = getMessageBundle(EVENTS_SUBTYPE, DISCOVERY_SUBFOLDER,
        new DiscoveryEvents());
    validator.validateMessage(eventBundle);

    advanceClockSec(10);

    Validator.MessageBundle configBundle = getMessageBundle(CONFIG_SUBTYPE, UPDATE_SUBFOLDER,
        new Config());
    validator.validateMessage(configBundle);

    // Only the event should update the last seen, since config is not from the device.
    ValidationState report = getValidationReport();
    DeviceValidationEvents deviceValidationEvents = report.devices.get(TestCommon.DEVICE_ID);
    Date lastSeen = deviceValidationEvents.last_seen;
    Instant parse = getInstant((String) eventBundle.message.get(TIMESTAMP_KEY));
    assertEquals("device last seen", isoConvert(Date.from(parse)), isoConvert(lastSeen));
  }

  @Test
  public void deviceMetadataUpdate() {
    Metadata messageObject = new Metadata();
    messageObject.version = TestCommon.UDMI_VERSION;
    messageObject.system = new SystemModel();
    messageObject.system.description = "Updated description";
    MessageBundle messageBundle = getMessageBundle(MODEL_SUBTYPE, UPDATE_SUBFOLDER, messageObject);

    validator.validateMessage(messageBundle);

    Map<String, ReportingDevice> reportingDevices = validator.getReportingDevices();
    assertEquals(messageObject.system.description,
        reportingDevices.get(TestCommon.DEVICE_ID).getMetadata().system.description);
  }

  @Test
  public void deviceDeleteMetadataUpdate() {
    Metadata messageObject = new Metadata();
    messageObject.version = TestCommon.UDMI_VERSION;
    messageObject.system = new SystemModel();
    messageObject.cloud = new CloudModel();
    messageObject.cloud.operation = ModelOperation.DELETE;
    MessageBundle messageBundle = getMessageBundle(MODEL_SUBTYPE, UPDATE_SUBFOLDER, messageObject);

    validator.validateMessage(messageBundle);

    Map<String, ReportingDevice> reportingDevices = validator.getReportingDevices();
    assertNull(reportingDevices.get(TestCommon.DEVICE_ID));
  }

  @Test
  public void addNewDeviceWithModelUpdate() {
    Metadata messageObject = new Metadata();
    messageObject.version = TestCommon.UDMI_VERSION;
    messageObject.system = new SystemModel();
    messageObject.system.description = "New description";
    MessageBundle messageBundle = getMessageBundle(MODEL_SUBTYPE, UPDATE_SUBFOLDER, messageObject);

    String newDeviceId = TestCommon.DEVICE_ID + "_1";
    messageBundle.attributes.put(DEVICE_ID_KEY, newDeviceId);

    validator.validateMessage(messageBundle);

    Map<String, ReportingDevice> reportingDevices = validator.getReportingDevices();
    Set<String> expectedDevices = validator.getExpectedDevices();

    assertTrue(expectedDevices.contains(newDeviceId));
    assertTrue(reportingDevices.containsKey(newDeviceId));
    assertEquals(messageObject.system.description,
        reportingDevices.get(newDeviceId).getMetadata().system.description);
  }

  @Test
  public void pendingDeviceLifecycle() {
    // 1. Device sends state message only -> should be marked as pending_devices
    State state = new State();
    state.timestamp = new Date();
    state.version = TestCommon.UDMI_VERSION;
    state.system = new SystemState();
    state.system.last_config = new Date();
    state.system.serial_no = "12345";
    state.system.hardware = new udmi.schema.StateSystemHardware();
    state.system.hardware.make = "Google";
    state.system.hardware.model = "UDMI";
    state.system.software = new java.util.HashMap<>();
    state.system.operation = new udmi.schema.StateSystemOperation();
    state.system.operation.operational = true;
    validator.validateMessage(getMessageBundle(STATE_SUBTYPE, UPDATE_SUBFOLDER, state));
    ValidationState report1 = getValidationReport();
    assertTrue("Device should be pending when only state received",
        report1.summary.pending_devices.contains(TestCommon.DEVICE_ID));

    // 2. Device subsequently sends telemetry -> transitions from pending_devices to correct_devices
    PointsetEvents pointsetEvents = basePointsetEvents();
    validator.validateMessage(getMessageBundle(EVENTS_SUBTYPE, POINTSET_SUBFOLDER, pointsetEvents));
    ValidationState report2 = getValidationReport();
    assertFalse("Device should no longer be pending after telemetry",
        report2.summary.pending_devices.contains(TestCommon.DEVICE_ID));
    assertTrue("Device should be marked correct after both state and telemetry",
        report2.summary.correct_devices.contains(TestCommon.DEVICE_ID));
  }

  @Test
  public void invalidTimestampFormat() throws Exception {
    PointsetEvents messageObject = basePointsetEvents();
    MessageBundle bundle = getMessageBundle(EVENTS_SUBTYPE, POINTSET_SUBFOLDER, messageObject);
    bundle.message.put("timestamp", "Jun 11, 2026, 8:04:00 AM");
    validator.validateMessage(bundle);
    ValidationState report = getValidationReport();
    assertEquals("One error summary", 1, report.summary.error_devices.size());
    ValidationEvents result = getValidationResult(TestCommon.DEVICE_ID, EVENTS_SUBTYPE,
        POINTSET_SUBFOLDER);
    boolean hasTimestampError = result.errors.stream()
        .anyMatch(entry -> (entry.message.toLowerCase().contains("timestamp")
            || entry.detail.toLowerCase().contains("timestamp")
            || entry.message.contains("could not be parsed"))
            && Category.VALIDATION_DEVICE_CONTENT.equals(entry.category));
    assertTrue("Should have timestamp error", hasTimestampError);
  }

  @Test
  public void excessivePresentValuePrecision() {
    PointsetEvents messageObject = basePointsetEvents();
    messageObject.points.get(FILTER_DIFFERENTIAL_PRESSURE_SETPOINT)
        .present_value = 296.04999961853025;
    MessageBundle bundle = getMessageBundle(EVENTS_SUBTYPE, POINTSET_SUBFOLDER, messageObject);
    validator.validateMessage(bundle);
    ValidationState report = getValidationReport();
    assertEquals("One error summary", 1, report.summary.error_devices.size());
    ValidationEvents result = getValidationResult(TestCommon.DEVICE_ID, EVENTS_SUBTYPE,
        POINTSET_SUBFOLDER);
    boolean hasPrecisionError = result.errors.stream()
        .anyMatch(entry -> entry.message.contains("excessive decimal precision")
            && Category.VALIDATION_DEVICE_CONTENT.equals(entry.category));
    assertTrue("Should have precision error", hasPrecisionError);
  }

  @Test
  public void baselineValueMismatch() {
    PointsetEvents messageObject = basePointsetEvents();
    messageObject.points.get(FILTER_DIFFERENTIAL_PRESSURE_SETPOINT).present_value = 20;
    MessageBundle bundle = getMessageBundle(EVENTS_SUBTYPE, POINTSET_SUBFOLDER, messageObject);
    validator.validateMessage(bundle);
    ValidationState report = getValidationReport();
    assertEquals("One error summary", 1, report.summary.error_devices.size());
    ValidationEvents result = getValidationResult(TestCommon.DEVICE_ID, EVENTS_SUBTYPE,
        POINTSET_SUBFOLDER);
    boolean hasBaselineError = result.errors.stream()
        .anyMatch(entry -> entry.message.contains("baseline_value")
            && Category.VALIDATION_DEVICE_CONTENT.equals(entry.category));
    assertTrue("Should have baseline_value error", hasBaselineError);
  }

  @Test
  public void baselineToleranceOutOfRange() {
    PointsetEvents messageObject = basePointsetEvents();
    messageObject.points.get(FILTER_DIFFERENTIAL_PRESSURE_SENSOR).present_value = 15;
    MessageBundle bundle = getMessageBundle(EVENTS_SUBTYPE, POINTSET_SUBFOLDER, messageObject);
    validator.validateMessage(bundle);
    ValidationState report = getValidationReport();
    assertEquals("One error summary", 1, report.summary.error_devices.size());
    ValidationEvents result = getValidationResult(TestCommon.DEVICE_ID, EVENTS_SUBTYPE,
        POINTSET_SUBFOLDER);
    boolean hasBaselineError = result.errors.stream()
        .anyMatch(entry -> entry.message.contains("baseline_value")
            && Category.VALIDATION_DEVICE_CONTENT.equals(entry.category));
    assertTrue("Should have baseline_tolerance error", hasBaselineError);
  }

  @Test
  public void missingAndExprPointsOmittedValidation() {
    Metadata deviceMetadata = validator.getReportingDevices().get(TestCommon.DEVICE_ID)
        .getMetadata();
    udmi.schema.PointPointsetModel missingModel = new udmi.schema.PointPointsetModel();
    missingModel.type = "missing";
    deviceMetadata.pointset.points.put("unimplemented_sensor", missingModel);

    udmi.schema.PointPointsetModel exprModel = new udmi.schema.PointPointsetModel();
    exprModel.expr = "VAV-3:supply_air_flowrate_sensor - VAV-1:supply_air_flowrate_sensor";
    deviceMetadata.pointset.points.put("derived_sensor", exprModel);

    PointsetEvents validEvents = basePointsetEvents();
    validator.validateMessage(getMessageBundle(EVENTS_SUBTYPE, POINTSET_SUBFOLDER, validEvents));
    PointsetState validState = basePointsetState();
    validator.validateMessage(getMessageBundle(STATE_SUBTYPE, POINTSET_SUBFOLDER, validState));
    ValidationState validReport = getValidationReport();
    assertEquals("No error devices when missing/expr points omitted",
        0, validReport.summary.error_devices.size());
  }

  @Test
  public void reportedMissingPointFlaggedAsExtra() {
    Metadata deviceMetadata = validator.getReportingDevices().get(TestCommon.DEVICE_ID)
        .getMetadata();
    udmi.schema.PointPointsetModel missingModel = new udmi.schema.PointPointsetModel();
    missingModel.type = "missing";
    deviceMetadata.pointset.points.put("unimplemented_sensor", missingModel);

    PointsetEvents extraMissingEvents = basePointsetEvents();
    extraMissingEvents.points.put("unimplemented_sensor", new PointPointsetEvents());
    validator.validateMessage(
        getMessageBundle(EVENTS_SUBTYPE, POINTSET_SUBFOLDER, extraMissingEvents));
    ValidationState report = getValidationReport();
    assertEquals("One error device when missing point is reported",
        1, report.summary.error_devices.size());
    ValidationEvents invalidResult = getValidationResult(TestCommon.DEVICE_ID, EVENTS_SUBTYPE,
        POINTSET_SUBFOLDER);
    assertTrue("Reported missing point flagged in extra",
        invalidResult.pointset.extra.contains("unimplemented_sensor"));
  }

  @Test
  public void invalidUufiControlOnConfigChannelFlagged() {
    MessageBundle bundle = getMessageBundle(CONFIG_SUBTYPE, POINTSET_SUBFOLDER, new HashMap<>());
    bundle.attributes.put("plane", "control");
    bundle.attributes.put("source", "udmis");
    bundle.attributes.put("principal", "client-1");
    bundle.message.put("version", TestCommon.UDMI_VERSION);
    bundle.message.put("control", Map.of("unexpected_field", true));

    validator.validateMessage(bundle);

    ReportingDevice device = validator.getReportingDevices().get(TestCommon.DEVICE_ID);
    assertTrue("Invalid control_uufi on config channel must be validated and flagged",
        device.hasErrors());
  }

  @Test
  public void uufiBareStringPayloadRejected() {
    MessageBundle bundle = getMessageBundle(EVENTS_SUBTYPE, POINTSET_SUBFOLDER, new HashMap<>());
    bundle.attributes.put("plane", "data");
    bundle.attributes.put("source", "udmis");
    bundle.attributes.put("principal", "client-1");
    bundle.message = null;
    bundle.rawMessage = "\"missing\"";

    validator.validateMessage(bundle);

    ValidationState report = getValidationReport();
    assertEquals("Bare JSON string on UUFI channel must fail validation",
        1, report.summary.error_devices.size());
  }

  @Test
  public void validUufiControlActionAndResultAccepted() {
    UufiControl actionCtrl = new UufiControl();
    actionCtrl.timestamp = new Date();
    actionCtrl.version = TestCommon.UDMI_VERSION;
    actionCtrl.control = new UufiControlBlock();
    actionCtrl.control.action = UufiControlBlock.Action.DELETE;

    MessageBundle actionBundle = getMessageBundle(CONFIG_SUBTYPE, POINTSET_SUBFOLDER, actionCtrl);
    actionBundle.attributes.put("plane", "control");
    actionBundle.attributes.put("source", "client-1");
    actionBundle.attributes.put("principal", "client-1");
    validator.validateMessage(actionBundle);

    UufiControl resultCtrl = new UufiControl();
    resultCtrl.timestamp = new Date();
    resultCtrl.version = TestCommon.UDMI_VERSION;
    resultCtrl.control = new UufiControlBlock();
    resultCtrl.control.result = UufiControlBlock.Result.MISSING;

    MessageBundle resultBundle = getMessageBundle(CONFIG_SUBTYPE, POINTSET_SUBFOLDER, resultCtrl);
    resultBundle.attributes.put("plane", "control");
    resultBundle.attributes.put("source", "udmis");
    resultBundle.attributes.put("principal", "client-1");
    validator.validateMessage(resultBundle);

    UufiControl conflictCtrl = new UufiControl();
    conflictCtrl.timestamp = new Date();
    conflictCtrl.version = TestCommon.UDMI_VERSION;
    conflictCtrl.control = new UufiControlBlock();
    conflictCtrl.control.result = UufiControlBlock.Result.CONFLICT;
    conflictCtrl.control.status = new Entry();
    conflictCtrl.control.status.message = "stale updateFrom";
    conflictCtrl.control.status.category = Category.SYSTEM_CONFIG_APPLY;
    conflictCtrl.control.status.level = Level.WARNING.value();
    conflictCtrl.control.status.timestamp = new Date();

    MessageBundle conflictBundle =
        getMessageBundle(CONFIG_SUBTYPE, POINTSET_SUBFOLDER, conflictCtrl);
    conflictBundle.attributes.put("plane", "control");
    conflictBundle.attributes.put("source", "udmis");
    conflictBundle.attributes.put("principal", "client-1");
    conflictBundle.attributes.put("updateFrom", "5");
    validator.validateMessage(conflictBundle);

    UufiControl deletedCtrl = new UufiControl();
    deletedCtrl.timestamp = new Date();
    deletedCtrl.version = TestCommon.UDMI_VERSION;
    deletedCtrl.control = new UufiControlBlock();
    deletedCtrl.control.result = UufiControlBlock.Result.DELETED;

    MessageBundle deletedBundle = getMessageBundle(CONFIG_SUBTYPE, POINTSET_SUBFOLDER, deletedCtrl);
    deletedBundle.attributes.put("plane", "control");
    deletedBundle.attributes.put("source", "udmis");
    deletedBundle.attributes.put("principal", "client-1");
    validator.validateMessage(deletedBundle);

    ReportingDevice device = validator.getReportingDevices().get(TestCommon.DEVICE_ID);
    assertFalse("Valid control_uufi action and result payloads must pass validation",
        device.hasErrors());

    // Consecutive invalid control_uufi must NOT be skipped by 1-hour throttle
    MessageBundle invalidConsecutive =
        getMessageBundle(CONFIG_SUBTYPE, POINTSET_SUBFOLDER, new HashMap<>());
    invalidConsecutive.attributes.put("plane", "control");
    invalidConsecutive.attributes.put("source", "udmis");
    invalidConsecutive.attributes.put("principal", "client-1");
    invalidConsecutive.message.put("version", TestCommon.UDMI_VERSION);
    invalidConsecutive.message.put("timestamp", "2026-11-24T19:00:01Z");
    invalidConsecutive.message.put("control", Map.of("result", "error"));
    validator.validateMessage(invalidConsecutive);
    assertTrue("Consecutive invalid control_uufi must not be throttled",
        device.hasErrors());
  }

  @Test
  public void uufiStateQueryAndScopedStateReplyDoNotUpdateDeviceLastSeen() {
    UufiControl queryCtrl = new UufiControl();
    queryCtrl.timestamp = new Date();
    queryCtrl.version = TestCommon.UDMI_VERSION;
    queryCtrl.control = new UufiControlBlock();
    queryCtrl.control.action = UufiControlBlock.Action.QUERY;

    MessageBundle stateQuery = getMessageBundle(STATE_SUBTYPE, POINTSET_SUBFOLDER, queryCtrl);
    stateQuery.attributes.put("plane", "control");
    stateQuery.attributes.put("source", "client-1");
    stateQuery.attributes.put("principal", "client-1");
    validator.validateMessage(stateQuery);

    MessageBundle scopedState = getMessageBundle(STATE_SUBTYPE, POINTSET_SUBFOLDER,
        new HashMap<>(Map.of("value_state", "applied")));
    scopedState.message.remove("timestamp");
    scopedState.attributes.put("plane", "data");
    scopedState.attributes.put("source", "udmis");
    scopedState.attributes.put("principal", "client-1");
    scopedState.attributes.put("subSetKey", "zone_temp");
    validator.validateMessage(scopedState);

    ReportingDevice device = validator.getReportingDevices().get(TestCommon.DEVICE_ID);
    assertFalse("Valid state query and scoped state entry should pass", device.hasErrors());
    assertEquals("control_uufi and scoped state reply must not update device lastSeen",
        new Date(0), device.getLastSeen());
  }

  @Test
  public void uufiSubSetKeyEntrySchemasAndUnsupportedFolderValidated() {
    MessageBundle validPoint = getMessageBundle(CONFIG_SUBTYPE, POINTSET_SUBFOLDER,
        new HashMap<>(Map.of("set_value", 22.5)));
    validPoint.message.remove("timestamp");
    validPoint.attributes.put("plane", "data");
    validPoint.attributes.put("source", "udmis");
    validPoint.attributes.put("principal", "client-1");
    validPoint.attributes.put("subSetKey", "zone_temp");
    validPoint.attributes.put("updateFrom", "3");
    validator.validateMessage(validPoint);

    ReportingDevice device = validator.getReportingDevices().get(TestCommon.DEVICE_ID);
    assertFalse("Valid bare PointPointsetConfig subSetKey entry must pass validation",
        device.hasErrors());

    MessageBundle unsupportedFolder = getMessageBundle(CONFIG_SUBTYPE, "system",
        new HashMap<>(Map.of("min_loglevel", 300)));
    unsupportedFolder.message.remove("timestamp");
    unsupportedFolder.attributes.put("plane", "data");
    unsupportedFolder.attributes.put("source", "client-1");
    unsupportedFolder.attributes.put("principal", "client-1");
    unsupportedFolder.attributes.put("subSetKey", "foo");
    validator.validateMessage(unsupportedFolder);

    assertTrue("Unsupported scoped config subFolder must record validation error",
        device.hasErrors());

    MessageBundle invalidPoint = getMessageBundle(CONFIG_SUBTYPE, POINTSET_SUBFOLDER,
        new HashMap<>(Map.of("version", TestCommon.UDMI_VERSION, "set_value", 22.5)));
    invalidPoint.message.remove("timestamp");
    invalidPoint.attributes.put("plane", "data");
    invalidPoint.attributes.put("source", "udmis");
    invalidPoint.attributes.put("principal", "client-1");
    invalidPoint.attributes.put("subSetKey", "zone_temp");
    validator.validateMessage(invalidPoint);

    assertTrue("Value-only PointPointsetConfig containing root version must fail validation",
        device.hasErrors());
  }

  @Test
  public void nonUufiDeviceMessageWithoutPlaneNotReclassifiedAsUufiControl() {
    UufiControl spoofedControl = new UufiControl();
    spoofedControl.timestamp = new Date();
    spoofedControl.version = TestCommon.UDMI_VERSION;
    spoofedControl.control = new UufiControlBlock();
    spoofedControl.control.status = new Entry();
    spoofedControl.control.status.message = "Not a pointset event";
    spoofedControl.control.status.category = Category.SYSTEM_CONFIG_PARSE;
    spoofedControl.control.status.level = Level.INFO.value();
    spoofedControl.control.status.timestamp = new Date();

    MessageBundle bundle = getMessageBundle(EVENTS_SUBTYPE, POINTSET_SUBFOLDER, spoofedControl);
    // Even with source=udmis and principal set, missing plane means non-UUFI.
    bundle.attributes.put("source", "udmis");
    bundle.attributes.put("principal", "deadbeef");

    validator.validateMessage(bundle);

    ValidationState report = getValidationReport();
    assertEquals("Message without envelope.plane must not pass as control_uufi",
        1, report.summary.error_devices.size());
  }

  @Test
  public void reflectedNonUufiMessageWithSourceAndPrincipalNotReclassifiedAsUufiControl() {
    UufiControl spoofedControl = new UufiControl();
    spoofedControl.timestamp = new Date();
    spoofedControl.version = TestCommon.UDMI_VERSION;
    spoofedControl.control = new UufiControlBlock();
    spoofedControl.control.status = new Entry();
    spoofedControl.control.status.message = "Reflected spoof";
    spoofedControl.control.status.category = Category.SYSTEM_CONFIG_PARSE;
    spoofedControl.control.status.level = Level.INFO.value();
    spoofedControl.control.status.timestamp = new Date();

    MessageBundle bundle = getMessageBundle(EVENTS_SUBTYPE, POINTSET_SUBFOLDER, spoofedControl);
    bundle.attributes.put("source", "pubsub+implicit");
    bundle.attributes.put("principal", "deadbeef");

    validator.validateMessage(bundle);

    ValidationState report = getValidationReport();
    assertEquals(
        "Reflected PubSub message without plane must not pass as control_uufi",
        1, report.summary.error_devices.size());
  }

}
